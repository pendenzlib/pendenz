package io.github.pendenzlib

import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * A handler that may run twice for the same row of the application, against PostgreSQL: the example of
 * `docs/concepts.md`, "Handlers that run twice for the same row", as it is written there, and the cases in
 * which a second run happens.
 */
class RepeatedRunEndToEndTest {
    @Serializable
    data class SendInvoice(
        val invoiceId: Long,
    )

    /**
     * The handler of the documentation: it marks the invoice as sent only where it is not yet, sends the
     * mail while it holds the row, and commits. A run that finds the invoice marked sends nothing.
     */
    class SendInvoiceHandler(
        private val dataSource: DataSource,
        private val invoiceTable: String,
        private val sendMail: (Long) -> Unit,
    ) : TaskHandler<Long, SendInvoice> {
        override suspend fun handle(
            context: TaskContext<Long>,
            payload: SendInvoice,
        ) = withContext(Dispatchers.IO) {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                try {
                    val marked =
                        connection
                            .prepareStatement(
                                """UPDATE "$invoiceTable" SET sent_at = now() WHERE id = ? AND sent_at IS NULL""",
                            ).use { update ->
                                update.setLong(1, payload.invoiceId)
                                update.executeUpdate()
                            }
                    if (marked == 1) sendMail(payload.invoiceId)
                    connection.commit()
                } catch (e: Exception) {
                    connection.rollback()
                    throw e
                }
            }
        }
    }

    private val twoAttempts = RetryPolicy { failure -> failure.failedAt.plusMillis(20).takeIf { failure.attempt < 2 } }
    private val sendInvoiceType = TaskType.withJsonPayload<SendInvoice>("send-invoice", retryPolicy = twoAttempts)

    private lateinit var table: TaskTable<Long>
    private lateinit var invoices: String
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()
    private val mails = CopyOnWriteArrayList<Long>()

    @BeforeEach
    fun createTables() {
        table = db.createTable("task", sendInvoiceType)
        invoices = db.uniqueName("invoice")
        db.sql("""CREATE TABLE "$invoices" (id bigint PRIMARY KEY, sent_at timestamptz)""")
        db.sql("""INSERT INTO "$invoices" (id) VALUES (4711)""")
    }

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    private fun queue(handler: TaskHandler<Long, SendInvoice>): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            register(sendInvoiceType, handler)
        }

    /** A queue with the handler of the documentation, whose mail goes through [sendMail] and is then recorded. */
    private fun queueThatSends(sendMail: (Long) -> Unit = {}): Pendenz<Long> =
        queue(
            SendInvoiceHandler(db.dataSource, invoices) { invoiceId ->
                sendMail(invoiceId)
                mails += invoiceId
            },
        )

    private fun startWorker(pendenz: Pendenz<Long>) {
        val options =
            WorkerOptions(
                parallelism = 2,
                pollInterval = Duration.ofMillis(50),
                heartbeatInterval = Duration.ofMillis(100),
                lockTimeout = Duration.ofSeconds(5),
            )
        workers += pendenz.startWorker(scope, options)
    }

    private fun awaitSucceeded(
        pendenz: Pendenz<Long>,
        vararg ids: Long,
    ) {
        await atMost Duration.ofSeconds(10) untilAsserted {
            val statuses = runBlocking { ids.map { pendenz.find(it)!!.status } }
            assertThat(statuses).containsOnly(TaskStatus.SUCCEEDED)
        }
    }

    private fun sentInvoices(): Long = db.count("""SELECT count(*) FROM "$invoices" WHERE sent_at IS NOT NULL""")

    /** Waits until a statement on the invoice table waits for a row another transaction holds. */
    private fun awaitAnotherRunAtTheInvoice() {
        await atMost Duration.ofSeconds(10) untilAsserted {
            val waiting =
                db.count(
                    """
                    SELECT count(*) FROM pg_stat_activity
                    WHERE wait_event_type = 'Lock' AND query LIKE '%$invoices%' AND pid <> pg_backend_pid()
                    """.trimIndent(),
                )
            assertThat(waiting).isEqualTo(1)
        }
    }

    @Nested
    inner class Lanes {
        @Test
        fun `worker - two tasks of one lane, parallelism of two - their handlers run at the same time`() =
            runBlocking<Unit> {
                // Arrange
                val bothRunning = CyclicBarrier(2)
                val pendenz = queue { _, _ -> bothRunning.await(10, TimeUnit.SECONDS) }
                val first = pendenz.enqueue(sendInvoiceType, SendInvoice(4711)) { lane = "october" }
                val second = pendenz.enqueue(sendInvoiceType, SendInvoice(4712)) { lane = "october" }

                // Act
                startWorker(pendenz)

                // Assert: each handler returns only when the other one is running beside it
                awaitSucceeded(pendenz, first, second)
                assertThat(bothRunning.isBroken).isFalse()
            }
    }

    @Nested
    inner class ConditionalUpdate {
        @Test
        fun `handler - two tasks for one invoice run at the same time - one mail, both tasks SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange: the run that sends goes on only when the other run waits for the invoice's row
                val pendenz = queueThatSends { awaitAnotherRunAtTheInvoice() }
                val first = pendenz.enqueue(sendInvoiceType, SendInvoice(4711))
                val second = pendenz.enqueue(sendInvoiceType, SendInvoice(4711))

                // Act
                startWorker(pendenz)

                // Assert
                awaitSucceeded(pendenz, first, second)
                assertThat(mails).containsExactly(4711L)
                assertThat(sentInvoices()).isEqualTo(1)
            }

        @Test
        fun `handler - task restarted after it succeeded - runs again and sends no second mail`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueThatSends()
                val id = pendenz.enqueue(sendInvoiceType, SendInvoice(4711))
                pendenz.runPending()
                pendenz.restart(id)

                // Act
                val ran = pendenz.runPending()

                // Assert
                assertThat(ran).isEqualTo(1)
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(mails).containsExactly(4711L)
            }

        @Test
        fun `handler - the mail fails in the first attempt - the mark is rolled back and the retry sends it`() =
            runBlocking<Unit> {
                // Arrange
                val attempts = AtomicInteger()
                val pendenz = queueThatSends { check(attempts.incrementAndGet() > 1) { "mail server unreachable" } }
                val id = pendenz.enqueue(sendInvoiceType, SendInvoice(4711))

                // Act
                startWorker(pendenz)

                // Assert
                awaitSucceeded(pendenz, id)
                assertThat(pendenz.find(id)!!.attempts).isEqualTo(2)
                assertThat(mails).containsExactly(4711L)
                assertThat(sentInvoices()).isEqualTo(1)
            }

        @Test
        fun `handler - the mail fails in every attempt - the task is FAILED and the invoice is not marked`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueThatSends { error("mail server unreachable") }
                val id = pendenz.enqueue(sendInvoiceType, SendInvoice(4711))

                // Act
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { pendenz.find(id)!!.status }).isEqualTo(TaskStatus.FAILED)
                }
                assertThat(mails).isEmpty()
                assertThat(sentInvoices()).isZero()
            }
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
