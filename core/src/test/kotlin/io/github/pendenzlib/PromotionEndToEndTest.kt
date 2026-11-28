package io.github.pendenzlib

import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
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

    private fun inAnHour(): Instant = Instant.now().plusSeconds(3600)

    private suspend fun scheduleReminder(customer: String): Long =
        reminders.enqueue(sendReminder, Reminder(customer), runAt = inAnHour())

    /** Moves the run time of the rows [where] names a minute into the past; they stay SCHEDULED. */
    private fun makeDue(where: String) {
        db.sql("""UPDATE "${table.name}" SET run_at = now() - interval '1 minute' WHERE $where""")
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
