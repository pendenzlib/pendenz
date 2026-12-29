package io.github.pendenzlib

import java.time.Instant

/**
 * One row of the pause table (ADR 0087): no worker claims a task of [taskType], and no planned cycle of it is started,
 * until the row is deleted.
 *
 * @property taskType the name of the paused task type, or [WHOLE_QUEUE].
 * @property reason why, as the caller of the pause gave it.
 * @property pausedBy who paused; null when neither the call nor the caller context named one.
 * @property pausedAt when the row was written.
 */
public class PauseSetting(
    public val taskType: String,
    public val reason: String,
    public val pausedBy: String?,
    public val pausedAt: Instant,
) {
    /** Whether the row pauses every task type. */
    public val isWholeQueue: Boolean
        get() = taskType == WHOLE_QUEUE

    override fun toString(): String =
        "PauseSetting(taskType=$taskType, reason=$reason, pausedBy=$pausedBy, pausedAt=$pausedAt)"

    public companion object {
        /** What stands in place of a task type in the row that pauses every type. */
        public const val WHOLE_QUEUE: String = "*"
    }
}
