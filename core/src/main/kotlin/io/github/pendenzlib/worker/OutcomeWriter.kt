package io.github.pendenzlib.worker

import io.github.pendenzlib.OutcomeNotRecordedException
import io.github.pendenzlib.RefusedWriteDetector
import io.github.pendenzlib.RequestedResourceBlock
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.cycle.CycleStarter
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schedule.InsertedScheduleOccurrence
import io.github.pendenzlib.schedule.ScheduleOccurrencePlanner
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.InsertedTask
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.TaskRunOutcome
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.TimeLimitedTaskStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant

/**
 * How a run ended: the outcome to record, what the handler threw if it
 * threw, the block it asked for, and the reason it gave for a deferral.
 *
 * @property outcome what is recorded for the run.
 * @property cause what the handler or the decoding of the payload threw, or what the queue found wrong with the result
 *   or with the write of the outcome; null when the handler returned and its result was recorded, also as rejected by
 *   the validator.
 * @property resourceBlock the block written in the same transaction; null when none is written, for example because the
 *   handler asked for none, the queue has no resource blocks, or the outcome of the handler could not be recorded.
 * @property reason the handler's words for a deferral, for the listener; null for any other end.
 */
internal class EndedRun(
    val outcome: TaskRunOutcome,
    val cause: Throwable?,
    val resourceBlock: RequestedResourceBlock? = null,
    val reason: String? = null,
)

/**
 * What was written for a run: how it ended as far as the row says, when,
 * and the events of what was written with it, in their order.
 *
 * @property endedRun the run as it was recorded, which differs from how the handler ended when its outcome could not be
 *   written.
 * @property recordedAt the time the row was finished or deferred at.
 * @param listenerCalls the calls for the follow-ups, the cycles and the occurrence written with the outcome, in their
 *   order. A follow-up adds one when it was inserted, and one when the rule of its type holds it, as a new task or as
 *   the replacement of a waiting one.
 */
internal class RecordedRunOutcome<ID : Any>(
    val endedRun: EndedRun,
    val recordedAt: Instant,
    private val listenerCalls: List<(TaskListener<ID>) -> Unit>,
) {
    /** Reports the follow-ups, cycles and the occurrence written with the outcome. */
    fun reportTo(listener: TaskListener<ID>) = listenerCalls.forEach { it(listener) }
}

/**
 * Writes the outcome of a run. A successful outcome takes the handler's
 * follow-ups with it, in the same transaction (ADR 0019), and the cycles
 * it started (ADR 0047); a final outcome of an occurrence takes its
 * schedule's next one (ADR 0033); a resource the handler reported
 * unavailable is blocked with it (ADR 0035). A write that still fails
 * after its repeats is followed by a second one of the row alone, so
 * that the task leaves RUNNING with the cause instead of waiting for its
 * lock to expire (ADR 0048). When the write of the row alone is refused too, the row is
 * written a last time without the provenance of the handler.
 *
 * @param workerId names the worker in the log.
 * @param storeWithoutTimeLimit the store of the queue as the builder has it; an outcome that starts a cycle runs in it
 *   without a time limit, since a query of the application may run there (ADR 0084).
 * @param taskRegistry the retry policies, the formatter of the error text and the schedules.
 * @param clock gives the time an outcome is stamped with.
 * @param workerOptions gives the time limit, and how long a refused write is repeated where the task type does not say.
 */
