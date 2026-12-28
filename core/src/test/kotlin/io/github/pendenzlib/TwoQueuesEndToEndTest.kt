package io.github.pendenzlib

import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.awaitStatus
import io.github.pendenzlib.testing.fastBackoff
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * A web node that runs one task type and only enqueues another: two queues on one table, of which only the
 * one with the types the node runs starts a worker.
 */
class TwoQueuesEndToEndTest {
    @Serializable
    data class Invoice(
        val number: String,
    )

    private val sendMailType = TaskType.withJsonPayload<Invoice>("send-mail", retryPolicy = NoRetryPolicy)
    private val renderPdfType = TaskType.withJsonPayload<Invoice>("render-pdf", retryPolicy = NoRetryPolicy)
    private val options = WorkerOptions(pollInterval = Duration.ofMillis(20))
    private lateinit var table: TaskTable<Long>
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()
    private val runs = ConcurrentLinkedQueue<String>()

    @BeforeEach
    fun createTable() {
        table = db.createTable("two_queues", sendMailType)
    }

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    @Test
    fun `worker - type enqueued through the second queue - leaves it PENDING and runs its own`() =
        runBlocking<Unit> {
            // Arrange
            val web = createWebQueue()
            val pdf = createEnqueueOnlyQueue().enqueue(renderPdfType, Invoice("2026-1")) { priority = 10 }
            val mail = web.enqueue(sendMailType, Invoice("2026-1"))

            // Act
            workers += web.startWorker(scope, options)

            // Assert
            awaitStatus(web, mail, TaskStatus.SUCCEEDED)
            // A second task shows that polls after the first one left the other type alone too
            awaitStatus(web, web.enqueue(sendMailType, Invoice("2026-2")), TaskStatus.SUCCEEDED)
            assertThat(web.find(pdf)!!.status).isEqualTo(TaskStatus.PENDING)
            assertThat(web.find(pdf)!!.attempts).isZero()
        }

    @Test
    fun `worker - web node and PDF node on one table - each runs only its own type`() =
        runBlocking<Unit> {
            // Arrange
            val web = createWebQueue()
            val enqueueOnly = createEnqueueOnlyQueue()
            val pdfNode = createPdfQueue()

            // Act
            workers += web.startWorker(scope, options)
            workers += pdfNode.startWorker(scope, options)
            val mails = (1..20).map { web.enqueue(sendMailType, Invoice("$it")) }
            val pdfs = (1..20).map { enqueueOnly.enqueue(renderPdfType, Invoice("$it")) }

            // Assert
            (mails + pdfs).forEach { awaitStatus(web, it, TaskStatus.SUCCEEDED) }
            assertThat(runs.groupingBy { it }.eachCount())
                .isEqualTo(mapOf("web:send-mail" to 20, "pdf:render-pdf" to 20))
        }

    @Test
    fun `enqueue - both queues on one connection, rollback - stores neither task`() =
        runBlocking<Unit> {
            // Arrange
            val web = createWebQueue()
            val enqueueOnly = createEnqueueOnlyQueue()

            // Act
            db.dataSource.connection.use { connection ->
                connection.autoCommit = false
                web.enqueue(connection, sendMailType, Invoice("2026-1"))
                enqueueOnly.enqueue(connection, renderPdfType, Invoice("2026-1"))
                connection.rollback()
            }

            // Assert
            assertThat(db.count("SELECT count(*) FROM ${table.name}")).isZero()
        }

    @Test
    fun `worker - due SCHEDULED task of the other type - promotes it and does not run it`() =
        runBlocking<Unit> {
            // Arrange
            val web = createWebQueue()
            val pdf =
                createEnqueueOnlyQueue().enqueue(renderPdfType, Invoice("2026-1")) {
                    runAt = Instant.now().plusMillis(200)
                }

            // Act
            workers += web.startWorker(scope, options)

            // Assert
            awaitStatus(web, pdf, TaskStatus.PENDING)
            awaitStatus(web, web.enqueue(sendMailType, Invoice("2026-2")), TaskStatus.SUCCEEDED)
            assertThat(web.find(pdf)!!.status).isEqualTo(TaskStatus.PENDING)
        }

