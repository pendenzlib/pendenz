package io.github.pendenzlib.listener

import io.github.pendenzlib.TaskStatus

/**
 * An operator's move of one task, as [TaskListener.onOperatorMove] reports
 * it once the move has committed (ADR 0032).
 *
 * @property action [Action.RESTART], [Action.COMPLETE], [Action.HOLD], [Action.RESUME] or [Action.CANCEL].
 * @property from the status the task left, read from the row the move changed.
 * @property to the status the task reached.
 * @property actor who moved it, as passed to the operation, or null.
 * @property reason the reason written into the status reason column, or null.
 * @constructor The queue builds the moves it reports. The constructor is public for the test of a listener,
 *   which hands its listener a move.
 */
@Suppress("LongParameterList") // one parameter per aspect of the move, by design
public class OperatorMove<ID : Any>(
    public val id: ID,
    public val type: String,
    public val action: Action,
    public val from: TaskStatus,
    public val to: TaskStatus,
    public val actor: String?,
    public val reason: String?,
) {
    override fun toString(): String = "OperatorMove(id=$id, type=$type, action=$action, $from -> $to, actor=$actor)"
}
