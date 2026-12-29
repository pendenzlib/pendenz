package io.github.pendenzlib

import io.github.pendenzlib.TaskStatus.CANCELLED
import io.github.pendenzlib.TaskStatus.FAILED
import io.github.pendenzlib.TaskStatus.ON_HOLD
import io.github.pendenzlib.TaskStatus.PENDING
import io.github.pendenzlib.TaskStatus.RUNNING
import io.github.pendenzlib.TaskStatus.SCHEDULED
import io.github.pendenzlib.TaskStatus.SUCCEEDED
import java.util.Collections

/**
 * The allowed transitions between [TaskStatus] values.
 *
 * This is the single source of truth. The library enforces it, the generated SQL
 * functions enforce it, and the documented raw SQL recipes follow it. Anything
 * not listed here is not a legal transition, for the API and the generated SQL alike.
 */
public object TaskStatusTransitionUtils {
    private val allowedTransitions: Map<TaskStatus, Set<TaskStatus>> =
        mapOf(
            SCHEDULED to setOf(PENDING, CANCELLED, ON_HOLD),
            PENDING to setOf(RUNNING, SCHEDULED, CANCELLED, ON_HOLD),
            // Resumed, to run now or at its run time; marked done; or cancelled (ADR 0054).
            ON_HOLD to setOf(PENDING, SCHEDULED, SUCCEEDED, CANCELLED),
            // ON_HOLD when the handler hands the task over to an operator (ADR 0035).
            // SCHEDULED when the task waits for its next attempt, after a failure or a deferral (ADR 0055).
            RUNNING to setOf(SUCCEEDED, SCHEDULED, FAILED, PENDING, CANCELLED, ON_HOLD),
            // Finished: an operator restarts it or marks it done (ADR 0053).
            FAILED to setOf(PENDING, SUCCEEDED),
            // Finished, and restarted as long as the row exists (ADR 0053).
            SUCCEEDED to setOf(PENDING),
            CANCELLED to setOf(PENDING),
        ).mapValues { (_, targets) -> toUnmodifiableSet(targets) }

    /**
     * The states an operator's restart takes a task from: the finished ones
     * (ADR 0053). A `CANCELLED` task whose handler has not returned, so that
     * the row still has its lock, is not restarted. A held task is not
     * restarted but resumed (ADR 0054).
     */
    @JvmField
    public val restartableStatuses: Set<TaskStatus> = toUnmodifiableSet(setOf(SUCCEEDED, FAILED, CANCELLED))

    /** The states an operator may mark done from: `FAILED` and `ON_HOLD`. */
    @JvmField
    public val completableStatuses: Set<TaskStatus> = toUnmodifiableSet(setOf(FAILED, ON_HOLD))

    /**
     * The states an operator may hold a task from. `RUNNING` is left out:
     * only the task's own handler hands a running task over (ADR 0035); an
     * operator stops one with a cancel, which keeps its resource slot until
     * the handler has returned (ADR 0031).
     */
    @JvmField
    public val holdableStatuses: Set<TaskStatus> =
        toUnmodifiableSet(TaskStatus.entries.filter { it != RUNNING && isAllowed(it, ON_HOLD) })

    /** The states an operator may cancel from: every one that is not finished (ADR 0053). */
    @JvmField
    public val cancellableStatuses: Set<TaskStatus> =
        toUnmodifiableSet(TaskStatus.entries.filter { isAllowed(it, CANCELLED) })

    /** All states a task in [fromStatus] may legally move to. */
    @JvmStatic
    public fun getTargetsFrom(fromStatus: TaskStatus): Set<TaskStatus> = allowedTransitions.getValue(fromStatus)

    /** A set Java callers cannot change either: `Set` is read-only in Kotlin only. */
    internal fun toUnmodifiableSet(states: Collection<TaskStatus>): Set<TaskStatus> =
        Collections.unmodifiableSet(states.toSet())

    /** Whether moving from [fromStatus] to [toStatus] is legal. */
    @JvmStatic
    public fun isAllowed(
        fromStatus: TaskStatus,
        toStatus: TaskStatus,
    ): Boolean = toStatus in getTargetsFrom(fromStatus)
}
