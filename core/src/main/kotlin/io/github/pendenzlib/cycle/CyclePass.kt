package io.github.pendenzlib.cycle

import io.github.pendenzlib.CancellationUtils.rethrowWhenStopped
import io.github.pendenzlib.FailureLogLimiter
import io.github.pendenzlib.PauseReader
import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.listener.QueueOperation
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.DueCycle
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.TimeLimitedTaskStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Clock

/**
 * One pass for cycles (ADR 0057): the cycles whose tasks are all finished
 * are marked FINISHED (ADR 0053), then the successors of rules that wait
 * behind a cancelled cycle are called off, on a queue with a rule (ADR
 * 0067), then the next cycle of every recurrence is planned (ADR 0059),
 * then the planned cycles that are due and whose type has a source on
 * this queue are started, each in a transaction of its own, unless the
 * type is paused (ADR 0087). A cycle
 * that waits for another so starts in the pass that ended it, and so
 * does the successor a recurrence plans for it.
 */
internal class CyclePass<ID : Any>(
    private val unlimitedStore: TaskStore<ID>,
    private val registry: TaskRegistry<ID>,
    private val clock: Clock,
    private val options: WorkerOptions,
    private val listener: TaskListener<ID>,
) {
    private val store = TimeLimitedTaskStore.of(unlimitedStore, options)
    private val log = LoggerFactory.getLogger(CyclePass::class.java)
    private val failureLogLimiter = FailureLogLimiter(options.failureLogInterval)
    private val pauseReader = PauseReader(store)
    private val recurrences = RecurringCyclePlanner(store, registry, clock, listener, failureLogLimiter)

    /**
     * Runs the pass every [WorkerOptions.cycleInterval], or every
     * maintenance interval when that is not given, the first time one
     * interval after the start, until cancelled. Zero means no pass on
     * this worker, and so does a store without cycles.
     */
    suspend fun runRegularly() {
        val interval = options.cyclePassInterval
        if (interval.isZero || store.cycles == null) return
        while (true) {
            delay(interval.toMillis())
            run()
        }
    }

    /** One pass. A part that fails is logged and the other still runs; the next pass tries again. */
    suspend fun run() {
        val cycles = store.cycles ?: return
        runAndLogFailure("finishing cycles") { finishCycles(cycles) }
        if (registry.cycleSuccessors.isNotEmpty()) {
            runAndLogFailure("calling off the successors of cancelled cycles") { callOffSuccessors(cycles) }
        }
        runAndLogFailure("planning for the recurrences") { recurrences.run(cycles) }
        runAndLogFailure("reading the planned cycles that are due") { startDueCycles(cycles) }
    }

    @Suppress("TooGenericExceptionCaught") // the worker must outlive any failure of a pass
    private suspend fun runAndLogFailure(
        stepName: String,
        part: suspend () -> Unit,
    ) {
        try {
            part()
            failureLogLimiter.recordSuccess(stepName)?.let { leftOut ->
                log.info("the pass for cycles runs again at {}; ${FailureLogLimiter.RUNS_AGAIN}", stepName, leftOut)
            }
        } catch (exception: Exception) {
            rethrowWhenStopped(exception)
            failureLogLimiter.recordFailure(stepName)?.let { leftOut ->
                log.error(
                    "the pass for cycles failed at {}, the next pass tries again{}",
                    stepName,
                    FailureLogLimiter.formatLeftOut(leftOut),
                    exception,
                )
            }
        }
    }

    /**
     * Marks cycles FINISHED whose tasks are all finished (ADR 0016, ADR 0053) and reports each (ADR 0068). The
     * stop is asked for before; the transaction and its events run non-cancellable, so that a finish that
     * commits is reported.
     */
    private suspend fun finishCycles(cycles: CycleStore<ID>) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            val finished = store.runInTransaction { transaction -> cycles.finishCycles(transaction, clock.instant()) }
            if (finished.isEmpty()) return@withContext
            store.runAfterCommit { finished.forEach { listener.onCycleFinished(it) } }
            log.info("{} cycle(s) finished", finished.size)
        }
    }

    /**
     * Cancels the planned cycles of rules that wait for FINISHED behind a cancelled cycle, in one
     * transaction, and reports each (ADR 0067): every such row, also one that another queue on these tables
     * planned. The stop is asked for before; the transaction and its events run non-cancellable, so that a
     * call-off that commits is reported.
     */
    private suspend fun callOffSuccessors(cycles: CycleStore<ID>) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            val calledOff =
                store.runInTransaction { transaction ->
                    cycles.callOffSuccessors(transaction, SuccessorCreatorUtils.CREATOR_PREFIX, clock.instant())
                }
            if (calledOff.isEmpty()) return@withContext
            val planned = CycleStatus.PLANNED
            store.runAfterCommit {
                calledOff.forEach {
                    val event =
                        CycleEvent(
                            it.id,
                            it.type,
                            QueueOperation.CANCEL_CYCLE,
                            planned,
                            CycleStatus.CANCELLED,
                            it.createdBy,
                            0,
                            0,
                        )
                    listener.onCycleMoved(event)
                }
            }
            log.info("{} planned cycle(s) called off behind a cancelled predecessor", calledOff.size)
        }
    }

    /**
     * Starts every planned cycle that is due and whose type is not paused, one after the other. A start
     * that fails leaves its cycle PLANNED and the others are still started;
     * the failures of one pass make one line in the log.
     */
    @Suppress("TooGenericExceptionCaught") // a source is code of the application and may throw anything
    private suspend fun startDueCycles(cycles: CycleStore<ID>) {
        val sources = registry.cycleSources
        if (sources.isEmpty()) return
        val due =
            store.runInReadTransaction { transaction ->
                val types = pauseReader.read(transaction, sources.keys).filterActive(sources.keys)
                if (types.isEmpty()) emptyList() else cycles.readDueCycles(transaction, types, clock.instant())
            }
        var failed = 0
        var first: Pair<DueCycle<ID>, Exception>? = null
        due.forEach { cycle ->
            try {
                start(cycles, cycle)
            } catch (exception: Exception) {
                rethrowWhenStopped(exception)
                failed++
                if (first == null) first = cycle to exception
            }
        }
        val failure = first
        if (failure == null) {
            // Says that no start failed in this pass, not that the cycles of before have started (ADR 0065)
            failureLogLimiter.recordSuccess(START_STEP_NAME)?.let { leftOut ->
                log.info("no start of a planned cycle failed in this pass; ${FailureLogLimiter.RUNS_AGAIN}", leftOut)
            }
            return
        }
        failureLogLimiter.recordFailure(START_STEP_NAME)?.let { leftOut ->
            log.error(
                "{} planned cycle(s) could not be started and stay PLANNED, the first is cycle {} of type {}; " +
                    "the next pass tries again{}",
                failed,
                failure.first.id,
                failure.first.type,
                FailureLogLimiter.formatLeftOut(leftOut),
                failure.second,
            )
        }
    }

    /**
     * Starts one planned cycle in a transaction of its own: reads the pauses again, since one may have been
     * written after the due cycles were read (ADR 0087), locks its row
     * and reads its conditions again, asks the source, inserts the tasks
     * and makes the cycle ACTIVE. A cycle whose row another transaction
     * holds, or that is not due any more, is left alone. A worker that is
     * stopped while the tasks are inserted rolls the start back, so the
     * cycle stays PLANNED for the next pass of any worker. A store without
     * transactions undoes a failed start in `runExclusiveCycleStart`.
     *
     * The stop is asked for before the start and once more before the cycle
     * becomes ACTIVE, on the job of the pass. Everything else runs
     * non-cancellable: a transaction that commits and then returns into a
     * cancelled coroutine would lose its result, and the listener would
     * never hear of a cycle that has started.
     */
    private suspend fun start(
        cycles: CycleStore<ID>,
        due: DueCycle<ID>,
    ) {
        val source = registry.cycleSources.getValue(due.type)
        // A pass that the source of this cycle runs on its own thread: the cycle is in the hands of the
        // start around it, as a row that is locked is on a database
        if (CycleStartReentryGuard.isStarting(unlimitedStore, due.id)) return
        val job = currentCoroutineContext().job
        job.ensureActive()
        withContext(NonCancellable) {
            val started =
                // The query of the source is the application's: no limit of the worker (ADR 0084)
                unlimitedStore.runInTransaction { transaction ->
                    val pauses = pauseReader.read(transaction, setOf(due.type))
                    if (pauses.filterActive(setOf(due.type)).isEmpty()) return@runInTransaction null
                    cycles.runExclusiveCycleStart(transaction, due.id) {
                        val now = clock.instant()
                        val cycle = cycles.lockDueCycle(transaction, due.id, now) ?: return@runExclusiveCycleStart null
                        val start =
                            CycleStartReentryGuard.runSourceCall(
                                unlimitedStore,
                                cycle.id,
                            ) { source.createStartRequest(cycle) }
                        createStarter(cycles).startPlanned(transaction, cycle, start, now) { job.ensureActive() }
                    }
                } ?: return@withContext
            store.runAfterCommit { started.report(listener) }
            val event = started.started
            log.info("planned cycle {} of type {} started with {} task(s)", event.id, event.type, event.taskCount)
        }
    }

    private fun createStarter(cycles: CycleStore<ID>) = CycleStarter(store, cycles, registry.cycleSuccessors)

    private companion object {
        const val START_STEP_NAME = "the starts of due cycles"
    }
}
