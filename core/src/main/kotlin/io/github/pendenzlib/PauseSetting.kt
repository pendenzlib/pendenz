package io.github.pendenzlib

import java.time.Instant

/**
 * One row of the pause table (ADR 0087): no worker claims a task of [type], and no planned cycle of it is started,
 * until the row is deleted.
 *
 * @property type the name of the paused task type, or [WHOLE_QUEUE].
 * @property reason why, as the caller of the pause gave it.
 * @property pausedBy who paused, null when the caller named nobody.
 * @property pausedAt when the row was written.
 */
public class PauseSetting(
    public val type: String,
    public val reason: String,
    public val pausedBy: String?,
    public val pausedAt: Instant,
) {
    /** Whether the row pauses every task type. */
    public val isWholeQueue: Boolean
        get() = type == WHOLE_QUEUE

    override fun toString(): String = "PauseSetting(type=$type, reason=$reason, pausedBy=$pausedBy, pausedAt=$pausedAt)"

    public companion object {
        /** What stands in place of a task type in the row that pauses every type. */
        public const val WHOLE_QUEUE: String = "*"
    }
}
