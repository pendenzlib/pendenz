package io.github.pendenzlib

import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.awaitStatus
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
import java.time.Duration
import java.time.Instant

/**
 * The promotion of due tasks on PostgreSQL (ADR 0050): in batches, and
 * with rows whose promotion the application's schema refuses. Tasks are
 * enqueued for later and made due by SQL. A second queue on the same
 * table plays workers of other task types.
 */
class PromotionEndToEndTest {
    @Serializable
    data class CloseInvoice(
        val invoiceId: Long,
    )

    @Serializable
    data class Reminder(
        val customer: String,
    )

    private val closeInvoice = TaskType.json<CloseInvoice>("close-invoice", retryPolicy = NoRetry)
    private val sendReminder = TaskType.json<Reminder>("send-reminder")

    private lateinit var table: TaskTable<Long>
    private lateinit var billing: Pendenz<Long>
    private lateinit var reminders: Pendenz<Long>
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @BeforeEach
    fun createTable() {
        table = db.createTable("promotion", closeInvoice, sendReminder)
        billing =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                register(closeInvoice) { _, _ -> }
            }
        reminders =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                register(sendReminder) { _, _ -> }
            }
    }

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    @Nested
    inner class Batches {
        @Test
        fun `worker - more tasks became due than the batch size - all run`() =
            runBlocking<Unit> {
                // Arrange
                repeat(12) { scheduleReminder("customer-$it") }
                makeDue("task_type = 'send-reminder'")

                // Act
                startWorker(reminders, promotionBatchSize = 5)

                // Assert
                awaitCount("task_type = 'send-reminder' AND status = 'SUCCEEDED'", 12)
            }

        @Test
        fun `worker - three batches of another type's tasks are due, poll interval of a minute - all become PENDING`() =
            runBlocking<Unit> {
                // Arrange: the worker of the reminders claims none of them, so only full batches make it poll again
                repeat(12) { billing.enqueue(closeInvoice, CloseInvoice(4700L + it), runAt = inAnHour()) }
                makeDue("task_type = 'close-invoice'")

                // Act
                startWorker(reminders, promotionBatchSize = 5, pollInterval = Duration.ofMinutes(1))

                // Assert
                awaitCount("task_type = 'close-invoice' AND status = 'PENDING'", 12)
            }
    }

    @Nested
    inner class RefusedRows {
        @Test
        fun `worker - a trigger refuses the promotion of one invoice - reminders run, it stays SCHEDULED`() =
            runBlocking<Unit> {
                // Arrange
                val invoice = scheduleInvoice(4711)
                repeat(20) { scheduleReminder("customer-$it") }
                makeDue("true")
                refusePromotion("OLD.id = $invoice")

                // Act
                startWorker(reminders)

                // Assert
                awaitCount("task_type = 'send-reminder' AND status = 'SUCCEEDED'", 20)
                assertThat(billing.find(invoice)!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `set aside - trigger dropped - the invoice runs once its time aside has passed`() =
            runBlocking<Unit> {
                // Arrange
                val invoice = scheduleInvoice(4711)
                val other = scheduleInvoice(4712)
                makeDue("true")
                refusePromotion("OLD.id = $invoice")
                startWorker(billing)
                awaitStatus(billing, other, TaskStatus.SUCCEEDED)

                // Act
                db.sql("""DROP TRIGGER refuse ON "${table.name}"""")

                // Assert
                awaitStatus(billing, invoice, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `worker - at most one waiting invoice per customer, two are due - one runs, then the other`() =
            runBlocking<Unit> {
                // Arrange
                oneWaitingTaskPerCustomer()
                val first = scheduleInvoice(4711, customer = "customer-7")
                val second = scheduleInvoice(4712, customer = "customer-7")
                makeDue("true")

                // Act
                startWorker(billing)

                // Assert
                awaitStatus(billing, first, TaskStatus.SUCCEEDED)
                awaitStatus(billing, second, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `runPending - a trigger refuses the promotion of one invoice - returns after running the reminders`() =
            runBlocking<Unit> {
                // Arrange
                val invoice = scheduleInvoice(4711)
                repeat(5) { scheduleReminder("customer-$it") }
                makeDue("true")
                refusePromotion("OLD.id = $invoice")

                // Act
                val ran = reminders.runPending()

                // Assert
                assertThat(ran).isEqualTo(5)
                assertThat(billing.find(invoice)!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `worker - a due reminder is held by another transaction - not set aside, runs after the release`() =
            runBlocking<Unit> {
                // Arrange: an operator's transaction holds one due reminder, beside an invoice that refuses
                val invoice = scheduleInvoice(4711)
                val held = scheduleReminder("customer-held")
                val free = scheduleReminder("customer-free")
                makeDue("true")
                refusePromotion("OLD.id = $invoice")
                db.dataSource.connection.use { operator ->
                    operator.autoCommit = false
                    operator.createStatement().use {
                        it.execute("""SELECT 1 FROM "${table.name}" WHERE id = $held FOR UPDATE""")
                    }
                    // A row set aside would stay so for this lock timeout, far longer than the test waits
                    startWorker(reminders, lockTimeout = Duration.ofMinutes(1))
                    awaitStatus(reminders, free, TaskStatus.SUCCEEDED)
                    assertThat(reminders.find(held)!!.status).isEqualTo(TaskStatus.SCHEDULED)

                    // Act
                    operator.rollback()
                }

                // Assert
                awaitStatus(reminders, held, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `two workers of different types - one invoice refuses its promotion - the tasks of both run`() =
            runBlocking<Unit> {
                // Arrange
                val refusing = scheduleInvoice(4711)
                repeat(10) { scheduleInvoice(4800L + it) }
                repeat(10) { scheduleReminder("customer-$it") }
                makeDue("true")
                refusePromotion("OLD.id = $refusing")

                // Act
                startWorker(billing)
                startWorker(reminders)

                // Assert
                awaitCount("task_type = 'close-invoice' AND status = 'SUCCEEDED'", 10)
                awaitCount("task_type = 'send-reminder' AND status = 'SUCCEEDED'", 10)
                assertThat(billing.find(refusing)!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `worker - one row refuses its promotion, another the record of its expired lock - due invoices run`() =
            runBlocking<Unit> {
                // Arrange: a poll interval longer than the test waits, so both passes follow the first poll
                val dead = billing.enqueue(closeInvoice, CloseInvoice(4600))
                db.sql(
                    """UPDATE "${table.name}" SET status = 'RUNNING', attempts = 1, locked_by = 'billing-1', """ +
                        "locked_until = now() - interval '1 minute' WHERE id = $dead",
                )
                val refusing = scheduleReminder("customer-refusing")
                repeat(5) { scheduleInvoice(4800L + it) }
                makeDue("status = 'SCHEDULED'")
                refusePromotion("OLD.id = $refusing")
                refuse("refuse_dead", "OLD.id = $dead")

                // Act
                startWorker(billing, pollInterval = Duration.ofMinutes(1))

                // Assert
                awaitCount("task_type = 'close-invoice' AND status = 'SUCCEEDED'", 5)
                assertThat(billing.find(dead)!!.status).isEqualTo(TaskStatus.RUNNING)
                assertThat(reminders.find(refusing)!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }
    }

    @Nested
    inner class Bounds {
        @Test
        fun `worker - 101 customers with two due invoices each, poll interval of a minute - one of each runs`() =
            runBlocking<Unit> {
                // Arrange: more refusals than one pass sets aside, between rows that are promoted
                oneWaitingTaskPerCustomer()
                repeat(101) { customer ->
                    scheduleInvoice(1000L + customer, customer = "customer-$customer")
                    scheduleInvoice(2000L + customer, customer = "customer-$customer")
                }
                repeat(20) { scheduleReminder("customer-$it") }
                makeDue("true")

                // Act: the second invoice of a customer stays aside for the lock timeout, longer than the test waits
                startWorker(office(), pollInterval = Duration.ofMinutes(1), lockTimeout = Duration.ofMinutes(1))

                // Assert
                awaitCount("task_type = 'close-invoice' AND status = 'SUCCEEDED'", 101)
                awaitCount("task_type = 'send-reminder' AND status = 'SUCCEEDED'", 20)
                assertThat(
                    db.count(
                        """SELECT count(DISTINCT correlation_id) FROM "${table.name}" WHERE status = 'SUCCEEDED' """ +
                            "AND task_type = 'close-invoice'",
                    ),
                ).isEqualTo(101)
            }

        @Test
        fun `worker - 105 invoices a trigger refuses are due longer than the reminders - the reminders run`() =
            runBlocking<Unit> {
                // Arrange: the first pass meets refusals only and ends at a hundred; a later poll starts the next
                repeat(105) { scheduleInvoice(5000L + it) }
                makeDue("task_type = 'close-invoice'", ago = "2 minutes")
                repeat(20) { scheduleReminder("customer-$it") }
                makeDue("task_type = 'send-reminder'")
                refusePromotion("OLD.task_type = 'close-invoice'")

                // Act
                startWorker(reminders, lockTimeout = Duration.ofSeconds(30))

                // Assert
                awaitCount("task_type = 'send-reminder' AND status = 'SUCCEEDED'", 20)
                assertThat(count("task_type = 'close-invoice' AND status = 'SCHEDULED'")).isEqualTo(105)
            }

        @Test
        fun `runPending - 101 customers with two due invoices each - returns after running one of each`() =
            runBlocking<Unit> {
                // Arrange
                oneWaitingTaskPerCustomer()
                repeat(101) { customer ->
                    scheduleInvoice(1000L + customer, customer = "customer-$customer")
                    scheduleInvoice(2000L + customer, customer = "customer-$customer")
                }
                makeDue("true")

                // Act
                val ran = billing.runPending()

                // Assert
                assertThat(ran).isEqualTo(101)
            }
    }

    /** A queue with both task types, for a worker that runs invoices and reminders. */
    private fun office(): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            register(closeInvoice) { _, _ -> }
            register(sendReminder) { _, _ -> }
        }

    private suspend fun scheduleInvoice(
        invoiceId: Long,
        customer: String? = null,
    ): Long = billing.enqueue(closeInvoice, CloseInvoice(invoiceId), runAt = inAnHour(), correlationId = customer)

    /** The rule of an application: at most one task per customer waits for a worker. */
    private fun oneWaitingTaskPerCustomer() {
        db.sql(
            """CREATE UNIQUE INDEX "${table.name}_one_waiting" ON "${table.name}" (correlation_id) """ +
                "WHERE status = 'PENDING'",
        )
    }

    /** A trigger that raises when one of the rows [condition] names is to become PENDING. */
    private fun refusePromotion(condition: String) = refuse("refuse", "($condition) AND NEW.status = 'PENDING'")

    /** A trigger with this [name] that raises on every update of the rows [condition] names. */
    private fun refuse(
        name: String,
        condition: String,
    ) {
        val function = "${name}_${table.name}"
        db.sql(
            """
            CREATE FUNCTION $function() RETURNS trigger AS $$
            BEGIN
                RAISE EXCEPTION 'this row is closed';
            END $$ LANGUAGE plpgsql
            """.trimIndent(),
        )
        db.sql(
            """CREATE TRIGGER $name BEFORE UPDATE ON "${table.name}" FOR EACH ROW WHEN ($condition) """ +
                "EXECUTE FUNCTION $function()",
        )
    }

    private fun inAnHour(): Instant = Instant.now().plusSeconds(3600)

    private suspend fun scheduleReminder(customer: String): Long =
        reminders.enqueue(sendReminder, Reminder(customer), runAt = inAnHour())

    /** Moves the run time of the rows [where] names into the past; they stay SCHEDULED. */
    private fun makeDue(
        where: String,
        ago: String = "1 minute",
    ) {
        db.sql("""UPDATE "${table.name}" SET run_at = now() - interval '$ago' WHERE $where""")
    }

    private fun awaitCount(
        where: String,
        expected: Long,
    ) {
        await atMost Duration.ofSeconds(10) untilAsserted {
            assertThat(count(where)).describedAs(where).isEqualTo(expected)
        }
    }

    private fun count(where: String): Long = db.count("""SELECT count(*) FROM "${table.name}" WHERE $where""")

    private fun startWorker(
        pendenz: Pendenz<Long>,
        promotionBatchSize: Int = WorkerOptions.DEFAULT_PROMOTION_BATCH_SIZE,
        pollInterval: Duration = Duration.ofMillis(50),
        lockTimeout: Duration = Duration.ofSeconds(1),
    ) {
        val options =
            WorkerOptions(
                pollInterval = pollInterval,
                heartbeatInterval = Duration.ofMillis(100),
                lockTimeout = lockTimeout,
                maintenanceInterval = Duration.ZERO,
                promotionBatchSize = promotionBatchSize,
            )
        workers += pendenz.startWorker(scope, options)
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
