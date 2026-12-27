package io.github.pendenzlib.worker

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.WorkerState
import io.github.pendenzlib.claim.ClaimContext
import io.github.pendenzlib.claim.ClaimRequest
import io.github.pendenzlib.claim.ClaimStrategy
import io.github.pendenzlib.claim.FairClaimStrategy
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.time.Duration

/** What the workers of a queue say about their polls (ADR 0079), on the in-memory store. */
class WorkerStateTest {
    @Serializable
    data class Greeting(
        val name: String,
    )

    /** The in-memory store, whose transactions fail as those of a database that starts while [failing] is set. */
    private class StoreThatCanFail(
        private val inner: InMemoryTaskStore<Long>,
    ) : TaskStore<Long> by inner {
        @Volatile
        var failing = false

        override suspend fun <T> runInTransaction(block: (StoreTransaction) -> T): T {
            if (failing) throw SQLException("the database system is starting up", "57P03")
            return inner.runInTransaction(block)
        }
    }

    /** Ends the worker once it [isLost]; a worker outlives every exception and no error. */
    private class ClaimStrategyThatLosesItsLibrary : ClaimStrategy {
        @Volatile
        var isLost = false

        override fun <ID : Any> claim(
            claimContext: ClaimContext<ID>,
            request: ClaimRequest,
        ): List<ClaimedTask<ID>> {
            if (isLost) throw NoClassDefFoundError("com/example/Weights")
            return FairClaimStrategy().claim(claimContext, request)
        }
    }

