package io.github.pendenzlib.listener

import io.github.pendenzlib.LockExpiredException
import io.github.pendenzlib.OutcomeNotRecordedException
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.cycle.CycleEvent
import io.github.pendenzlib.cycle.FinishedCycle
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

/**
 * Hooks for metrics and logs, and for a message when a cycle has
 * finished. Every method has an empty default, so a listener implements
 * only what it needs.
 *
 * An event means that a row changed, and it arrives once that change has
 * committed (ADR 0032). Events of a task's run come from the worker, after
 * the outcome is written. Enqueues, holds, operator moves and cycle
 * operations come from the caller once its transaction has committed;
 * inside a transaction the queue joined through its connection provider,
 * such as Spring's, after that transaction commits, and not at all when it
 * rolls back. The overloads that take a `Connection` cannot see the
 * caller's commit and report when they return, before it. What the pass
 * for cycles does, the end of a cycle among it, comes from the worker
 * that ran the pass or from the caller of `runMaintenance` (ADR 0068).
 *
 * Delivery is at most once: a process that dies right after a commit
 * loses its events. A listener must be quick, since the caller waits for
 * it; one that throws is logged and ignored, it never changes what
 * happens to the task.
 *
 * Register listeners with [Pendenz.Builder.listener].
 */
@Suppress("TooManyFunctions") // one method per event in a task's life, the events dictate the count
public interface TaskListener<ID : Any> {
    /**
     * [Pendenz.enqueue] stored the new task [id]. A repeat under a taken
     * idempotency key does not fire this, also when it replaced the waiting
     * task; [onHeld] fires when the rule of the type holds the replaced
     * task. Tasks of a cycle are reported by [onCycleStarted] instead.
     *
     * @param taskType the name of the task's type.
     */
    public fun onEnqueued(
        id: ID,
        taskType: String,
    ) {
    }

    /**
     * A worker claimed the task and is about to run its handler.
     *
     * @param task the claimed task with its attempt.
     */
    public fun onClaimed(task: TaskContext<ID>) {}

    /**
     * The handler returned and the row is `SUCCEEDED`.
     *
     * @param task the task whose handler returned.
     * @param runDuration how long the run took: the handler with its interceptors, the decoding of the payload and the
     *   validation of the result.
     */
    public fun onSucceeded(
        task: TaskContext<ID>,
        runDuration: Duration,
    ) {
    }

    /**
     * The handler threw and the retry policy scheduled another attempt at [nextAttemptTime]. Also fires when
     * the task's lock expired because its worker died; [error] is then a [LockExpiredException] (ADR 0026).
     * And when a handler ended without failing but its outcome could not be written; [error] is then an
     * [OutcomeNotRecordedException] (ADR 0048). And when a large payload could not be read, before the handler;
     * [error] is then what the read threw.
     *
     * @param task the task with the attempt that failed.
     */
    public fun onRetryScheduled(
        task: TaskContext<ID>,
        error: Throwable,
        nextAttemptTime: Instant,
    ) {
    }

    /**
     * The handler returned, but the validator refused the result; the row
     * is `FAILED` and keeps the result (ADR 0020, ADR 0053).
     *
     * @param task the task whose result was refused.
     * @param reason the reason the validator gave, stored as the status reason.
     */
    public fun onRejected(
        task: TaskContext<ID>,
        reason: String,
    ) {
    }

    /**
     * The handler threw and the row is `FAILED`: attempts exhausted, or the failure is not retryable.
     * Also fires for an expired lock, with a [LockExpiredException] as [error] (ADR 0026), and for an
     * outcome that could not be written, with an [OutcomeNotRecordedException] (ADR 0048), and for a large
     * payload that could not be read, with what the read threw.
     *
     * @param task the task with its last attempt.
     */
    public fun onFailed(
        task: TaskContext<ID>,
        error: Throwable,
    ) {
    }

    /**
     * The worker stopped and gave the task back as `PENDING` (ADR 0005):
     * while its handler ran, or right after claiming it, before it started.
     *
     * @param task the task that was given back; its attempt stays counted.
     */
    public fun onReleased(task: TaskContext<ID>) {}

