package io.github.pendenzlib.cycle

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.RetryPolicy
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.CycleColumnMapping
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.PostgresOperatorDdlGenerator
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * Planned cycles against PostgreSQL (ADR 0057): the pass of a worker, the start from a query, the locks of a
 * start that is running, and the generated SQL.
 */
class PlannedCycleEndToEndTest {
    data class Invoice(
        val invoiceId: Long,
        val customer: String,
    )

    private val columns = listOf(PayloadColumn("invoice_id", SqlType.BIGINT), PayloadColumn("customer", SqlType.TEXT))

    private fun type(
        name: String,
        retryPolicy: RetryPolicy = NoRetryPolicy,
        retention: Retention = Retention.Keep,
    ): TaskType<Invoice> =
        TaskType.withColumnPayload(
            name,
            columns,
            toColumnValues = { mapOf("invoice_id" to it.invoiceId, "customer" to it.customer) },
            toPayload = { Invoice(it.getLong("invoice_id"), it.getString("customer")) },
            retryPolicy = retryPolicy,
            retention = retention,
        )

    private val sendInvoice = type("send-invoice")
    private val sendReminder = type("send-reminder")
    private val clock = MutableClock()
    private val oneHour = Duration.ofHours(1)

    private lateinit var suffix: String
    private lateinit var table: TaskTable<Long>
    private lateinit var cycleTable: CycleTable<Long>
    private lateinit var invoices: String
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()
    private val held = mutableListOf<Connection>()

    @BeforeEach
    fun createTables() {
        suffix = db.uniqueSuffix()
        table = TaskTable(name = "task_$suffix")
        cycleTable = CycleTable(name = "cycle_$suffix")
        invoices = "invoice_$suffix"
        db.sql(PostgresDdlGenerator.createTable(table, sendInvoice))
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        db.sql(PostgresDdlGenerator.createCycleProgressView(table, cycleTable))
        db.sql(PostgresOperatorDdlGenerator.createFunctions(table, cycleTable))
        db.sql("""CREATE TABLE "$invoices" (id bigint PRIMARY KEY, customer text NOT NULL)""")
        (1..5).forEach { db.sql("""INSERT INTO "$invoices" VALUES ($it, 'customer-$it')""") }
    }

    @AfterEach
    fun stopWorkersAndReleaseLocks() =
        runBlocking<Unit> {
            held.forEach { runCatching { it.rollback() }.also { _ -> it.close() } }
            workers.forEach { it.cancelAndJoin() }
        }

    private val openInvoices get() = """SELECT id, customer FROM "$invoices" ORDER BY id"""

