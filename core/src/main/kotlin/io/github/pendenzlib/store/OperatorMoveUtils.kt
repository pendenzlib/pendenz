package io.github.pendenzlib.store

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskStatusTransitionUtils
import java.time.Instant
import java.util.Collections

/**
 * What a move by an operator, a cycle operation or a resume writes
 * beside the status, described once (ADR 0031). The in-memory store follows
 * these rules directly; [io.github.pendenzlib.schema.PostgresOperatorMoveSql]
 * spells them out in SQL for the JDBC statements and the generated functions.
 *
 * - `finished_at` is now for a finished target and cleared otherwise.
 * - The lock is cleared, except by a cancel: a running handler holds its resource slot until it returns.
 * - The error column is left as it is: it holds what an attempt left (ADR 0056).
 * - The status reason takes the reason of a hold, takes the reason of a cancel or keeps what it has when the
 *   cancel gives none, and is cleared by every other move and by a release.
 * - A cancelled row that still has its lock is not moved: its handler has not returned (ADR 0053).
 * - A move to PENDING runs the task now: a run time ahead becomes now, so PENDING always means due.
 * - A released task is PENDING when due and SCHEDULED when its run time lies ahead.
 */
internal object OperatorMoveUtils {
    /** The states a pause holds a task from: those an operator may hold from. A held task is left alone. */
    val pausableStatuses: Set<TaskStatus> = TaskStatusTransitionUtils.holdableStatuses

    /** The states a cycle's cancel takes its tasks from. */
    val cancellableStatuses: Set<TaskStatus> = TaskStatusTransitionUtils.cancellableStatuses

    /** The states that keep a cycle from finishing: every one that is not finished. */
    val unfinishedStatuses: Set<TaskStatus> = freeze(TaskStatus.entries.filter { !it.isFinished })

    /** Whether a row in [status] with the lock holder [lockedBy] may be moved: not a cancelled one with a lock. */
    fun isMovable(
        status: TaskStatus,
        lockedBy: String?,
    ): Boolean = status != TaskStatus.CANCELLED || lockedBy == null

    /** The status reason after a move to [toStatus] with the reason [given], for a row that holds [current]. */
    fun resolveStatusReason(
        toStatus: TaskStatus,
        given: String?,
        current: String?,
    ): String? =
        when (toStatus) {
            TaskStatus.ON_HOLD -> given
            TaskStatus.CANCELLED -> given ?: current
            else -> null
        }

    /** Whether a move to [toStatus] leaves the lock in place: only a cancel, so a running task keeps its slot. */
    fun keepsLock(toStatus: TaskStatus): Boolean = toStatus == TaskStatus.CANCELLED

    /** The run time after a move to [toStatus] at [now]: now for PENDING when the run time lies ahead. */
    fun resolveRunTime(
        toStatus: TaskStatus,
        runAt: Instant,
        now: Instant,
    ): Instant = if (toStatus == TaskStatus.PENDING && runAt.isAfter(now)) now else runAt

    /** Where a released task goes: PENDING when due at [now], SCHEDULED when its run time lies ahead. */
    fun resolveReleaseStatus(
        runAt: Instant,
        now: Instant,
    ): TaskStatus = if (runAt.isAfter(now)) TaskStatus.SCHEDULED else TaskStatus.PENDING

    private fun freeze(states: Collection<TaskStatus>): Set<TaskStatus> =
        Collections.unmodifiableSet(states.toCollection(LinkedHashSet()))
}