    /**
     * The row had been changed since the claim, by the cancel of an operator for example, so the run left no
     * outcome. The handler has finished, or it never ran, because the change was found while a large payload was
     * read ([io.github.pendenzlib.store.ClaimedTask.isPayloadLeftOut]).
     *
     * Also called when the outcome is in the row, but its commit looked like a failure to the worker: the
     * connection broke before the answer, or a timeout of the connection provider threw after the commit. The
     * row then holds the outcome of this run.
     *
     * @param task the task as it was claimed.
     */
    public fun onOutcomeDropped(task: TaskContext<ID>) {}

    /**
     * The lock of [task] expired, and the failed attempt could not be written:
     * [error] is what the store threw, and its message can quote values of
     * the row, as a database does for a violated constraint. The row stays
     * `RUNNING`, keeps the slot of its resource and holds its schedule; the
     * worker tries again after one lock timeout and reports each time it
     * fails (ADR 0049).
     */
    public fun onExpiredLockNotRecorded(
        task: TaskContext<ID>,
        error: Throwable,
    ) {
    }

    /** A maintenance sweep removed or archived [taskCount] finished tasks of [taskType] (ADR 0011). */
    public fun onRetentionApplied(
        taskType: String,
        taskCount: Int,
    ) {
    }

    /**
     * The rule of the type held the task with [reason] when it was enqueued, or when a repeat enqueue replaced
     * it; it is ON_HOLD until an operator resumes it (ADR 0054). Not for a repeat that changed nothing, and not for
     * tasks of a cycle, which [onCycleStarted] counts. A hold by an operator arrives as [onOperatorMove], one by
     * the handler as [onHandedOver].
     *
     * @param id the held task.
     * @param taskType the name of the task's type.
     */
    public fun onHeld(
        id: ID,
        taskType: String,
        reason: String,
    ) {
    }

    /**
     * An operator restarted, completed, held, resumed or cancelled a task; see [OperatorMove].
     *
     * @param move the task, the operation, the status before and after, and who asked for it.
     */
    public fun onOperatorMove(move: OperatorMove<ID>) {}

    /**
     * A cycle was started with [CycleEvent.taskCount] tasks, [CycleEvent.heldTaskCount] of them held by the rule of
     * their type: by `cycles.start`, or by the pass for cycles, which reports PLANNED as the status the cycle
     * left (ADR 0057).
     *
     * @param event the cycle with its type and actor, and the status it left and reached.
     */
    public fun onCycleStarted(event: CycleEvent<ID>) {}

    /**
     * A cycle was paused, resumed or cancelled, together with [CycleEvent.taskCount] of its tasks; or
     * [CycleEvent.taskCount] held tasks of it were resumed at once ([QueueOperation.RESUME_HELD]), which is not
     * reported when there were none; or a cycle was planned ([QueueOperation.PLAN_CYCLE]) or its plan changed
     * ([QueueOperation.REPLAN_CYCLE]), both without tasks (ADR 0057). A start of a type with a rule of `cycleAfter`
     * reports the plan of each successor here, after [onCycleStarted]; the pass that calls a successor off
     * behind a cancelled cycle reports [QueueOperation.CANCEL_CYCLE] for it (ADR 0067).
     *
     * @param event the cycle, the operation, the status it left and reached, and who asked for it.
     */
    public fun onCycleMoved(event: CycleEvent<ID>) {}

    /**
     * The pass for cycles marked a cycle FINISHED: every task of it is finished, [FinishedCycle.failedTaskCount] of
     * them as FAILED (ADR 0068). Reported once per end, after the commit of the finish and before the same pass
     * starts a cycle that waited for this one; a cycle that a restart reopened is reported again when it has
     * finished again. A cancel is not reported here but as [onCycleMoved], and `runPending` runs no pass and
     * reports no end. Like every event it can be lost when the process ends between the commit and the call;
     * work that has to follow a cycle is a cycle planned behind it.
     *
     * @param cycle the cycle, its type and the time of its end.
     */
    public fun onCycleFinished(cycle: FinishedCycle<ID>) {}

    /**
     * The handler reported that [task] cannot run yet, and the attempt does not count (ADR 0035). The task waits
     * in `SCHEDULED` until [runAt], the time the handler gave. When the handler reported the task's own resource
     * and [onResourceBlocked] came before, it waits in `PENDING` behind the block instead, and runs earlier than
     * [runAt] when the block is lifted (ADR 0078).
     *
     * @param reason the reason the handler gave, stored as the status reason.
     */
    public fun onDeferred(
        task: TaskContext<ID>,
        runAt: Instant,
        reason: String,
    ) {
    }

