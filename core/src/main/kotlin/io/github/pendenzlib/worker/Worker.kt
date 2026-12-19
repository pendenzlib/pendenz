package io.github.pendenzlib.worker

import io.github.pendenzlib.ExecutionTimeoutSetting
import io.github.pendenzlib.RefusedWrite
import io.github.pendenzlib.RepeatedFailures
import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.WakeUp
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.claim.ClaimRequest
import io.github.pendenzlib.context
import io.github.pendenzlib.cycle.CyclePass
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.TaskStore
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
    private val store: TaskStore<ID>,
    private val registry: TaskRegistry<ID>,
    private val clock: Clock,
    private val options: WorkerOptions,
    private val listener: TaskListener<ID>,
) {
    init {
        registry.requireFits(options)
    }

    private val log = LoggerFactory.getLogger(Worker::class.java)
    private val permits = Semaphore(options.parallelism)

    /** Signalled when one of this worker's handlers ends: a permit and perhaps a resource slot are free. */
    private val handlerEnded = Channel<Unit>(Channel.CONFLATED)
    private val runner = TaskRunner(workerId, store, registry, clock, options, listener)
    private val maintenance = Maintenance(store, registry, clock, options, listener)
    private val cyclePass = CyclePass(store, registry, clock, options, listener)
    private val failures = RepeatedFailures(options.failureLogInterval)
    private val pause get() = options.pollInterval
    private val clockWatch =
        ClockWatch(
            workerId,
            ClockComparison(store, clock, onWritePath = true),
            options.allowedClockDifference,
            options.maintenanceInterval,
        )
    private val promotion = Promotion(workerId, store, options.promotionBatchSize, options.lockTimeout)
    private val promotionPass = PromotionPass(store, promotion, clock)
    private val lockExpiry = LockExpiry(workerId, store, registry, listener)
    private val polledTimeouts = PolledTimeouts(workerId, store, registry)

    /** Whether the last poll promoted a full batch: more may be due, so the next poll follows at once (ADR 0050). */
    @Volatile
    private var promotedFullBatch = false
    private val expiredLockPass = ExpiredLockPass(workerId, store, lockExpiry, listener, options.lockTimeout, clock)

    /** Runs until the coroutine is cancelled, then drains running handlers before returning. */
    suspend fun run() {
        val uncaught =
            CoroutineExceptionHandler { _, e ->
                log.error("worker {} lost a handler coroutine to an uncaught exception", workerId, e)
            }
        val handlers = CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob() + uncaught)
        log.info("worker {} started for task types {}", workerId, registry.typeNames)
        // Before the first poll, so the log names a clock that is off before a task is claimed with it (ADR 0058)
        clockWatch.check()
        maintenance.checkSchedules()
        try {
            coroutineScope {
                // At the pace of the sweep but not behind it: a long sweep does not delay the comparison
                launch { clockWatch.runRegularly() }
                // Beside the loop, so a long sweep never delays a claim (ADR 0029); stops with the worker
                launch { maintenance.runRegularly(workerId) }
                // In a coroutine of its own: a start with a long query holds neither a claim nor the sweep (ADR 0057)
                launch { cyclePass.runRegularly() }
                claimLoop(handlers)
            }
        } finally {
            withContext(NonCancellable) { shutdown(handlers) }
        }
    }

    private suspend fun claimLoop(handlers: CoroutineScope) {
        while (currentCoroutineContext().isActive) {
            val reserved = reservePermits()
            // A handler that ended before this poll is seen by it; only later ends should wake the next wait
            handlerEnded.tryReceive()
            val polled = pollSafely(reserved)
            val claimed = keepOrGiveBack(polled.tasks)
            repeat(reserved - claimed.size) { permits.release() }
            claimed.forEach { task ->
                handlers.launch {
                    try {
                        runner.runSafely(task, polled.timeouts[task.type])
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
            val polled = pollOnce(1)
            val task = polled.tasks.singleOrNull()
            if (task != null) {
                runner.runSafely(task, polled.timeouts[task.type])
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
     * a [PromotionPass], as often as that pass allows (ADR 0050); one that
     * fails while it records expired locks and got an answer of the
     * database, once by an [ExpiredLockPass] (ADR 0049). Any other failure
     * is the caller's, and so is one of a pass. A worker that is stopping
     * claims nothing more.
     */
    @Suppress("TooGenericExceptionCaught") // the markers of the two steps may be anywhere among the causes
    internal suspend fun pollOnce(limit: Int): Polled<ID> {
        val promotions = promotionPass.forOnePoll()
        var expiredLocksRecorded = false
        while (true) {
            try {
                return pollInOneTransaction(limit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A store or connection provider of the application may wrap what its transaction throws
                val promotionFailure = PromotionWriteException.failureIn(e)
                val expiredLockFailure = ExpiredLockWriteException.failureIn(e)
                val repeat =
                    when {
                        promotionFailure != null -> {
                            promotions.afterFailedPoll(promotionFailure)
                        }

                        expiredLockFailure == null || expiredLocksRecorded ||
                            !RefusedWrite.isAnswer(expiredLockFailure) -> {
                            throw expiredLockFailure ?: e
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
                if (!repeat) return Polled.nothing()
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
    private suspend fun pollInOneTransaction(limit: Int): Polled<ID> {
        val now = clock.instant()
        promotedFullBatch = false
        var fullBatch = false
        var timeoutRows: List<ExecutionTimeoutSetting>? = null
        val (expired, claimed) =
            withContext(NonCancellable) {
                store.runInTransaction { transaction ->
                    fullBatch = promotion.promote(transaction, now)
                    val expired = lockExpiry.failExpired(transaction, now)
                    val tally =
                        store.resourceLimits?.let { limits ->
                            limits.lockClaims(transaction)
                            ResourceTally(
                                store.countRunningPerResource(transaction, now),
                                limits.readLimits(transaction),
                            )
                        }
                    // Rates count under the claim lock the limits take (ADR 0040)
                    val rateStore = store.resourceRates?.takeIf { tally != null }
                    val rates =
                        rateStore?.let {
                            RateTally(
                                it.countStartsPerResource(transaction, now),
                                it.readRates(transaction),
                            )
                        }
                    val blocked = store.resourceBlocks?.readActiveBlocks(transaction, now).orEmpty()
                    val lockedUntil = now.plus(options.lockTimeout)
                    val resources = PollResources(tally, blocked, rates)
                    val claims =
                        PollClaims(store, transaction, registry.typeNames, workerId, now, lockedUntil, resources)
                    val claimed = options.claimStrategy.claim(claims, ClaimRequest(registry.batchSizes, limit))
                    rateStore?.recordStarts(transaction, resources.starts, now)
                    // Read with the claim, so the tasks run under what applied when they were claimed (ADR 0060)
                    if (claimed.isNotEmpty()) timeoutRows = polledTimeouts.read(transaction)
                    expired to claimed
                }
            }
        promotedFullBatch = fullBatch
        lockExpiry.report(expired)
        claimed.forEach { listener.onClaimed(it.context()) }
        return Polled(claimed, timeoutRows?.let { polledTimeouts.usable(it) }.orEmpty())
    }

    /**
     * Releases tasks claimed in the poll during which the worker was cancelled; nobody would run them. One
     * that was cancelled since the claim keeps the lock of the claim (ADR 0031) and has no handler and no
     * heartbeat that would give it up, so the lock is cleared here; a row in any other state is left alone.
     */
    private suspend fun keepOrGiveBack(claimed: List<ClaimedTask<ID>>): List<ClaimedTask<ID>> {
        if (claimed.isEmpty() || currentCoroutineContext().isActive) return claimed
        log.info("worker {} stopping, giving back {} task(s) it had just claimed", workerId, claimed.size)
        withContext(NonCancellable) {
            val released =
                store.runInTransaction { transaction ->
                    val (released, changed) = claimed.partition { store.release(transaction, it.id, it.version) }
                    changed.forEach { store.unlockCancelled(transaction, it.id, workerId) }
                    released
                }
            released.forEach { listener.onReleased(it.context()) }
        }
        return emptyList()
    }

    /**
     * Waits for the configured [WakeUp], or for one of this worker's own
     * handlers to end, whichever comes first. A handler that ends may have
     * freed a resource slot (ADR 0017) that a pending task was waiting for,
     * and nothing else would announce that before the poll interval. A
     * [WakeUp] that throws is logged and stood in for by the poll interval.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun awaitWork() =
        coroutineScope {
            val external =
                async {
                    try {
                        options.wakeUp.await(registry.typeNames, options.pollInterval)
                        // A wait that a handler's end cancels is neither a failure nor a run (ADR 0065)
                        failures.ran(WAIT)?.let {
                            log.info("worker {} waits for work again; ${RepeatedFailures.RUNS_AGAIN}", workerId, it)
                        }
                    } catch (e: CancellationException) {
                        // Someone else's cancellation, say a timeout inside the WakeUp, is a failure, not a stop
                        if (!currentCoroutineContext().isActive) throw e
                        failures.logFailure(
                            log,
                            WAIT,
                            "worker $workerId could not wait for work, polling after $pause",
                            e,
                        )
                        delay(options.pollInterval.toMillis())
                    } catch (e: Exception) {
                        failures.logFailure(
                            log,
                            WAIT,
                            "worker $workerId could not wait for work, polling after $pause",
                            e,
                        )
                        delay(options.pollInterval.toMillis())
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

    private suspend fun shutdown(handlers: CoroutineScope) {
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
    private suspend fun pollSafely(limit: Int): Polled<ID> =
        try {
            pollOnce(limit).also {
                failures.ran(POLL)?.let { leftOut ->
                    log.info("worker {} polls again; ${RepeatedFailures.RUNS_AGAIN}", workerId, leftOut)
                }
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            failures.logFailure(log, POLL, "worker $workerId could not poll, retrying after $pause", e)
            Polled.nothing()
        } catch (e: Exception) {
            failures.logFailure(log, POLL, "worker $workerId could not poll, retrying after $pause", e)
            Polled.nothing()
        }

    private companion object {
        const val POLL = "poll"
        const val WAIT = "wait"
    }
}

/**
 * Logs [text] with [e] at ERROR, unless [step] has its entry for this interval; the entry ends with the number
 * of failures left out before it (ADR 0065).
 */
private fun RepeatedFailures.logFailure(
    log: Logger,
    step: String,
    text: String,
    e: Exception,
) {
    failed(step)?.let { leftOut -> log.error("{}{}", text, RepeatedFailures.leftOut(leftOut), e) }
}
