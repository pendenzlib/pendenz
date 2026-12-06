package io.github.pendenzlib

import io.github.pendenzlib.TaskStatus.AWAITING_APPROVAL
import io.github.pendenzlib.TaskStatus.CANCELLED
import io.github.pendenzlib.TaskStatus.FAILED
import io.github.pendenzlib.TaskStatus.PENDING
import io.github.pendenzlib.TaskStatus.QUARANTINED
import io.github.pendenzlib.TaskStatus.RETRY_PENDING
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
public object TaskStatusTransitions {
    /** Transitions a human may trigger from any state that is waiting for a decision. */
    private val humanDecisions: Set<TaskStatus> = setOf(PENDING, SUCCEEDED, CANCELLED, QUARANTINED)

    private val allowed: Map<TaskStatus, Set<TaskStatus>> =
        mapOf(
            SCHEDULED to setOf(PENDING, CANCELLED, QUARANTINED),
            PENDING to setOf(RUNNING, SCHEDULED, CANCELLED, QUARANTINED),
            // Approved, declined or cancelled; never quarantined, which would forget that approval was due.
            AWAITING_APPROVAL to setOf(PENDING, SCHEDULED, CANCELLED),
            // QUARANTINED when the handler hands the task over to a person (ADR 0035).
            RUNNING to setOf(SUCCEEDED, RETRY_PENDING, FAILED, PENDING, CANCELLED, QUARANTINED),
            RETRY_PENDING to setOf(PENDING, CANCELLED, QUARANTINED),
            // Finished: an operator restarts it or marks it done (ADR 0053).
            FAILED to setOf(PENDING, SUCCEEDED),
            // Resuming a cycle puts a task back on its schedule when its run time lies ahead (ADR 0031).
            QUARANTINED to humanDecisions - QUARANTINED + SCHEDULED,
            // Finished, and restarted as long as the row exists (ADR 0053).
            SUCCEEDED to setOf(PENDING),
            CANCELLED to setOf(PENDING),
        ).mapValues { (_, targets) -> frozen(targets) }

    /**
     * The states an operator's restart takes a task from: the finished ones
     * (ADR 0053) and `QUARANTINED`. Not `AWAITING_APPROVAL`, which only an
     * approval moves on (ADR 0018). A `CANCELLED` task whose handler has not
     * returned, so that the row still has its lock, is not restarted.
     */
    @JvmField
    public val restartable: Set<TaskStatus> = frozen(setOf(SUCCEEDED, FAILED, CANCELLED, QUARANTINED))

    /** The states an operator may mark done from: `FAILED` and `QUARANTINED`. */
    @JvmField
    public val completable: Set<TaskStatus> = frozen(setOf(FAILED, QUARANTINED))

    /**
     * The states an operator may quarantine from. `RUNNING` is left out:
     * only the task's own handler sets a running task aside (ADR 0035); an
     * operator stops one with a cancel, which keeps its resource slot until
     * the handler has returned (ADR 0031).
     */
    @JvmField
    public val quarantinable: Set<TaskStatus> =
        frozen(TaskStatus.entries.filter { it != RUNNING && isAllowed(it, QUARANTINED) })

    /** The states an operator may cancel from: every one that is not finished (ADR 0053). */
    @JvmField
    public val cancellable: Set<TaskStatus> = frozen(TaskStatus.entries.filter { isAllowed(it, CANCELLED) })

    /** All states a task in [from] may legally move to. */
    @JvmStatic
    public fun targetsFrom(from: TaskStatus): Set<TaskStatus> = allowed.getValue(from)

    /** A set Java callers cannot change either: `Set` is read-only in Kotlin only. */
    private fun frozen(states: Collection<TaskStatus>): Set<TaskStatus> = Collections.unmodifiableSet(states.toSet())

    /** Whether moving from [from] to [to] is legal. */
    @JvmStatic
    public fun isAllowed(
        from: TaskStatus,
        to: TaskStatus,
    ): Boolean = to in targetsFrom(from)
}