    /** The handler handed [task] over to an operator: it is `ON_HOLD` with [reason] (ADR 0035, ADR 0054). */
    public fun onHandedOver(
        task: TaskContext<ID>,
        reason: String,
    ) {
    }

    /**
     * No task of [resource], an exact name or a `LIKE` pattern, is claimed
     * before [blockedUntil]: a handler reported it unavailable, or an operator
     * blocked it through the API (ADR 0035). A report that did not extend an
     * existing, longer block is reported too, with the time it asked for.
     * [resource] is the name of the row: for a report of a handler, `%`, `_`
     * and a backslash are escaped, `shop\_1` for the resource `shop_1` (ADR 0077).
     *
     * @param reason why, as the handler or the operator gave it.
     */
    public fun onResourceBlocked(
        resource: String,
        blockedUntil: Instant,
        reason: String,
    ) {
    }
}

/**
 * Fans out to every registered listener and shields the worker from their exceptions.
 *
 * @param listeners the listeners of the builder, called in this order; empty when none is registered.
 */
@Suppress("TooManyFunctions") // one method per event, the interface dictates the count
internal class CompositeTaskListener<ID : Any>(
    private val listeners: List<TaskListener<ID>>,
) : TaskListener<ID> {
    private val log = LoggerFactory.getLogger(TaskListener::class.java)

    override fun onEnqueued(
        id: ID,
        taskType: String,
    ) = notifyEach { it.onEnqueued(id, taskType) }

    override fun onClaimed(task: TaskContext<ID>) = notifyEach { it.onClaimed(task) }

    override fun onSucceeded(
        task: TaskContext<ID>,
        runDuration: Duration,
    ) = notifyEach { it.onSucceeded(task, runDuration) }

    override fun onRetryScheduled(
        task: TaskContext<ID>,
        error: Throwable,
        nextAttemptTime: Instant,
    ) = notifyEach { it.onRetryScheduled(task, error, nextAttemptTime) }

    override fun onFailed(
        task: TaskContext<ID>,
        error: Throwable,
    ) = notifyEach { it.onFailed(task, error) }

    override fun onRejected(
        task: TaskContext<ID>,
        reason: String,
    ) = notifyEach { it.onRejected(task, reason) }

    override fun onReleased(task: TaskContext<ID>) = notifyEach { it.onReleased(task) }

    override fun onOutcomeDropped(task: TaskContext<ID>) = notifyEach { it.onOutcomeDropped(task) }

    override fun onExpiredLockNotRecorded(
        task: TaskContext<ID>,
        error: Throwable,
    ) = notifyEach { it.onExpiredLockNotRecorded(task, error) }

    override fun onRetentionApplied(
        taskType: String,
        taskCount: Int,
    ) = notifyEach { it.onRetentionApplied(taskType, taskCount) }

    override fun onHeld(
        id: ID,
        taskType: String,
        reason: String,
    ) = notifyEach { it.onHeld(id, taskType, reason) }

    override fun onOperatorMove(move: OperatorMove<ID>) = notifyEach { it.onOperatorMove(move) }

    override fun onCycleStarted(event: CycleEvent<ID>) = notifyEach { it.onCycleStarted(event) }

    override fun onCycleMoved(event: CycleEvent<ID>) = notifyEach { it.onCycleMoved(event) }

    override fun onCycleFinished(cycle: FinishedCycle<ID>) = notifyEach { it.onCycleFinished(cycle) }

    override fun onDeferred(
        task: TaskContext<ID>,
        runAt: Instant,
        reason: String,
    ) = notifyEach { it.onDeferred(task, runAt, reason) }

    override fun onHandedOver(
        task: TaskContext<ID>,
        reason: String,
    ) = notifyEach { it.onHandedOver(task, reason) }

    override fun onResourceBlocked(
        resource: String,
        blockedUntil: Instant,
        reason: String,
    ) = notifyEach { it.onResourceBlocked(resource, blockedUntil, reason) }

    // A listener must never take the worker down, whatever it throws.
    @Suppress("TooGenericExceptionCaught")
    private inline fun notifyEach(notify: (TaskListener<ID>) -> Unit) {
        listeners.forEach { listener ->
            try {
                notify(listener)
            } catch (e: Exception) {
                log.error("listener {} threw and was ignored", listener::class.simpleName, e)
            }
        }
    }
}
