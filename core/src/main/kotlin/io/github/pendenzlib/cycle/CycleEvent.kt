package io.github.pendenzlib.cycle

import io.github.pendenzlib.listener.QueueOperation
import io.github.pendenzlib.listener.TaskListener

/**
 * One operation on a cycle, as the cycle events of [TaskListener] report
 * it once the operation has committed: one event per operation, with the
 * number of tasks it touched, not one per task (ADR 0032).
 *
 * @property operation [QueueOperation.START_CYCLE], [QueueOperation.RESUME_HELD], [QueueOperation.PAUSE_CYCLE],
 *   [QueueOperation.RESUME_CYCLE], [QueueOperation.CANCEL_CYCLE], [QueueOperation.PLAN_CYCLE] or
 *   [QueueOperation.REPLAN_CYCLE].
 * @property from the status the cycle left, read from the row the operation changed; null for a start and for a
 *   plan, PLANNED for the start of a planned cycle (ADR 0057).
 * @property to the status the cycle is in afterwards; resuming held tasks leaves it ACTIVE, and a pause or a
 *   resume of a planned cycle leaves it PLANNED, as [from] says (ADR 0064).
 * @property actor who ran the operation, the creator for a start and for a plan, or null. For a cycle a rule
 *   of `cycleAfter` planned it is `successor:` and the type of the predecessor, for the plan and for the
 *   [QueueOperation.CANCEL_CYCLE] with which the pass calls it off (ADR 0067).
 * @property tasks how many tasks the operation inserted, resumed, held, gave back or cancelled.
 * @property held how many of the inserted tasks the rule of their type holds; 0 for every other operation.
 * @constructor The queue builds the events it reports. The constructor is public for the test of a listener,
 *   which hands its listener an event.
 */
@Suppress("LongParameterList") // one parameter per aspect of the operation, by design
public class CycleEvent<ID : Any>(
    public val id: ID,
    public val type: String,
    public val operation: QueueOperation,
    public val from: CycleStatus?,
    public val to: CycleStatus,
    public val actor: String?,
    public val tasks: Int,
    public val held: Int,
) {
    override fun toString(): String =
        "CycleEvent(id=$id, type=$type, action=$operation, $from -> $to, actor=$actor, tasks=$tasks)"
}
