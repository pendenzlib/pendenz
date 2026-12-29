package io.github.pendenzlib.cycle

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.PostgresOperatorDdlGenerator
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Successor cycles against PostgreSQL (ADR 0067): the successor is written in the transaction of the start,
 * and the pass calls it off behind a predecessor that was cancelled by any way.
 */
class SuccessorCycleEndToEndTest {
    data class Invoice(
        val invoiceId: Long,
        val customer: String,
    )

    @Serializable
    data class InvoiceRun(
        val month: String,
    )

    private val columns = listOf(PayloadColumn("invoice_id", SqlType.BIGINT), PayloadColumn("customer", SqlType.TEXT))

    private fun type(
        name: String,
        retention: Retention = Retention.Keep,
    ): TaskType<Invoice> =
        TaskType.withColumnPayload(
            name,
            columns,
            toColumnValues = { mapOf("invoice_id" to it.invoiceId, "customer" to it.customer) },
            toPayload = { Invoice(it.getLong("invoice_id"), it.getString("customer")) },
            retryPolicy = NoRetryPolicy,
            retention = retention,
        )

    private val sendInvoice = type("send-invoice")
    private val sendReminder = type("send-reminder")
    private val archive = type("archive-invoice")
    private val startRunType = TaskType.withJsonPayload<InvoiceRun>("start-invoice-run", retryPolicy = NoRetryPolicy)
    private val bySuccessor = "successor:send-invoice"

    private lateinit var suffix: String
    private lateinit var table: TaskTable<Long>
    private lateinit var cycleTable: CycleTable<Long>
    private lateinit var invoices: String
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()
    private val held = mutableListOf<Connection>()
    private val events = CopyOnWriteArrayList<String>()

    private val recording =
        object : TaskListener<Long> {
            override fun onCycleMoved(event: CycleEvent<Long>) {
                events += "${event.operation} #${event.id} ${event.taskType} by ${event.actor}"
            }
        }

    @BeforeEach
    fun createTables() {
        suffix = db.uniqueSuffix()
        table = TaskTable(name = "task_$suffix")
        cycleTable = CycleTable(name = "cycle_$suffix")
        invoices = "invoice_$suffix"
        db.sql(PostgresDdlGenerator.createTable(table, sendInvoice, startRunType))
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        db.sql(PostgresOperatorDdlGenerator.createFunctions(table, cycleTable))
        db.sql("""CREATE TABLE "$invoices" (id bigint PRIMARY KEY, customer text NOT NULL)""")
        (1..3).forEach { db.sql("""INSERT INTO "$invoices" VALUES ($it, 'customer-$it')""") }
    }

    @AfterEach
    fun stopWorkersAndReleaseLocks() =
        runBlocking<Unit> {
            held.forEach { runCatching { it.rollback() }.also { _ -> it.close() } }
            workers.forEach { it.cancelAndJoin() }
        }

    private val openInvoices get() = """SELECT id, customer FROM "$invoices" ORDER BY id"""