    /**
     * A queue on the tables of the test with both types and a source for each: the open invoices. [failing]
     * makes the handler of invoice 3 fail, [configure] adds to the builder.
     */
    private fun queue(
        clock: Clock = Clock.systemUTC(),
        failing: Boolean = false,
        invoiceSource: CycleSource<Long, Invoice>? = CycleSource { CyclePlan(CycleTaskDefinition.query(openInvoices)) },
        configure: Pendenz.Builder<Long>.() -> Unit = {},
    ): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            enableCycles(cycleTable)
            clock(clock)
            register(sendInvoice) { _, invoice -> check(!failing || invoice.invoiceId != 3L) { "printer jam" } }
            register(sendReminder) { _, _ -> }
            if (invoiceSource != null) cycleSource(sendInvoice, invoiceSource)
            cycleSource(sendReminder) { CycleTaskDefinition.query(openInvoices) }
            configure()
        }

    private fun startWorker(
        pendenz: Pendenz<Long>,
        cycleInterval: Duration?,
        maintenanceInterval: Duration,
    ): Job {
        val options =
            WorkerOptions(
                parallelism = 4,
                pollInterval = Duration.ofMillis(50),
                heartbeatInterval = Duration.ofMillis(100),
                lockTimeout = Duration.ofSeconds(5),
                maintenanceInterval = maintenanceInterval,
                cycleInterval = cycleInterval,
            )
        return pendenz.startWorker(scope, options).also { workers += it }
    }

    private suspend fun Pendenz<Long>.statusOf(id: Long): CycleStatus = cycles.find(id)!!.status

    private fun tasksOf(cycle: Long): Long =
        db.count("""SELECT count(*) FROM "${table.name}" WHERE lane = 'cycle:$cycle'""")

    /** A cycle of invoices that ran and is FINISHED; with a queue that fails, its third task is FAILED. */
    private suspend fun Pendenz<Long>.finishedCycle(): Long {
        val id = cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
        runPending()
        runMaintenance()
        return id
    }

    private fun failedTaskOf(cycle: Long): Long =
        db.long("""SELECT id FROM "${table.name}" WHERE lane = 'cycle:$cycle' AND status = 'FAILED'""")

    /** Runs [statement] on a connection of its own and leaves the transaction open; closed after the test. */
    private fun holding(statement: String): Connection {
        val connection = db.dataSource.connection.also { held += it }
        connection.autoCommit = false
        connection.createStatement().use { it.execute(statement) }
        return connection
    }

    /**
     * Locks the invoice table, so that a start whose source reads it waits in its `INSERT ... SELECT`, with
     * the row of its planned cycle locked, until the returned connection commits.
     */
    private fun holdingTheInvoices(): Connection = holding("""LOCK TABLE "$invoices" IN ACCESS EXCLUSIVE MODE""")

    /**
     * The data source of the test, whose connections wait in `commit` for [mayCommit] when the thread has set
     * [nextCommitWaits], once per setting; [atCommit] tells that a commit waits. So a test can stop a worker
     * between the last statement of a transaction and its commit.
     */
    private fun waitingAtCommit(
        nextCommitWaits: ThreadLocal<Boolean>,
        atCommit: CountDownLatch,
        mayCommit: CountDownLatch,
    ): DataSource {
        fun connection(real: Connection) =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
                if (method.name == "commit" && nextCommitWaits.get() == true) {
                    nextCommitWaits.remove()
                    atCommit.countDown()
                    mayCommit.await(10, TimeUnit.SECONDS)
                }
                try {
                    method.invoke(real, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            } as Connection
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DataSource::class.java)) { _, method, args ->
            val result = method.invoke(db.dataSource, *(args ?: emptyArray()))
            if (method.name == "getConnection") connection(result as Connection) else result
        } as DataSource
    }

    /** Waits until [statements] statements on this test's tables wait for a lock another transaction holds. */
    private fun awaitWaitingForALock(statements: Long = 1) {
        await atMost Duration.ofSeconds(10) untilAsserted {
            val waiting =
                db.count(
                    """
                    SELECT count(*) FROM pg_stat_activity
                    WHERE wait_event_type = 'Lock' AND query LIKE '%$suffix%' AND pid <> pg_backend_pid()
                    """.trimIndent(),
                )
            assertThat(waiting).isEqualTo(statements)
        }
    }

    /** A pass of [pendenz] that runs beside the test, and waits in its start while the invoices are locked. */
    private fun passBeside(pendenz: Pendenz<Long>): Deferred<Int> =
        scope.async(Dispatchers.IO) { pendenz.runMaintenance() }.also { awaitWaitingForALock() }

    @Nested
    inner class PassOfAWorker {
        @Test
        fun `worker - cycle interval of 100 ms, no maintenance - finishes a cycle and starts the one behind it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val first = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                val second = pendenz.cycles.plan(sendReminder) { predecessorId = first }

                // Act
                startWorker(pendenz, cycleInterval = Duration.ofMillis(100), maintenanceInterval = Duration.ZERO)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { pendenz.statusOf(first) }).isEqualTo(CycleStatus.FINISHED)
                    assertThat(runBlocking { pendenz.cycles.find(second)!!.startedAt }).isNotNull()
                }
                assertThat(tasksOf(second)).isEqualTo(5)
            }

        @Test
        fun `pass - query of the source runs longer than the transaction timeout - the cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val slow = """SELECT id, customer FROM "$invoices", pg_sleep(1) ORDER BY id"""
                val pendenz = queue(invoiceSource = { CyclePlan(CycleTaskDefinition.query(slow)) })
                val id = pendenz.cycles.plan(sendInvoice)

                // Act
                pendenz.runMaintenance(WorkerOptions(transactionTimeout = Duration.ofMillis(200)))

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(tasksOf(id)).isEqualTo(5)
            }

        @Test
        fun `worker - cycle interval of zero, maintenance every 50 ms - neither finishes nor starts a cycle`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val first = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                val second = pendenz.cycles.plan(sendReminder) { predecessorId = first }

                // Act
                startWorker(pendenz, cycleInterval = Duration.ZERO, maintenanceInterval = Duration.ofMillis(50))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(
                        runBlocking { pendenz.cycles.readProgress(first) },
                    ).isEqualTo(mapOf(TaskStatus.SUCCEEDED to 5))
                }
                // A fixed wait, to show what does not happen: ten maintenance sweeps finish and start nothing
                delay(500)
                assertThat(pendenz.statusOf(first)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.statusOf(second)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `worker - no cycle interval, maintenance every 100 ms - finishes and starts at that pace`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val first = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                val second = pendenz.cycles.plan(sendReminder) { predecessorId = first }

                // Act
                startWorker(pendenz, cycleInterval = null, maintenanceInterval = Duration.ofMillis(100))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { pendenz.statusOf(first) }).isEqualTo(CycleStatus.FINISHED)
                    assertThat(runBlocking { pendenz.cycles.find(second)!!.startedAt }).isNotNull()
                }
            }

        @Test
        fun `worker - source throws a CancellationException once - a later pass starts the cycle`() =
            runBlocking<Unit> {
                // Arrange
                val calls = AtomicInteger()
                val cancelledOnce =
                    CycleSource<Long, Invoice> {
                        if (calls.incrementAndGet() == 1) throw CancellationException("customer lookup timed out")
                        CyclePlan(CycleTaskDefinition.query(openInvoices))
                    }
                val pendenz = queue(invoiceSource = cancelledOnce)
                val id = pendenz.cycles.plan(sendInvoice)

                // Act
                startWorker(pendenz, cycleInterval = Duration.ofMillis(50), maintenanceInterval = Duration.ZERO)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { pendenz.cycles.find(id)!!.startedAt }).isNotNull()
                }
                assertThat(tasksOf(id)).isEqualTo(5)
            }

        @Test
        fun `worker - stopped while the commit of a start runs - the listener still hears onCycleStarted`() =
            runBlocking<Unit> {
                // Arrange
                val starts = CopyOnWriteArrayList<Long>()
                val hears =
                    object : TaskListener<Long> {
                        override fun onCycleStarted(event: CycleEvent<Long>) {
                            starts += event.id
                        }
                    }
                val nextCommitWaits = ThreadLocal<Boolean>()
                val atCommit = CountDownLatch(1)
                val mayCommit = CountDownLatch(1)
                val source =
                    CycleSource<Long, Invoice> {
                        nextCommitWaits.set(true)
                        CyclePlan(CycleTaskDefinition.query(openInvoices))
                    }
                val pendenz =
                    queue(invoiceSource = source) {
                        dataSource(waitingAtCommit(nextCommitWaits, atCommit, mayCommit))
                        listener(hears)
                    }
                val id = pendenz.cycles.plan(sendInvoice)
                val worker =
                    startWorker(pendenz, cycleInterval = Duration.ofMillis(50), maintenanceInterval = Duration.ZERO)
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(atCommit.count).isZero() }

                // Act
                worker.cancel()
                mayCommit.countDown()
                worker.join()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(starts).containsExactly(id)
            }

        @Test
        fun `worker - stopped while its source's query runs - the cycle stays PLANNED without tasks`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycles.plan(sendInvoice)
                val invoicesLocked = holdingTheInvoices()
                val worker =
                    startWorker(pendenz, cycleInterval = Duration.ofMillis(50), maintenanceInterval = Duration.ZERO)
                awaitWaitingForALock()

                // Act
                worker.cancel()
                invoicesLocked.commit()
                worker.join()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                assertThat(tasksOf(id)).isZero()
            }

        @Test
        fun `worker - a first worker was stopped during the start - a second worker starts the cycle`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycles.plan(sendInvoice)
                val invoicesLocked = holdingTheInvoices()
                val stopped =
                    startWorker(pendenz, cycleInterval = Duration.ofMillis(50), maintenanceInterval = Duration.ZERO)
                awaitWaitingForALock()
                stopped.cancel()
                invoicesLocked.commit()
                stopped.join()

                // Act
                startWorker(queue(), cycleInterval = Duration.ofMillis(50), maintenanceInterval = Duration.ZERO)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { pendenz.cycles.find(id)!!.startedAt }).isNotNull()
                }
                assertThat(tasksOf(id)).isEqualTo(5)
            }
    }

    @Nested
    inner class Start {
        @Test
        fun `pass - source that is a query - one task per row in the cycle's lane, the cycle ACTIVE`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycles.plan(sendInvoice) { createdBy = "billing-run" }

                // Act
                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.startedAt).isNotNull()
                val tasks = pendenz.readTasks(TaskQuery(types = setOf("send-invoice")))
                assertThat(tasks.map { it.payload["invoice_id"] }).containsExactlyInAnyOrder(1L, 2L, 3L, 4L, 5L)
                assertThat(tasks).allSatisfy { task ->
                    assertThat(task.lane).isEqualTo("cycle:$id")
                    assertThat(task.status).isEqualTo(TaskStatus.PENDING)
                    assertThat(task.createdBy).isEqualTo("billing-run")
                }
            }

        @Test
        fun `pass - cycle planned with a plain INSERT - starts with the tasks of the type's source`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                db.sql(
                    """
                    INSERT INTO "${cycleTable.name}" (task_type, status, starts_at)
                    VALUES ('send-invoice', 'PLANNED', now() - interval '1 second')
                    """.trimIndent(),
                )
                val id = db.long("""SELECT id FROM "${cycleTable.name}"""")

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(tasksOf(id)).isEqualTo(5)
            }

        @Test
        fun `pass - two queues at once - one starts the cycle, the other leaves the locked row alone`() =
            runBlocking<Unit> {
                // Arrange
                val starts = CopyOnWriteArrayList<Long>()
                val hears =
                    object : TaskListener<Long> {
                        override fun onCycleStarted(event: CycleEvent<Long>) {
                            starts += event.id
                        }
                    }
                val first = queue { listener(hears) }
                val second = queue { listener(hears) }
                val id = first.cycles.plan(sendInvoice)
                val invoicesLocked = holdingTheInvoices()
                val starting = passBeside(first)

                // Act
                second.runMaintenance()

                // Assert
                assertThat(second.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                invoicesLocked.commit()
                starting.await()
                second.runMaintenance()
                assertThat(first.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(tasksOf(id)).isEqualTo(5)
                assertThat(starts).containsExactly(id)
            }

        @Test
        fun `pass - queue without a source for the type - leaves the cycle PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val id = queue().cycles.plan(sendInvoice)
                val withoutSource = queue(invoiceSource = null)

                // Act
                withoutSource.runMaintenance()

                // Assert
                assertThat(withoutSource.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                assertThat(tasksOf(id)).isZero()
            }

        @Test
        fun `pass - query the database refuses - its cycle stays PLANNED and the next due cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val refused =
                    CycleSource<Long, Invoice> {
                        CyclePlan(
                            CycleTaskDefinition.query("""SELECT nothing FROM "$invoices""""),
                        )
                    }
                val pendenz = queue(invoiceSource = refused)
                val failing = pendenz.cycles.plan(sendInvoice)
                val next = pendenz.cycles.plan(sendReminder)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(failing)).isEqualTo(CycleStatus.PLANNED)
                assertThat(pendenz.statusOf(next)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(tasksOf(failing)).isZero()
                assertThat(tasksOf(next)).isEqualTo(5)
            }

        @Test
        fun `pass - source omits the resource its type derives - PLANNED until a queue whose source gives it`() =
            runBlocking<Unit> {
                // Arrange
                val perCustomer = TaskResourceAssignment.fromPayload<Invoice>({ "customer:${it.customer}" })
                val perCustomerType = sendInvoice.toBuilder().resource(perCustomer).build()

                fun queueWith(resource: String?) =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableCycles(cycleTable)
                        register(perCustomerType) { _, _ -> }
                        register(sendReminder) { _, _ -> }
                        cycleSource(perCustomerType) { CycleTaskDefinition.query(openInvoices, resource) }
                        cycleSource(sendReminder) { CycleTaskDefinition.query(openInvoices) }
                    }
                val omitting = queueWith(resource = null)
                val refused = omitting.cycles.plan(perCustomerType)
                val next = omitting.cycles.plan(sendReminder)

                // Act
                omitting.runMaintenance()
                val statusBefore = omitting.statusOf(refused)
                queueWith(resource = "'customer:' || q.customer").runMaintenance()

                // Assert
                assertThat(statusBefore).isEqualTo(CycleStatus.PLANNED)
                assertThat(tasksOf(next)).isEqualTo(5)
                assertThat(omitting.statusOf(refused)).isEqualTo(CycleStatus.ACTIVE)
                val withResource = "lane = 'cycle:$refused' AND resource = 'customer:' || customer"
                assertThat(db.count("SELECT count(*) FROM \"${table.name}\" WHERE $withResource")).isEqualTo(5)
            }

        @Test
        fun `pass - source throws a CancellationException - its cycle stays PLANNED and the next due cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val cancelled = CycleSource<Long, Invoice> { throw CancellationException("customer lookup timed out") }
                val pendenz = queue(invoiceSource = cancelled)
                val failing = pendenz.cycles.plan(sendInvoice)
                val next = pendenz.cycles.plan(sendReminder)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(failing)).isEqualTo(CycleStatus.PLANNED)
                assertThat(pendenz.statusOf(next)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - query that yields columns the type does not have - the cycle stays PLANNED without tasks`() =
            runBlocking<Unit> {
                // Arrange
                val tooWide =
                    CycleSource<Long, Invoice> {
                        CyclePlan(
                            CycleTaskDefinition.query("""SELECT id, customer, 1 FROM "$invoices""""),
                        )
                    }
                val pendenz = queue(invoiceSource = tooWide)
                val id = pendenz.cycles.plan(sendInvoice)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                assertThat(tasksOf(id)).isZero()
            }

        @Test
        fun `pass - tables with uuid ids - a cycle planned after a finished one starts`() =
            runBlocking<Unit> {
                // Arrange
                val tasks = db.createTable(IdType.UUID, "uuid_task")
                val cycles = CycleTable(IdType.UUID, name = "${tasks.name}_cycle")
                db.sql(PostgresDdlGenerator.createCycleTable(cycles))
                val greetType = TaskType.withJsonPayload<String>("greet")
                val pendenz =
                    Pendenz.create(tasks) {
                        dataSource(db.dataSource)
                        enableCycles(cycles)
                        register(greetType) { _, _ -> }
                        cycleSource(greetType) { CycleTaskDefinition.of(listOf("Ada", "Bob")) }
                    }
                val first: UUID = pendenz.cycles.start(greetType, CycleTaskDefinition.of(listOf("Cleo")))
                pendenz.runPending()
                val second = pendenz.cycles.plan(greetType) { predecessorId = first }

                // Act
                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.cycles.find(second)!!
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.predecessorId).isEqualTo(first)
                assertThat(pendenz.cycles.readProgress(second)).isEqualTo(mapOf(TaskStatus.PENDING to 2))
            }
    }

    @Nested
    inner class Due {
        @Test
        fun `pass - start time a millisecond ahead of the queue's clock - the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(clock)
                val id = pendenz.cycles.plan(sendInvoice) { startsAt = clock.now.plusMillis(1) }

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - the queue's clock has reached the start time - the cycle starts, startedAt is that time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(clock)
                val startsAt = clock.now.plus(oneHour)
                val id = pendenz.cycles.plan(sendInvoice, PlanOptions(startsAt = startsAt))
                clock.advance(oneHour)

                // Act
                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.startsAt).isEqualTo(startsAt)
                assertThat(cycle.startedAt).isEqualTo(startsAt)
            }

        @Test
        fun `pass - predecessor ACTIVE - the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val running = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                val id = pendenz.cycles.plan(sendReminder) { predecessorId = running }

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - FINISHED asked for, predecessor CANCELLED - the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val cancelled = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                val id = pendenz.cycles.plan(sendReminder) { predecessorId = cancelled }
                pendenz.cycles.cancel(cancelled)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - ANY asked for, predecessor CANCELLED - the cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val cancelled = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                val id =
                    pendenz.cycles.plan(sendReminder) {
                        predecessorId = cancelled
                        awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY
                    }
                pendenz.cycles.cancel(cancelled)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - awaited_predecessor_end 'any' in lower case, predecessor FINISHED - the cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycles.plan(sendReminder) { predecessorId = pendenz.finishedCycle() }
                db.sql("""UPDATE "${cycleTable.name}" SET awaited_predecessor_end = 'any' WHERE id = $id""")

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `find - awaited_predecessor_end 'any' in lower case - the record reads FINISHED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val first = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                val id = pendenz.cycles.plan(sendReminder) { predecessorId = first }
                db.sql("""UPDATE "${cycleTable.name}" SET awaited_predecessor_end = 'any' WHERE id = $id""")

                val found = pendenz.cycles.find(id)

                assertThat(found!!.awaitedPredecessorEnd).isEqualTo(AwaitedPredecessorEnd.FINISHED)
            }

        @Test
        fun `pass - awaited_predecessor_end set to NULL with SQL, predecessor FINISHED - the cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycles.plan(sendReminder) { predecessorId = pendenz.finishedCycle() }
                db.sql("""UPDATE "${cycleTable.name}" SET awaited_predecessor_end = NULL WHERE id = $id""")

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - awaited_predecessor_end set to NULL with SQL, predecessor CANCELLED - the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val cancelled = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                val id = pendenz.cycles.plan(sendReminder) { predecessorId = cancelled }
                pendenz.cycles.cancel(cancelled)
                db.sql("""UPDATE "${cycleTable.name}" SET awaited_predecessor_end = NULL WHERE id = $id""")

                // Act
                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.awaitedPredecessorEnd).isNull()
            }

        @Test
        fun `pass - predecessor reopened by a restart before the pass - its successor keeps waiting`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(failing = true)
                val reopened = pendenz.finishedCycle()
                val id = pendenz.cycles.plan(sendReminder) { predecessorId = reopened }
                pendenz.restart(failedTaskOf(reopened))

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(reopened)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }
    }

    @Nested
    inner class WhileAStartIsRunning {
        @Test
        fun `replan - sent while the cycle's start is running - waits for the row and returns false`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycles.plan(sendInvoice)
                val invoicesLocked = holdingTheInvoices()
                val starting = passBeside(pendenz)

                // Act
                val replan = async(Dispatchers.IO) { pendenz.cycles.replan(id, startsAt = clock.now.plus(oneHour)) }

                // Assert
                awaitWaitingForALock(statements = 2)
                invoicesLocked.commit()
                starting.await()
                assertThat(replan.await()).isFalse()
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.startsAt).isNull()
            }

        @Test
        fun `restart - task of the predecessor while its successor starts - does not wait for the start`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(failing = true)
                val predecessor = pendenz.finishedCycle()
                val id = pendenz.cycles.plan(sendReminder) { predecessorId = predecessor }
                val invoicesLocked = holdingTheInvoices()
                val starting = passBeside(pendenz)

                // Act
                val restarted = pendenz.restart(failedTaskOf(predecessor))

                // Assert
                assertThat(restarted).isTrue()
                assertThat(pendenz.statusOf(predecessor)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                invoicesLocked.commit()
                starting.await()
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `cancel - reopened predecessor while its successor starts - does not wait for the start`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(failing = true)
                val predecessor = pendenz.finishedCycle()
                val id = pendenz.cycles.plan(sendReminder) { predecessorId = predecessor }
                val invoicesLocked = holdingTheInvoices()
                val starting = passBeside(pendenz)
                pendenz.restart(failedTaskOf(predecessor))

                // Act
                val cancelled = pendenz.cycles.cancel(predecessor)

                // Assert
                assertThat(cancelled).isTrue()
                assertThat(pendenz.statusOf(predecessor)).isEqualTo(CycleStatus.CANCELLED)
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                invoicesLocked.commit()
                starting.await()
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `retention - sweep of a second queue while a start is running - removes an expired cycle`() =
            runBlocking<Unit> {
                // Arrange
                val fleeting = type("send-invoice", retention = Retention.delete(Duration.ofDays(7)))
                val build = {
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableCycles(cycleTable)
                        clock(clock)
                        register(fleeting) { _, _ -> }
                        register(sendReminder) { _, _ -> }
                        cycleSource(sendReminder) { CycleTaskDefinition.query(openInvoices) }
                    }
                }
                val pendenz = build()
                val expired = pendenz.cycles.start(fleeting, CycleTaskDefinition.query(openInvoices))
                pendenz.runPending()
                pendenz.runMaintenance()
                val id = pendenz.cycles.plan(sendReminder)
                val invoicesLocked = holdingTheInvoices()
                val starting = passBeside(pendenz)
                clock.advance(Duration.ofDays(8)) // after the sweep of the first queue, so the second finds the cycle

                // Act
                val removed = build().runMaintenance()

                // Assert
                assertThat(removed).isEqualTo(5)
                assertThat(pendenz.cycles.find(expired)).isNull()
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                invoicesLocked.commit()
                starting.await()
            }
    }

    /** Pausing a planned cycle (ADR 0064). */
    @Nested
    inner class Pause {
        private val events = CopyOnWriteArrayList<String>()

        private val recording =
            object : TaskListener<Long> {
                override fun onCycleMoved(event: CycleEvent<Long>) {
                    events += "${event.operation} ${event.fromStatus} -> ${event.toStatus}, ${event.taskCount} tasks"
                }
            }

        private fun pausedOf(id: Long): String? =
            db.string("""SELECT paused::text FROM "${cycleTable.name}" WHERE id = $id""")

        /**
         * A queue whose source for invoices tells [asked] that the start has the row of the cycle, waits for
         * [mayAnswer] and then answers with [answer].
         */
        private fun queueWhoseSourceWaits(
            asked: CountDownLatch,
            mayAnswer: CountDownLatch,
            answer: () -> CyclePlan<Invoice>,
        ): Pendenz<Long> =
            queue(
                invoiceSource =
                    CycleSource {
                        asked.countDown()
                        mayAnswer.await(10, TimeUnit.SECONDS)
                        answer()
                    },
            ) { listener(recording) }

        @Test
        fun `pause - sent while the start has the row, the start commits - true, PAUSED with its tasks ON_HOLD`() =
            runBlocking<Unit> {
                // Arrange
                val asked = CountDownLatch(1)
                val mayAnswer = CountDownLatch(1)
                val pendenz =
                    queueWhoseSourceWaits(asked, mayAnswer) { CyclePlan(CycleTaskDefinition.query(openInvoices)) }
                val id = pendenz.cycles.plan(sendInvoice)
                val starting = async(Dispatchers.IO) { pendenz.runMaintenance() }
                asked.await(10, TimeUnit.SECONDS)

                // Act
                val pause = async(Dispatchers.IO) { pendenz.cycles.pause(id) }

                // Assert
                awaitWaitingForALock()
                mayAnswer.countDown()
                starting.await()
                assertThat(pause.await()).isTrue()
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PAUSED)
                assertThat(pendenz.cycles.readProgress(id)).containsEntry(TaskStatus.ON_HOLD, 5)
                assertThat(pausedOf(id)).isEqualTo("false")
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(events).contains("PAUSE_CYCLE ACTIVE -> PAUSED, 5 tasks")
                }
            }

        @Test
        fun `pause - sent while the start has the row, the start fails - true, PLANNED with the mark`() =
            runBlocking<Unit> {
                // Arrange
                val asked = CountDownLatch(1)
                val mayAnswer = CountDownLatch(1)
                val pendenz = queueWhoseSourceWaits(asked, mayAnswer) { error("no connection to the ledger") }
                val id = pendenz.cycles.plan(sendInvoice)
                val starting = async(Dispatchers.IO) { pendenz.runMaintenance() }
                asked.await(10, TimeUnit.SECONDS)

                // Act
                val pause = async(Dispatchers.IO) { pendenz.cycles.pause(id) }

                // Assert
                awaitWaitingForALock()
                mayAnswer.countDown()
                starting.await()
                assertThat(pause.await()).isTrue()
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                assertThat(pendenz.cycles.find(id)!!.paused).isTrue()
                assertThat(tasksOf(id)).isZero()
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(events).contains("PAUSE_CYCLE PLANNED -> PLANNED, 0 tasks")
                }
            }

        @Test
        fun `resume - sent while the start has the row - false without waiting for the start`() =
            runBlocking<Unit> {
                // Arrange
                val asked = CountDownLatch(1)
                val mayAnswer = CountDownLatch(1)
                val pendenz =
                    queueWhoseSourceWaits(asked, mayAnswer) { CyclePlan(CycleTaskDefinition.query(openInvoices)) }
                val id = pendenz.cycles.plan(sendInvoice)
                val starting = async(Dispatchers.IO) { pendenz.runMaintenance() }
                asked.await(10, TimeUnit.SECONDS)

                val resumed = pendenz.cycles.resume(id)

                // Assert
                assertThat(resumed).isFalse()
                assertThat(starting.isCompleted).isFalse()
                mayAnswer.countDown()
                starting.await()
            }

        @Test
        fun `pass - a pause of the cycle is not committed yet - leaves the cycle, also after the commit`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycles.plan(sendInvoice)
                val pausing =
                    holding(
                        """UPDATE "${cycleTable.name}" SET paused = true, version = version + 1
                           WHERE id = $id AND status = 'PLANNED'""",
                    )

                // Act
                pendenz.runMaintenance()
                val whilePausing = pendenz.statusOf(id)
                pausing.commit()
                pendenz.runMaintenance()

                // Assert
                assertThat(whilePausing).isEqualTo(CycleStatus.PLANNED)
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                assertThat(tasksOf(id)).isZero()
            }

        @Test
        fun `pass - row inserted with SQL as paused - stays PLANNED until the UPDATE of the recipe resumes it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id =
                    db.long(
                        """INSERT INTO "${cycleTable.name}" (task_type, status, paused)
                           VALUES ('send-invoice', 'PLANNED', true) RETURNING id""",
                    )

                // Act
                pendenz.runMaintenance()
                val whilePaused = pendenz.statusOf(id)
                db.sql(
                    """UPDATE "${cycleTable.name}" SET paused = false, version = version + 1
                       WHERE id = $id AND status = 'PLANNED'""",
                )
                pendenz.runMaintenance()

                // Assert
                assertThat(whilePaused).isEqualTo(CycleStatus.PLANNED)
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(tasksOf(id)).isEqualTo(5)
            }

        @Test
        fun `pass - column that allows NULL, row where it is NULL - the record reads false and the cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                db.sql("""ALTER TABLE "${cycleTable.name}" ALTER COLUMN paused DROP NOT NULL""")
                val id =
                    db.long(
                        """INSERT INTO "${cycleTable.name}" (task_type, status, paused)
                           VALUES ('send-invoice', 'PLANNED', NULL) RETURNING id""",
                    )
                val read = pendenz.cycles.find(id)!!.paused

                pendenz.runMaintenance()

                assertThat(read).isFalse()
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pause - column that allows NULL, row where it is NULL - true, and no pass starts the cycle`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                db.sql("""ALTER TABLE "${cycleTable.name}" ALTER COLUMN paused DROP NOT NULL""")
                val id =
                    db.long(
                        """INSERT INTO "${cycleTable.name}" (task_type, status, paused)
                           VALUES ('send-invoice', 'PLANNED', NULL) RETURNING id""",
                    )

                // Act
                val paused = pendenz.cycles.pause(id)
                pendenz.runMaintenance()

                // Assert
                assertThat(paused).isTrue()
                assertThat(pausedOf(id)).isEqualTo("true")
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pause - ACTIVE cycle whose mark was set with SQL - PAUSED, resumed and finished as any cycle`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                db.sql("""UPDATE "${cycleTable.name}" SET paused = true WHERE id = $id""")

                // Act
                val paused = pendenz.cycles.pause(id)
                val afterThePause = pendenz.statusOf(id)
                val resumed = pendenz.cycles.resume(id)
                pendenz.runPending()
                pendenz.runMaintenance()

                // Assert
                assertThat(paused).isTrue()
                assertThat(afterThePause).isEqualTo(CycleStatus.PAUSED)
                assertThat(resumed).isTrue()
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.FINISHED)
                assertThat(pendenz.cycles.readProgress(id)).containsEntry(TaskStatus.SUCCEEDED, 5)
            }

        @Test
        fun `pause - mapping with another name for the column - plan, pass and pause use that column`() =
            runBlocking<Unit> {
                // Arrange
                val renamed = CycleTable(name = "run_$suffix", columnMapping = CycleColumnMapping(paused = "not_yet"))
                db.sql(PostgresDdlGenerator.createCycleTable(renamed))
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableCycles(renamed)
                        register(sendInvoice) { _, _ -> }
                        cycleSource(sendInvoice) { CycleTaskDefinition.query(openInvoices) }
                    }

                // Act
                val first = pendenz.cycles.plan(sendInvoice) { paused = true }
                val second = pendenz.cycles.plan(sendInvoice) { startsAt = Instant.now().plus(oneHour) }
                pendenz.runMaintenance()
                val paused = pendenz.cycles.pause(second)

                // Assert
                assertThat(paused).isTrue()
                assertThat(pendenz.statusOf(first)).isEqualTo(CycleStatus.PLANNED)
                assertThat(db.count("""SELECT count(*) FROM "${renamed.name}" WHERE not_yet""")).isEqualTo(2)
            }

        @Test
        fun `progress view - planned cycle that is paused - shows the mark`() =
            runBlocking<Unit> {
                val pendenz = queue()

                val id = pendenz.cycles.plan(sendInvoice) { paused = true }

                val row = """FROM "${cycleTable.name}_progress" WHERE id = $id"""
                assertThat(db.string("SELECT paused::text $row")).isEqualTo("true")
                assertThat(db.string("SELECT status $row")).isEqualTo("PLANNED")
            }
    }

    @Nested
    inner class Plan {
        @Test
        fun `plan - the predecessor's row is being deleted - waits for the delete and refuses the cycle`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val finished = pendenz.finishedCycle()
                val deleting = holding("""DELETE FROM "${cycleTable.name}" WHERE id = $finished""")
                val planning =
                    scope.async(Dispatchers.IO) {
                        runCatching { pendenz.cycles.plan(sendReminder) { predecessorId = finished } }
                    }
                awaitWaitingForALock()

                // Act
                deleting.commit()

                // Assert
                assertThat(planning.await().exceptionOrNull())
                    .isInstanceOf(IllegalArgumentException::class.java)
                    .hasMessageContaining("there is no cycle $finished")
            }

        @Test
        fun `plan - inside the caller's transaction, rolled back - no cycle row exists`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()

                // Act
                db.dataSource.connection.use { connection ->
                    connection.autoCommit = false
                    pendenz.cycles.plan(connection, sendInvoice) { description = "January invoices" }
                    connection.rollback()
                }

                // Assert
                assertThat(db.count("""SELECT count(*) FROM "${cycleTable.name}"""")).isZero()
            }

        @Test
        fun `plan - start time, predecessor and ANY - the row carries all three and no start`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(clock)
                val running = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                val startsAt = clock.now.plus(oneHour)

                // Act
                val id =
                    pendenz.cycles.plan(
                        sendReminder,
                        PlanOptions(
                            startsAt = startsAt,
                            predecessorId = running,
                            awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY,
                            description = "January reminders",
                        ),
                    )

                // Assert
                val row = """FROM "${cycleTable.name}" WHERE id = $id"""
                assertThat(db.string("SELECT status $row")).isEqualTo("PLANNED")
                assertThat(db.long("SELECT predecessor_id $row")).isEqualTo(running)
                assertThat(db.string("SELECT awaited_predecessor_end $row")).isEqualTo("ANY")
                assertThat(db.count("SELECT count(*) $row AND started_at IS NULL AND finished_at IS NULL")).isEqualTo(1)
                assertThat(pendenz.cycles.find(id)!!.startsAt).isEqualTo(startsAt)
            }

        @Test
        fun `replan - another predecessor and a start time - the row carries the whole new plan`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(clock)
                val first = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                val second = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))
                val id =
                    pendenz.cycles.plan(sendReminder) {
                        predecessorId = first
                        awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY
                    }
                val startsAt = clock.now.plus(oneHour)

                // Act
                val changed = pendenz.cycles.replan(id, startsAt = startsAt, predecessorId = second)

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(changed).isTrue()
                assertThat(cycle.startsAt).isEqualTo(startsAt)
                assertThat(cycle.predecessorId).isEqualTo(second)
                assertThat(cycle.awaitedPredecessorEnd).isEqualTo(AwaitedPredecessorEnd.FINISHED)
            }

        @Test
        fun `replan - inside the caller's transaction, rolled back - the plan is unchanged`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(clock)
                val id = pendenz.cycles.plan(sendInvoice) { startsAt = clock.now.plus(oneHour) }

                // Act
                db.dataSource.connection.use { connection ->
                    connection.autoCommit = false
                    pendenz.cycles.replan(connection, id)
                    connection.rollback()
                }

                // Assert
                assertThat(pendenz.cycles.find(id)!!.startsAt).isEqualTo(clock.now.plus(oneHour))
            }

        @Test
        fun `replan - cycle that the pass has started - returns false and writes nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycles.plan(sendInvoice)
                pendenz.runMaintenance()
                val started = pendenz.cycles.find(id)!!

                // Act
                val changed = pendenz.cycles.replan(id, startsAt = clock.now.plus(oneHour))

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(changed).isFalse()
                assertThat(cycle.startsAt).isNull()
                assertThat(cycle.version).isEqualTo(started.version)
            }
    }

    @Nested
    inner class CycleRetention {
        private val fleeting = type("send-invoice", retention = Retention.delete(Duration.ofDays(7)))

        private fun pendenz(): Pendenz<Long> =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                enableCycles(cycleTable)
                clock(clock)
                register(fleeting) { _, _ -> }
                register(sendReminder) { _, _ -> }
                cycleSource(sendReminder) { CycleTaskDefinition.query(openInvoices) }
            }

        @Test
        fun `retention - FINISHED cycle past its period that a planned cycle names - its row stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val finished = pendenz.cycles.start(fleeting, CycleTaskDefinition.query(openInvoices))
                pendenz.runPending()
                pendenz.runMaintenance()
                pendenz.cycles.plan(sendReminder) {
                    startsAt = clock.now.plus(Duration.ofDays(30))
                    predecessorId = finished
                }
                clock.advance(Duration.ofDays(8))

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(tasksOf(finished)).isZero()
                assertThat(pendenz.statusOf(finished)).isEqualTo(CycleStatus.FINISHED)
            }

        @Test
        fun `retention - a plan behind an expired cycle is not committed yet - the cycle's row stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val finished = pendenz.cycles.start(fleeting, CycleTaskDefinition.query(openInvoices))
                pendenz.runPending()
                pendenz.runMaintenance()
                clock.advance(Duration.ofDays(8))
                val planning = db.dataSource.connection.also { held += it }
                planning.autoCommit = false
                pendenz.cycles.plan(planning, sendReminder) { predecessorId = finished }

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(tasksOf(finished)).isZero()
                assertThat(pendenz.statusOf(finished)).isEqualTo(CycleStatus.FINISHED)
            }

        @Test
        fun `retention - the planned cycle that named it was cancelled - the row goes with the next sweep`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val finished = pendenz.cycles.start(fleeting, CycleTaskDefinition.query(openInvoices))
                pendenz.runPending()
                pendenz.runMaintenance()
                val waiting =
                    pendenz.cycles.plan(sendReminder) {
                        startsAt = clock.now.plus(Duration.ofDays(30))
                        predecessorId = finished
                    }
                clock.advance(Duration.ofDays(8))
                pendenz.cycles.cancel(waiting)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.cycles.find(finished)).isNull()
            }
    }

    @Nested
    inner class GeneratedSql {
        @Test
        fun `cycle cancel function - PLANNED cycle - CANCELLED with a finish time, and no pass starts it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycles.plan(sendInvoice)

                // Act
                val cancelled = db.long("""SELECT "${cycleTable.name}_cancel"($id, 0)::int""")

                // Assert
                pendenz.runMaintenance()
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cancelled).isEqualTo(1)
                assertThat(cycle.status).isEqualTo(CycleStatus.CANCELLED)
                assertThat(cycle.finishedAt).isNotNull()
                assertThat(cycle.startedAt).isNull()
                assertThat(tasksOf(id)).isZero()
            }

        @Test
        fun `progress view - PLANNED cycle - one row with its plan, no start and zero tasks`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val running = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))

                // Act
                val id =
                    pendenz.cycles.plan(sendReminder) {
                        startsAt = clock.now
                        predecessorId = running
                        awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY
                    }

                // Assert
                val row = """FROM "${cycleTable.name}_progress" WHERE id = $id"""
                assertThat(db.string("SELECT status $row")).isEqualTo("PLANNED")
                assertThat(db.long("SELECT task_count $row")).isZero()
                assertThat(db.long("SELECT predecessor_id $row")).isEqualTo(running)
                assertThat(db.string("SELECT awaited_predecessor_end $row")).isEqualTo("ANY")
                assertThat(
                    db.count("SELECT count(*) $row AND starts_at IS NOT NULL AND started_at IS NULL"),
                ).isEqualTo(1)
            }

        @Test
        fun `progress view - cycle started at once - shows when it started`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()

                // Act
                val id = pendenz.cycles.start(sendInvoice, CycleTaskDefinition.query(openInvoices))

                // Assert
                val row = """FROM "${cycleTable.name}_progress" WHERE id = $id"""
                assertThat(db.count("SELECT count(*) $row AND started_at IS NOT NULL")).isEqualTo(1)
                assertThat(db.long("SELECT task_count $row")).isEqualTo(5)
            }
    }

    /** A planned cycle waits for handlers of its predecessor that go on after a cancel (ADR 0061). */
    @Nested
    inner class HandlersOfAPredecessor {
        private val running = CountDownLatch(1)
        private val released = CountDownLatch(1)

        @AfterEach
        fun letTheHandlerReturn() = released.countDown()

        /** A queue whose invoice handler tells that it runs and then ignores a cancellation until it is released. */
        private fun queueWithAHandlerThatGoesOn(): Pendenz<Long> =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                enableCycles(cycleTable)
                register(sendInvoice) { _, _ ->
                    running.countDown()
                    released.await(10, TimeUnit.SECONDS)
                }
                register(sendReminder) { _, _ -> }
                cycleSource(sendReminder) { CycleTaskDefinition.query(openInvoices) }
            }

        /** A cycle of one invoice whose handler is running, on a worker with a pass for cycles every 50 ms. */
        private suspend fun Pendenz<Long>.cycleWithARunningHandler(): Long {
            val id = cycles.start(sendInvoice, CycleTaskDefinition.of(listOf(Invoice(1, "customer-1"))))
            startWorker(this, cycleInterval = Duration.ofMillis(50), maintenanceInterval = oneHour)
            check(running.await(10, TimeUnit.SECONDS)) { "the handler did not start" }
            return id
        }

        @Test
        fun `pass - cancel while a handler of the predecessor goes on - the successor stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueWithAHandlerThatGoesOn()
                val predecessor = pendenz.cycleWithARunningHandler()
                val successor =
                    pendenz.cycles.plan(sendReminder) {
                        predecessorId = predecessor
                        awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY
                    }
                pendenz.cycles.cancel(predecessor)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.PLANNED)
                assertThat(tasksOf(successor)).isZero()
            }

        @Test
        fun `pass - handler of the cancelled predecessor returns - the successor starts and its tasks run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueWithAHandlerThatGoesOn()
                val predecessor = pendenz.cycleWithARunningHandler()
                val successor =
                    pendenz.cycles.plan(sendReminder) {
                        predecessorId = predecessor
                        awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY
                    }
                pendenz.cycles.cancel(predecessor)

                // Act
                released.countDown()

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    val succeeded = """lane = 'cycle:$successor' AND status = 'SUCCEEDED'"""
                    assertThat(db.count("""SELECT count(*) FROM "${table.name}" WHERE $succeeded""")).isEqualTo(5)
                }
            }

        @Test
        fun `pass - the one running task cancelled, its handler goes on - cycle FINISHED, successor stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueWithAHandlerThatGoesOn()
                val predecessor = pendenz.cycleWithARunningHandler()
                val successor = pendenz.cycles.plan(sendReminder) { predecessorId = predecessor }
                pendenz.cancel(db.long("""SELECT id FROM "${table.name}" WHERE lane = 'cycle:$predecessor'"""))

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(predecessor)).isEqualTo(CycleStatus.FINISHED)
                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.PLANNED)
            }
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
