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
 * The part of the pass for cycles that keeps one planned cycle ahead for every recurrence that is switched on (ADR
 * 0059): for each type with a source on this queue and such a row, a cycle is planned when no cycle of the recurrence
 * is open. The rule of the recurrence says whether its start counts from the end of the last one. One read finds the
 * types without an open cycle; only those get a transaction.
 *
 * @param taskStore the store with the table of recurrences; without one nothing is planned.
 * @param taskRegistry the types with a cycle source on this queue; only for those a cycle is planned.
 * @param clock gives the creation time of the plan, and the time from which the next start is searched where the
 *   recurrence does not count from an end or has none yet, unless the last cycle was planned for a later time.
 * @param taskListener hears of every plan as `onCycleMoved`, after the commit.
 * @param failureLogLimiter decides whether a failed pass writes its log entry; shared with the pass this one is part
 *   of.
 */
internal class RecurringCyclePlanner<ID : Any>(
    private val taskStore: TaskStore<ID>,
    private val taskRegistry: TaskRegistry<ID>,
    private val clock: Clock,
    private val taskListener: TaskListener<ID>,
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
        val recurrences = taskStore.cycleRecurrences ?: return
        val sources = taskRegistry.cycleSources.keys
        if (sources.isEmpty()) return
        val types =
            taskStore.runInReadTransaction { transaction ->
                recurrences.readTypesWithoutOpenCycle(transaction, sources, RecurrenceCreatorUtils.CREATOR_PREFIX)
            }
        var failedTypeCount = 0
        var firstFailure: Pair<String, Exception>? = null
        types.forEach { type ->
            try {
                plan(recurrences, cycles, type)
            } catch (exception: Exception) {
                rethrowWhenStopped(exception)
                failedTypeCount++
                if (firstFailure == null) firstFailure = type to exception
            }
        }
        val failure = firstFailure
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
                failedTypeCount,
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
        taskType: String,
    ) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            val planEvent =
                taskStore.runInTransaction { transaction ->
                    recurrences.runExclusivePlanning(
                        transaction,
                        taskType,
                    ) { planNextCycle(transaction, recurrences, cycles, taskType) }
                }
                    ?: return@withContext
            taskStore.runAfterCommit { taskListener.onCycleMoved(planEvent) }
            log.info("cycle {} of type {} planned by its recurrence", planEvent.id, planEvent.taskType)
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
        taskType: String,
    ): CycleEvent<ID>? {
        val setting = recurrences.lockEnabledRecurrence(transaction, taskType) ?: return null
        val recurrence = setting.toRecurrence()
        val creator = RecurrenceCreatorUtils.formatCreator(taskType)
        val newestCycle = cycles.findNewestCycle(transaction, taskType, creator)
        if (newestCycle != null && !newestCycle.status.isFinal) return null
        val now = clock.instant()
        // Only the rule that counts from an end needs it, and not for the first cycle
        val counts = newestCycle != null && recurrence is CycleRecurrence.AfterEnd
        val lastEnd = if (counts) cycles.findLatestCycleEnd(transaction, taskType, creator) else null
        // A predecessor that retention has deleted since the read is not named
        val predecessor = newestCycle?.let { cycles.lockPredecessor(transaction, it.id) }
        val plan =
            NewCycle(
                id = null,
                taskType = taskType,
                description = null,
                createdAt = now,
                createdBy = creator,
                status = CycleStatus.PLANNED,
                startsAt = recurrence.calculateNextStart(newestCycle, lastEnd, now),
                predecessorId = predecessor?.id,
                awaitedPredecessorEnd = predecessor?.let { AwaitedPredecessorEnd.ANY },
                startedAt = null,
                paused = false,
            )
        val id = cycles.insertCycle(transaction, plan)
        return CycleEvent(id, taskType, QueueOperation.PLAN_CYCLE, null, CycleStatus.PLANNED, creator, 0, 0)
    }

    private companion object {
        const val PLANNING_STEP_NAME = "the plans for recurrences"
    }
}
