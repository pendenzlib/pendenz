package io.github.pendenzlib.worker

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.OutcomeNotRecordedException
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.RetryPolicy
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.awaitStatus
import io.github.pendenzlib.testing.fastBackoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The write of an outcome that fails against PostgreSQL (ADR 0048): a
 * follow-up the application's schema refuses, a trigger that raises, a
 * text the table does not take. A foreign key from the follow-up's
 * `invoice_id` to the invoice table stands for the application's schema.
 */
class OutcomeWriteEndToEndTest {
    @Serializable
    data class CloseInvoice(
        val invoiceId: Long,
    )

    data class NotifyCustomer(
        val invoiceId: Long,
    )

    @Serializable
    data class Reminder(
        val customer: String,
    )

    private val notifyCustomerType =
        TaskType.withColumnPayload<NotifyCustomer>(
            "notify-customer",
            listOf(PayloadColumn("invoice_id", SqlType.BIGINT)),
            toColumnValues = { mapOf("invoice_id" to it.invoiceId) },
            toPayload = { NotifyCustomer(it.getLong("invoice_id")) },
        )
    private val sendReminderType = TaskType.withJsonPayload<Reminder>("send-reminder")
    private val scoreInvoiceType = TaskType.withJsonPayload<CloseInvoice>("score-invoice")

    private lateinit var table: TaskTable<Long>
    private lateinit var invoices: String
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()
    private val events = CopyOnWriteArrayList<String>()
    private val runs = AtomicInteger()

    @BeforeEach
    fun createTables() {
        val suffix = db.uniqueSuffix()
        table = TaskTable(name = "task_$suffix")
        invoices = "invoice_$suffix"
        db.sql(PostgresDdlGenerator.createTable(table, notifyCustomerType, sendReminderType))
        db.sql("""CREATE TABLE "$invoices" (id bigint PRIMARY KEY)""")
        db.sql("""INSERT INTO "$invoices" VALUES (7)""")
        db.sql(
            """ALTER TABLE "${table.name}" ADD CONSTRAINT notified_invoice_exists """ +
                """FOREIGN KEY (invoice_id) REFERENCES "$invoices" (id)""",
        )
    }

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    @Nested
    inner class RefusedWrite {
        @Test
        fun `outcome write - follow-up violates a foreign key - FAILED after one run, constraint named, not the key`() =
            runBlocking<Unit> {
                // Arrange
                val closeInvoiceType = TaskType.withJsonPayload<CloseInvoice>("close-invoice")
                val pendenz = pendenz(closeInvoiceType)
                val id = pendenz.enqueue(closeInvoiceType, CloseInvoice(4711))

                // Act
                startWorker(pendenz)

                // Assert
                val task = awaitStatus(pendenz, id, TaskStatus.FAILED)
                assertThat(task.attempts).isEqualTo(1)
                assertThat(task.lastError)
                    .contains("outcome SUCCEEDED could not be recorded")
                    .contains("notified_invoice_exists")
                    .doesNotContain("4711")
                assertThat(runs).hasValue(1)
                assertThat(count("task_type = 'notify-customer'")).isZero()
                awaitEvents("failed OutcomeNotRecordedException refused")
            }

        @Test
        fun `outcome write - refused under a policy of the application that retries - the handler runs again`() =
            runBlocking<Unit> {
                // Arrange
                val twice = RetryPolicy { failure -> failure.failedAt.plusMillis(20).takeIf { failure.attempt < 2 } }
                val closeInvoiceType = TaskType.withJsonPayload<CloseInvoice>("close-invoice", retryPolicy = twice)
                val pendenz = pendenz(closeInvoiceType)
                val id = pendenz.enqueue(closeInvoiceType, CloseInvoice(4711))

                // Act
                startWorker(pendenz)

                // Assert
                awaitStatus(pendenz, id, TaskStatus.FAILED)
                assertThat(runs).hasValue(2)
                awaitEvents("retry OutcomeNotRecordedException refused", "failed OutcomeNotRecordedException refused")
            }

        @Test
        fun `outcome write - trigger raises with check_violation - FAILED after one run as a refused write`() =
            runBlocking<Unit> {
                // Arrange
                refuseFollowUps("USING ERRCODE = 'check_violation'")
                val closeInvoiceType =
                    TaskType.withJsonPayload<CloseInvoice>(
                        "close-invoice",
                        retryPolicy = fastBackoff(2),
                    )
                val pendenz = pendenz(closeInvoiceType)
                val id = pendenz.enqueue(closeInvoiceType, CloseInvoice(7))

                // Act
                startWorker(pendenz)

                // Assert
                awaitStatus(pendenz, id, TaskStatus.FAILED)
                assertThat(runs).hasValue(1)
                awaitEvents("failed OutcomeNotRecordedException refused")
            }

        @Test
        fun `outcome write - twenty refused beside twenty reminders, long lock timeout - all end within seconds`() =
            runBlocking<Unit> {
                // Arrange: at half the lock timeout each, twenty refused tasks would hold the four permits for 25 s
                val closeInvoiceType = TaskType.withJsonPayload<CloseInvoice>("close-invoice")
                val pendenz = pendenz(closeInvoiceType)
                repeat(20) { pendenz.enqueue(closeInvoiceType, CloseInvoice(4000L + it)) }
                repeat(20) { pendenz.enqueue(sendReminderType, Reminder("customer-$it")) }

                // Act
                startWorker(pendenz, lockTimeout = Duration.ofSeconds(10))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(count("task_type = 'send-reminder' AND status = 'SUCCEEDED'")).isEqualTo(20)
                    assertThat(count("task_type = 'close-invoice' AND status = 'FAILED'")).isEqualTo(20)
                }
                assertThat(count("last_error LIKE '%lock expired%'")).isZero()
            }

