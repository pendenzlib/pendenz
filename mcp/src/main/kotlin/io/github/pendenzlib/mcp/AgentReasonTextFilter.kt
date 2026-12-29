package io.github.pendenzlib.mcp

import io.github.pendenzlib.TaskRecord

/**
 * What `get_task` and the answer of an enqueue tool tell the agent of a
 * task's status reason, as `reason` (ADR 0056): why the task is held,
 * cancelled or deferred, why its handler reported the resource it waits for
 * as unavailable (ADR 0078), or why a validator refused its result. A rule
 * that shows some reasons and keeps others, such as the reason of a
 * hand-over, decides over the status of the task.
 */
public fun interface AgentReasonTextFilter {
    /** The reason the agent sees for [task], or null to show none. */
    public fun filter(task: TaskRecord<*>): String?

    public companion object {
        /** The column as it is. The default. */
        @JvmField
        public val EVERYTHING: AgentReasonTextFilter = AgentReasonTextFilter { it.statusReason }

        /** No reason. */
        @JvmField
        public val NOTHING: AgentReasonTextFilter = AgentReasonTextFilter { null }
    }
}

/**
 * The two rules for the texts of a task an agent may read.
 *
 * @property errorTextFilter decides about the text of the error column; by default none is shown.
 * @property reasonTextFilter decides about the text of the status reason column; by default it is shown as it is.
 */
internal class AgentTextFilterPair(
    val errorTextFilter: AgentErrorTextFilter = AgentErrorTextFilter.NOTHING,
    val reasonTextFilter: AgentReasonTextFilter = AgentReasonTextFilter.EVERYTHING,
)
