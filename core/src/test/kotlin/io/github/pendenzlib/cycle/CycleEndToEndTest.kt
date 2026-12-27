package io.github.pendenzlib.cycle

import io.github.pendenzlib.HoldOnEnqueueRule
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskHandler
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Cycles against PostgreSQL (ADR 0016): INSERT ... SELECT from the application's query, the view, the worker. */
class CycleEndToEndTest {
    data class SendInvoice(
        val invoiceId: Long,
        val customer: String,
    )

    private val sendInvoiceType =
        TaskType.withColumnPayload<SendInvoice>(
            "send-invoice",
            listOf(PayloadColumn("invoice_id", SqlType.BIGINT), PayloadColumn("customer", SqlType.TEXT)),
            toColumnValues = { mapOf("invoice_id" to it.invoiceId, "customer" to it.customer) },
            toPayload = { SendInvoice(it.getLong("invoice_id"), it.getString("customer")) },
        )

    /** A second type on the same table, with a column of its own, so the table is wider than one type's payload. */
    private val sendReminderType =
        TaskType.withColumnPayload<Reminder>(
            "send-reminder",
            listOf(PayloadColumn("invoice_id", SqlType.BIGINT), PayloadColumn("reminder_text", SqlType.TEXT)),
            toColumnValues = { mapOf("invoice_id" to it.invoiceId, "reminder_text" to it.text) },
            toPayload = { Reminder(it.getLong("invoice_id"), it.getString("reminder_text")) },
        )

    data class Reminder(
        val invoiceId: Long,
        val text: String,
    )

    private lateinit var table: TaskTable<Long>
    private lateinit var cycleTable: CycleTable<Long>
    private lateinit var invoices: String
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @BeforeEach
    fun createTables() {
        val suffix = db.uniqueSuffix()
        table = TaskTable(name = "task_$suffix")
        cycleTable = CycleTable(name = "cycle_$suffix")
        invoices = "invoice_$suffix"
        db.sql(PostgresDdlGenerator.createTable(table, sendInvoiceType, sendReminderType))
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        db.sql(PostgresDdlGenerator.createCycleProgressView(table, cycleTable))
        db.sql("""CREATE TABLE "$invoices" (id bigint PRIMARY KEY, customer text NOT NULL, sent boolean NOT NULL)""")
        (1..20).forEach { db.sql("""INSERT INTO "$invoices" VALUES ($it, 'customer-$it', ${it > 15})""") }
    }

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    private val unsentInvoices get() = """SELECT id, customer FROM "$invoices" WHERE sent = false ORDER BY id"""

    @Nested
    inner class Start {
        @Test
        fun `start - query over the invoice table - one task per unsent invoice, with its columns, in the lane`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }

