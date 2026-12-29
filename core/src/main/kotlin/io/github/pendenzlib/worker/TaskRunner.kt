package io.github.pendenzlib.worker

import io.github.pendenzlib.HandlerDecisionMapper
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.TaskResultVerdict
import io.github.pendenzlib.ValidatedTaskResult
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.payload.UnsupportedPayloadVersionException
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.TaskRunOutcome
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.TimeLimitedTaskStore
import io.github.pendenzlib.toContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration

/**
 * Runs one claimed task: the handler with a heartbeat beside it, then records
 * the outcome. Shared by the polling [Worker] and by [Pendenz.runPending].
 *
 * @param workerId the owner of the locks that the heartbeat extends.
 * @param storeWithoutTimeLimit the store of the queue as the builder has it; everything but the write of an outcome
 *   that starts a cycle runs with the time limit of the options.
 * @param taskRegistry finds the handler, the interceptors and the retry policy.
 * @param clock gives the time of a run and of the lock's next expiry.
 * @param workerOptions gives the heartbeat interval, the lock timeout and the default of the execution timeout.
 * @param taskListener hears of every outcome, after the commit.
 */
internal class TaskRunner<ID : Any>(
    private val workerId: String,
    storeWithoutTimeLimit: TaskStore<ID>,
    private val taskRegistry: TaskRegistry<ID>,
    private val clock: Clock,
    private val workerOptions: WorkerOptions,
    private val taskListener: TaskListener<ID>,
) {
    private val taskStore = TimeLimitedTaskStore.of(storeWithoutTimeLimit, workerOptions)
    private val log = LoggerFactory.getLogger(TaskRunner::class.java)
    private val cancelledTaskLockExtender = CancelledTaskLockExtender(workerId, taskStore, clock, workerOptions)
    private val decisionMapper = HandlerDecisionMapper<ID>(taskStore, clock)
    private val lockWaitRetryRunner = LockWaitRetryRunner(workerId)
    private val leftOutPayloadReader = LeftOutPayloadReader(workerId, taskStore, workerOptions)
    private val outcomeWriter = OutcomeWriter(workerId, storeWithoutTimeLimit, taskRegistry, clock, workerOptions)

    /**
     * Runs [task]; a failure to record its outcome is logged, whatever was thrown, and the caller goes on.
     * [fromTable] is the timeout the poll read for the type of the task when it claimed it, which wins over
     * those in code (ADR 0060).
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun runAndLogFailure(
        task: ClaimedTask<ID>,
        fromTable: Duration? = null,
    ) {
        try {
            runWithHeartbeat(task, fromTable)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Throwable) {
            log.error("worker {} could not record the outcome of task {}", workerId, task.id, exception)
        }
    }

    /**
     * Runs the handler with a heartbeat beside it. If the heartbeat finds that
     * the row moved on without us, for example because an operator cancelled
     * the task with SQL, the handler is cancelled and its outcome dropped. If
     * the worker itself is being stopped, the handler is cancelled and the task
     * released for another worker. Anything else the handler throws, an
     * [Error] included, is a failed attempt for the retry policy (ADR 0026).
     * A payload the claim left out is read first, beside the heartbeat; the
     * execution timeout begins after it (ADR 0085).
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun runWithHeartbeat(
        task: ClaimedTask<ID>,
        fromTable: Duration?,
    ) = supervisorScope {
        val timeout = fromTable ?: taskRegistry.resolveExecutionTimeout(task.type, workerOptions.executionTimeout)
        val run = HandlerRun(task, timeout, taskRegistry, clock, taskStore.cycles, leftOutPayloadReader)
        val handler = async { run.run() }
        val heartbeat = startHeartbeat(task, handler)
        val endedRun =
            try {
                handler.await()?.let { evaluateResult(task, it, run.taskContext) }
            } catch (exception: TimeoutCancellationException) {
                run.validatedResult?.let { evaluateResult(task, it, run.taskContext) }
                    ?: evaluateFailure(task, run.taskContext, exception)
            } catch (exception: UnsupportedPayloadVersionException) {
                log.error("task {} cannot run on worker {}: {}", task.id, workerId, exception.message)
                EndedRun(
                    TaskRunOutcome.Failed(
                        taskRegistry.formatLastError(run.taskContext, exception),
                        run.taskContext.provenance,
                    ),
                    exception,
                )
            } catch (exception: CancellationException) {
                // Being cancelled makes await() return before the handler has ended. A blocking handler
                // cannot be interrupted, so wait for it; what it produced meanwhile is recorded, not lost.
                withContext(NonCancellable) { handler.join() }
                heartbeat.cancel()
                val done = run.validatedResult
                when {
                    heartbeat.isTaskTakenAway -> {
                        releaseLockOfLostTask(task, run.taskContext)
                        return@supervisorScope
                    }

                    done != null -> {
                        evaluateResult(task, done, run.taskContext)
                    }

                    // The handler threw a CancellationException of another scope: a failure of its own, not ours.
                    currentCoroutineContext().isActive -> {
                        evaluateFailure(task, run.taskContext, exception)
                    }

                    else -> {
                        release(task)
                        throw exception
                    }
                }
            } catch (exception: Throwable) {
                evaluateFailure(task, run.taskContext, exception)
            }
        if (endedRun == null) {
            log.warn("task {} moved on before worker {} read its payload, not running it", task.id, workerId)
            heartbeat.cancel()
            releaseLockOfLostTask(task, run.taskContext)
            return@supervisorScope
        }
        // The heartbeat keeps the lock while the outcome is written, so a retried write still finds the row ours
        heartbeat.isRecordingOutcome = true
        try {
            recordOutcome(task, run, endedRun)
        } finally {
            heartbeat.cancel()
        }
    }

    /** The row moved on without us: gives up the lock a cancelled task keeps, and tells the listener. */
    private suspend fun releaseLockOfLostTask(
        task: ClaimedTask<ID>,
        context: TaskContext<ID>,
    ) {
        cancelledTaskLockExtender.releaseLock(task)
        taskListener.onOutcomeDropped(context)
    }

    /**
     * Refreshes the lock beside the handler, on a dispatcher of its own: a
     * handler that blocks the worker's thread must not keep its own lock
     * from being renewed (ADR 0005, amended). A heartbeat that fails, say
     * because the pool is briefly exhausted, is logged and tried again at
     * the next interval; it must not stop, or the lock would go stale and
     * another worker would run the task a second time. A heartbeat that
     * finds the row moved on cancels the handler. If an operator cancelled
     * the task, it goes on renewing the lock until the handler has returned,
     * so the task's resource slot stays taken while the handler may still
     * be talking to the resource (ADR 0031).
     */
    private fun CoroutineScope.startHeartbeat(
        task: ClaimedTask<ID>,
        handler: Job,
    ): HeartbeatState {
        val state = HeartbeatState()
        state.heartbeatJob =
            launch(HEARTBEAT_DISPATCHER) {
                var stillOurs = true
                while (isActive && stillOurs) {
                    delay(workerOptions.heartbeatInterval.toMillis())
                    stillOurs = refreshLock(task)
                }
                // Once the outcome is being written, the row moving on is that write's own doing
                if (!stillOurs && !state.isRecordingOutcome) {
                    log.warn("task {} moved on without worker {}, cancelling its handler", task.id, workerId)
                    state.isTaskTakenAway = true
                    handler.cancel()
                    cancelledTaskLockExtender.extendWhileRunning(task, handler)
                }
            }
        return state
    }

    /** False only when the row moved on without us; a refresh that fails is logged and counts as still ours. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun refreshLock(task: ClaimedTask<ID>): Boolean =
        try {
            taskStore.runInTransaction {
                taskStore.extendLock(
                    it,
                    task.id,
                    task.version,
                    clock.instant().plus(workerOptions.lockTimeout),
                )
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            log.warn("worker {} could not refresh the lock of task {}, trying again", workerId, task.id, exception)
            true
        }

    /** The heartbeat's job and whether it found the row taken away. */
    private class HeartbeatState {
        lateinit var heartbeatJob: Job

        @Volatile
        var isTaskTakenAway: Boolean = false

        @Volatile
        var isRecordingOutcome: Boolean = false

        fun cancel() = heartbeatJob.cancel()
    }

    /**
     * Recording an outcome must not be lost to a cancellation that arrives
     * at the same moment. What is written, and what happens when the write
     * fails, is the [OutcomeWriter]'s business.
     */
    private suspend fun recordOutcome(
        task: ClaimedTask<ID>,
        run: HandlerRun<ID>,
        endedRun: EndedRun,
    ) {
        val context = run.taskContext
        val recordedOutcome = withContext(NonCancellable) { outcomeWriter.write(task, context, endedRun) }
        if (recordedOutcome == null) {
            log.warn(
                "task {} was changed while running, dropping outcome {}",
                task.id,
                endedRun.outcome::class.simpleName,
            )
            releaseLockOfLostTask(task, context)
            return
        }
        recordedOutcome.reportTo(taskListener)
        reportOutcome(context, recordedOutcome.endedRun, Duration.between(run.startedAt, recordedOutcome.recordedAt))
    }

    /** Tells the listener how the run ended, once the outcome is written. */
    private fun reportOutcome(
        context: TaskContext<ID>,
        endedRun: EndedRun,
        duration: Duration,
    ) {
        endedRun.resourceBlock?.let { taskListener.onResourceBlocked(it.name, it.blockedUntil, it.reason) }
        when (val outcome = endedRun.outcome) {
            is TaskRunOutcome.Succeeded -> {
                taskListener.onSucceeded(context, duration)
            }

            is TaskRunOutcome.Rejected -> {
                taskListener.onRejected(context, outcome.reason)
            }

            is TaskRunOutcome.Retry -> {
                taskListener.onRetryScheduled(context, endedRun.cause!!, outcome.runAt)
            }

            is TaskRunOutcome.Failed -> {
                taskListener.onFailed(context, endedRun.cause!!)
            }

            is TaskRunOutcome.Deferred -> {
                taskListener.onDeferred(context, outcome.runAt, endedRun.reason!!)
            }

            // Behind its block, the task waits for the time the handler gave the block (ADR 0078)
            is TaskRunOutcome.Blocked -> {
                taskListener.onDeferred(
                    context,
                    endedRun.resourceBlock!!.blockedUntil,
                    endedRun.reason!!,
                )
            }

            is TaskRunOutcome.HandedOver -> {
                taskListener.onHandedOver(context, outcome.reason)
            }
        }
    }

    /**
     * The handler returned: accepted results succeed, refused ones are
     * FAILED with the result kept and without a retry. A result that is not JSON cannot be stored
     * and fails the attempt here, instead of failing the write later.
     */
    private fun evaluateResult(
        task: ClaimedTask<ID>,
        validatedResult: ValidatedTaskResult,
        context: TaskContext<ID>,
    ): EndedRun {
        val result = validatedResult.result
        if (result != null && runCatching { Json.parseToJsonElement(result) }.isFailure) {
            return evaluateFailure(
                task,
                context,
                IllegalStateException("the result of task type '${task.type}' is not JSON"),
            )
        }
        return when (val verdict = validatedResult.verdict) {
            TaskResultVerdict.Accept -> {
                EndedRun(TaskRunOutcome.Succeeded(result, context.provenance), null)
            }

            is TaskResultVerdict.Reject -> {
                EndedRun(
                    TaskRunOutcome.Rejected(result, verdict.reason, context.provenance),
                    null,
                )
            }
        }
    }

    private suspend fun release(task: ClaimedTask<ID>) {
        log.info("worker {} stopping, releasing task {} for another worker", workerId, task.id)
        val isReleased =
            withContext(NonCancellable) {
                lockWaitRetryRunner.runWithRetries("release task ${task.id}") {
                    taskStore.runInTransaction { taskStore.releaseClaim(it, task.id, task.version) }
                }
            }
        if (isReleased) {
            taskListener.onReleased(task.toContext())
        } else {
            log.warn("task {} was changed while running, not released", task.id)
            // Cancelled since the last heartbeat: the handler has ended with the worker, and no heartbeat
            // will come to give up the lock the row kept for it (ADR 0031). Any other row is left alone.
            cancelledTaskLockExtender.releaseLock(task)
        }
    }

    /**
     * The handler threw [cause]. A decision in it or its causes is recorded
     * as such (ADR 0035); anything else is a failed attempt, and the retry
     * policy decides between another attempt and FAILED.
     */
    private fun evaluateFailure(
        task: ClaimedTask<ID>,
        context: TaskContext<ID>,
        cause: Throwable,
    ): EndedRun {
        decisionMapper.resolveOutcome(task, context, cause)?.let {
            return EndedRun(it.outcome, cause, it.resourceBlock, it.reason)
        }
        val error = taskRegistry.formatLastError(context, cause)
        val nextAttemptTime = taskRegistry.calculateNextAttemptTime(task, clock.instant(), cause)
        log.debug("task {} attempt {} failed: {}", task.id, task.attempt, error)
        val provenance = context.provenance
        val outcome =
            if (nextAttemptTime ==
                null
            ) {
                TaskRunOutcome.Failed(error, provenance)
            } else {
                TaskRunOutcome.Retry(nextAttemptTime, error, provenance)
            }
        return EndedRun(outcome, cause)
    }
}

