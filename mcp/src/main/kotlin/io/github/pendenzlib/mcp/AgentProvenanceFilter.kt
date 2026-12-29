package io.github.pendenzlib.mcp

import io.github.pendenzlib.TaskRecord

/**
 * What `get_task` tells the agent of a task's provenance, the pairs its
 * handler attached to say what produced the outcome (ADR 0090). It is asked
 * only for a task whose type the server names, with [PendenzMcp.Builder.tool]
 * or [PendenzMcp.Builder.readableType]; of any other task none is shown.
 */
public fun interface AgentProvenanceFilter {
    /** The pairs the agent sees for [task]; an empty map shows none. */
    public fun filter(task: TaskRecord<*>): Map<String, String>

    public companion object {
        /** No pair. The default. */
        @JvmField
        public val NOTHING: AgentProvenanceFilter = AgentProvenanceFilter { emptyMap() }

        /** All stored pairs. */
        @JvmField
        public val EVERYTHING: AgentProvenanceFilter = AgentProvenanceFilter { it.provenance }
    }
}
