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

    /**
     * Not finished, and not run until it is resumed: held by the rule of
     * its type at the enqueue, by an operator, by its handler or by the
     * pause of its cycle. The error column says why (ADR 0054).
     */
    ON_HOLD(Kind.HELD),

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

        /** Nothing happens until somebody resumes, completes or cancels the task (ADR 0054). */
        HELD,

        /** The run has ended; retention applies (ADR 0053). */
        FINISHED,
    }
}

/** The finished statuses, named in one place: what retention removes and what lets a cycle finish (ADR 0053). */
internal val FINISHED_STATUSES: Set<TaskStatus> =
    java.util.Collections.unmodifiableSet(TaskStatus.entries.filterTo(LinkedHashSet()) { it.isFinished })
