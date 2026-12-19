package io.github.pendenzlib.listener

import io.github.pendenzlib.LockExpiredException
import io.github.pendenzlib.OutcomeNotRecordedException
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskContext

/**
 * The text stored in `last_error` when an attempt fails: on a retry and
 * on FAILED. Registered with [Pendenz.Builder.lastErrorFormatter], once per
 * queue. See ADR 0043.
 *
 * Every exception that becomes `last_error` is described here: what the
 * handler threw, its timeout, a payload that cannot be decoded or
 * migrated, the [LockExpiredException] of a task whose worker died, and
 * the [OutcomeNotRecordedException] of an outcome that could not be written.
 * Reasons given on purpose, for a rejection, a deferral, a hand-over or by
 * an operator, are stored as given and not described.
 *
 * The text is stored as returned, without a length limit. A description
 * that throws is logged, and the attempt is recorded with the exception's
 * class name only. The listener still receives the exception itself.
 */
public fun interface LastErrorFormatter {
    /** The text to store for [error], which ended an attempt of the task in [context]. */
    public fun format(
        context: TaskContext<*>,
        error: Throwable,
    ): String

    public companion object {
        /** The class name and the message, `Throwable.toString()`. The default of every queue. */
        @JvmField
        public val DEFAULT: LastErrorFormatter = LastErrorFormatter { _, error -> error.toString() }
    }
}
