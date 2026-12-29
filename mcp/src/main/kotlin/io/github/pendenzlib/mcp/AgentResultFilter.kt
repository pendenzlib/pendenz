package io.github.pendenzlib.mcp

import io.github.pendenzlib.TaskRecord
import io.github.pendenzlib.TaskStatus

/**
 * What `get_task` tells the agent of a task's result (ADR 0090). It is asked
 * only for a task whose type the server names, with [PendenzMcp.Builder.tool]
 * or [PendenzMcp.Builder.readableType]; of any other task no result is shown.
 *
 * It is asked in every status. A filter that only removes fields starts from
 * what [OF_SUCCEEDED_TASKS] returns, so that a refused result stays hidden.
 */
public fun interface AgentResultFilter {
    /**
     * The result the agent sees for [task], as JSON, or null to show none. Text that is not JSON is shown as a JSON
     * string.
     */
    public fun filter(task: TaskRecord<*>): String?

    public companion object {
        /**
         * The stored result while the task is `SUCCEEDED`, none in any other status. A result the validator refused,
         * or one of an earlier run of a restarted task, is therefore not shown, unless an operator completes the task
         * while that result is still stored. The default.
         */
        @JvmField
        public val OF_SUCCEEDED_TASKS: AgentResultFilter =
            AgentResultFilter { task -> task.result.takeIf { task.status == TaskStatus.SUCCEEDED } }

        /** The stored result in every status, a refused one included. */
        @JvmField
        public val EVERYTHING: AgentResultFilter = AgentResultFilter { it.result }

        /** No result. */
        @JvmField
        public val NOTHING: AgentResultFilter = AgentResultFilter { null }
    }
}
