package io.github.pendenzlib.mcp

import io.github.pendenzlib.TaskRecord

/**
 * What an agent reads of the tasks its actor created (ADR 0056, ADR 0090).
 *
 * @property disclosedTypeNames the names of the task types whose result, provenance and preview may be shown: those
 *   exposed as a tool and those that are only read.
 * @property errorTextFilter decides about the text of the error column, for every type.
 * @property reasonTextFilter decides about the text of the status reason column, for every type.
 * @property resultFilter decides about the result of a task of a disclosed type.
 * @property provenanceFilter decides about the provenance of a task of a disclosed type.
 */
internal class TaskDisclosureConfig(
    val disclosedTypeNames: Set<String>,
    val errorTextFilter: AgentErrorTextFilter,
    val reasonTextFilter: AgentReasonTextFilter,
    val resultFilter: AgentResultFilter,
    val provenanceFilter: AgentProvenanceFilter,
) {
    /** Whether the type of [task] is disclosed; if not, its result, provenance and preview are left out. */
    fun isTypeDisclosed(task: TaskRecord<*>): Boolean = task.type in disclosedTypeNames
}
