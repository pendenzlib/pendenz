package io.github.pendenzlib.worker

import ch.qos.logback.classic.Level
import io.github.pendenzlib.ExponentialBackoffRetryPolicy
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskHandler
import io.github.pendenzlib.TaskResultConfig
import io.github.pendenzlib.TaskResultVerdict
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.WorkerWakeUpStrategy
import io.github.pendenzlib.claim.FairClaimStrategy
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.payload.PayloadCodec
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.StoreClaimRequest
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskRunOutcome
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.LogRecorder
import io.github.pendenzlib.testing.awaitStatus
import io.github.pendenzlib.testing.guest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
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
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The worker and the runner under adverse conditions, with a store that can misbehave on request. */
class WorkerResilienceTest {
    @Serializable
    data class Greeting(
        val name: String,
    )

    /** An in-memory store whose heartbeat and claim can be made to fail or stall for a test. */
    private class Misbehaving(
        private val inner: InMemoryTaskStore<Long>,
    ) : TaskStore<Long> by inner {
        val failNextHeartbeat = AtomicBoolean(false)
        val failNextFinish = AtomicBoolean(false)

        /** How many of the next calls throw a cancellation of the store's own, as a `withTimeout` in it does. */
        val heartbeatTimeoutCount = AtomicInteger()
        val finishTimeoutCount = AtomicInteger()
        val cancelledLockTimeoutCount = AtomicInteger()

        override fun finish(
            transaction: StoreTransaction,
            id: Long,
            expectedVersion: Long,
            outcome: TaskRunOutcome,
            now: Instant,
        ): Boolean {
            if (failNextFinish.compareAndSet(true, false)) error("connection reset")
            if (finishTimeoutCount.getAndDecrement() > 0) throw CancellationException("the write timed out")
            return inner.finish(transaction, id, expectedVersion, outcome, now)
        }

        /** Runs once before the next release, in its transaction: what an operator did since the claim. */
        @Volatile
        var beforeNextRelease: (() -> Unit)? = null

        override fun releaseClaim(
            transaction: StoreTransaction,
            id: Long,
            expectedVersion: Long,
        ): Boolean {
            beforeNextRelease?.also { beforeNextRelease = null }?.invoke()
            return inner.releaseClaim(transaction, id, expectedVersion)
        }

        /** When set, a claim announces itself on [claimStarted] and then blocks until [claimMayFinish]. */
        @Volatile
        var stallClaims: Boolean = false
        val claimStarted = CountDownLatch(1)
        val claimMayFinish = CountDownLatch(1)

        override fun extendLock(
            transaction: StoreTransaction,
            id: Long,
            expectedVersion: Long,
            lockedUntil: Instant,
        ): Boolean {
            if (failNextHeartbeat.compareAndSet(true, false)) error("pool exhausted")
            if (heartbeatTimeoutCount.getAndDecrement() > 0) throw CancellationException("the refresh timed out")
            return inner.extendLock(transaction, id, expectedVersion, lockedUntil).also {
                if (refreshes.incrementAndGet() >= 2) twoRefreshes.complete(Unit)
            }
        }

        override fun extendCancelledTaskLock(
            transaction: StoreTransaction,
            id: Long,
            workerId: String,
            lockedUntil: Instant,
        ): Boolean {
            if (cancelledLockTimeoutCount.getAndDecrement() > 0) throw CancellationException("the refresh timed out")
            return inner.extendCancelledTaskLock(transaction, id, workerId, lockedUntil).also {
                cancelledLockExtensions.incrementAndGet()
            }
        }

        /** Refreshes of the lock of a cancelled task that got through. */
        val cancelledLockExtensions = AtomicInteger()

        /** Heartbeats that got through; [twoRefreshes] completes with the second. */
        val refreshes = AtomicInteger()
        val twoRefreshes = CompletableDeferred<Unit>()

        /** When set, a retention sweep announces itself on [sweepStarted] and then blocks until [sweepMayFinish]. */
        @Volatile
        var stallSweeps: Boolean = false
        val sweepStarted = CountDownLatch(1)
        val sweepMayFinish = CountDownLatch(1)
        val sweeps = AtomicInteger()

        override fun deleteFinished(
            transaction: StoreTransaction,
            taskType: String,
            statuses: Set<TaskStatus>,
            finishedBefore: Instant,
            limit: Int,
        ): Int {
            sweeps.incrementAndGet()
            if (timeOutNextSweep.compareAndSet(true, false)) throw CancellationException("the statement timed out")
            if (stallSweeps) {
                sweepStarted.countDown()
                // Longer than any wait of a test, so a claim blocked behind the sweep shows as a failure
                check(sweepMayFinish.await(30, TimeUnit.SECONDS)) { "the stalled sweep was never let go" }
            }
            return inner.deleteFinished(transaction, taskType, statuses, finishedBefore, limit)
        }

        /** When set, the next lock of a schedule or retention statement throws a cancellation of the store's own. */
        val timeOutNextScheduleLock = AtomicBoolean(false)
        val timeOutNextSweep = AtomicBoolean(false)

        override fun lockSchedule(
            transaction: StoreTransaction,
            name: String,
        ) {
            if (timeOutNextScheduleLock.compareAndSet(true, false)) throw CancellationException("the lock timed out")
            inner.lockSchedule(transaction, name)
        }

        /** The first step of every poll under the default [FairClaimStrategy]; a stall here stalls the claim. */
        override fun readDueGroups(
            transaction: StoreTransaction,
            taskTypes: Collection<String>,
            request: StoreClaimRequest,
        ): List<ClaimGroup> {
            if (stallClaims) {
                claimStarted.countDown()
                check(claimMayFinish.await(10, TimeUnit.SECONDS)) { "the stalled claim was never let go" }
            }
            return inner.readDueGroups(transaction, taskTypes, request)
        }
    }