        @Test
        fun `outcome write - refused, error description registered - it receives the driver's exception as cause`() =
            runBlocking<Unit> {
                // Arrange
                val described = AtomicReference<Throwable>()
                val closeInvoiceType = TaskType.withJsonPayload<CloseInvoice>("close-invoice")
                val pendenz =
                    pendenz(closeInvoiceType) {
                        lastErrorFormatter { _, error ->
                            described.set(error)
                            "follow-up refused"
                        }
                    }
                val id = pendenz.enqueue(closeInvoiceType, CloseInvoice(4711))

                // Act
                startWorker(pendenz)

                // Assert
                assertThat(awaitStatus(pendenz, id, TaskStatus.FAILED).lastError).isEqualTo("follow-up refused")
                assertThat(described.get()).isInstanceOf(OutcomeNotRecordedException::class.java)
                val causes = generateSequence(described.get().cause) { it.cause }.toList()
                assertThat(causes.filterIsInstance<SQLException>().map { it.sqlState }).contains("23503")
            }
    }

    @Nested
    inner class RefusedProvenance {
        @Test
        fun `outcome write - provenance with a NUL, default policy - FAILED after one run with the cause`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = attachingPendenz("model" to "gpt\u0000")
                val id = pendenz.enqueue(scoreInvoiceType, CloseInvoice(7))

                // Act
                startWorker(pendenz)

                // Assert
                val task = awaitStatus(pendenz, id, TaskStatus.FAILED)
                assertThat(task.lastError)
                    .contains("outcome SUCCEEDED could not be recorded")
                    .contains("unsupported Unicode escape sequence")
                assertThat(task.provenance).isEmpty()
                assertThat(runs).hasValue(1)
                awaitEvents("failed OutcomeNotRecordedException refused")
            }

        @Test
        fun `outcome write - provenance a CHECK refuses, policy that retries - the handler runs again`() =
            runBlocking<Unit> {
                // Arrange
                refuseProvenance("unreviewed")
                val twice = RetryPolicy { failure -> failure.failedAt.plusMillis(20).takeIf { failure.attempt < 2 } }
                val scoreTwiceType = TaskType.withJsonPayload<CloseInvoice>("score-invoice", retryPolicy = twice)
                val pendenz = attachingPendenz("model" to "unreviewed", type = scoreTwiceType)
                val id = pendenz.enqueue(scoreTwiceType, CloseInvoice(7))

                // Act
                startWorker(pendenz)

                // Assert
                awaitStatus(pendenz, id, TaskStatus.FAILED)
                assertThat(runs).hasValue(2)
                awaitEvents("retry OutcomeNotRecordedException refused", "failed OutcomeNotRecordedException refused")
            }

        @Test
        fun `outcome write - handler threw, its provenance refused - FAILED after one run with the class name`() =
            runBlocking<Unit> {
                // Arrange
                refuseProvenance("unreviewed")
                val scoreOnceType = TaskType.withJsonPayload<CloseInvoice>("score-invoice", retryPolicy = NoRetryPolicy)
                val pendenz = attachingPendenz("model" to "unreviewed", scoreOnceType) { error("no answer") }
                val id = pendenz.enqueue(scoreOnceType, CloseInvoice(7))

                // Act
                startWorker(pendenz)

                // Assert
                val task = awaitStatus(pendenz, id, TaskStatus.FAILED)
                assertThat(task.lastError).isEqualTo("java.lang.IllegalStateException")
                assertThat(task.provenance).isEmpty()
                assertThat(runs).hasValue(1)
            }

        @Test
        fun `outcome write - follow-up refused, provenance accepted - FAILED with the provenance`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    attachingPendenz("model" to "rules-7") { ctx ->
                        ctx.enqueue(notifyCustomerType, NotifyCustomer(4711))
                    }
                val id = pendenz.enqueue(scoreInvoiceType, CloseInvoice(7))

                // Act
                startWorker(pendenz)

                // Assert
                val task = awaitStatus(pendenz, id, TaskStatus.FAILED)
                assertThat(task.lastError).contains("notified_invoice_exists")
                assertThat(task.provenance).containsExactlyEntriesOf(mapOf("model" to "rules-7"))
            }
    }

    @Nested
    inner class RefusedWriteRetry {
        @Test
        fun `refusedWriteRetryPeriod - long on one type, constraint dropped meanwhile - SUCCEEDED after one run`() =
            runBlocking<Unit> {
                // Arrange: the type without a value has failed by the time the constraint goes
                val quickType = TaskType.withJsonPayload<CloseInvoice>("close-invoice")
                val patientType =
                    TaskType.withJsonPayload<CloseInvoice>(
                        "close-audited-invoice",
                        refusedWriteRetryPeriod = Duration.ofSeconds(5),
                    )
                val patientRuns = AtomicInteger()
                val pendenz =
                    pendenz(quickType) {
                        register(patientType) { ctx, invoice ->
                            patientRuns.incrementAndGet()
                            ctx.enqueue(notifyCustomerType, NotifyCustomer(invoice.invoiceId))
                        }
                    }
                val failing = pendenz.enqueue(quickType, CloseInvoice(4711))
                val waiting = pendenz.enqueue(patientType, CloseInvoice(4712))
                startWorker(pendenz, lockTimeout = Duration.ofSeconds(10))
                awaitStatus(pendenz, failing, TaskStatus.FAILED)

                // Act
                db.sql("""ALTER TABLE "${table.name}" DROP CONSTRAINT notified_invoice_exists""")

                // Assert
                awaitStatus(pendenz, waiting, TaskStatus.SUCCEEDED)
                assertThat(patientRuns).hasValue(1)
                assertThat(count("task_type = 'notify-customer' AND invoice_id = 4712")).isEqualTo(1)
            }
    }

    @Nested
    inner class RefusedWriteRetryOfTheWorker {
        @Test
        fun `refusedWriteRetryPeriod - long on the worker, constraint dropped meanwhile - SUCCEEDED after one run`() =
            runBlocking<Unit> {
                // Arrange
                val closeInvoiceType = TaskType.withJsonPayload<CloseInvoice>("close-invoice")
                val pendenz = pendenz(closeInvoiceType)
                val id = pendenz.enqueue(closeInvoiceType, CloseInvoice(4711))
                val options =
                    WorkerOptions(
                        pollInterval = Duration.ofMillis(50),
                        heartbeatInterval = Duration.ofMillis(100),
                        lockTimeout = Duration.ofSeconds(10),
                        refusedWriteRetryPeriod = Duration.ofSeconds(5),
                    )
                workers += pendenz.startWorker(scope, options)
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(runs).hasValue(1) }

                // Act
                db.sql("""ALTER TABLE "${table.name}" DROP CONSTRAINT notified_invoice_exists""")

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                assertThat(runs).hasValue(1)
                assertThat(count("task_type = 'notify-customer' AND invoice_id = 4711")).isEqualTo(1)
            }
    }

    @Nested
    inner class OtherFailures {
        @Test
        fun `outcome write - trigger raises without an error code - repeated, then the policy retries`() =
            runBlocking<Unit> {
                // Arrange
                refuseFollowUps("")
                val closeInvoiceType =
                    TaskType.withJsonPayload<CloseInvoice>(
                        "close-invoice",
                        retryPolicy = fastBackoff(2),
                    )
                val pendenz = pendenz(closeInvoiceType)
                val id = pendenz.enqueue(closeInvoiceType, CloseInvoice(7))

                // Act
                startWorker(pendenz)

                // Assert
                val task = awaitStatus(pendenz, id, TaskStatus.FAILED)
                assertThat(
                    task.lastError,
                ).contains("outcome SUCCEEDED could not be recorded").doesNotContain("lock expired")
                assertThat(runs).hasValue(2)
                awaitEvents("retry OutcomeNotRecordedException other", "failed OutcomeNotRecordedException other")
            }

        @Test
        fun `outcome write - second write refused too - the task ends by its expired lock`() =
            runBlocking<Unit> {
                // Arrange: the table takes no error text but the one of an expired lock
                db.sql(
                    """ALTER TABLE "${table.name}" ADD CONSTRAINT only_expired_locks """ +
                        "CHECK (last_error IS NULL OR last_error LIKE '%lock expired%')",
                )
                val closeInvoiceType =
                    TaskType.withJsonPayload<CloseInvoice>(
                        "close-invoice",
                        retryPolicy = NoRetryPolicy,
                    )
                val pendenz = pendenz(closeInvoiceType)
                val id = pendenz.enqueue(closeInvoiceType, CloseInvoice(4711))

                // Act
                startWorker(pendenz)

                // Assert
                assertThat(awaitStatus(pendenz, id, TaskStatus.FAILED).lastError).contains("lock expired")
                awaitEvents("failed LockExpiredException")
            }
    }

    @Nested
    inner class AttemptAlreadyFailed {
        @Test
        fun `outcome write - handler threw and the table refuses its text - policy's statuses, class name stored`() =
            runBlocking<Unit> {
                // Arrange
                db.sql("""ALTER TABLE "${table.name}" ADD CONSTRAINT short_error CHECK (length(last_error) <= 200)""")
                val closeInvoiceType =
                    TaskType.withJsonPayload<CloseInvoice>(
                        "close-invoice",
                        retryPolicy = fastBackoff(2),
                    )
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        listener(Recording())
                        register(closeInvoiceType) { _, _ -> error("ledger refused the booking: " + "9".repeat(300)) }
                    }
                val id = pendenz.enqueue(closeInvoiceType, CloseInvoice(7))

                // Act
                startWorker(pendenz)

                // Assert
                val task = awaitStatus(pendenz, id, TaskStatus.FAILED)
                assertThat(task.attempts).isEqualTo(2)
                assertThat(task.lastError).isEqualTo("java.lang.IllegalStateException")
                awaitEvents("retry IllegalStateException", "failed IllegalStateException")
            }

        @Test
        fun `outcome write - handler threw, next occurrence fails by a trigger without a code - handler's text kept`() =
            runBlocking<Unit> {
                // Arrange: the first occurrence exists before the trigger refuses every further one
                val reconcileType = TaskType.withJsonPayload<Reminder>("reconcile-ledger", retryPolicy = NoRetryPolicy)
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        listener(Recording())
                        register(reconcileType) { _, _ -> error("ledger is closed for the month") }
                        schedule("reconcile", reconcileType, Reminder("Globex"), Schedule.every(Duration.ofMillis(200)))
                    }
                pendenz.runMaintenance()
                raiseOnInsert("NEW.created_by = 'schedule:reconcile'", "")

                // Act
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    val occurrence =
                        runBlocking {
                            pendenz.readTasks(
                                TaskQuery(createdBy = "schedule:reconcile"),
                            )
                        }.single()
                    assertThat(occurrence.status).isEqualTo(TaskStatus.FAILED)
                    assertThat(occurrence.lastError).contains("ledger is closed for the month")
                }
                awaitEvents("failed IllegalStateException")
            }
    }

    @Nested
    inner class Schedules {
        @Test
        fun `outcome write - occurrences refused, no sweep - the next one is reported and runs, FAILED too`() =
            runBlocking<Unit> {
                // Arrange: the worker runs no maintenance, so only the outcome's own write can add an occurrence
                val closeMonthType = TaskType.withJsonPayload<CloseInvoice>("close-month")
                val heard = CopyOnWriteArrayList<Long>()
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        listener(
                            object : TaskListener<Long> {
                                override fun onEnqueued(
                                    id: Long,
                                    taskType: String,
                                ) {
                                    heard += id
                                }
                            },
                        )
                        register(notifyCustomerType) { _, _ -> }
                        register(
                            closeMonthType,
                        ) { ctx, month -> ctx.enqueue(notifyCustomerType, NotifyCustomer(month.invoiceId)) }
                        schedule(
                            "close-month",
                            closeMonthType,
                            CloseInvoice(4711),
                            Schedule.every(Duration.ofSeconds(1)),
                        )
                    }

                // Act
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    val failed =
                        runBlocking { pendenz.readTasks(TaskQuery(createdBy = "schedule:close-month")) }
                            .filter { it.status == TaskStatus.FAILED }
                    assertThat(failed).hasSizeGreaterThanOrEqualTo(2)
                    assertThat(heard).containsAll(failed.map { it.id })
                }
            }

        @Test
        fun `outcome write - schedule times out in a lookup of its own - FAILED after one run, listener hears it`() =
            runBlocking<Unit> {
                // Arrange: once the handler has run, the schedule throws as a withTimeout in it does
                val reminderType = TaskType.withJsonPayload<Reminder>("send-reminder", retryPolicy = NoRetryPolicy)
                val schedule =
                    Schedule { referenceTime ->
                        if (runs.get() > 0) throw CancellationException("the lookup of the holidays timed out")
                        referenceTime.plusMillis(1)
                    }
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        listener(Recording())
                        register(notifyCustomerType) { _, _ -> }
                        register(reminderType) { _, _ -> runs.incrementAndGet() }
                        schedule("reminder", reminderType, Reminder("Ada"), schedule)
                    }

                // Act
                startWorker(pendenz)

                // Assert
                awaitEvents("failed OutcomeNotRecordedException other")
                assertThat(count("status = 'FAILED' AND attempts = 1")).isOne()
                assertThat(runs).hasValue(1)
            }
    }

    @Nested
    inner class OperatorInterventions {
        @Test
        fun `outcome write - operator cancels while the write is repeated - stays CANCELLED, outcome dropped`() =
            runBlocking<Unit> {
                // Arrange: a sequence keeps its value through a rollback, so it shows that a write was refused
                val writes = countFollowUpInserts()
                val patientType =
                    TaskType.withJsonPayload<CloseInvoice>(
                        "close-invoice",
                        refusedWriteRetryPeriod = Duration.ofSeconds(5),
                    )
                val pendenz = pendenz(patientType)
                val id = pendenz.enqueue(patientType, CloseInvoice(4711))
                startWorker(pendenz, lockTimeout = Duration.ofSeconds(10))
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(db.count("SELECT count(*) FROM $writes WHERE is_called")).isEqualTo(1)
                }

                // Act
                pendenz.cancel(id)

                // Assert
                awaitEvents("dropped")
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.CANCELLED)
            }
    }

    /** A sequence that a trigger advances for every follow-up of type notify-customer a write tries to insert. */
    private fun countFollowUpInserts(): String {
        val sequence = "writes_${table.name}"
        db.sql("CREATE SEQUENCE $sequence")
        db.sql(
            """
            CREATE FUNCTION count_${table.name}() RETURNS trigger AS $$
            BEGIN
                PERFORM nextval('$sequence');
                RETURN NEW;
            END $$ LANGUAGE plpgsql
            """.trimIndent(),
        )
        db.sql(
            """CREATE TRIGGER count_inserts BEFORE INSERT ON "${table.name}" FOR EACH ROW """ +
                "WHEN (NEW.task_type = 'notify-customer') EXECUTE FUNCTION count_${table.name}()",
        )
        return sequence
    }

    /** A trigger that refuses every follow-up of type notify-customer, with or without an error code. */
    private fun refuseFollowUps(using: String) = raiseOnInsert("NEW.task_type = 'notify-customer'", using)

    private fun raiseOnInsert(
        condition: String,
        using: String,
    ) {
        val function = "refuse_${table.name}"
        db.sql(
            """
            CREATE FUNCTION $function() RETURNS trigger AS $$
            BEGIN
                RAISE EXCEPTION 'this row is not accepted' $using;
            END $$ LANGUAGE plpgsql
            """.trimIndent(),
        )
        db.sql(
            """CREATE TRIGGER refuse BEFORE INSERT ON "${table.name}" FOR EACH ROW WHEN ($condition) """ +
                "EXECUTE FUNCTION $function()",
        )
    }

    /** The listener hears of an outcome after its commit, so the events are waited for like any other state. */
    private fun awaitEvents(vararg expected: String) {
        await atMost Duration.ofSeconds(10) untilAsserted { assertThat(events).containsExactly(*expected) }
    }

    private fun count(where: String): Long = db.count("""SELECT count(*) FROM "${table.name}" WHERE $where""")

    /** A queue whose handler of [closing] notifies the customer of the invoice: the follow-up the schema may refuse. */
    private fun pendenz(
        closing: TaskType<CloseInvoice>,
        configure: Pendenz.Builder<Long>.() -> Unit = {},
    ): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            listener(Recording())
            register(notifyCustomerType) { _, _ -> }
            register(sendReminderType) { _, _ -> }
            register(closing) { ctx, invoice ->
                runs.incrementAndGet()
                ctx.enqueue(notifyCustomerType, NotifyCustomer(invoice.invoiceId))
            }
            configure()
        }

    /** A queue whose handler of [type] attaches [provenance], then does [work]. */
    private fun attachingPendenz(
        provenance: Pair<String, String>,
        type: TaskType<CloseInvoice> = scoreInvoiceType,
        work: (TaskContext<Long>) -> Unit = {},
    ): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            listener(Recording())
            register(notifyCustomerType) { _, _ -> }
            register(type) { ctx, _ ->
                runs.incrementAndGet()
                ctx.addProvenance(provenance.first, provenance.second)
                work(ctx)
            }
        }

    private fun refuseProvenance(value: String) {
        db.sql(
            """ALTER TABLE "${table.name}" ADD CONSTRAINT reviewed_model """ +
                "CHECK (provenance ->> 'model' <> '$value')",
        )
    }

    private fun startWorker(
        pendenz: Pendenz<Long>,
        lockTimeout: Duration = Duration.ofSeconds(2),
    ) {
        val options =
            WorkerOptions(
                pollInterval = Duration.ofMillis(50),
                heartbeatInterval = Duration.ofMillis(100),
                lockTimeout = lockTimeout,
                maintenanceInterval = Duration.ZERO,
            )
        workers += pendenz.startWorker(scope, options)
    }

    /** Records how every attempt ended: the cause's class and, for an unrecorded outcome, whether it was refused. */
    private inner class Recording : TaskListener<Long> {
        override fun onRetryScheduled(
            task: TaskContext<Long>,
            error: Throwable,
            nextAttemptTime: Instant,
        ) {
            events += "retry ${describe(error)}"
        }

        override fun onFailed(
            task: TaskContext<Long>,
            error: Throwable,
        ) {
            events += "failed ${describe(error)}"
        }

        override fun onOutcomeDropped(task: TaskContext<Long>) {
            events += "dropped"
        }

        private fun describe(error: Throwable): String {
            val name = error.javaClass.simpleName
            if (error !is OutcomeNotRecordedException) return name
            return "$name ${if (error.isRefused) "refused" else "other"}"
        }
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
