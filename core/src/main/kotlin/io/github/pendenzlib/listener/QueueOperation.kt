package io.github.pendenzlib.listener

import io.github.pendenzlib.cycle.CycleEvent

/**
 * The operations on a task or a cycle that are reported with their actor:
 * [OperatorMove.operation] and [CycleEvent.operation] name one of them. Who may
 * do which is decided by the application before it calls (ADR 0052).
 */
public enum class QueueOperation {
    RESTART,
    COMPLETE,
    HOLD,
    RESUME,
    CANCEL,
    START_CYCLE,
    RESUME_HELD,
    PAUSE_CYCLE,
    RESUME_CYCLE,
    CANCEL_CYCLE,
    PLAN_CYCLE,
    REPLAN_CYCLE,
}
