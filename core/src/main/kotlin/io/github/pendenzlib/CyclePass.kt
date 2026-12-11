package io.github.pendenzlib

import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.DueCycle
import io.github.pendenzlib.store.TaskStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Clock

/**
 * One pass for cycles (ADR 0057): the cycles whose tasks are all finished
 * are marked FINISHED (ADR 0053), then the planned cycles that are due and
 * whose type has a source on this queue are started, each in a transaction
 * of its own. A cycle that waits for another so starts in the pass that
 * ended it.
 */
internal class CyclePass<ID : Any>(
    private val store: TaskStore<ID>,
    private val registry: TaskRegistry<ID>,
    private val clock: Clock,
    private val options: WorkerOptions,
    private val listener: TaskListener<ID>,
) {
    private val log = LoggerFactory.getLogger(CyclePass::class.java)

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
        isolated("finishing cycles") { finish(cycles) }
        isolated("reading the planned cycles that are due") { startDue(cycles) }
    }

    @Suppress("TooGenericExceptionCaught") // the worker must outlive any failure of a pass
    private suspend fun isolated(
        what: String,
        part: suspend () -> Unit,
    ) {
        try {
            part()
        } catch (e: Exception) {
            rethrowWhenStopped(e)
            log.error("the pass for cycles failed at {}, the next pass tries again", what, e)
        }
    }

    /**
     * A [CancellationException] ends the pass only when the pass itself was
     * cancelled. One that a source or the store throws while the pass is
     * still active, a timeout or a cancelled lookup of the application, is a
     * failure like any other: it must not end the pass of a worker for good.
     */
    private suspend fun rethrowWhenStopped(e: Exception) {
        if (e is CancellationException && !currentCoroutineContext().isActive) throw e
    }

    /** Marks cycles FINISHED whose tasks are all finished (ADR 0016, ADR 0053). */
    private suspend fun finish(cycles: CycleStore<ID>) {
        val finished = store.transaction { tx -> cycles.finishCycles(tx, clock.instant()) }
        if (finished > 0) log.info("{} cycle(s) finished", finished)
    }

    /**
     * Starts every planned cycle that is due, one after the other. A start
     * that fails leaves its cycle PLANNED and the others are still started;
     * the failures of one pass make one line in the log.
     */
    @Suppress("TooGenericExceptionCaught") // a source is code of the application and may throw anything
    private suspend fun startDue(cycles: CycleStore<ID>) {
        val sources = registry.cycleSources
        if (sources.isEmpty()) return
        val due = store.readTransaction { tx -> cycles.dueCycles(tx, sources.keys, clock.instant()) }
        var failed = 0
        var first: Pair<DueCycle<ID>, Exception>? = null
        due.forEach { cycle ->
            try {
                start(cycles, cycle)
            } catch (e: Exception) {
                rethrowWhenStopped(e)
                failed++
                if (first == null) first = cycle to e
            }
        }
        first?.let { (cycle, failure) ->
            log.error(
                "{} planned cycle(s) could not be started and stay PLANNED, the first is cycle {} of type {}; " +
                    "the next pass tries again",
                failed,
                cycle.id,
                cycle.type,
                failure,
            )
        }
    }

    /**
     * Starts one planned cycle in a transaction of its own: locks its row
     * and reads its conditions again, asks the source, inserts the tasks
     * and makes the cycle ACTIVE. A cycle whose row another transaction
     * holds, or that is not due any more, is left alone. A worker that is
     * stopped while the tasks are inserted rolls the start back, so the
     * cycle stays PLANNED for the next pass of any worker. A store without
     * transactions undoes a failed start in `startOfPlannedCycle`.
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
        if (CycleBeingStarted.isAsked(store, due.id)) return
        val job = currentCoroutineContext().job
        job.ensureActive()
        withContext(NonCancellable) {
            val started =
                store.transaction { tx ->
                    cycles.startOfPlannedCycle(tx, due.id) {
                        val now = clock.instant()
                        val cycle = cycles.lockDueCycle(tx, due.id, now) ?: return@startOfPlannedCycle null
                        val start = CycleBeingStarted.during(store, cycle.id) { source.startOf(cycle) }
                        CycleStarter(store, cycles).startPlanned(tx, cycle, start, now) { job.ensureActive() }
                    }
                } ?: return@withContext
            store.afterCommit { listener.onCycleStarted(started) }
            log.info("planned cycle {} of type {} started with {} task(s)", started.id, started.type, started.tasks)
        }
    }
}
