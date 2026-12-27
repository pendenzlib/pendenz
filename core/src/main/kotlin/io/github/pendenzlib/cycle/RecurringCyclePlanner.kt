package io.github.pendenzlib.cycle

import io.github.pendenzlib.CancellationUtils.rethrowWhenStopped
import io.github.pendenzlib.FailureLogLimiter
import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.listener.QueueOperation
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.store.CycleRecurrenceStore
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.NewCycle
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Clock

/**
 * The part of the pass for cycles that keeps one planned cycle ahead for
 * every recurrence that is switched on (ADR 0059): for each type with a
 * source on this queue and such a row, a cycle is planned when no cycle
 * of the recurrence is open, counted from the last one that has ended.
 * One read finds the types without an open cycle; only those get a
 * transaction.
 */
internal class RecurringCyclePlanner<ID : Any>(
    private val store: TaskStore<ID>,
    private val registry: TaskRegistry<ID>,
    private val clock: Clock,
    private val listener: TaskListener<ID>,
    private val failureLogLimiter: FailureLogLimiter,
) {
    private val log = LoggerFactory.getLogger(RecurringCyclePlanner::class.java)

    /**
     * Plans for every recurrence, one after the other. A row that cannot
     * be planned for leaves its type without a cycle in this pass and the
     * others are still planned; the failures of one pass make one line in
     * the log.
     */
    @Suppress("TooGenericExceptionCaught") // a row is written by operators and the database may refuse anything
    suspend fun run(cycles: CycleStore<ID>) {
        val recurrences = store.cycleRecurrences ?: return
        val sources = registry.cycleSources.keys
        if (sources.isEmpty()) return
        val types =
            store.runInReadTransaction { transaction ->
                recurrences.readTypesWithoutOpenCycle(transaction, sources, RecurrenceCreatorUtils.CREATOR_PREFIX)
            }
        var failed = 0
        var first: Pair<String, Exception>? = null
        types.forEach { type ->
            try {
                plan(recurrences, cycles, type)
            } catch (exception: Exception) {
                rethrowWhenStopped(exception)
                failed++
                if (first == null) first = type to exception
            }
        }
        val failure = first
        if (failure == null) {
            failureLogLimiter.recordSuccess(PLANNING_STEP_NAME)?.let { leftOut ->
                log.info("no recurrence of cycles failed in this pass; ${FailureLogLimiter.RUNS_AGAIN}", leftOut)
            }
            return
        }
        failureLogLimiter.recordFailure(PLANNING_STEP_NAME)?.let { leftOut ->
            log.error(
                "{} recurrence(s) of cycles could not be planned for, the first is that of type {}; " +
                    "the next pass tries again{}",
                failed,
                failure.first,
                FailureLogLimiter.formatLeftOut(leftOut),
                failure.second,
            )
        }
    }

    /**
     * Plans the next cycle of one type in a transaction of its own. The
     * transaction runs non-cancellable, so that one that commits is
     * reported to the listener; the stop is asked for before it.
     */
    private suspend fun plan(
        recurrences: CycleRecurrenceStore,
        cycles: CycleStore<ID>,
        type: String,
    ) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            val planned =
                store.runInTransaction { transaction ->
                    recurrences.runExclusivePlanning(
                        transaction,
                        type,
                    ) { planNextCycle(transaction, recurrences, cycles, type) }
                }
                    ?: return@withContext
            store.runAfterCommit { listener.onCycleMoved(planned) }
            log.info("cycle {} of type {} planned by its recurrence", planned.id, planned.type)
        }
    }

    /**
     * Under the lock of the row, read again: nothing while a cycle of
     * the recurrence is PLANNED, ACTIVE or PAUSED, otherwise the next
     * one, waiting for the last ended cycle with [AwaitedPredecessorEnd.ANY].
     */
    private fun planNextCycle(
        transaction: StoreTransaction,
        recurrences: CycleRecurrenceStore,
        cycles: CycleStore<ID>,
        type: String,
    ): CycleEvent<ID>? {
        val setting = recurrences.lockEnabledRecurrence(transaction, type) ?: return null
        val recurrence = setting.toRecurrence()
        val creator = RecurrenceCreatorUtils.formatCreator(type)
        val last = cycles.findNewestCycle(transaction, type, creator)
        if (last != null && !last.status.isFinal) return null
        val now = clock.instant()
        // Only the rule that counts from an end needs it, and not for the first cycle
        val counts = last != null && recurrence is CycleRecurrence.AfterEnd
        val lastEnd = if (counts) cycles.findLatestCycleEnd(transaction, type, creator) else null
        // A predecessor that retention has deleted since the read is not named
        val predecessor = last?.let { cycles.lockPredecessor(transaction, it.id) }
        val plan =
            NewCycle(
                id = null,
                type = type,
                description = null,
                createdAt = now,
                createdBy = creator,
                status = CycleStatus.PLANNED,
                startsAt = recurrence.calculateNextStart(last, lastEnd, now),
                predecessorId = predecessor?.id,
                awaitedPredecessorEnd = predecessor?.let { AwaitedPredecessorEnd.ANY },
                startedAt = null,
                paused = false,
            )
        val id = cycles.insertCycle(transaction, plan)
        return CycleEvent(id, type, QueueOperation.PLAN_CYCLE, null, CycleStatus.PLANNED, creator, 0, 0)
    }

    private companion object {
        const val PLANNING_STEP_NAME = "the plans for recurrences"
    }
}
