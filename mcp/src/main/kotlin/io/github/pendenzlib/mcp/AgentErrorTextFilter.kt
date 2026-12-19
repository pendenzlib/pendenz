package io.github.pendenzlib.mcp

import io.github.pendenzlib.TaskRecord

/**
 * What `get_task` tells the agent of a task's `lastError` (ADR 0021): the
 * column holds what a failed attempt left, by default the handler's
 * exception text, which may name hosts, queries or data the agent should
 * not see. What somebody said about a task, such as the reason of a hold
 * or of a refused result, is not in this column; see [AgentReasonTextFilter]
 * (ADR 0056).
 */
public fun interface AgentErrorTextFilter {
    /** The text the agent sees for [task], or null to show none. */
    public fun filter(task: TaskRecord<*>): String?

    public companion object {
        /** No text of the error column: it stays in the log and the table. The default. */
        @JvmField
        public val NOTHING: AgentErrorTextFilter = AgentErrorTextFilter { null }

        /** The column as it is, exception texts included; for agents trusted with them. */
        @JvmField
        public val EVERYTHING: AgentErrorTextFilter = AgentErrorTextFilter { it.lastError }
    }
}
