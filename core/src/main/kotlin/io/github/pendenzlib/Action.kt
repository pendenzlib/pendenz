package io.github.pendenzlib

/**
 * The operations on a task or a cycle that are reported with their actor:
 * [OperatorMove.action] and [CycleEvent.action] name one of them. Who may
 * do which is decided by the application before it calls (ADR 0052).
 */
public enum class Action {
    RESTART,
    COMPLETE,
    QUARANTINE,
    CANCEL,
    START_CYCLE,
    APPROVE_CYCLE,
    PAUSE_CYCLE,
    RESUME_CYCLE,
    CANCEL_CYCLE,
}