    /**
     * A queue on the tables of the test whose types take their planned cycles from the open invoices, with
     * the rule that a cycle of reminders follows every cycle of invoices unless [rules] says otherwise.
     */
    private fun queue(
        clock: Clock = Clock.systemUTC(),
        invoiceType: TaskType<Invoice> = sendInvoice,
        reminderType: TaskType<Invoice> = sendReminder,
        rules: Pendenz.Builder<Long>.() -> Unit = { cycleAfter(invoiceType, reminderType) },
    ): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            enableCycles(cycleTable)
            clock(clock)
            register(invoiceType) { _, _ -> }
            register(reminderType) { _, _ -> }
            cycleSource(invoiceType) { CycleTaskDefinition.query(openInvoices) }
            cycleSource(reminderType) { CycleTaskDefinition.query(openInvoices) }
            listener(recording)
            rules()
        }

    private fun startWorker(pendenz: Pendenz<Long>): Job {
        val options =
            WorkerOptions(
                parallelism = 2,
                pollInterval = Duration.ofMillis(50),
                heartbeatInterval = Duration.ofMillis(100),
                lockTimeout = Duration.ofSeconds(5),
                maintenanceInterval = Duration.ofHours(1),
                cycleInterval = Duration.ofMillis(50),
            )
        return pendenz.startWorker(scope, options).also { workers += it }
    }

    private suspend fun Pendenz<Long>.statusOf(id: Long): CycleStatus = cycles.find(id)!!.status

    private fun cyclesOf(type: TaskType<*>): Long =
        db.count("""SELECT count(*) FROM "${cycleTable.name}" WHERE task_type = '${type.name}'""")

    private fun allCycles(): Long = db.count("""SELECT count(*) FROM "${cycleTable.name}"""")

    /** The one cycle that is planned behind the cycle [id]. */
    private fun successorOf(id: Long): Long =
        db.long("""SELECT id FROM "${cycleTable.name}" WHERE predecessor_id = $id""")

    private fun tasksOf(cycle: Long): Long =
        db.count("""SELECT count(*) FROM "${table.name}" WHERE lane = 'cycle:$cycle'""")

    /** Runs [statement] on a connection of its own and leaves the transaction open; closed after the test. */
    private fun holding(statement: String): Connection {
        val connection = db.dataSource.connection.also { held += it }
        connection.autoCommit = false
        connection.createStatement().use { it.execute(statement) }
        return connection
    }

    /** Waits until one statement on this test's tables waits for a lock another transaction holds. */
    private fun awaitWaitingForALock() {
        await atMost Duration.ofSeconds(10) untilAsserted {
            val waiting =
                db.count(
                    """
                    SELECT count(*) FROM pg_stat_activity
                    WHERE wait_event_type = 'Lock' AND query LIKE '%$suffix%' AND pid <> pg_backend_pid()
                    """.trimIndent(),
                )
            assertThat(waiting).isEqualTo(1)
        }
    }

    /** A cycle of invoices that was started and cancelled, and the successor its start planned. */
    private suspend fun Pendenz<Long>.cancelledCycle(): Pair<Long, Long> {
        val started = cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
        cycles.cancel(started)
        return started to successorOf(started)
    }

    @Nested
    inner class TransactionOfTheStart {
        @Test
        fun `start - inside the caller's transaction, rolled back - neither cycle exists`() {
            // Arrange
            val pendenz = queue()

            // Act
            db.dataSource.connection.use { connection ->
                connection.autoCommit = false
                pendenz.cycles.start(connection, sendInvoice, CycleTaskDefinition.query(openInvoices))
                connection.rollback()
            }

            assertThat(allCycles()).isZero()
        }

        @Test
        fun `start - inside the caller's transaction, committed - the cycle and its successor exist`() {
            // Arrange
            val pendenz = queue()

            // Act
            val started =
                db.dataSource.connection.use { connection ->
                    connection.autoCommit = false
                    pendenz.cycles.start(connection, sendInvoice, CycleTaskDefinition.query(openInvoices)).also {
                        connection.commit()
                    }
                }

            // Assert
            assertThat(cyclesOf(sendInvoice)).isEqualTo(1)
            assertThat(cyclesOf(sendReminder)).isEqualTo(1)
            val creator = db.string("""SELECT created_by FROM "${cycleTable.name}" WHERE predecessor_id = $started""")
            assertThat(creator).isEqualTo(bySuccessor)
        }

        @Test
        fun `pass - cycle table refuses the successor of a planned cycle - it stays PLANNED without tasks`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val planned = pendenz.cycles.plan(sendInvoice)
                db.sql("""ALTER TABLE "${cycleTable.name}" ADD CHECK (task_type <> 'send-reminder')""")

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(planned)).isEqualTo(CycleStatus.PLANNED)
                assertThat(tasksOf(planned)).isZero()
                assertThat(cyclesOf(sendReminder)).isZero()
            }

        @Test
        fun `pass - planned cycle of a type with a rule from a query - ACTIVE with its tasks and one successor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val planned = pendenz.cycles.plan(sendInvoice)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(planned)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(tasksOf(planned)).isEqualTo(3)
                assertThat(pendenz.statusOf(successorOf(planned))).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `context startCycle - cycle table refuses the successor - the task is FAILED, no cycle exists`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    queue {
                        register(
                            startRunType,
                        ) { ctx, _ -> ctx.startCycle(sendInvoice, CycleTaskDefinition.query(openInvoices)) }
                        cycleAfter(sendInvoice, sendReminder)
                    }
                db.sql("""ALTER TABLE "${cycleTable.name}" ADD CHECK (task_type <> 'send-reminder')""")
                val starting = pendenz.enqueue(startRunType, InvoiceRun("October"))

                // Act
                pendenz.runPending()

                // Assert
                val task = pendenz.find(starting)!!
                assertThat(task.status).isEqualTo(TaskStatus.FAILED)
                assertThat(task.lastError).contains("OutcomeNotRecordedException")
                assertThat(allCycles()).isZero()
            }

        @Test
        fun `pass - two queues at once for one due cycle - one starts it, and one successor is planned`() =
            runBlocking<Unit> {
                // Arrange
                val first = queue()
                val second = queue()
                val planned = first.cycles.plan(sendInvoice)
                val invoicesLocked = holding("""LOCK TABLE "$invoices" IN ACCESS EXCLUSIVE MODE""")
                val starting = scope.async(Dispatchers.IO) { first.runMaintenance() }
                awaitWaitingForALock()

                // Act
                second.runMaintenance()

                // Assert
                invoicesLocked.commit()
                starting.await()
                second.runMaintenance()
                assertThat(first.statusOf(planned)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cyclesOf(sendReminder)).isEqualTo(1)
            }
    }

    @Nested
    inner class CallOff {
        private val weekly = Retention.delete(Duration.ofDays(7))
        private val clock = MutableClock(Instant.now())

        private val fleetingInvoice = type("send-invoice", weekly)

        /** A queue whose two types are deleted a week after they finished, on the clock of the test. */
        private fun fleeting(): Pendenz<Long> = queue(clock, fleetingInvoice, type("send-reminder", weekly))

        @Test
        fun `worker - predecessor cancelled with the generated function - its pass calls the successor off`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val started = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                val successor = successorOf(started)
                db.long("""SELECT "${cycleTable.name}_cancel"($started, 0)::int""")
                events.clear()

                // Act
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { pendenz.statusOf(successor) }).isEqualTo(CycleStatus.CANCELLED)
                    assertThat(events).containsExactly("CANCEL_CYCLE #$successor send-reminder by $bySuccessor")
                }
            }

        @Test
        fun `pass - predecessor cancelled with an UPDATE - calls the successor off, retention removes both rows`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = fleeting()
                val started = pendenz.cycles.start(fleetingInvoice, CycleTaskDefinition.of(emptyList()))
                val successor = successorOf(started)
                db.sql(
                    """UPDATE "${cycleTable.name}" SET status = 'CANCELLED', finished_at = now() WHERE id = $started""",
                )

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.CANCELLED)
                clock.advance(Duration.ofDays(8))
                pendenz.runMaintenance()
                assertThat(allCycles()).isZero()
            }

        @ParameterizedTest
        @ValueSource(strings = ["NULL", "'later'", "'any'"])
        fun `pass - awaited_predecessor_end set with SQL to a value that is none - called off as for FINISHED`(
            end: String,
        ) = runBlocking<Unit> {
            // Arrange
            val pendenz = queue()
            val (_, successor) = pendenz.cancelledCycle()
            db.sql("""UPDATE "${cycleTable.name}" SET awaited_predecessor_end = $end WHERE id = $successor""")

            // Act
            pendenz.runMaintenance()

            assertThat(pendenz.statusOf(successor)).describedAs("end %s", end).isEqualTo(CycleStatus.CANCELLED)
        }

        @Test
        fun `pass - rule with ANY, predecessor CANCELLED - the successor starts with its tasks`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue { cycleAfter(sendInvoice, sendReminder, AwaitedPredecessorEnd.ANY) }
                val (_, successor) = pendenz.cancelledCycle()

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(tasksOf(successor)).isEqualTo(3)
            }

        @Test
        fun `pass - the successor's row is held by another transaction - leaves it, and calls it off afterwards`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val (_, successor) = pendenz.cancelledCycle()
                val holder = holding("""SELECT 1 FROM "${cycleTable.name}" WHERE id = $successor FOR UPDATE""")

                // Act
                pendenz.runMaintenance()

                // Assert
                val whileHeld = pendenz.cycles.find(successor)!!
                assertThat(whileHeld.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(whileHeld.version).isZero()
                holder.rollback()
                pendenz.runMaintenance()
                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.CANCELLED)
            }

        @Test
        fun `pass - the holder of the row replans it to ANY with a start ahead and commits - stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val (_, successor) = pendenz.cancelledCycle()
                val replanning =
                    holding(
                        """
                        UPDATE "${cycleTable.name}"
                        SET awaited_predecessor_end = 'ANY', starts_at = now() + interval '1 hour' WHERE id = $successor
                        """.trimIndent(),
                    )

                // Act
                pendenz.runMaintenance()

                // Assert
                replanning.commit()
                pendenz.runMaintenance()
                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - successor that cycles cancel has cancelled - reports nothing for it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val (_, successor) = pendenz.cancelledCycle()
                pendenz.cycles.cancel(successor, actor = "release-manager")
                events.clear()

                // Act
                pendenz.runMaintenance()

                assertThat(events).isEmpty()
            }

        @Test
        fun `pass - successor of a rule the queue does not have - calls it off, its listener hears the type`() =
            runBlocking<Unit> {
                // Arrange
                val (_, successor) = queue().cancelledCycle()
                val other =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableCycles(cycleTable)
                        register(archive) { _, _ -> }
                        register(startRunType) { _, _ -> }
                        cycleSource(archive) { CycleTaskDefinition.query(openInvoices) }
                        listener(recording)
                        cycleAfter(startRunType, archive)
                    }
                events.clear()

                // Act
                other.runMaintenance()

                // Assert
                assertThat(other.statusOf(successor)).isEqualTo(CycleStatus.CANCELLED)
                assertThat(events).containsExactly("CANCEL_CYCLE #$successor send-reminder by $bySuccessor")
            }

        @Test
        fun `pass - queue without a rule - leaves the successor behind the cancelled cycle PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val (_, successor) = queue().cancelledCycle()
                val withoutARule = queue {}

                // Act
                withoutARule.runMaintenance()

                assertThat(withoutARule.statusOf(successor)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - the database refuses the call-off - a planned cycle that is due is still started`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val (_, successor) = pendenz.cancelledCycle()
                val due = pendenz.cycles.plan(sendInvoice)
                db.sql(
                    """
                    ALTER TABLE "${cycleTable.name}"
                    ADD CHECK (status <> 'CANCELLED' OR created_by IS NULL OR created_by NOT LIKE 'successor:%')
                    """.trimIndent(),
                )

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.PLANNED)
                assertThat(pendenz.statusOf(due)).isEqualTo(CycleStatus.ACTIVE)
            }
    }

    @Nested
    inner class HandlerOfThePredecessor {
        private val running = CountDownLatch(1)
        private val released = CountDownLatch(1)

        @AfterEach
        fun letTheHandlerReturn() = released.countDown()

        @Test
        fun `pass - predecessor cancelled while a handler of it still runs - the successor is called off`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableCycles(cycleTable)
                        // Tells that it runs and then ignores a cancellation until the test releases it
                        register(sendInvoice) { _, _ ->
                            running.countDown()
                            released.await(10, TimeUnit.SECONDS)
                        }
                        register(sendReminder) { _, _ -> }
                        cycleSource(sendReminder) { CycleTaskDefinition.query(openInvoices) }
                        cycleAfter(sendInvoice, sendReminder)
                    }
                val started =
                    pendenz.cycles.start(
                        sendInvoice,
                        CycleTaskDefinition.of(listOf(Invoice(1, "customer-1"))),
                    )
                val successor = successorOf(started)
                startWorker(pendenz)
                check(running.await(10, TimeUnit.SECONDS)) { "the handler did not start" }
                pendenz.cycles.cancel(started)

                // Act
                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.CANCELLED)
            }
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
