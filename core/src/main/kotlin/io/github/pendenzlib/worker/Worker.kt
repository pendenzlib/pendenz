package io.github.pendenzlib.worker

import io.github.pendenzlib.CancellationUtils.rethrowWhenStopped
import io.github.pendenzlib.ExecutionTimeoutSetting
import io.github.pendenzlib.FailureLogLimiter
import io.github.pendenzlib.RefusedWriteDetector
import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.WorkerState
import io.github.pendenzlib.WorkerWakeUpStrategy
import io.github.pendenzlib.claim.ClaimRequest
import io.github.pendenzlib.cycle.CyclePass
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.TimeLimitedTaskStore
import io.github.pendenzlib.toContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration

/**
 * The poll-claim-run loop. One instance per worker; several workers on several
 * JVMs may share one table, `SKIP LOCKED` keeps them from colliding.
 *
 * Handlers do not run as children of the loop. Cancelling the loop stops
 * claiming at once, but running handlers get [WorkerOptions.shutdownTimeout]
 * to finish before they are cancelled and their tasks released (ADR 0005).
 */
internal class Worker<ID : Any>(
    private val workerId: String,
    unlimitedStore: TaskStore<ID>,
    private val registry: TaskRegistry<ID>,
    private val clock: Clock,
    private val options: WorkerOptions,
    private val listener: TaskListener<ID>,
) {
    init {
        registry.requireSufficientLockTimeout(options)
    }

    /** For the transactions of the worker itself; its parts limit theirs, some of which have no limit (ADR 0084). */
    private val store = TimeLimitedTaskStore.of(unlimitedStore, options)
    private val log = LoggerFactory.getLogger(Worker::class.java)
    private val permits = Semaphore(options.parallelism)
    private val startedAt = clock.instant()
    private val pollTracker = PollTracker(clock)

    /** Of a worker that [run]s; [runPending] keeps none (ADR 0079). */
    val state: WorkerState get() = pollTracker.createWorkerState(workerId, startedAt, options.pollInterval)

    /** Signalled when one of this worker's handlers ends: a permit and perhaps a resource slot are free. */
    private val handlerEnded = Channel<Unit>(Channel.CONFLATED)
    private val runner = TaskRunner(workerId, unlimitedStore, registry, clock, options, listener)
    private val maintenance = MaintenancePass(unlimitedStore, registry, clock, options, listener)
    private val cyclePass = CyclePass(unlimitedStore, registry, clock, options, listener)
    private val failureLogLimiter = FailureLogLimiter(options.failureLogInterval)
    private val pause get() = options.pollInterval
    private val clockWatch =
        DatabaseClockMonitor(
            workerId,
            DatabaseClockReader(store, clock, onWritePath = true),
            options.allowedClockDifference,
            options.maintenanceInterval,
        )
    private val isolationLevelCheck = IsolationLevelCheck(workerId, store)
    private val promoter = TaskPromoter(workerId, store, options.promotionBatchSize, options.lockTimeout)
    private val promotionRepairPassFactory = PromotionRepairPassFactory(store, promoter, clock)
    private val expiredLockRecorder = ExpiredLockRecorder(workerId, store, registry, listener)
    private val timeoutReader = ExecutionTimeoutReader(workerId, store, registry)

    /** Whether the last poll promoted a full batch: more may be due, so the next poll follows at once (ADR 0050). */
    @Volatile
    private var promotedFullBatch = false
    private val expiredLockPass =
        ExpiredLockPass(workerId, store, expiredLockRecorder, listener, options.lockTimeout, clock)

    /** Runs until the coroutine is cancelled, then drains running handlers before returning. */
    suspend fun run() {
        val uncaught =
            CoroutineExceptionHandler { _, exception ->
                log.error("worker {} lost a handler coroutine to an uncaught exception", workerId, exception)
            }
        val handlers = CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob() + uncaught)
        log.info("worker {} started for task types {}", workerId, registry.typeNames)
        // Before the first poll, so the log names a clock that is off before a task is claimed with it (ADR 0058)
        clockWatch.check()
        isolationLevelCheck.check()
        maintenance.checkSchedules()
        try {
            coroutineScope {
                // At the pace of the sweep but not behind it: a long sweep does not delay the comparison
                launch { clockWatch.runRegularly() }
                // Beside the loop, so a long sweep never delays a claim (ADR 0029); stops with the worker
                launch { maintenance.runRegularly(workerId) }
                // In a coroutine of its own: a start with a long query holds neither a claim nor the sweep (ADR 0057)
                launch { cyclePass.runRegularly() }
                runClaimLoop(handlers)
            }
        } finally {
            // Only when it was stopped: an error in a poll ends the loop too, and that poll stays open
            if (!currentCoroutineContext().isActive) pollTracker.recordStop()
            withContext(NonCancellable) { stopHandlers(handlers) }
        }
    }

    private suspend fun runClaimLoop(handlers: CoroutineScope) {
        while (currentCoroutineContext().isActive) {
            val reserved = reservePermits()
            // A handler that ended before this poll is seen by it; only later ends should wake the next wait
            handlerEnded.tryReceive()
            val polled = pollAndLogFailure(reserved)
            // A worker that was cancelled during the poll would not run what it has just claimed
            val isStopping = !currentCoroutineContext().isActive
            if (isStopping) releaseClaimedTasks(polled.tasks)
            val claimed = if (isStopping) emptyList() else polled.tasks
            repeat(reserved - claimed.size) { permits.release() }
            claimed.forEach { task ->
                handlers.launch {
                    try {
                        runner.runAndLogFailure(task, polled.timeouts[task.type])
                    } finally {
                        permits.release()
                        handlerEnded.trySend(Unit)
                    }
                }
            }
            if (claimed.isEmpty() && !promotedFullBatch) awaitWork()
        }
    }

    /**
     * Claims and runs due tasks in this coroutine, one at a time, until
     * nothing is due. Returns how many ran. One at a time, because a task
     * claimed but not yet running has no heartbeat and would go stale behind
     * a long-running predecessor. Schedules get their next occurrence
     * first, so that one that is due runs too (ADR 0033).
     */
    suspend fun runPending(): Int {
        maintenance.checkSchedules()
        var ran = 0
        while (true) {
            val polled = pollWithRepeats(1)
            val task = polled.tasks.singleOrNull()
            if (task != null) {
                runner.runAndLogFailure(task, polled.timeouts[task.type])
                ran++
            } else if (!promotedFullBatch) {
                // Nothing claimed, and the promotion had no further batch to move
                return ran
            }
        }
    }

    /**
     * One poll, in one transaction, repeated after a pass that repaired
     * what it failed at. A poll that fails at the promotion is followed by
     * a repair pass, as often as its [PromotionRepairPassFactory.PromotionRepairPassRunner] allows (ADR 0050); one that
     * fails while it records expired locks for a reason that can lie in the
     * row, once by an [ExpiredLockPass] (ADR 0049). Any other failure
     * is the caller's, and so is one of a pass. A worker that is stopping
     * claims nothing more.
     */
    @Suppress("TooGenericExceptionCaught") // the markers of the two steps may be anywhere among the causes
    internal suspend fun pollWithRepeats(limit: Int): PollClaimResult<ID> {
        val promotionRepairPassRunner = promotionRepairPassFactory.createRunner()
        var expiredLocksRecorded = false
        while (true) {
            try {
                return pollInOneTransaction(limit)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                // A store or connection provider of the application may wrap what its transaction throws
                val promotionFailure = PromotionWriteException.findFailure(exception)
                val expiredLockFailure = ExpiredLockWriteException.findFailure(exception)
                val repeat =
                    when {
                        promotionFailure != null -> {
                            promotionRepairPassRunner.runPass(promotionFailure)
                        }

                        expiredLockFailure == null || expiredLocksRecorded ||
                            !RefusedWriteDetector.isRowError(expiredLockFailure) -> {
                            throw expiredLockFailure ?: exception
                        }

                        else -> {
                            expiredLocksRecorded = true
                            log.warn(
                                "worker {} could not record expired locks in its poll, recording them one by one",
                                workerId,
                                expiredLockFailure,
                            )
                            expiredLockPass.run(clock.instant())
                        }
                    }
                if (!repeat) return PollClaimResult.nothing()
            }
        }
    }

    /**
     * One pass: promote due tasks, record expired locks as failed attempts,
     * read the limits, the rates and the active blocks, then claim up to [limit] tasks and record the starts
     * of rate-limited ones; a pass that claimed reads the execution timeouts of the types (ADR 0060).
     * The transaction runs to its end even
     * when the worker is being cancelled, because its claim commits either
     * way; the caller gives the tasks back when it finds itself stopping.
     */
    private suspend fun pollInOneTransaction(limit: Int): PollClaimResult<ID> {
        val now = clock.instant()
        promotedFullBatch = false
        var fullBatch = false
        var timeoutRows: List<ExecutionTimeoutSetting>? = null
        val (expired, claimed) =
            withContext(NonCancellable) {
                store.runInTransaction { transaction ->
                    fullBatch = promoter.promote(transaction, now)
                    val expired = expiredLockRecorder.recordExpiredLocks(transaction, now)
                    val limitTracker =
                        store.resourceLimits?.let { limits ->
                            limits.acquireClaimLock(transaction)
                            ResourceLimitTracker(
                                store.countRunningPerResource(transaction, now),
                                limits.readLimits(transaction),
                            )
                        }
                    // Rates count under the claim lock the limits take (ADR 0040)
                    val rateStore = store.resourceRates?.takeIf { limitTracker != null }
                    val rateTracker =
                        rateStore?.let {
                            ResourceRateTracker(
                                it.countStartsPerResource(transaction, now),
                                it.readRates(transaction),
                            )
                        }
                    val blocked = store.resourceBlocks?.readActiveBlocks(transaction, now).orEmpty()
                    val lockedUntil = now.plus(options.lockTimeout)
                    val resourceState = PollResourceState(limitTracker, blocked, rateTracker)
                    val claimContext =
                        PollClaimContext(
                            store,
                            transaction,
                            registry.typeNames,
                            workerId,
                            now,
                            lockedUntil,
                            resourceState,
                        )
                    val claimed = options.claimStrategy.claim(claimContext, ClaimRequest(registry.batchSizes, limit))
                    rateStore?.recordStarts(transaction, resourceState.starts, now)
                    // Read with the claim, so the tasks run under what applied when they were claimed (ADR 0060)
                    if (claimed.isNotEmpty()) timeoutRows = timeoutReader.read(transaction)
                    expired to claimed
                }
            }
        promotedFullBatch = fullBatch
        expiredLockRecorder.report(expired)
        claimed.forEach { listener.onClaimed(it.toContext()) }
        return PollClaimResult(claimed, timeoutRows?.let { timeoutReader.filterUsable(it) }.orEmpty())
    }

    /**
     * Releases tasks claimed in the poll during which the worker was cancelled; nobody would run them. One
     * that was cancelled since the claim keeps the lock of the claim (ADR 0031) and has no handler and no
     * heartbeat that would give it up, so the lock is cleared here; a row in any other state is left alone.
     */
    private suspend fun releaseClaimedTasks(claimed: List<ClaimedTask<ID>>) {
        if (claimed.isEmpty()) return
        log.info("worker {} stopping, giving back {} task(s) it had just claimed", workerId, claimed.size)
        withContext(NonCancellable) {
            val released =
                store.runInTransaction { transaction ->
                    val (released, changed) = claimed.partition { store.releaseClaim(transaction, it.id, it.version) }
                    changed.forEach { store.unlockCancelled(transaction, it.id, workerId) }
                    released
                }
            released.forEach { listener.onReleased(it.toContext()) }
        }
    }

    /**
     * Waits for the configured [WorkerWakeUpStrategy], or for one of this worker's own
     * handlers to end, whichever comes first. A handler that ends may have
     * freed a resource slot (ADR 0017) that a pending task was waiting for,
     * and nothing else would announce that before the poll interval. A
     * [WorkerWakeUpStrategy] that throws is logged, and the rest of the poll interval stands in for it.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun awaitWork() =
        coroutineScope {
            val external =
                async {
                    val waitingSince = System.nanoTime()
                    try {
                        options.wakeUpStrategy.await(registry.typeNames, options.pollInterval)
                        // A wait that a handler's end cancels is neither a failure nor a run (ADR 0065)
                        failureLogLimiter.recordSuccess(WAIT_STEP_NAME)?.let {
                            log.info("worker {} waits for work again; ${FailureLogLimiter.RUNS_AGAIN}", workerId, it)
                        }
                    } catch (exception: Exception) {
                        // Another scope's cancellation, say a timeout inside the wake-up strategy, is a failure,
                        // not a stop
                        rethrowWhenStopped(exception)
                        // The interval is the upper bound between two polls, also when a strategy throws late
                        val waited = Duration.ofNanos(System.nanoTime() - waitingSince)
                        val rest = Duration.ofMillis(pause.minus(waited).toMillis().coerceAtLeast(0))
                        failureLogLimiter.logFailure(
                            log,
                            WAIT_STEP_NAME,
                            "worker $workerId could not wait for work, polling after $rest",
                            exception,
                        )
                        delay(rest.toMillis())
                    }
                }
            select {
                external.onAwait {}
                handlerEnded.onReceive {}
            }
            external.cancel()
        }

    /** Waits for one free slot, then takes every other free slot without waiting. */
    private suspend fun reservePermits(): Int {
        permits.acquire()
        var reserved = 1
        while (permits.tryAcquire()) reserved++
        return reserved
    }

    private suspend fun stopHandlers(handlers: CoroutineScope) {
        val supervisor = handlers.coroutineContext.job
        val running = supervisor.children.toList()
        if (running.isNotEmpty()) {
            val timeout = options.shutdownTimeout
            log.info("worker {} stopping, waiting up to {} for {} running task(s)", workerId, timeout, running.size)
            val finished = withTimeoutOrNull(timeout.toMillis()) { running.joinAll() } != null
            if (!finished) {
                val stillRunning = running.count { it.isActive }
                log.warn("worker {} cancelling {} task(s) still running after {}", workerId, stillRunning, timeout)
            }
        }
        supervisor.cancelAndJoin()
        log.info("worker {} stopped", workerId)
    }

    // The worker must outlive any single failure, so it catches everything but cancellation.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun pollAndLogFailure(limit: Int): PollClaimResult<ID> =
        try {
            pollTracker.recordStart()
            pollWithRepeats(limit).also {
                pollTracker.recordSuccess()
                failureLogLimiter.recordSuccess(POLL_STEP_NAME)?.let { leftOut ->
                    log.info("worker {} polls again; ${FailureLogLimiter.RUNS_AGAIN}", workerId, leftOut)
                }
            }
        } catch (exception: CancellationException) {
            if (!currentCoroutineContext().isActive) throw exception
            failureLogLimiter.logFailure(
                log,
                POLL_STEP_NAME,
                "worker $workerId could not poll, retrying after $pause",
                exception,
            )
            PollClaimResult.nothing()
        } catch (exception: Exception) {
            failureLogLimiter.logFailure(
                log,
                POLL_STEP_NAME,
                "worker $workerId could not poll, retrying after $pause",
                exception,
            )
            PollClaimResult.nothing()
        }

    private companion object {
        const val POLL_STEP_NAME = "poll"
        const val WAIT_STEP_NAME = "wait"
    }
}

/**
 * Logs [text] with [exception] at ERROR, unless [step] has its entry for this interval; the entry ends with the number
 * of failures left out before it (ADR 0065).
 */
private fun FailureLogLimiter.logFailure(
    log: Logger,
    step: String,
    text: String,
    exception: Exception,
) {
    recordFailure(step)?.let { leftOut -> log.error("{}{}", text, FailureLogLimiter.formatLeftOut(leftOut), exception) }
}