/**
 * The lock of a task an operator cancelled while this worker ran it: held
 * while the handler has not returned, so the task's resource slot stays
 * taken, and given up once it has (ADR 0031).
 *
 * @param workerId the owner of the lock; a lock of another worker is not touched.
 * @param taskStore extends and clears the lock.
 * @param clock gives the time the lock is extended from.
 * @param workerOptions gives the heartbeat interval and the lock timeout.
 */
private class CancelledTaskLockExtender<ID : Any>(
    private val workerId: String,
    private val taskStore: TaskStore<ID>,
    private val clock: Clock,
    private val workerOptions: WorkerOptions,
) {
    private val log = LoggerFactory.getLogger(TaskRunner::class.java)

    /** Keeps the lock of a cancelled task alive while [handler] has not returned; stops when the row is not ours. */
    suspend fun extendWhileRunning(
        task: ClaimedTask<ID>,
        handler: Job,
    ) {
        // A cancelled job stops being active at once; a handler that ignores the cancel completes only on return
        while (currentCoroutineContext().isActive && !handler.isCompleted && extendLock(task)) {
            delay(workerOptions.heartbeatInterval.toMillis())
        }
    }

    /** False only when the row is not a cancelled task of ours; a hold that fails is logged and tried again. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun extendLock(task: ClaimedTask<ID>): Boolean =
        try {
            taskStore.runInTransaction {
                taskStore.extendCancelledTaskLock(
                    it,
                    task.id,
                    workerId,
                    clock.instant().plus(workerOptions.lockTimeout),
                )
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            log.warn(
                "worker {} could not hold the lock of cancelled task {}, trying again",
                workerId,
                task.id,
                exception,
            )
            true
        }

    /**
     * Gives up the lock a cancelled task kept while its handler ran (ADR
     * 0031). A row that is not a cancelled task of ours is left alone; a
     * failure is logged, and the lock then expires by itself.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun releaseLock(task: ClaimedTask<ID>) {
        try {
            withContext(
                NonCancellable,
            ) { taskStore.runInTransaction { taskStore.unlockCancelled(it, task.id, workerId) } }
        } catch (exception: Exception) {
            log.warn("worker {} could not release the lock of cancelled task {}", workerId, task.id, exception)
        }
    }
}

/**
 * Where heartbeats run: a few threads of the IO pool kept for them, so a
 * handler blocking the worker's dispatcher cannot starve its own lock.
 * The connection provider moves the write elsewhere; the default one has threads of its own as well.
 */
private const val HEARTBEAT_THREAD_COUNT = 8
private val HEARTBEAT_DISPATCHER = Dispatchers.IO.limitedParallelism(HEARTBEAT_THREAD_COUNT)