    @JvmField
    @RegisterExtension
    val log = LogRecorder()

    private val inner = InMemoryTaskStore(IdType.BIGINT)
    private val store = Misbehaving(inner)
    private val greetType = TaskType.withJsonPayload<Greeting>("greet", retryPolicy = NoRetryPolicy)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    @Nested
    inner class Heartbeat {
        @Test
        fun `extendLock - one refresh fails - the next refreshes go on and the task finishes under its lock`() =
            runBlocking<Unit> {
                // Arrange: the handler runs until two refreshes got through after the failed one; without them it
                // times out and the attempt FAILS
                val pendenz = pendenz { _, _ -> withTimeout(5_000) { store.twoRefreshes.await() } }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                store.failNextHeartbeat.set(true)

                // Act
                startWorker(pendenz, heartbeat = Duration.ofMillis(20), lockTimeout = Duration.ofSeconds(1))

                // Assert
                val record = awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                assertThat(record.attempts).isEqualTo(1)
                assertThat(store.failNextHeartbeat.get()).isFalse()
            }

        @Test
        fun `extendLock - handler blocks the only thread of its worker - the lock still holds, the task runs once`() =
            runBlocking<Unit> {
                // Arrange: the owner's dispatcher has one thread, which the handler blocks for a while
                val runs = AtomicInteger()
                val handler = TaskHandler<Long, Greeting> { _, _ -> runs.incrementAndGet().also { Thread.sleep(800) } }
                val single = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
                try {
                    val owner = pendenz(handler)
                    val id = owner.enqueue(greetType, Greeting("Ada"))
                    val ownerOptions =
                        WorkerOptions(
                            pollInterval = Duration.ofMillis(20),
                            heartbeatInterval = Duration.ofMillis(50),
                            lockTimeout = Duration.ofMillis(300),
                        )
                    workers += owner.startWorker(CoroutineScope(single), ownerOptions)
                    awaitStatus(owner, id, TaskStatus.RUNNING)

                    // Act: a second worker polls beside it and would take over an expired lock
                    startWorker(
                        pendenz(handler),
                        heartbeat = Duration.ofMillis(50),
                        lockTimeout = Duration.ofMillis(300),
                    )

                    // Assert
                    val record = awaitStatus(owner, id, TaskStatus.SUCCEEDED)
                    assertThat(record.attempts).isEqualTo(1)
                    assertThat(runs.get()).isEqualTo(1)
                } finally {
                    workers.forEach { it.cancelAndJoin() }
                    single.close()
                }
            }

        @Test
        fun `lock - second worker has a shorter lock timeout - leaves the task to its owner, which runs it once`() =
            runBlocking<Unit> {
                // Arrange: the owner beats every 400 ms, far beyond the other worker's 100 ms lock timeout
                val runs = AtomicInteger()
                val handler =
                    TaskHandler<Long, Greeting> { _, _ ->
                        runs.incrementAndGet()
                        delay(600)
                    }
                val owner = pendenz(handler)
                val id = owner.enqueue(greetType, Greeting("Ada"))
                startWorker(owner, heartbeat = Duration.ofMillis(400), lockTimeout = Duration.ofSeconds(2))
                awaitStatus(owner, id, TaskStatus.RUNNING)

                // Act
                startWorker(pendenz(handler), heartbeat = Duration.ofMillis(20), lockTimeout = Duration.ofMillis(100))

                // Assert
                val record = awaitStatus(owner, id, TaskStatus.SUCCEEDED)
                assertThat(record.attempts).isEqualTo(1)
                assertThat(runs.get()).isEqualTo(1)
            }
    }