    @Test
    fun `worker - expired lock of the other type - leaves the task to a worker of that type`() =
        runBlocking<Unit> {
            // Arrange
            val web = createWebQueue()
            val pdf = createEnqueueOnlyQueue().enqueue(renderPdfType, Invoice("2026-1"))
            db.sql(
                "UPDATE ${table.name} SET status = 'RUNNING', locked_by = 'dead', " +
                    "locked_until = now() - interval '1 minute' WHERE id = $pdf",
            )

            // Act
            workers += web.startWorker(scope, options)

            // Assert
            awaitStatus(web, web.enqueue(sendMailType, Invoice("2026-2")), TaskStatus.SUCCEEDED)
            assertThat(web.find(pdf)!!.status).isEqualTo(TaskStatus.RUNNING)
            assertThat(web.find(pdf)!!.lockedBy).isEqualTo("dead")
        }

    @Test
    fun `follow-up - type of the second queue on the context - fails the attempt`() =
        runBlocking<Unit> {
            // Arrange
            val web = createWebQueue { context, invoice -> context.enqueue(renderPdfType, invoice) }

            // Act
            val mail = web.enqueue(sendMailType, Invoice("2026-1"))
            workers += web.startWorker(scope, options)

            // Assert
            awaitStatus(web, mail, TaskStatus.FAILED)
            assertThat(web.find(mail)!!.lastError).contains("'render-pdf' is not registered")
        }

    @Test
    fun `handler - enqueues through the second queue, then throws - keeps the enqueued task`() =
        runBlocking<Unit> {
            // Arrange
            val enqueueOnly = createEnqueueOnlyQueue()
            val web =
                createWebQueue { _, invoice ->
                    enqueueOnly.enqueue(renderPdfType, invoice)
                    error("mail server refused")
                }

            // Act
            val mail = web.enqueue(sendMailType, Invoice("2026-1"))
            workers += web.startWorker(scope, options)

            // Assert
            awaitStatus(web, mail, TaskStatus.FAILED)
            assertThat(web.readTasks(TaskQuery(types = setOf("render-pdf")))).hasSize(1)
        }

    @Test
    fun `handler - enqueues through the second queue with a key, second attempt - stores one task`() =
        runBlocking<Unit> {
            // Arrange
            val retriedMailType = TaskType.withJsonPayload<Invoice>("send-mail", retryPolicy = fastBackoff(2))
            val enqueueOnly = createEnqueueOnlyQueue()
            val web =
                Pendenz.create(table) {
                    dataSource(db.dataSource)
                    register(retriedMailType) { context, invoice ->
                        enqueueOnly.enqueue(renderPdfType, invoice) { idempotencyKey = "mail-${context.id}" }
                        check(context.attempt > 1) { "mail server refused" }
                    }
                }

            // Act
            val mail = web.enqueue(retriedMailType, Invoice("2026-1"))
            workers += web.startWorker(scope, options)

            // Assert
            awaitStatus(web, mail, TaskStatus.SUCCEEDED)
            assertThat(web.readTasks(TaskQuery(types = setOf("render-pdf")))).hasSize(1)
        }

    @Test
    fun `worker - one queue with both types instead of two - runs the type it should only enqueue`() =
        runBlocking<Unit> {
            // Arrange
            val single =
                Pendenz.create(table) {
                    dataSource(db.dataSource)
                    register(sendMailType) { _, _ -> }
                    register(renderPdfType) { _, _ -> error("this node renders no PDF") }
                }

            // Act
            val pdf = single.enqueue(renderPdfType, Invoice("2026-1"))
            workers += single.startWorker(scope, options)

            // Assert
            awaitStatus(single, pdf, TaskStatus.FAILED)
        }

    private fun createWebQueue(handler: suspend (TaskContext<Long>, Invoice) -> Unit = { _, _ -> }): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            register(sendMailType) { context, invoice ->
                runs += "web:${context.type}"
                handler(context, invoice)
            }
        }

    private fun createEnqueueOnlyQueue(): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            register(renderPdfType) { _, _ -> error("this queue runs no worker") }
        }

    private fun createPdfQueue(): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            register(renderPdfType) { context, _ -> runs += "pdf:${context.type}" }
        }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
