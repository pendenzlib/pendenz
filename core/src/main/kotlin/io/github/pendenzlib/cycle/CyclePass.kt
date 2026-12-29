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
 *
 * @param storeWithoutTimeLimit the store of the queue as the builder has it; the start of a planned cycle runs in it
 *   without a time limit, since a query of the application may run there (ADR 0084).
 * @param taskRegistry the cycle sources and the rules for successors; planned cycles of a type without a source on this
 *   queue are not started here, while cycles of every type are finished.
 * @param clock gives the time a planned cycle is compared with and a finish is stamped with.
 * @param workerOptions gives the time limit of the other transactions and the interval of the failure log.
 * @param taskListener hears of every cycle that finished, started, was planned or called off, after the commit.
 */
internal class CyclePass<ID : Any>(
    private val storeWithoutTimeLimit: TaskStore<ID>,
    private val taskRegistry: TaskRegistry<ID>,
    private val clock: Clock,
    private val workerOptions: WorkerOptions,
    private val taskListener: TaskListener<ID>,
) {
    private val taskStore = TimeLimitedTaskStore.of(storeWithoutTimeLimit, workerOptions)
    private val log = LoggerFactory.getLogger(CyclePass::class.java)
    private val failureLogLimiter = FailureLogLimiter(workerOptions.failureLogInterval)
    private val pauseReader = PauseReader(taskStore)
    private val recurringCyclePlanner =
        RecurringCyclePlanner(taskStore, taskRegistry, clock, taskListener, failureLogLimiter)

    /**
     * Runs the pass every [WorkerOptions.cycleInterval], or every
     * maintenance interval when that is not given, the first time one
     * interval after the start, until cancelled. Zero means no pass on
     * this worker, and so does a store without cycles.
     */
    suspend fun runRegularly() {
        val interval = workerOptions.cyclePassInterval
        if (interval.isZero || taskStore.cycles == null) return
        while (true) {
            delay(interval.toMillis())
            run()
        }
    }

    /** One pass. A part that fails is logged and the other still runs; the next pass tries again. */
    suspend fun run() {
        val cycles = taskStore.cycles ?: return
        runAndLogFailure("finishing cycles") { finishCycles(cycles) }
        if (taskRegistry.cycleSuccessors.isNotEmpty()) {
            runAndLogFailure("calling off the successors of cancelled cycles") { callOffSuccessors(cycles) }
        }
        runAndLogFailure("planning for the recurrences") { recurringCyclePlanner.run(cycles) }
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
            val finishedCycles =
                taskStore.runInTransaction { transaction ->
                    cycles.finishCycles(transaction, clock.instant())
                }
            if (finishedCycles.isEmpty()) return@withContext
            taskStore.runAfterCommit { finishedCycles.forEach { taskListener.onCycleFinished(it) } }
            log.info("{} cycle(s) finished", finishedCycles.size)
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
                taskStore.runInTransaction { transaction ->
                    cycles.callOffSuccessors(transaction, SuccessorCreatorUtils.CREATOR_PREFIX, clock.instant())
                }
            if (calledOff.isEmpty()) return@withContext
            val plannedStatus = CycleStatus.PLANNED
            taskStore.runAfterCommit {
                calledOff.forEach {
                    val event =
                        CycleEvent(
                            it.id,
                            it.taskType,
                            QueueOperation.CANCEL_CYCLE,
                            plannedStatus,
                            CycleStatus.CANCELLED,
                            it.createdBy,
                            0,
                            0,
                        )
                    taskListener.onCycleMoved(event)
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
        val sources = taskRegistry.cycleSources
        if (sources.isEmpty()) return
        val due =
            taskStore.runInReadTransaction { transaction ->
                val types = pauseReader.read(transaction, sources.keys).filterActive(sources.keys)
                if (types.isEmpty()) emptyList() else cycles.readDueCycles(transaction, types, clock.instant())
            }
        var failedCycleCount = 0
        var firstFailure: Pair<DueCycle<ID>, Exception>? = null
        due.forEach { cycle ->
            try {
                start(cycles, cycle)
            } catch (exception: Exception) {
                rethrowWhenStopped(exception)
                failedCycleCount++
                if (firstFailure == null) firstFailure = cycle to exception
            }
        }
        val failure = firstFailure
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
                failedCycleCount,
                failure.first.id,
                failure.first.taskType,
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
        val source = taskRegistry.cycleSources.getValue(due.taskType)
        // A pass that the source of this cycle runs on its own thread: the cycle is in the hands of the
        // start around it, as a row that is locked is on a database
        if (CycleStartReentryGuard.isStarting(storeWithoutTimeLimit, due.id)) return
        val job = currentCoroutineContext().job
        job.ensureActive()
        withContext(NonCancellable) {
            val startResult =
                // The query of the source is the application's: no limit of the worker (ADR 0084)
                storeWithoutTimeLimit.runInTransaction { transaction ->
                    val pauses = pauseReader.read(transaction, setOf(due.taskType))
                    if (pauses.filterActive(setOf(due.taskType)).isEmpty()) return@runInTransaction null
                    cycles.runExclusiveCycleStart(transaction, due.id) {
                        val now = clock.instant()
                        val cycle = cycles.lockDueCycle(transaction, due.id, now) ?: return@runExclusiveCycleStart null
                        val start =
                            CycleStartReentryGuard.runSourceCall(
                                storeWithoutTimeLimit,
                                cycle.id,
                            ) { source.createStartRequest(cycle) }
                        createStarter(cycles).startPlanned(transaction, cycle, start, now) { job.ensureActive() }
                    }
                } ?: return@withContext
            taskStore.runAfterCommit { startResult.report(taskListener) }
            val event = startResult.startEvent
            log.info("planned cycle {} of type {} started with {} task(s)", event.id, event.taskType, event.taskCount)
        }
    }

    private fun createStarter(cycles: CycleStore<ID>) = CycleStarter(taskStore, cycles, taskRegistry.cycleSuccessors)

    private companion object {
        const val START_STEP_NAME = "the starts of due cycles"
    }
}
