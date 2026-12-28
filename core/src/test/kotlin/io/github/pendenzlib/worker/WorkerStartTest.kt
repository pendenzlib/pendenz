package io.github.pendenzlib.worker

import ch.qos.logback.classic.Level
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.resource.ResourceLimit
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.ResourceLimitStore
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.LogRecorder
import io.github.pendenzlib.testing.awaitStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The insert of a declared limit at the start of a worker (ADR 0086), on a store whose insert fails as told. */
class WorkerStartTest {
    @Serializable
    data class Reminder(
        val customer: String,
    )

    /** The in-memory store; [onInsert] runs before each insert of a declared limit with the number of the attempt. */
    private class StoreWithInsertHook(
        private val inner: InMemoryTaskStore<Long>,
        private val onInsert: (attempt: Int) -> Unit,
    ) : TaskStore<Long> by inner {
        val attempts = AtomicInteger()

        override val resourceLimits: ResourceLimitStore =
            object : ResourceLimitStore by inner.resourceLimits {
                override fun seedLimit(
                    transaction: StoreTransaction,
                    limit: ResourceLimit,
                ) {
                    onInsert(attempts.incrementAndGet())
                    inner.resourceLimits.seedLimit(transaction, limit)
                }
            }
    }

    @JvmField
    @RegisterExtension
    val log = LogRecorder()

    private val reminderType =
        TaskType.withJsonPayload<Reminder>(
            "send-reminder",
            resource = TaskResourceAssignment.fixed("mail-server", maxRunning = 2),
        )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()
    private val release = CountDownLatch(1)

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            release.countDown()
            workers.forEach { it.cancelAndJoin() }
        }

    private fun queue(store: TaskStore<Long>): Pendenz<Long> =
        Pendenz.create {
            store(store)
            register(reminderType) { _, _ -> }
        }

    private fun options(pollInterval: Duration = Duration.ofMillis(20)) =
        WorkerOptions(pollInterval = pollInterval, maintenanceInterval = Duration.ZERO)

    private fun awaitAttempts(
        store: StoreWithInsertHook,
        count: Int,
    ) {
        await atMost Duration.ofSeconds(10) untilAsserted
            { assertThat(store.attempts).hasValueGreaterThanOrEqualTo(count) }
    }

    private fun refuse(): Nothing = throw SQLException("the database system is starting up", "57P03")

    @Nested
    inner class FailedInsert {
        @Test
        fun `start - the store cancels the insert with a timeout of its own - tried again, and the task runs`() =
            runBlocking<Unit> {
                // Arrange
                val store =
                    StoreWithInsertHook(InMemoryTaskStore(IdType.BIGINT)) { attempt ->
                        if (attempt == 1) throw CancellationException("no connection within a second")
                    }
                val pendenz = queue(store)
                val id = pendenz.enqueue(reminderType, Reminder("Ada"))

                // Act
                workers += pendenz.startWorker(scope, options())

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                assertThat(store.attempts).hasValue(2)
            }

        @Test
        fun `start - the insert throws an Error - the worker ends with it after one attempt`() =
            runBlocking<Unit> {
                // Arrange
                val store =
                    StoreWithInsertHook(InMemoryTaskStore(IdType.BIGINT)) {
                        throw NoClassDefFoundError("com/example/Limits")
                    }
                val failures = CopyOnWriteArrayList<Throwable>()
                val failing = scope + CoroutineExceptionHandler { _, exception -> failures += exception }

                // Act
                val worker = queue(store).startWorker(failing, options())

                // Assert
                worker.join()
                assertThat(failures).singleElement().isInstanceOf(NoClassDefFoundError::class.java)
                assertThat(store.attempts).hasValue(1)
            }

        @Test
        fun `runPending - the insert of a declared limit fails - throws after one attempt`() =
            runBlocking<Unit> {
                // Arrange
                val store = StoreWithInsertHook(InMemoryTaskStore(IdType.BIGINT)) { refuse() }

                // Act
                val thrown = runCatching { queue(store).runPending(options()) }

                // Assert
                assertThat(thrown.exceptionOrNull()).isInstanceOf(SQLException::class.java)
                assertThat(store.attempts).hasValue(1)
            }
    }

    @Nested
    inner class Stop {
        @Test
        fun `stop - between two attempts an hour apart - the worker ends without a further attempt`() =
            runBlocking<Unit> {
                // Arrange
                val store = StoreWithInsertHook(InMemoryTaskStore(IdType.BIGINT)) { refuse() }
                val worker = queue(store).startWorker(scope, options(pollInterval = Duration.ofHours(1)))
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(log.getEntries("could not insert")).hasSize(1)
                }

                // Act
                worker.cancel()

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(worker.isCompleted).isTrue() }
                assertThat(store.attempts).hasValue(1)
            }

        @Test
        fun `stop - during an attempt - the worker ends once the attempt has, without a further one`() =
            runBlocking<Unit> {
                // Arrange
                val store =
                    StoreWithInsertHook(InMemoryTaskStore(IdType.BIGINT)) {
                        release.await(10, TimeUnit.SECONDS)
                        refuse()
                    }
                val worker = queue(store).startWorker(scope, options())
                awaitAttempts(store, 1)

                // Act
                worker.cancel()

                // Assert
                // A fixed wait, since it shows that the worker does not end while the attempt goes on
                delay(200)
                assertThat(worker.isCompleted).isFalse()
                release.countDown()
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(worker.isCompleted).isTrue() }
                assertThat(store.attempts).hasValue(1)
            }
    }

    @Nested
    inner class Log {
        @Test
        fun `log - several failures within the interval, then success - one entry at ERROR and one at INFO`() =
            runBlocking<Unit> {
                // Arrange
                val store = StoreWithInsertHook(InMemoryTaskStore(IdType.BIGINT)) { if (it <= 4) refuse() }

                // Act
                workers += queue(store).startWorker(scope, options())

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(log.getEntries("has inserted the declared limits"))
                        .singleElement()
                        .satisfies({
                            assertThat(it.level).isEqualTo(Level.INFO)
                            assertThat(it.formattedMessage).contains("3 failure(s)")
                        })
                }
                assertThat(log.getEntries("could not insert"))
                    .singleElement()
                    .satisfies({ assertThat(it.level).isEqualTo(Level.ERROR) })
            }

        @Test
        fun `log - one failure, then success - the entry of the failure alone`() =
            runBlocking<Unit> {
                // Arrange
                val store = StoreWithInsertHook(InMemoryTaskStore(IdType.BIGINT)) { if (it == 1) refuse() }

                // Act
                workers += queue(store).startWorker(scope, options())

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(log.getEntries("started for task types")).hasSize(1)
                }
                assertThat(log.getEntries("could not insert")).hasSize(1)
                assertThat(log.getEntries("has inserted")).isEmpty()
            }
    }
}
