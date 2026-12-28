package io.github.pendenzlib.worker

import io.github.pendenzlib.EnqueueRequest
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.awaitStatus
import io.github.pendenzlib.testing.guest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class WorkerEndToEndTest {
    @Serializable
    data class Greeting(
        val name: String,
    )

    private lateinit var table: TaskTable<Long>
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @BeforeEach
    fun createTable() {
        table = db.createTable()
    }

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    @Nested
    inner class Shutdown {
        @Test
        fun `worker stop - handler finishes within the shutdown timeout - waits for it and records SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val started = CompletableDeferred<Unit>()
                val completed = AtomicBoolean()
                val type = TaskType.withJsonPayload<Greeting>("slow")
                val pendenz =
                    pendenz {
                        register(type) { _, _ ->
                            started.complete(Unit)
                            delay(300)
                            completed.set(true)
                        }
                    }
                val id = pendenz.enqueue(type, Greeting("Ada"))
                val worker = startWorker(pendenz, options(shutdownTimeout = Duration.ofSeconds(5)))
                withTimeout(10_000) { started.await() }

                // Act
                worker.cancelAndJoin()

                // Assert
                assertThat(completed).isTrue()
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(record.lockedBy).isNull()
            }

        @Test
        fun `worker stop - handler exceeds the shutdown timeout - cancels it and releases the task as PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val started = CompletableDeferred<Unit>()
                val type = TaskType.withJsonPayload<Greeting>("endless")
                val pendenz =
                    pendenz {
                        register(type) { _, _ ->
                            started.complete(Unit)
                            delay(60_000)
                        }
                    }
                val id = pendenz.enqueue(type, Greeting("Bob"))
                val worker = startWorker(pendenz, options(shutdownTimeout = Duration.ofMillis(200)))
                withTimeout(10_000) { started.await() }

                // Act
                worker.cancelAndJoin()

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.lockedBy).isNull()
                assertThat(record.lockedUntil).isNull()
                assertThat(record.attempts).isEqualTo(1)
            }

        @Test
        fun `worker stop - released task - is picked up by the next worker`() =
            runBlocking<Unit> {
                // Arrange
                val stopping = AtomicBoolean(true)
                val type = TaskType.withJsonPayload<Greeting>("handover")
                val pendenz =
                    pendenz {
                        register(type) { _, _ ->
                            if (stopping.get()) delay(60_000)
                        }
                    }
                val id = pendenz.enqueue(type, Greeting("Cleo"))
                val first = startWorker(pendenz, options(shutdownTimeout = Duration.ofMillis(100)))
                awaitStatus(pendenz, id, TaskStatus.RUNNING)
                first.cancelAndJoin()
                stopping.set(false)

                // Act
                startWorker(pendenz)

                // Assert
                val record = awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                assertThat(record.attempts).isEqualTo(2)
            }
    }

    @Nested
    inner class Parallelism {
        @Test
        fun `worker - parallelism 2 and six tasks - holds exactly two tasks RUNNING at most`() =
            runBlocking<Unit> {
                // Arrange
                val mostRunning = AtomicLong()
                // The first two handlers wait for each other, so a worker that ran one at a time would show 1
                val firstTwo = CountDownLatch(2)
                val type = TaskType.withJsonPayload<Greeting>("counted")
                val pendenz =
                    pendenz {
                        register(type) { _, _ ->
                            val running = db.count("""SELECT count(*) FROM "${table.name}" WHERE status = 'RUNNING'""")
                            mostRunning.accumulateAndGet(running, ::maxOf)
                            firstTwo.countDown()
                            withContext(Dispatchers.IO) { firstTwo.await(5, TimeUnit.SECONDS) }
                            delay(100)
                        }
                    }
                val ids = (1..6).map { pendenz.enqueue(type, Greeting(guest(it))) }

                // Act
                startWorker(pendenz, options(parallelism = 2))

                // Assert
                ids.forEach { awaitStatus(pendenz, it, TaskStatus.SUCCEEDED) }
                assertThat(mostRunning.get()).isEqualTo(2)
            }
    }

    @Nested
    inner class Heartbeat {
        @Test
        fun `heartbeat - handlers block every thread of the IO dispatcher - every lock is still renewed`() =
            runBlocking<Unit> {
                // Arrange
                val threadCount = maxOf(DEFAULT_IO_THREAD_COUNT, Runtime.getRuntime().availableProcessors())
                val started = CountDownLatch(threadCount)
                val release = CountDownLatch(1)
                val type = TaskType.withJsonPayload<Greeting>("blocking")
                val pendenz =
                    pendenz {
                        register(type) { _, _ ->
                            withContext(Dispatchers.IO) {
                                started.countDown()
                                release.await()
                            }
                        }
                    }
                pendenz.enqueueAll((1..threadCount).map { EnqueueRequest(type, Greeting(guest(it))) })

                try {
                    // Act
                    startWorker(pendenz, options(parallelism = threadCount, heartbeatInterval = Duration.ofMillis(100)))

                    // Assert
                    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue()
                    val lockedUntil = db.string("""SELECT max(locked_until) FROM "${table.name}"""")
                    await atMost Duration.ofSeconds(10) untilAsserted {
                        val renewed = """SELECT count(*) FROM "${table.name}" WHERE locked_until > '$lockedUntil'"""
                        assertThat(db.count(renewed)).isEqualTo(threadCount.toLong())
                    }
                } finally {
                    release.countDown()
                }
            }
    }

    @Nested
    inner class Maintenance {
        @Test
        fun `worker - task type with retention - deletes the succeeded task after the period`() =
            runBlocking<Unit> {
                // Arrange
                val type =
                    TaskType.withJsonPayload<Greeting>(
                        "fleeting",
                        retention = Retention.delete(Duration.ofMillis(100)),
                    )
                val ran = AtomicInteger()
                val pendenz = pendenz { register(type) { _, _ -> ran.incrementAndGet() } }
                val id = pendenz.enqueue(type, Greeting("Ada"))

                // Act
                startWorker(pendenz, options(maintenanceInterval = Duration.ofMillis(50)))

                // Assert: the task ran and is gone; its short SUCCEEDED moment is not waited for, it may pass unseen
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(ran.get()).isOne()
                    assertThat(runBlocking { pendenz.find(id) }).isNull()
                }
            }

        @Test
        fun `worker - task type with archive retention - moves the succeeded task into the archive table`() =
            runBlocking<Unit> {
                // Arrange
                val archive = "${table.name}_archive"
                db.sql("""CREATE TABLE "$archive" (LIKE "${table.name}" INCLUDING ALL EXCLUDING INDEXES)""")
                val retention = Retention.archive(Duration.ofMillis(100), archive)
                val type = TaskType.withJsonPayload<Greeting>("fleeting", retention = retention)
                val pendenz = pendenz { register(type) { _, _ -> } }
                val id = pendenz.enqueue(type, Greeting("Bob"))

                // Act
                startWorker(pendenz, options(maintenanceInterval = Duration.ofMillis(50)))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(db.count("""SELECT count(*) FROM "$archive" WHERE id = $id""")).isEqualTo(1)
                }
                assertThat(pendenz.find(id)).isNull()
            }
    }

    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            configure()
        }

    private fun startWorker(
        pendenz: Pendenz<Long>,
        options: WorkerOptions = options(),
    ): Job = pendenz.startWorker(scope, options).also { workers += it }

    private fun options(
        parallelism: Int = 1,
        shutdownTimeout: Duration = WorkerOptions.DEFAULT_SHUTDOWN_TIMEOUT,
        maintenanceInterval: Duration = WorkerOptions.DEFAULT_MAINTENANCE_INTERVAL,
        heartbeatInterval: Duration = WorkerOptions.DEFAULT_HEARTBEAT_INTERVAL,
    ) = WorkerOptions(
        parallelism = parallelism,
        heartbeatInterval = heartbeatInterval,
        pollInterval = Duration.ofMillis(50),
        shutdownTimeout = shutdownTimeout,
        maintenanceInterval = maintenanceInterval,
    )

    companion object {
        /** The threads of `Dispatchers.IO` unless the machine has more processors. */
        private const val DEFAULT_IO_THREAD_COUNT = 64

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