                // Act
                val id =
                    pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.query(unsentInvoices)) {
                        description = "October"
                        createdBy = "billing-run"
                    }

                // Assert
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.PENDING to 15))
                val customers =
                    db.count(
                        """SELECT count(DISTINCT customer) FROM "${table.name}" WHERE lane = 'cycle:$id'""",
                    )
                assertThat(customers).isEqualTo(15)
                assertThat(
                    db.long("""SELECT min(invoice_id) FROM "${table.name}" WHERE lane = 'cycle:$id'"""),
                ).isEqualTo(1)
                assertThat(
                    db.count("""SELECT count(*) FROM "${table.name}" WHERE created_by = 'billing-run'"""),
                ).isEqualTo(15)
            }

        @Test
        fun `start - another type with other columns on the same table - the query fills this type's columns`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableCycles(cycleTable)
                        register(sendInvoiceType) { _, _ -> }
                        register(sendReminderType) { _, _ -> }
                    }

                // Act
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.query(unsentInvoices))

                // Assert
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.PENDING to 15))
                assertThat(
                    db.count("""SELECT count(*) FROM "${table.name}" WHERE reminder_text IS NULL"""),
                ).isEqualTo(15)
            }

        @Test
        fun `start - query and a type with a fixed resource - every task carries the type's resource`() =
            runBlocking<Unit> {
                // Arrange
                val throttledType =
                    TaskType.withColumnPayload<SendInvoice>(
                        sendInvoiceType.name,
                        sendInvoiceType.payloadMapping.columns,
                        toColumnValues = { mapOf("invoice_id" to it.invoiceId, "customer" to it.customer) },
                        toPayload = { SendInvoice(it.getLong("invoice_id"), it.getString("customer")) },
                        resource = TaskResourceAssignment.fixed("billing-api"),
                    )
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableCycles(cycleTable)
                        register(throttledType) { _, _ -> }
                    }

                // Act
                pendenz.cycles.start(throttledType, CycleTaskDefinition.query(unsentInvoices))

                // Assert
                assertThat(
                    db.count("""SELECT count(*) FROM "${table.name}" WHERE resource = 'billing-api'"""),
                ).isEqualTo(15)
            }

        @Test
        fun `start - query for a type that holds - the listener hears one start, 15 tasks, all held`() =
            runBlocking<Unit> {
                // Arrange
                val heldType =
                    TaskType.withColumnPayload<SendInvoice>(
                        "send-invoice",
                        sendInvoiceType.payloadMapping.columns,
                        toColumnValues = { mapOf("invoice_id" to it.invoiceId, "customer" to it.customer) },
                        toPayload = { SendInvoice(it.getLong("invoice_id"), it.getString("customer")) },
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                    )
                val started = CopyOnWriteArrayList<CycleEvent<Long>>()
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableCycles(cycleTable)
                        register(heldType) { _, _ -> }
                        listener(
                            object : TaskListener<Long> {
                                override fun onCycleStarted(event: CycleEvent<Long>) {
                                    started += event
                                }
                            },
                        )
                    }

                // Act
                val id =
                    pendenz.cycles.start(heldType, CycleTaskDefinition.query(unsentInvoices)) {
                        createdBy =
                            "billing-run"
                    }

                // Assert
                assertThat(started).singleElement().satisfies({ event ->
                    assertThat(event.id).isEqualTo(id)
                    assertThat(event.taskCount).isEqualTo(15)
                    assertThat(event.heldTaskCount).isEqualTo(15)
                    assertThat(event.actor).isEqualTo("billing-run")
                })
            }

        @Test
        fun `start - query for a type that holds - every row is ON_HOLD with the reason of the rule`() =
            runBlocking<Unit> {
                // Arrange
                val heldType =
                    TaskType.withColumnPayload<SendInvoice>(
                        "send-invoice",
                        sendInvoiceType.payloadMapping.columns,
                        toColumnValues = { mapOf("invoice_id" to it.invoiceId, "customer" to it.customer) },
                        toPayload = { SendInvoice(it.getLong("invoice_id"), it.getString("customer")) },
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                    )
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableCycles(cycleTable)
                        register(heldType) { _, _ -> }
                    }

                // Act
                val id = pendenz.cycles.start(heldType, CycleTaskDefinition.query(unsentInvoices))

                // Assert
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.ON_HOLD to 15))
                assertThat(
                    db.count(
                        """SELECT count(*) FROM "${table.name}"
                           WHERE lane = 'cycle:$id' AND status_reason = 'second pair of eyes'""",
                    ),
                ).isEqualTo(15)
            }

        @Test
        fun `start - inside the caller's transaction, rolled back - neither cycle nor tasks exist`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }

                // Act
                val id =
                    db.dataSource.connection.use { connection ->
                        connection.autoCommit = false
                        val id =
                            pendenz.cycles.start(
                                connection,
                                sendInvoiceType,
                                CycleTaskDefinition.query(unsentInvoices),
                            )
                        connection.rollback()
                        id
                    }

                // Assert
                assertThat(pendenz.cycles.find(id)).isNull()
                assertThat(db.count("""SELECT count(*) FROM "${table.name}"""")).isZero()
            }
    }

    /** What the tasks of a query cycle run against when the type decides, the query, or the start (ADR 0074). */
    @Nested
    inner class ResourceOfAQuery {
        private val perCustomerType =
            sendInvoiceType
                .toBuilder()
                .resource(TaskResourceAssignment.fromPayload({ "customer:${it.customer}" }))
                .build()
        private val fixedType =
            sendInvoiceType.toBuilder().resource(TaskResourceAssignment.fixed("billing-api")).build()

        @Test
        fun `start - expression per row, type limited to one per customer - never two tasks of a customer at once`() =
            runBlocking<Unit> {
                // Arrange
                val onePerCustomer =
                    TaskResourceAssignment.fromPayload<SendInvoice>({ "customer:${it.customer}" }, "customer:%", 1)
                val limitedType = sendInvoiceType.toBuilder().resource(onePerCustomer).build()
                val limitTable = ResourceLimitTable("limit_${db.uniqueSuffix()}")
                db.sql(PostgresDdlGenerator.createResourceLimitTable(limitTable))
                val running = AtomicInteger()
                val mostRunning = AtomicInteger()
                val pendenz =
                    queue(limitedType, { enableResourceLimits(limitTable) }) { _, _ ->
                        mostRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                        delay(50)
                        running.decrementAndGet()
                    }
                val sameCustomer = "SELECT id, 'Globex' AS customer FROM \"$invoices\" WHERE id <= 6"
                val tasks = CycleTaskDefinition.query<SendInvoice>(sameCustomer, resource = "'customer:' || q.customer")

                // Act
                pendenz.cycles.start(limitedType, tasks)
                startWorker(pendenz, parallelism = 4)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(
                        db.count("SELECT count(*) FROM \"${table.name}\" WHERE status = 'SUCCEEDED'"),
                    ).isEqualTo(6)
                }
                assertThat(mostRunning.get()).isEqualTo(1)
            }

        @Test
        fun `start - expression that is null for one row - that task has no resource, the others have theirs`() =
            runBlocking<Unit> {
                val pendenz = queue(perCustomerType)
                val exceptTheFirst = "CASE WHEN q.id > 1 THEN 'customer:' || q.customer END"

                pendenz.cycles.start(perCustomerType, CycleTaskDefinition.query(unsentInvoices, exceptTheFirst))

                // Assert
                assertThat(tasksWhere("resource IS NULL AND invoice_id = 1")).isEqualTo(1)
                assertThat(tasksWhere("resource = 'customer:' || customer")).isEqualTo(14)
            }

        @Test
        fun `start - none for the cycle, type that derives a resource - every task without one, and they run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(perCustomerType)

                // Act
                pendenz.cycles.start(perCustomerType, CycleTaskDefinition.query(unsentInvoices)) {
                    resource = CycleResource.none()
                }
                pendenz.runPending()

                // Assert
                assertThat(tasksWhere("resource IS NULL AND status = 'SUCCEEDED'")).isEqualTo(15)
            }

        @Test
        fun `start - none for the cycle, type with a fixed resource - every task without a resource`() =
            runBlocking<Unit> {
                val pendenz = queue(fixedType)

                pendenz.cycles.start(fixedType, CycleTaskDefinition.query(unsentInvoices)) {
                    resource = CycleResource.none()
                }

                assertThat(tasksWhere("resource IS NULL")).isEqualTo(15)
            }

        @Test
        fun `start - no resource in the caller's transaction - refused, what the caller wrote before commits`() {
            // Arrange
            val pendenz = queue(perCustomerType)

            // Act
            val refusal =
                db.dataSource.connection.use { connection ->
                    connection.autoCommit = false
                    connection.createStatement().use { it.execute("UPDATE \"$invoices\" SET sent = true WHERE id = 1") }
                    val attempt =
                        runCatching {
                            pendenz.cycles.start(
                                connection,
                                perCustomerType,
                                CycleTaskDefinition.query(unsentInvoices),
                            )
                        }
                    connection.commit()
                    attempt.exceptionOrNull()
                }

            // Assert
            assertThat(refusal).isInstanceOf(IllegalArgumentException::class.java)
            assertThat(db.count("SELECT count(*) FROM \"$invoices\" WHERE sent AND id = 1")).isEqualTo(1)
            assertThat(db.count("SELECT count(*) FROM \"${cycleTable.name}\"")).isZero()
        }

        private fun queue(
            type: TaskType<SendInvoice>,
            configure: Pendenz.Builder<Long>.() -> Unit = {},
            handler: TaskHandler<Long, SendInvoice> = TaskHandler { _, _ -> },
        ): Pendenz<Long> =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                enableCycles(cycleTable)
                register(type, handler)
                configure()
            }

        private fun tasksWhere(condition: String): Long =
            db.count("SELECT count(*) FROM \"${table.name}\" WHERE $condition")
    }

    @Nested
    inner class Progress {
        @Test
        fun `worker - cycle of fifteen - runs every task, the view counts them and maintenance finishes the cycle`() =
            runBlocking<Unit> {
                // Arrange
                val sent = CopyOnWriteArrayList<SendInvoice>()
                val pendenz = pendenz { _, invoice -> sent += invoice }
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.query(unsentInvoices))

                // Act
                startWorker(pendenz, parallelism = 4)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { pendenz.cycles.find(id)!!.status }).isEqualTo(CycleStatus.FINISHED)
                }
                assertThat(sent.map { it.invoiceId }).containsExactlyInAnyOrderElementsOf((1L..15L).toList())
                val view = "${cycleTable.name}_progress"
                assertThat(db.long("""SELECT succeeded_count FROM "$view" WHERE id = $id""")).isEqualTo(15)
                assertThat(db.long("""SELECT task_count FROM "$view" WHERE id = $id""")).isEqualTo(15)
                assertThat(db.long("""SELECT pending_count FROM "$view" WHERE id = $id""")).isZero()
            }

        @Test
        fun `progress view - one task finished, one pending - counts both and shows the time of each`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                val query = """SELECT id, customer FROM "$invoices" WHERE id <= 2"""
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.query(query))
                db.sql(
                    """UPDATE "${table.name}" SET status = 'SUCCEEDED', finished_at = '2026-10-02 08:00:00+00' """ +
                        "WHERE invoice_id = 1",
                )
                db.sql("""UPDATE "${table.name}" SET run_at = '2026-10-01 08:00:00+00' WHERE invoice_id = 2""")

                // Act
                val found =
                    db.count(
                        """SELECT count(*) FROM "${cycleTable.name}_progress" WHERE id = $id """ +
                            "AND task_count = 2 AND succeeded_count = 1 AND pending_count = 1 " +
                            "AND oldest_due_at = '2026-10-01 08:00:00+00' " +
                            "AND last_finished_at = '2026-10-02 08:00:00+00'",
                    )

                // Assert
                assertThat(found).isEqualTo(1)
            }

        @Test
        fun `progress view - another number of tasks in each status - counts each status, first due and last end`() =
            runBlocking<Unit> {
                // Arrange: two PENDING tasks, three SCHEDULED ones and so on, a minute apart
                val pendenz = pendenz { _, _ -> }
                val none = """SELECT id, customer FROM "$invoices" WHERE false"""
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.query(none))
                TaskStatus.entries.forEachIndexed { index, status ->
                    db.sql(
                        """
                        INSERT INTO "${table.name}" (task_type, status, lane, run_at, finished_at)
                        SELECT 'send-invoice', '${status.name}', 'cycle:$id', '2026-10-01 08:00:00+00'::timestamptz + at,
                            CASE WHEN '${status.name}' = 'FAILED' THEN '2026-10-02 08:00:00+00'::timestamptz + at END
                        FROM (SELECT i * interval '1 minute' AS at FROM generate_series(0, ${index + 1}) AS i) AS times
                        """.trimIndent(),
                    )
                }
                val columns = TaskStatus.entries.joinToString(" || ',' || ") { "${it.name.lowercase()}_count" }
                val times = "oldest_due_at = '2026-10-01 08:00:00+00' AND last_finished_at = '2026-10-02 08:06:00+00'"
                val view = "${cycleTable.name}_progress"

                // Act
                val counts = db.string("""SELECT $columns || ' ' || ($times) FROM "$view" WHERE id = $id""")

                // Assert
                assertThat(counts).isEqualTo("2,3,4,5,6,7,8 true")
            }

        @Test
        fun `progress view - only task SCHEDULED with a run time that has passed - no oldest due time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                val query = """SELECT id, customer FROM "$invoices" WHERE id = 1"""
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.query(query))
                db.sql(
                    """UPDATE "${table.name}" SET status = 'SCHEDULED', run_at = now() - interval '1 hour' """ +
                        "WHERE invoice_id = 1",
                )

                // Act
                val found =
                    db.count(
                        """SELECT count(*) FROM "${cycleTable.name}_progress" WHERE id = $id """ +
                            "AND scheduled_count = 1 AND oldest_due_at IS NULL",
                    )

                // Assert
                assertThat(found).isEqualTo(1)
            }

        @Test
        fun `progress view - its columns - one per status, none for a task between two attempts`() {
            // Arrange
            val statuses = TaskStatus.entries.joinToString { "'${it.name.lowercase()}_count'" }

            // Act
            val columns =
                db.count(
                    "SELECT count(*) FROM information_schema.columns " +
                        "WHERE table_name = '${cycleTable.name}_progress' " +
                        "AND column_name IN ($statuses, 'retry_pending')",
                )

            // Assert
            assertThat(columns).isEqualTo(7)
        }
    }

    @Nested
    inner class CycleRetention {
        @Test
        fun `worker - type with retention - the finished cycle row goes after its tasks`() =
            runBlocking<Unit> {
                // Arrange
                val fleetingType =
                    TaskType.withColumnPayload<SendInvoice>(
                        "send-invoice",
                        listOf(PayloadColumn("invoice_id", SqlType.BIGINT), PayloadColumn("customer", SqlType.TEXT)),
                        toColumnValues = { mapOf("invoice_id" to it.invoiceId, "customer" to it.customer) },
                        toPayload = { SendInvoice(it.getLong("invoice_id"), it.getString("customer")) },
                        retention = Retention.delete(Duration.ofMillis(200)),
                    )
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableCycles(cycleTable)
                        register(fleetingType) { _, _ -> }
                    }
                val id = pendenz.cycles.start(fleetingType, CycleTaskDefinition.query(unsentInvoices))

                // Act
                startWorker(pendenz, parallelism = 4)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { pendenz.cycles.find(id) }).isNull()
                }
                assertThat(db.count("""SELECT count(*) FROM "${table.name}"""")).isZero()
            }
    }

    @Nested
    inner class PauseResumeCancel {
        @Test
        fun `pause - worker running one task at a time - the rest are ON_HOLD and none runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> delay(50) }
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.query(unsentInvoices))
                startWorker(pendenz, parallelism = 1)
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(
                        runBlocking { pendenz.cycles.readProgress(id) }[TaskStatus.SUCCEEDED] ?: 0,
                    ).isGreaterThanOrEqualTo(1)
                }

                // Act
                val paused = pendenz.cycles.pause(id)

                // Assert
                assertThat(paused).isTrue()
                await atMost Duration.ofSeconds(10) untilAsserted {
                    val progress = runBlocking { pendenz.cycles.readProgress(id) }
                    assertThat(progress[TaskStatus.RUNNING] ?: 0).isZero()
                    assertThat(progress[TaskStatus.ON_HOLD] ?: 0).isGreaterThanOrEqualTo(1)
                }
                val whilePaused = pendenz.cycles.readProgress(id)
                delay(300) // fixed wait on purpose: nothing of a paused cycle may run meanwhile
                assertThat(pendenz.cycles.readProgress(id)).isEqualTo(whilePaused)
            }

        @Test
        fun `resume - paused while a worker runs - the worker runs every task of the cycle`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> delay(50) }
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.query(unsentInvoices))
                startWorker(pendenz, parallelism = 1)
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(
                        runBlocking { pendenz.cycles.readProgress(id) }[TaskStatus.SUCCEEDED] ?: 0,
                    ).isGreaterThanOrEqualTo(1)
                }
                pendenz.cycles.pause(id)

                // Act
                val resumed = pendenz.cycles.resume(id)

                // Assert
                assertThat(resumed).isTrue()
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { pendenz.cycles.readProgress(id) }).containsExactlyEntriesOf(
                        mapOf(TaskStatus.SUCCEEDED to 15),
                    )
                }
            }

        @Test
        fun `resume - a task the operator holds for another reason - stays ON_HOLD`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.query(unsentInvoices))
                pendenz.cycles.pause(id)
                val held = """UPDATE "${table.name}" SET status_reason = 'held by operator', version = version + 1"""
                db.sql("$held WHERE invoice_id = 7")

                // Act
                pendenz.cycles.resume(id)

                // Assert
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyInAnyOrderEntriesOf(
                    mapOf(TaskStatus.PENDING to 14, TaskStatus.ON_HOLD to 1),
                )
            }

        @Test
        fun `cancel - a task of it is RUNNING - that task is cancelled too and the worker drops its outcome`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> delay(3_000) }
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.query(unsentInvoices))
                startWorker(pendenz, parallelism = 1)
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { pendenz.cycles.readProgress(id) }[TaskStatus.RUNNING] ?: 0).isEqualTo(1)
                }

                // Act
                val cancelled = pendenz.cycles.cancel(id)

                // Assert
                assertThat(cancelled).isTrue()
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.CANCELLED)
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.CANCELLED to 15))
                // fixed wait on purpose: the running handler ends meanwhile and must not overwrite CANCELLED
                delay(3_500)
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.CANCELLED to 15))
            }
    }

    @Nested
    inner class NotEnabled {
        private val withoutCycles by lazy {
            Pendenz.create(table) {
                dataSource(db.dataSource)
                register(sendInvoiceType) { _, _ -> }
            }
        }
        private val message = "cycles are not enabled; call enableCycles() on the builder"

        @Test
        fun `find - queue without enableCycles - throws IllegalStateException naming the builder call`() {
            val attempt = ThrowingCallable { runBlocking { withoutCycles.cycles.find(1) } }

            assertThatThrownBy(attempt).isInstanceOf(IllegalStateException::class.java).hasMessage(message)
        }

        @Test
        fun `read - queue without enableCycles - throws IllegalStateException naming the builder call`() {
            val attempt = ThrowingCallable { runBlocking { withoutCycles.cycles.read() } }

            assertThatThrownBy(attempt).isInstanceOf(IllegalStateException::class.java).hasMessage(message)
        }

        @Test
        fun `pause - queue without enableCycles - throws IllegalStateException naming the builder call`() {
            val attempt = ThrowingCallable { runBlocking { withoutCycles.cycles.pause(1) } }

            assertThatThrownBy(attempt).isInstanceOf(IllegalStateException::class.java).hasMessage(message)
        }
    }

    private fun pendenz(handler: TaskHandler<Long, SendInvoice>): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            enableCycles(cycleTable)
            register(sendInvoiceType, handler)
        }

    private fun startWorker(
        pendenz: Pendenz<Long>,
        parallelism: Int,
    ) {
        val options =
            WorkerOptions(
                parallelism = parallelism,
                pollInterval = Duration.ofMillis(50),
                heartbeatInterval = Duration.ofMillis(100),
                lockTimeout = Duration.ofSeconds(5),
                maintenanceInterval = Duration.ofMillis(100),
            )
        workers += pendenz.startWorker(scope, options)
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