    @Nested
    inner class ExecutionTimeout {
        @Test
        fun `worker - handler suspends past the execution timeout - cancelled, the attempt fails with the timeout`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> delay(5_000) }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))

                startWorker(pendenz, executionTimeout = Duration.ofMillis(100))

                // Assert
                assertThat(awaitStatus(pendenz, id, TaskStatus.FAILED).lastError).contains("Timed out")
            }

        @Test
        fun `worker - blocking handler that runs past the execution timeout - its result is recorded when it ends`() =
            runBlocking<Unit> {
                // Arrange: Thread.sleep cannot be interrupted by a coroutine timeout, the work gets done
                val pendenz = pendenz { _, _ -> Thread.sleep(300) }
                val id = pendenz.enqueue(greetType, Greeting("Bob"))

                startWorker(pendenz, executionTimeout = Duration.ofMillis(50))

                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `worker - handler that suspends, then blocks past the execution timeout - its result is recorded`() =
            runBlocking<Unit> {
                // Arrange: once it has suspended, the timeout is reported although the handler returned a result
                val pendenz =
                    pendenz { _, _ ->
                        delay(1)
                        Thread.sleep(300)
                    }
                val id = pendenz.enqueue(greetType, Greeting("Bea"))

                startWorker(pendenz, executionTimeout = Duration.ofMillis(50))

                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `worker - type's own timeout shorter than the worker's - cancelled after the type's, attempt fails`() =
            runBlocking<Unit> {
                // Arrange
                val quickType =
                    TaskType.withJsonPayload<Greeting>(
                        "greet-quickly",
                        retryPolicy = NoRetryPolicy,
                        executionTimeout = 100.ms,
                    )
                val pendenz =
                    Pendenz.create {
                        store(store)
                        register(quickType) { _, _ -> delay(5_000) }
                    }
                val id = pendenz.enqueue(quickType, Greeting("Cleo"))

                startWorker(pendenz, executionTimeout = Duration.ofMinutes(10))

                // Assert
                assertThat(awaitStatus(pendenz, id, TaskStatus.FAILED).lastError).contains("Timed out")
            }

        @Test
        fun `worker - type's own timeout longer than the worker's - the handler runs to its end, SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val patientType =
                    TaskType.withJsonPayload<Greeting>(
                        "greet-patiently",
                        retryPolicy = NoRetryPolicy,
                        executionTimeout = 5_000.ms,
                    )
                val pendenz =
                    Pendenz.create {
                        store(store)
                        register(patientType) { _, _ -> delay(300) }
                    }
                val id = pendenz.enqueue(patientType, Greeting("Dan"))

                startWorker(pendenz, executionTimeout = 50.ms)

                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }
    }

    @Nested
    inner class Recording {
        @Test
        fun `runPending - writing the outcome fails once - written on the next try, the handler ran once`() =
            runBlocking<Unit> {
                // Arrange
                val runs = AtomicInteger()
                val pendenz = pendenz { _, _ -> runs.incrementAndGet() }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                store.failNextFinish.set(true)

                pendenz.runPending()

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(record.attempts).isEqualTo(1)
                assertThat(runs.get()).isEqualTo(1)
                assertThat(store.failNextFinish.get()).isFalse()
            }
    }

    @Nested
    inner class HandlerErrors {
        @Test
        fun `runPending - handler calls TODO() - task ends FAILED with the error instead of throwing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> TODO("greeting in Klingon") }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))

                pendenz.runPending()

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.FAILED)
                assertThat(record.lastError).contains("NotImplementedError", "greeting in Klingon")
                assertThat(record.lockedBy).isNull()
            }

        @Test
        fun `runPending - handler overflows its stack - the retry policy schedules the next attempt`() =
            runBlocking<Unit> {
                // Arrange
                val retriedType =
                    TaskType.withJsonPayload<Greeting>(
                        "retried",
                        retryPolicy = ExponentialBackoffRetryPolicy(jitter = 0.0),
                    )
                val pendenz =
                    Pendenz.create {
                        store(store)
                        register(retriedType) { _, _ -> throw StackOverflowError() }
                    }
                val id = pendenz.enqueue(retriedType, Greeting("Bob"))

                pendenz.runPending()

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.attempts).isEqualTo(1)
                assertThat(record.lastError).contains("StackOverflowError")
            }

        @Test
        fun `runPending - result that is not JSON - the attempt fails instead of the write`() =
            runBlocking<Unit> {
                // Arrange: a result codec that writes plain text
                val textType = TaskType.withJsonPayload<Greeting>("text", retryPolicy = NoRetryPolicy)
                val plain =
                    TaskResultConfig<Greeting, Greeting>(
                        object : PayloadCodec<Greeting> {
                            override fun encode(payload: Greeting) = "hello ${payload.name}"

                            override fun decode(text: String) = Greeting(text)
                        },
                    ) { _, _ -> TaskResultVerdict.accept() }
                val pendenz =
                    Pendenz.create {
                        store(store)
                        register(textType, plain) { _, g -> g }
                    }
                val id = pendenz.enqueue(textType, Greeting("Ada"))

                pendenz.runPending()

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.FAILED)
                assertThat(record.lastError).contains("not JSON")
            }

        @Test
        fun `worker - handler throws an AssertionError - task ends FAILED and the worker runs the next task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, payload -> if (payload.name == "Cleo") throw AssertionError("not Cleo") }
                val broken = pendenz.enqueue(greetType, Greeting("Cleo"))
                val fine = pendenz.enqueue(greetType, Greeting("Dan"))

                startWorker(pendenz)

                // Assert
                assertThat(awaitStatus(pendenz, broken, TaskStatus.FAILED).lastError).contains("AssertionError")
                awaitStatus(pendenz, fine, TaskStatus.SUCCEEDED)
            }
    }

    @Nested
    inner class Cancellation {
        @Test
        fun `worker stop - handler that ignores cancellation finishes after the timeout - its result is recorded`() =
            runBlocking<Unit> {
                // Arrange: Thread.sleep on the worker thread never checks for cancellation, as blocking code does
                val pendenz = pendenz { _, _ -> Thread.sleep(400) }
                val id = pendenz.enqueue(greetType, Greeting("Bob"))
                val worker = startWorker(pendenz, shutdownTimeout = Duration.ofMillis(50))
                awaitStatus(pendenz, id, TaskStatus.RUNNING)

                worker.cancelAndJoin()

                // Assert: the work was done, so it is SUCCEEDED, not given back as PENDING
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `worker stop - cooperative handler cancelled after the timeout - the task is given back as PENDING`() =
            runBlocking<Unit> {
                // Arrange: withContext checks for cancellation on the way out, so this handler cooperates
                val pendenz = pendenz { _, _ -> withContext(Dispatchers.IO) { Thread.sleep(400) } }
                val id = pendenz.enqueue(greetType, Greeting("Bob"))
                val worker = startWorker(pendenz, shutdownTimeout = Duration.ofMillis(50))
                awaitStatus(pendenz, id, TaskStatus.RUNNING)

                worker.cancelAndJoin()

                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `worker stop - task cancelled since the last heartbeat, handler ends with the stop - lock cleared`() =
            runBlocking<Unit> {
                // Arrange: the heartbeat is too far away to see the cancel before the worker stops
                val pendenz = pendenz { _, _ -> delay(10_000) }
                val id = pendenz.enqueue(greetType, Greeting("Bob"))
                val worker =
                    startWorker(
                        pendenz,
                        heartbeat = Duration.ofSeconds(20),
                        lockTimeout = Duration.ofSeconds(60),
                        shutdownTimeout = 50.ms,
                    )
                awaitStatus(pendenz, id, TaskStatus.RUNNING)
                pendenz.cancel(id)

                worker.cancelAndJoin()

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.lockedBy).isNull()
            }

        @Test
        fun `runPending - handler throws a foreign CancellationException - FAILED with the lock cleared`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> throw CancellationException("another scope") }
                val id = pendenz.enqueue(greetType, Greeting("Cleo"))

                pendenz.runPending()

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.FAILED)
                assertThat(record.lockedBy).isNull()
            }

        @Test
        fun `worker stop - cancelled while a claim is in flight - the claimed task is given back as PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val released = CopyOnWriteArrayList<Long>()
                val pendenz =
                    Pendenz.create {
                        store(store)
                        register(greetType) { _, _ -> }
                        listener(
                            object : TaskListener<Long> {
                                override fun onReleased(task: TaskContext<Long>) {
                                    released += task.id
                                }
                            },
                        )
                    }
                val id = pendenz.enqueue(greetType, Greeting("Dan"))
                store.stallClaims = true
                val worker = startWorker(pendenz)
                // The poll under the default FairClaimStrategy starts with readDueGroups, where the store stalls it
                assertThat(store.claimStarted.await(10, TimeUnit.SECONDS)).describedAs("claim started").isTrue()

                // Act: cancelled while the claim is in flight, then the claim is let through
                worker.cancel()
                store.claimMayFinish.countDown()
                worker.join()

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.lockedBy).isNull()
                assertThat(released).containsExactly(id)
            }

        @Test
        fun `worker stop - task cancelled between its claim and the give-back - CANCELLED with the lock cleared`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                val id = pendenz.enqueue(greetType, Greeting("Finn"))
                store.beforeNextRelease = { runBlocking { pendenz.cancel(id) } }
                store.stallClaims = true
                val worker = startWorker(pendenz)
                assertThat(store.claimStarted.await(10, TimeUnit.SECONDS)).describedAs("claim started").isTrue()

                // Act: stopped while the claim is in flight, then the claim is let through
                worker.cancel()
                store.claimMayFinish.countDown()
                worker.join()

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.lockedBy).isNull()
            }

        @Test
        fun `runPending - task cancelled by an operator while running - returns normally, task stays CANCELLED`() =
            runBlocking<Unit> {
                // Arrange
                lateinit var pendenz: Pendenz<Long>
                pendenz =
                    pendenz { ctx, _ ->
                        pendenz.cancel(ctx.id)
                        delay(300)
                    }
                val id = pendenz.enqueue(greetType, Greeting("Eve"))

                val ran = pendenz.runPending(WorkerOptions(heartbeatInterval = Duration.ofMillis(20)))

                // Assert
                assertThat(ran).isEqualTo(1)
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.CANCELLED)
            }
    }

    @Nested
    inner class RunPending {
        @Test
        fun `runPending - four pending tasks - claims one at a time, so none waits RUNNING without a heartbeat`() =
            runBlocking<Unit> {
                // Arrange
                val mostRunning = AtomicInteger()
                val pendenz =
                    pendenz { _, _ ->
                        val running = inner.getTasks().count { it.status == TaskStatus.RUNNING }
                        mostRunning.accumulateAndGet(running, ::maxOf)
                    }
                repeat(4) { pendenz.enqueue(greetType, Greeting(guest(it))) }

                val ran = pendenz.runPending(WorkerOptions(parallelism = 4))

                // Assert
                assertThat(ran).isEqualTo(4)
                assertThat(mostRunning.get()).isEqualTo(1)
            }
    }

    @Nested
    inner class Maintenance {
        private val fleetingType =
            TaskType.withJsonPayload<Greeting>(
                "greet",
                retryPolicy = NoRetryPolicy,
                retention = Retention.delete(Duration.ZERO),
            )

        @Test
        fun `worker - retention sweep that takes long - tasks are claimed and run meanwhile`() =
            runBlocking<Unit> {
                // Arrange
                store.stallSweeps = true
                val pendenz = retaining()
                startWorker(pendenz, maintenanceInterval = Duration.ofMillis(50))
                try {
                    assertThat(store.sweepStarted.await(10, TimeUnit.SECONDS)).isTrue()

                    // Act
                    val id = pendenz.enqueue(fleetingType, Greeting("Ada"))

                    // Assert: the sweep still blocks, the task ran anyway
                    awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                } finally {
                    store.sweepMayFinish.countDown()
                }
            }

        @Test
        fun `worker - maintenance interval zero - never sweeps`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = retaining()
                val id = pendenz.enqueue(fleetingType, Greeting("Bob"))

                // Act
                startWorker(pendenz, maintenanceInterval = Duration.ZERO)

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                delay(200) // fixed wait on purpose: a sweep must not happen meanwhile
                assertThat(store.sweeps.get()).isZero()
                assertThat(pendenz.find(id)).isNotNull()
            }

        private fun retaining(): Pendenz<Long> =
            Pendenz.create {
                store(store)
                register(fleetingType) { _, _ -> }
            }
    }

    @Nested
    inner class WakeUpFailures {
        @Test
        fun `worker - wake-up strategy that throws - keeps polling and runs the task`() =
            runBlocking<Unit> {
                // Arrange: the task comes only after the worker hit the broken wake-up
                val pendenz = pendenz { _, _ -> }
                val calls = AtomicInteger()
                val broken =
                    WorkerWakeUpStrategy { _, _ ->
                        calls.incrementAndGet()
                        error("listener down")
                    }
                startWorker(pendenz, wakeUpStrategy = broken)
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(calls.get()).isPositive() }

                // Act
                val id = pendenz.enqueue(greetType, Greeting("Fay"))

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `worker - wake-up strategy that throws late in the poll interval - the next poll follows at its end`() {
            // Arrange
            val waitStarts = CopyOnWriteArrayList<Long>()
            val losingItsConnection =
                WorkerWakeUpStrategy { _, atMost ->
                    waitStarts += System.nanoTime()
                    delay(atMost.toMillis() * 9 / 10)
                    error("connection lost")
                }

            // Act
            startWorker(
                pendenz { _, _ -> },
                wakeUpStrategy = losingItsConnection,
                pollInterval = Duration.ofSeconds(2),
            )

            // Assert: a full interval after the exception would make it 3.8 s
            await atMost Duration.ofSeconds(10) untilAsserted { assertThat(waitStarts).hasSizeGreaterThan(1) }
            assertThat(Duration.ofNanos(waitStarts[1] - waitStarts[0]))
                .isBetween(Duration.ofMillis(1_900), Duration.ofMillis(3_500))
        }
    }

    @Nested
    inner class ForeignCancellation {
        @Test
        fun `worker - wake-up strategy that times out with its own withTimeout - keeps polling and runs the task`() =
            runBlocking<Unit> {
                // Arrange: a wake-up strategy written the natural way, throwing TimeoutCancellationException when
                // nothing came; the task comes only after it timed out a few times
                val pendenz = pendenz { _, _ -> }
                val timeouts = AtomicInteger()
                val timingOut =
                    WorkerWakeUpStrategy { _, atMost ->
                        try {
                            withTimeout(atMost.toMillis()) { awaitCancellation() }
                        } finally {
                            timeouts.incrementAndGet()
                        }
                    }
                startWorker(pendenz, wakeUpStrategy = timingOut)
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(timeouts.get()).isGreaterThan(2) }

                // Act
                val id = pendenz.enqueue(greetType, Greeting("Gil"))

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `worker - schedule check of its start times out in the store - keeps running and runs the task`() =
            runBlocking<Unit> {
                // Arrange
                store.timeOutNextScheduleLock.set(true)
                val pendenz =
                    Pendenz.create {
                        store(store)
                        register(greetType) { _, _ -> }
                        schedule("morning-greeting", greetType, Greeting("Hal"), Schedule.every(Duration.ofHours(1)))
                    }
                val id = pendenz.enqueue(greetType, Greeting("Ida"))

                startWorker(pendenz)

                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `worker - retention of one sweep times out in the store - the next sweeps still run`() =
            runBlocking<Unit> {
                // Arrange
                store.timeOutNextSweep.set(true)
                val fleetingType =
                    TaskType.withJsonPayload<Greeting>(
                        "greet",
                        retention = Retention.delete(Duration.ZERO),
                    )
                val pendenz =
                    Pendenz.create {
                        store(store)
                        register(fleetingType) { _, _ -> }
                    }

                startWorker(pendenz, maintenanceInterval = Duration.ofMillis(50))

                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(store.sweeps.get()).isGreaterThan(2) }
            }
    }

    @Nested
    inner class ForeignCancellationOfARun {
        @Test
        fun `extendLock - one refresh times out in the store - the next refreshes go on, the task runs once`() =
            runBlocking<Unit> {
                // Arrange: without two refreshes after the one that timed out, the handler times out and FAILS
                val pendenz = pendenz { _, _ -> withTimeout(5_000) { store.twoRefreshes.await() } }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                store.heartbeatTimeoutCount.set(1)

                // Act
                startWorker(pendenz, heartbeat = Duration.ofMillis(20), lockTimeout = Duration.ofSeconds(1))

                // Assert
                val record = awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                assertThat(record.attempts).isEqualTo(1)
            }

        @Test
        fun `extendCancelledTaskLock - one refresh times out in the store - the lock is held while the handler runs`() =
            runBlocking<Unit> {
                // Arrange: a handler that ignores its cancellation until the test lets it go
                val handlerMayReturn = CountDownLatch(1)
                val pendenz = pendenz { _, _ -> handlerMayReturn.await(10, TimeUnit.SECONDS) }
                val id = pendenz.enqueue(greetType, Greeting("Bob"))
                store.cancelledLockTimeoutCount.set(1)
                startWorker(pendenz, heartbeat = Duration.ofMillis(20))
                awaitStatus(pendenz, id, TaskStatus.RUNNING)

                try {
                    pendenz.cancel(id)

                    await atMost Duration.ofSeconds(5) untilAsserted {
                        assertThat(store.cancelledLockExtensions.get()).isGreaterThan(1)
                    }
                } finally {
                    handlerMayReturn.countDown()
                }
            }

        @Test
        fun `runPending - writing the outcome times out once in the store - written on the next try, SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val runs = AtomicInteger()
                val pendenz = pendenz { _, _ -> runs.incrementAndGet() }
                val id = pendenz.enqueue(greetType, Greeting("Cleo"))
                store.finishTimeoutCount.set(1)

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(runs.get()).isEqualTo(1)
            }

        @Test
        fun `worker - every write of the outcome times out in the store - the lost outcome is logged at ERROR`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                val id = pendenz.enqueue(greetType, Greeting("Eve"))
                store.finishTimeoutCount.set(Int.MAX_VALUE)

                // Act
                startWorker(pendenz, lockTimeout = Duration.ofMillis(400))

                // Assert
                await atMost Duration.ofSeconds(5) untilAsserted {
                    assertThat(log.getEntries("could not record the outcome of task $id"))
                        .anySatisfy { assertThat(it.level).isEqualTo(Level.ERROR) }
                }
            }
    }

    private fun pendenz(handler: TaskHandler<Long, Greeting>): Pendenz<Long> =
        Pendenz.create {
            store(store)
            register(greetType, handler)
        }

    @Suppress("LongParameterList") // one parameter per worker option a test varies, the rest stay at short defaults
    private fun startWorker(
        pendenz: Pendenz<Long>,
        heartbeat: Duration = Duration.ofMillis(50),
        lockTimeout: Duration = Duration.ofSeconds(5),
        shutdownTimeout: Duration = Duration.ofSeconds(5),
        wakeUpStrategy: WorkerWakeUpStrategy = WorkerWakeUpStrategy.POLLING,
        maintenanceInterval: Duration = WorkerOptions.DEFAULT_MAINTENANCE_INTERVAL,
        executionTimeout: Duration = WorkerOptions.DEFAULT_EXECUTION_TIMEOUT,
        pollInterval: Duration = Duration.ofMillis(50),
    ): Job {
        val options =
            WorkerOptions(
                parallelism = 2,
                pollInterval = pollInterval,
                heartbeatInterval = heartbeat,
                lockTimeout = lockTimeout,
                shutdownTimeout = shutdownTimeout,
                wakeUpStrategy = wakeUpStrategy,
                maintenanceInterval = maintenanceInterval,
                executionTimeout = executionTimeout,
            )
        return pendenz.startWorker(scope, options).also { workers += it }
    }
}

private val Int.ms: Duration get() = Duration.ofMillis(toLong())
