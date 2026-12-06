package io.github.pendenzlib

/**
 * Lifecycle state of a task.
 *
 * The status model is part of the public schema contract: the names are stored
 * verbatim in the user's status column and are read by user interfaces built on
 * that schema. See ADR 0002.
 *
 * @property kind who is expected to act next while a task is in this state.
 */
public enum class TaskStatus(
    public val kind: Kind,
) {
    /** Enqueued and due. Waiting to be claimed by a worker. */
    PENDING(Kind.ACTIVE),

    /** Enqueued with a run time in the future. Becomes [PENDING] when due. */
    SCHEDULED(Kind.ACTIVE),

    /** The task type requires a human decision before the task may run. */
    AWAITING_APPROVAL(Kind.WAITING_FOR_HUMAN),

    /** Claimed by a worker that is sending heartbeats. */
    RUNNING(Kind.ACTIVE),

    /** Handler finished and the result was accepted. */
    SUCCEEDED(Kind.FINISHED),

    /** Handler threw, attempts remain. Becomes [PENDING] once the backoff elapsed. */
    RETRY_PENDING(Kind.ACTIVE),

    /**
     * Attempts exhausted, or the result was refused by the task type's
     * validation; a refused result is kept in the result column. The run
     * has ended: retention applies and a cycle finishes with it (ADR 0053).
     */
    FAILED(Kind.FINISHED),

    /** Deliberately taken out of circulation, with a reason, until a human decides. */
    QUARANTINED(Kind.WAITING_FOR_HUMAN),

    /** Stopped before it ran, or while it ran. */
    CANCELLED(Kind.FINISHED),
    ;

    /** Convenience for [Kind.FINISHED]. */
    public val isFinished: Boolean
        get() = kind == Kind.FINISHED

    /** Who acts next while a task is in a given state. */
    public enum class Kind {
        /** The library moves the task on by itself: scheduling, claiming, retrying. */
        ACTIVE,

        /** Nothing happens until a person restarts, completes, cancels or releases the task. */
        WAITING_FOR_HUMAN,

        /** The run has ended; retention applies (ADR 0053). */
        FINISHED,
    }
}

/** The finished statuses, named in one place: what retention removes and what lets a cycle finish (ADR 0053). */
internal val FINISHED_STATUSES: Set<TaskStatus> =
    java.util.Collections.unmodifiableSet(TaskStatus.entries.filterTo(LinkedHashSet()) { it.isFinished })
