package io.github.pendenzlib.testing

import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import kotlinx.serialization.Serializable

/**
 * One step of a random sequence, as plain values: the same step can be carried out on two queues, and a failure
 * message can print it. A step names an existing task or cycle by an index, which [RandomStepRunner] counts round
 * the rows that are there, so a sequence stays valid when a step is left out of it. A move whose `isAimed` is true
 * counts only the rows the operation can change; the others also meet rows it has to refuse.
 */
sealed interface RandomStep {
    data class ClockStep(
        val seconds: Long,
    ) : RandomStep

    /** One errand goes through `enqueue`, several go through `enqueueAll`. */
    data class EnqueueStep(
        val tasks: List<RandomTask>,
    ) : RandomStep

    data class TaskMoveStep(
        val operation: TaskOperationKind,
        val taskIndex: Int,
        val isAimed: Boolean,
    ) : RandomStep

    data class CycleStartStep(
        val taskType: String,
        val cycleId: Long,
        val errands: List<Errand>,
        val priority: Int,
        val resource: String?,
    ) : RandomStep

    data class CyclePlanStep(
        val taskType: String,
        val cycleId: Long,
        val errands: List<Errand>,
        val conditions: RandomCycleConditions,
        val isPaused: Boolean,
    ) : RandomStep

    data class CycleReplanStep(
        val cycleIndex: Int,
        val conditions: RandomCycleConditions,
    ) : RandomStep

    data class CycleMoveStep(
        val operation: CycleOperationKind,
        val cycleIndex: Int,
        val isAimed: Boolean,
    ) : RandomStep

    /** Pauses or resumes [taskType], or the whole queue when it is null. */
    data class PauseStep(
        val taskType: String?,
        val isPaused: Boolean,
    ) : RandomStep

    /** Sets the limit [name], or removes it when [maxRunning] is null. */
    data class LimitStep(
        val name: String,
        val maxRunning: Int?,
    ) : RandomStep

    /** Sets the rate [name] to [maxStarts] in [minutes], or removes it when [maxStarts] is null. */
    data class RateStep(
        val name: String,
        val maxStarts: Int?,
        val minutes: Long,
    ) : RandomStep

    /** Blocks the resource [name] for [seconds], or unblocks it when that is null. */
    data class BlockStep(
        val name: String,
        val seconds: Long?,
    ) : RandomStep

    /** Sets the recurrence of [taskType] to [minutes] after the end of its last cycle, or removes it when null. */
    data class RecurrenceStep(
        val taskType: String,
        val minutes: Long?,
    ) : RandomStep

    data object RunPendingStep : RandomStep

    data object MaintenanceStep : RandomStep
}

/** The payload of every random task: a [name] that is unique in its sequence, and what each run of it does. */
@Serializable
data class Errand(
    val name: String,
    val runs: List<ErrandRun> = emptyList(),
)

/** What one run of a handler does: first the [interruptions] in their order, then [outcome]. */
@Serializable
data class ErrandRun(
    val interruptions: List<RunInterruptionKind>,
    val outcome: RunOutcomeKind,
)

/** What happens to the queue while the handler of a task runs. */
enum class RunInterruptionKind {
    CANCEL_TASK,
    HOLD_TASK,
    RESTART_TASK,
    CANCEL_CYCLE,
    PAUSE_CYCLE,

    /** A second worker runs its maintenance and what is due. */
    RUN_SECOND_WORKER,

    /** The lock expires, and a second worker records that and runs what is due. */
    LOSE_LOCK,
}

/** How the handler of a task returns or what it throws. */
enum class RunOutcomeKind {
    SUCCEED,
    SUCCEED_WITH_FOLLOW_UP,
    SUCCEED_WITH_CYCLE,
    SUCCEED_WITH_REJECTED_RESULT,
    FAIL,
    RETRY_LATER,
    BLOCK_OWN_RESOURCE,
    BLOCK_OTHER_RESOURCE,
    HAND_OVER,
}

enum class TaskOperationKind { CANCEL, CANCEL_WITH_REASON, HOLD, RESUME, RESTART, COMPLETE }

enum class CycleOperationKind { PAUSE, RESUME, CANCEL, RESUME_HELD_TASKS }

/** A task to enqueue, with the options that differ between the tasks of a sequence. */
data class RandomTask(
    val taskType: String,
    val errand: Errand,
    val delaySeconds: Long?,
    val idempotencyKey: String?,
    val lane: String?,
    val priority: Int,
    val resource: String?,
)

/** When a planned cycle starts: null stands for a condition it does not have. */
data class RandomCycleConditions(
    val delaySeconds: Long?,
    val predecessorIndex: Int?,
    val awaitedPredecessorEnd: AwaitedPredecessorEnd?,
)
