package io.github.pendenzlib.store

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskStatusTransitions
import java.time.Instant
import java.util.Collections

/**
 * What a move by an operator, a cycle operation or an approval writes
 * beside the status, described once (ADR 0031). The in-memory store follows
 * these rules directly; [io.github.pendenzlib.schema.PostgresMoves]
 * spells them out in SQL for the JDBC statements and the generated functions.
 *
 * - `finished_at` is now for a finished target and cleared otherwise.
 * - The lock is cleared, except by a cancel: a running handler holds its resource slot until it returns.
 * - The error column takes the reason when there is one, and is kept otherwise.
 * - A cancelled row that still has its lock is not moved: its handler has not returned (ADR 0053).
 * - A move to PENDING runs the task now: a run time ahead becomes now, so PENDING always means due.
 * - A released task is PENDING when due and SCHEDULED when its run time lies ahead.
 */
internal object OperatorMoves {
    /** The states a pause sets aside: those the library moves on by itself and a quarantine may stop. */
    val pausable: Set<TaskStatus> =
        frozen(TaskStatusTransitions.quarantinable.filter { it.kind == TaskStatus.Kind.ACTIVE })

    /** The states a cycle's cancel takes its tasks from. */
    val cancellable: Set<TaskStatus> = TaskStatusTransitions.cancellable

    /** The states that keep a cycle from finishing: every one that is not finished. */
    val unfinished: Set<TaskStatus> = frozen(TaskStatus.entries.filter { !it.isFinished })

    /** Whether a row in [status] with the lock holder [lockedBy] may be moved: not a cancelled one with a lock. */
    fun movable(
        status: TaskStatus,
        lockedBy: String?,
    ): Boolean = status != TaskStatus.CANCELLED || lockedBy == null

    /** Whether a move to [to] leaves the lock in place: only a cancel, so a running task keeps its slot. */
    fun keepsLock(to: TaskStatus): Boolean = to == TaskStatus.CANCELLED

    /** The run time after a move to [to] at [now]: now for PENDING when the run time lies ahead. */
    fun runAt(
        to: TaskStatus,
        runAt: Instant,
        now: Instant,
    ): Instant = if (to == TaskStatus.PENDING && runAt.isAfter(now)) now else runAt

    /** Where a released task goes: PENDING when due at [now], SCHEDULED when its run time lies ahead. */
    fun released(
        runAt: Instant,
        now: Instant,
    ): TaskStatus = if (runAt.isAfter(now)) TaskStatus.SCHEDULED else TaskStatus.PENDING

    private fun frozen(states: Collection<TaskStatus>): Set<TaskStatus> =
        Collections.unmodifiableSet(states.toCollection(LinkedHashSet()))
}