    private val clock = MutableClock()
    private val store = StoreThatCanFail(InMemoryTaskStore(IdType.BIGINT))
    private val greetType = TaskType.withJsonPayload<Greeting>("greet")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()
    private val handlerStarted = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            release.complete(Unit)
            workers.forEach { it.cancelAndJoin() }
        }

    private fun pendenz(handler: suspend () -> Unit = {}): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            workerId("billing-1")
            register(greetType) { _, _ -> handler() }
        }

    /** A queue with one task, whose handler goes on until [release], also when it is cancelled. */
    private suspend fun pendenzWithBlockedHandler(): Pendenz<Long> {
        val pendenz =
            pendenz {
                handlerStarted.complete(Unit)
                withContext(NonCancellable) { release.await() }
            }
        pendenz.enqueue(greetType, Greeting("Ada"))
        return pendenz
    }

    private fun Pendenz<Long>.work(
        pollInterval: Duration = Duration.ofMillis(10),
        parallelism: Int = 1,
    ): Job {
        val options =
            WorkerOptions(
                pollInterval = pollInterval,
                parallelism = parallelism,
                maintenanceInterval = Duration.ZERO,
            )
        return startWorker(scope, options).also { workers += it }
    }

    private fun awaitState(
        pendenz: Pendenz<Long>,
        assertion: (WorkerState) -> Unit,
    ) {
        await atMost Duration.ofSeconds(10) untilAsserted { assertion(pendenz.getWorkerStates().single()) }
    }

    @Test
    fun `worker states - no worker was started - none`() {
        val states = pendenz().getWorkerStates()

        assertThat(states).isEmpty()
    }

    @Test
    fun `worker states - nothing to do and a poll interval of one hour - no open poll`() =
        runBlocking<Unit> {
            // Arrange
            val pendenz = pendenz()

            // Act
            pendenz.work(pollInterval = Duration.ofHours(1))

            // Assert
            awaitState(pendenz) { assertThat(it.lastPollSucceededAt).isEqualTo(clock.now) }
            delay(300) // the wait for work must not count as an open poll
            val state = pendenz.getWorkerStates().single()
            assertThat(state.openPollDuration).isZero()
            assertThat(state.workerId).isEqualTo("billing-1")
            assertThat(state.startedAt).isEqualTo(clock.now)
            assertThat(state.pollInterval).isEqualTo(Duration.ofHours(1))
        }

    @Test
    fun `worker states - every slot taken by a handler that goes on - no open poll`() =
        runBlocking<Unit> {
            // Arrange
            val pendenz = pendenzWithBlockedHandler()

            // Act
            pendenz.work(parallelism = 1)

            // Assert
            handlerStarted.await()
            delay(300) // a worker without a free slot must not count as one that polls
            assertThat(
                pendenz
                    .getWorkerStates()
                    .single()
                    .openPollDuration,
            ).isZero()
        }

    @Test
    fun `worker states - polls fail and the clock is set back by an hour - the duration goes on`() {
        // Arrange
        val pendenz = pendenz()
        pendenz.work()
        awaitState(pendenz) { assertThat(it.lastPollSucceededAt).isNotNull() }
        store.failing = true
        awaitState(pendenz) { assertThat(it.openPollDuration).isGreaterThan(Duration.ofMillis(100)) }

        // Act
        clock.advance(Duration.ofHours(-1))

        // Assert
        awaitState(pendenz) {
            assertThat(it.openPollDuration).isBetween(Duration.ofMillis(200), Duration.ofMinutes(1))
        }
    }

    @Test
    fun `worker states - two workers of one queue - two entries with the same id`() {
        // Arrange
        val pendenz = pendenz()

        // Act
        pendenz.work()
        clock.advance(Duration.ofMinutes(5))
        pendenz.work()

        // Assert
        await atMost Duration.ofSeconds(10) untilAsserted {
            assertThat(pendenz.getWorkerStates().map { it.workerId }).containsExactly("billing-1", "billing-1")
        }
    }

    @Test
    fun `worker states - worker stopped - none`() =
        runBlocking<Unit> {
            // Arrange
            val pendenz = pendenz()
            val worker = pendenz.work()
            awaitState(pendenz) { assertThat(it.lastPollSucceededAt).isNotNull() }

            // Act
            worker.cancelAndJoin()

            // Assert
            assertThat(pendenz.getWorkerStates()).isEmpty()
        }

    @Test
    fun `worker states - stopped after failed polls while a handler goes on - no open poll`() =
        runBlocking<Unit> {
            // Arrange
            val pendenz = pendenzWithBlockedHandler()
            val worker = pendenz.work(parallelism = 2)
            handlerStarted.await()
            store.failing = true
            awaitState(pendenz) { assertThat(it.openPollDuration).isGreaterThan(Duration.ofMillis(100)) }

            // Act
            worker.cancel()

            // Assert
            awaitState(pendenz) { assertThat(it.openPollDuration).isZero() }
            delay(200) // a worker that only waits for its handler must not count as one that polls
            assertThat(
                pendenz
                    .getWorkerStates()
                    .single()
                    .openPollDuration,
            ).isZero()
        }

    @Test
    fun `worker states - an error in a poll while a handler goes on - the poll stays open`() =
        runBlocking<Unit> {
            // Arrange
            val pendenz = pendenzWithBlockedHandler()
            val claimStrategy = ClaimStrategyThatLosesItsLibrary()
            val options = WorkerOptions(pollInterval = Duration.ofMillis(10), claimStrategy = claimStrategy)
            val ignored = CoroutineExceptionHandler { _, _ -> }
            workers += pendenz.startWorker(scope + ignored, options)
            handlerStarted.await()

            // Act
            claimStrategy.isLost = true

            // Assert
            awaitState(pendenz) { assertThat(it.openPollDuration).isGreaterThan(Duration.ofMillis(500)) }
        }

    @Test
    fun `worker states - worker ended by an error - none`() =
        runBlocking<Unit> {
            // Arrange
            val pendenz = pendenz()
            val claimStrategy = ClaimStrategyThatLosesItsLibrary().apply { isLost = true }

            // Act
            val ended = runCatching { pendenz.runWorker(WorkerOptions(claimStrategy = claimStrategy)) }

            // Assert
            assertThat(ended.exceptionOrNull()).isInstanceOf(NoClassDefFoundError::class.java)
            assertThat(pendenz.getWorkerStates()).isEmpty()
        }

    @Test
    fun `worker states - read by a handler that runPending runs - none`() =
        runBlocking<Unit> {
            // Arrange
            lateinit var pendenz: Pendenz<Long>
            val seen = mutableListOf<List<WorkerState>>()
            pendenz = pendenz { seen += pendenz.getWorkerStates() }
            pendenz.enqueue(greetType, Greeting("Bob"))

            // Act
            pendenz.runPending()

            // Assert
            assertThat(seen).containsExactly(emptyList())
        }
}
