package io.github.pendenzlib.testing

import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.cycle.CycleEvent
import io.github.pendenzlib.cycle.FinishedCycle
import io.github.pendenzlib.listener.OperatorMove
import io.github.pendenzlib.listener.TaskListener
import java.time.Duration
import java.time.Instant

/**
 * Collects what a listener hears as text without the ids of the tasks, so that the events of two queues can be
 * compared. A run duration is real time and is left out.
 */
class ListenerEventRecorder : TaskListener<Long> {
    private val events = ArrayList<String>()

    /**
     * The events since the last call, sorted: a statement that changes several rows promises no order for them.
     */
    fun takeEvents(): List<String> = events.sorted().also { events.clear() }

    override fun onEnqueued(
        id: Long,
        taskType: String,
    ) = add("enqueued $taskType")

    override fun onClaimed(task: TaskContext<Long>) = add("claimed ${describe(task)}")

    override fun onSucceeded(
        task: TaskContext<Long>,
        runDuration: Duration,
    ) = add("succeeded ${describe(task)}")

    override fun onRetryScheduled(
        task: TaskContext<Long>,
        error: Throwable,
        nextAttemptTime: Instant,
    ) = add("retry ${describe(task)} at $nextAttemptTime: $error")

    override fun onRejected(
        task: TaskContext<Long>,
        reason: String,
    ) = add("rejected ${describe(task)}: $reason")

    override fun onFailed(
        task: TaskContext<Long>,
        error: Throwable,
    ) = add("failed ${describe(task)}: $error")

    override fun onReleased(task: TaskContext<Long>) = add("released ${describe(task)}")

    override fun onOutcomeDropped(task: TaskContext<Long>) = add("outcome dropped ${describe(task)}")

    override fun onExpiredLockNotRecorded(
        task: TaskContext<Long>,
        error: Throwable,
    ) = add("expired lock not recorded ${describe(task)}: $error")

    override fun onRetentionApplied(
        taskType: String,
        taskCount: Int,
    ) = add("retention $taskType: $taskCount")

    override fun onHeld(
        id: Long,
        taskType: String,
        reason: String,
    ) = add("held $taskType: $reason")

    override fun onOperatorMove(move: OperatorMove<Long>) =
        add(
            "${move.operation} ${move.taskType} ${move.fromStatus} to ${move.toStatus} " +
                "by ${move.actor}: ${move.reason}",
        )

    override fun onCycleStarted(event: CycleEvent<Long>) = add("cycle started: $event")

    override fun onCycleMoved(event: CycleEvent<Long>) = add("cycle moved: $event")

    override fun onCycleFinished(cycle: FinishedCycle<Long>) = add("cycle finished: $cycle")

    override fun onDeferred(
        task: TaskContext<Long>,
        runAt: Instant,
        reason: String,
    ) = add("deferred ${describe(task)} to $runAt: $reason")

    override fun onHandedOver(
        task: TaskContext<Long>,
        reason: String,
    ) = add("handed over ${describe(task)}: $reason")

    override fun onResourceBlocked(
        resource: String,
        blockedUntil: Instant,
        reason: String,
    ) = add("blocked $resource until $blockedUntil: $reason")

    private fun add(event: String) {
        events += event
    }

    private fun describe(task: TaskContext<Long>) =
        "${task.type} due ${task.dueAt}, attempt ${task.attempt}, lane ${task.lane}, resource ${task.resource}"
}