internal class OutcomeWriter<ID : Any>(
    private val workerId: String,
    private val storeWithoutTimeLimit: TaskStore<ID>,
    private val taskRegistry: TaskRegistry<ID>,
    private val clock: Clock,
    private val workerOptions: WorkerOptions,
) {
    private val taskStore = TimeLimitedTaskStore.of(storeWithoutTimeLimit, workerOptions)
    private val log = LoggerFactory.getLogger(OutcomeWriter::class.java)
    private val lockWaitRetryRunner = LockWaitRetryRunner(workerId)
    private val occurrencePlanner = ScheduleOccurrencePlanner(taskStore, taskRegistry.schedules)
    private val cycleStarter = taskStore.cycles?.let { CycleStarter(taskStore, it, taskRegistry.cycleSuccessors) }

    /**
     * Writes how [task]'s run [endedRun] and returns what was written, or
     * null when the row moved on meanwhile, for example by an operator's
     * SQL. A failure of the last write propagates, and the lock expires.
     */
    @Suppress("TooGenericExceptionCaught") // whatever the store throws, the attempt must still get an outcome
    suspend fun write(
        task: ClaimedTask<ID>,
        context: TaskContext<ID>,
        endedRun: EndedRun,
    ): RecordedRunOutcome<ID>? {
        val now = clock.instant()
        return try {
            writeWithRetries(task) { tryWrite(task, context, endedRun, now) }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            writeRowWithoutFollowUps(task, context, endedRun, exception)
        }
    }

    /**
     * One try of the write, repeated by [writeWithRetries]. A table may refuse the row of a task that is to
     * wait `PENDING` behind its block, by a rule such as one `PENDING` row per customer. When the database
     * answers with an error, the task is deferred to the time of the block at once, in one transaction with
     * the block, so that the block does not wait for the repeats (ADR 0078).
     */
    @Suppress("TooGenericExceptionCaught") // a store may wrap the answer in an exception of its own
    private suspend fun tryWrite(
        task: ClaimedTask<ID>,
        context: TaskContext<ID>,
        endedRun: EndedRun,
        now: Instant,
    ): RecordedRunOutcome<ID>? {
        val deferral =
            createDeferralUntilBlockEnd(endedRun) ?: return writeInOneTransaction(task, context, endedRun, now)
        return try {
            writeInOneTransaction(task, context, endedRun, now)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            if (!RefusedWriteDetector.isRowError(exception)) throw exception
            // Null when an operator changed the row meanwhile: nothing was deferred then
            val recordedOutcome = writeInOneTransaction(task, context, deferral, now) ?: return null
            log.warn(
                "worker {} could not record task {} as PENDING behind the block of its resource, it is deferred to " +
                    "the time of the block",
                workerId,
                task.id,
                exception,
            )
            recordedOutcome
        }
    }

    /**
     * What the listener hears of the follow-ups. One whose idempotency key was taken stored no row and reports
     * no enqueue (ADR 0032); one that replaced a waiting task may be held by the rule of its type (ADR 0044,
     * ADR 0054).
     */
    private fun createFollowUpEvents(
        followUps: List<NewTask<ID>>,
        insertedTasks: List<InsertedTask<ID>>,
    ): List<(TaskListener<ID>) -> Unit> =
        buildList {
            followUps.zip(insertedTasks).forEach { (followUp, stored) ->
                if (stored.isNew) add { it.onEnqueued(stored.id, followUp.type) }
                val reason = followUp.statusReason
                if ((stored.isNew || stored.isReplacement) && reason != null) {
                    add { it.onHeld(stored.id, followUp.type, reason) }
                }
            }
        }

    /** The outcome and everything that belongs to it, in one transaction; null when the row is not ours any more. */
    private suspend fun writeInOneTransaction(
        task: ClaimedTask<ID>,
        context: TaskContext<ID>,
        endedRun: EndedRun,
        now: Instant,
    ): RecordedRunOutcome<ID>? {
        val outcome = endedRun.outcome
        val followUps = if (outcome is TaskRunOutcome.Succeeded) context.followUps else emptyList()
        val cycleStarts = if (outcome is TaskRunOutcome.Succeeded) context.cycleStarts else emptyList()
        // The query of a cycle is the application's, and how long it takes is not for the worker to judge (ADR 0084)
        val outcomeStore = if (cycleStarts.isEmpty()) taskStore else storeWithoutTimeLimit
        return outcomeStore.runInTransaction { transaction ->
            if (!taskStore.finish(transaction, task.id, task.version, outcome, now)) return@runInTransaction null
            val listenerCalls = ArrayList<(TaskListener<ID>) -> Unit>()
            listenerCalls += createFollowUpEvents(followUps, taskStore.insertAll(transaction, followUps))
            // The handler could only collect a start with cycles enabled, so the starter exists
            cycleStarts.forEach { start ->
                val startResult = cycleStarter!!.start(transaction, start, now)
                listenerCalls += { startResult.report(it) }
            }
            // A task that waits for its next run or is held is still open: its series gets no occurrence
            if (isFinalOutcome(outcome)) {
                val nextOccurrence =
                    occurrencePlanner.ensureOpenOccurrenceAfterOutcome(
                        transaction,
                        task.createdBy,
                        task.type,
                        now,
                    )
                if (nextOccurrence != null) listenerCalls += { nextOccurrence.report(it) }
            }
            endedRun.resourceBlock?.let {
                taskStore.resourceBlocks?.block(
                    transaction,
                    it.name,
                    it.blockedUntil,
                    it.reason,
                    now,
                )
            }
            RecordedRunOutcome(endedRun, now, listenerCalls)
        }
    }

    /**
     * Runs [write], and runs it again after a pause when it fails, as long as
     * half the lock timeout has not passed: the work is done, and losing the
     * outcome to a brief database hiccup would let the lock expire and the
     * work run once more. A write the database refuses is repeated only while
     * its pauses fit into the type's or the worker's `refusedWriteRetryPeriod`,
     * since waiting does not change a refusal. Past that point the failure
     * propagates. A write that waited for a lock for too long is repeated
     * until the lock is released, by [LockWaitRetryRunner], and the time of
     * these waits does not count towards half the lock timeout: the failure
     * that follows them gets its repeats as well (ADR 0084).
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> writeWithRetries(
        task: ClaimedTask<ID>,
        write: suspend () -> T,
    ): T {
        var giveUpAt = System.nanoTime() + workerOptions.lockTimeout.toNanos() / 2
        val refusedRetry =
            taskRegistry
                .resolveRefusedWriteRetryPeriod(
                    task.type,
                    workerOptions.refusedWriteRetryPeriod,
                ).toMillis()
        var paused = 0L
        var pause = LockWaitRetryRunner.FIRST_PAUSE_MILLIS
        while (true) {
            try {
                return lockWaitRetryRunner.runWithRetries(
                    "record the outcome of task ${task.id}",
                    onWaited = { giveUpAt += it },
                    write,
                )
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                val outOfTime = System.nanoTime() + pause * NANOS_PER_MILLI > giveUpAt
                val refusedLongEnough = RefusedWriteDetector.isRefused(exception) && paused + pause > refusedRetry
                if (outOfTime || refusedLongEnough) throw exception
                log.warn(
                    "worker {} could not record the outcome of task {}, again in {} ms",
                    workerId,
                    task.id,
                    pause,
                    exception,
                )
                delay(pause)
                paused += pause
                pause = (pause * 2).coerceAtMost(LockWaitRetryRunner.MAX_PAUSE_MILLIS)
            }
        }
    }

    /**
     * The write of the outcome failed for good with [failure]: the row
     * alone is written, in a transaction of its own. After a FAILED of an
     * occurrence, its schedule gets the next one in a further transaction.
     */
    private suspend fun writeRowWithoutFollowUps(
        task: ClaimedTask<ID>,
        context: TaskContext<ID>,
        endedRun: EndedRun,
        failure: Exception,
    ): RecordedRunOutcome<ID>? {
        log.error(
            "worker {} could not record outcome {} of task {}, recording the attempt without it",
            workerId,
            endedRun.outcome::class.simpleName,
            task.id,
            failure,
        )
        val now = clock.instant()
        val replacement = createFallbackRun(task, context, endedRun, failure, now)
        if (!finishDroppingRefusedProvenance(task, replacement.outcome, now)) return null
        val nextOccurrence = if (replacement.outcome is TaskRunOutcome.Failed) insertNextOccurrence(task, now) else null
        return RecordedRunOutcome(
            replacement,
            now,
            listOfNotNull(nextOccurrence).map { occurrence ->
                { occurrence.report(it) }
            },
        )
    }

    /**
     * Writes [outcome] to the row, and once more without its provenance when
     * the database refuses the write: the provenance is the only other value
     * of the handler in it, and with it every further write would be refused
     * as well, until the lock expires and the handler runs again. False when
     * the row moved on meanwhile.
     */
    @Suppress("TooGenericExceptionCaught") // a store may wrap the refusal in an exception of its own
    private suspend fun finishDroppingRefusedProvenance(
        task: ClaimedTask<ID>,
        outcome: TaskRunOutcome,
        now: Instant,
    ): Boolean =
        try {
            taskStore.runInTransaction { taskStore.finish(it, task.id, task.version, outcome, now) }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            if (outcome.provenance.isEmpty() || !RefusedWriteDetector.isRefused(exception)) throw exception
            log.warn(
                "worker {} could not record the attempt of task {} with its provenance, recording it without",
                workerId,
                task.id,
            )
            val bare = createOutcomeWithoutProvenance(outcome)
            taskStore.runInTransaction { taskStore.finish(it, task.id, task.version, bare, now) }
        }

    /**
     * What the second write records instead of [endedRun]. An attempt that had
     * failed already keeps the decision of its retry policy, and after a
     * refusal only the class name of its text. Any other outcome becomes a
     * failed attempt with an [OutcomeNotRecordedException], and the policy
     * is asked.
     */
    private fun createFallbackRun(
        task: ClaimedTask<ID>,
        context: TaskContext<ID>,
        endedRun: EndedRun,
        failure: Exception,
        now: Instant,
    ): EndedRun {
        val outcome = endedRun.outcome
        val provenance = outcome.provenance
        if (outcome is TaskRunOutcome.Retry || outcome is TaskRunOutcome.Failed) {
            if (!RefusedWriteDetector.isRefused(failure)) return endedRun
            // Of what this write contains, the text is what a constraint most likely refused: the class name fits
            val cause = checkNotNull(endedRun.cause) { "a failed attempt has a cause" }
            val name = cause.javaClass.name
            val retryAt = (outcome as? TaskRunOutcome.Retry)?.runAt
            val shortenedOutcome =
                if (retryAt ==
                    null
                ) {
                    TaskRunOutcome.Failed(name, provenance)
                } else {
                    TaskRunOutcome.Retry(retryAt, name, provenance)
                }
            return EndedRun(shortenedOutcome, cause)
        }
        val notRecorded = OutcomeNotRecordedException.of(outcome, failure)
        val error = taskRegistry.formatLastError(context, notRecorded)
        val nextAttemptTime = taskRegistry.calculateNextAttemptTime(task, now, notRecorded)
        val fallbackOutcome =
            if (nextAttemptTime ==
                null
            ) {
                TaskRunOutcome.Failed(error, provenance)
            } else {
                TaskRunOutcome.Retry(nextAttemptTime, error, provenance)
            }
        return EndedRun(fallbackOutcome, notRecorded)
    }

    /** A failure is logged; the maintenance sweep inserts the occurrence later (ADR 0033). */
    @Suppress("TooGenericExceptionCaught") // the task has its outcome; the sweep covers whatever goes wrong here
    private suspend fun insertNextOccurrence(
        task: ClaimedTask<ID>,
        now: Instant,
    ): InsertedScheduleOccurrence<ID>? =
        try {
            taskStore.runInTransaction {
                occurrencePlanner.ensureOpenOccurrenceAfterOutcome(
                    it,
                    task.createdBy,
                    task.type,
                    now,
                )
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            log.warn("worker {} could not insert the next occurrence after task {}", workerId, task.id, exception)
            null
        }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

/** For a run whose task is to wait behind its block: the deferral to the time of that block; null for others. */
private fun createDeferralUntilBlockEnd(endedRun: EndedRun): EndedRun? {
    val block = endedRun.resourceBlock
    if (endedRun.outcome !is TaskRunOutcome.Blocked || block == null) return null
    val outcome = TaskRunOutcome.Deferred(block.blockedUntil, block.reason, endedRun.outcome.provenance)
    return EndedRun(outcome, endedRun.cause, block, endedRun.reason)
}

/** Whether [outcome] ends the task; every other one leaves it open. */
private fun isFinalOutcome(outcome: TaskRunOutcome): Boolean =
    when (outcome) {
        is TaskRunOutcome.Succeeded, is TaskRunOutcome.Rejected, is TaskRunOutcome.Failed -> true

        is TaskRunOutcome.Retry, is TaskRunOutcome.Deferred, is TaskRunOutcome.Blocked,
        is TaskRunOutcome.HandedOver,
        -> false
    }

private fun createOutcomeWithoutProvenance(outcome: TaskRunOutcome): TaskRunOutcome =
    when (outcome) {
        is TaskRunOutcome.Failed -> TaskRunOutcome.Failed(outcome.error)
        is TaskRunOutcome.Retry -> TaskRunOutcome.Retry(outcome.runAt, outcome.error)
        else -> error("only a failed attempt is recorded in place of an outcome")
    }
