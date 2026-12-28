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
 */
internal class RecordedRunOutcome<ID : Any>(
    val ended: EndedRun,
    val recordedAt: Instant,
    private val events: List<(TaskListener<ID>) -> Unit>,
) {
    /** Reports the follow-ups, cycles and the occurrence written with the outcome. */
    fun reportTo(listener: TaskListener<ID>) = events.forEach { it(listener) }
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
 */
internal class OutcomeWriter<ID : Any>(
    private val workerId: String,
    private val unlimitedStore: TaskStore<ID>,
    private val registry: TaskRegistry<ID>,
    private val clock: Clock,
    private val options: WorkerOptions,
) {
    private val store = TimeLimitedTaskStore.of(unlimitedStore, options)
    private val log = LoggerFactory.getLogger(OutcomeWriter::class.java)
    private val lockWaitRetryRunner = LockWaitRetryRunner(workerId)
    private val occurrences = ScheduleOccurrencePlanner(store, registry.schedules)
    private val cycleStarter = store.cycles?.let { CycleStarter(store, it, registry.cycleSuccessors) }

    /**
     * Writes how [task]'s run [ended] and returns what was written, or
     * null when the row moved on meanwhile, for example by an operator's
     * SQL. A failure of the last write propagates, and the lock expires.
     */
    @Suppress("TooGenericExceptionCaught") // whatever the store throws, the attempt must still get an outcome
    suspend fun write(
        task: ClaimedTask<ID>,
        context: TaskContext<ID>,
        ended: EndedRun,
    ): RecordedRunOutcome<ID>? {
        val now = clock.instant()
        return try {
            writeWithRetries(task) { tryWrite(task, context, ended, now) }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            writeRowWithoutFollowUps(task, context, ended, exception)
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
        ended: EndedRun,
        now: Instant,
    ): RecordedRunOutcome<ID>? {
        val deferral = createDeferralUntilBlockEnd(ended) ?: return writeInOneTransaction(task, context, ended, now)
        return try {
            writeInOneTransaction(task, context, ended, now)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            if (!RefusedWriteDetector.isRowError(exception)) throw exception
            // Null when an operator changed the row meanwhile: nothing was deferred then
            val recorded = writeInOneTransaction(task, context, deferral, now) ?: return null
            log.warn(
                "worker {} could not record task {} as PENDING behind the block of its resource, it is deferred to " +
                    "the time of the block",
                workerId,
                task.id,
                exception,
            )
            recorded
        }
    }

    /**
     * What the listener hears of the follow-ups. One whose idempotency key was taken stored no row and reports
     * no enqueue (ADR 0032); one that replaced a waiting task may be held by the rule of its type (ADR 0044,
     * ADR 0054).
     */
    private fun createFollowUpEvents(
        followUps: List<NewTask<ID>>,
        inserted: List<InsertedTask<ID>>,
    ): List<(TaskListener<ID>) -> Unit> =
        buildList {
            followUps.zip(inserted).forEach { (followUp, stored) ->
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
        ended: EndedRun,
        now: Instant,
    ): RecordedRunOutcome<ID>? {
        val outcome = ended.outcome
        val followUps = if (outcome is TaskRunOutcome.Succeeded) context.followUps else emptyList()
        val cycleStarts = if (outcome is TaskRunOutcome.Succeeded) context.cycleStarts else emptyList()
        // The query of a cycle is the application's, and how long it takes is not for the worker to judge (ADR 0084)
        val outcomeStore = if (cycleStarts.isEmpty()) store else unlimitedStore
        return outcomeStore.runInTransaction { transaction ->
            if (!store.finish(transaction, task.id, task.version, outcome, now)) return@runInTransaction null
            val events = ArrayList<(TaskListener<ID>) -> Unit>()
            events += createFollowUpEvents(followUps, store.insertAll(transaction, followUps))
            // The handler could only collect a start with cycles enabled, so the starter exists
            cycleStarts.forEach { start ->
                val started = cycleStarter!!.start(transaction, start, now)
                events += { started.report(it) }
            }
            // A task that waits for its next run or is held is still open: its series gets no occurrence
            if (isFinalOutcome(outcome)) {
                val next = occurrences.ensureOpenOccurrenceAfterOutcome(transaction, task.createdBy, task.type, now)
                if (next != null) events += { next.report(it) }
            }
            ended.resourceBlock?.let {
                store.resourceBlocks?.block(
                    transaction,
                    it.name,
                    it.blockedUntil,
                    it.reason,
                    now,
                )
            }
            RecordedRunOutcome(ended, now, events)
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
        var giveUpAt = System.nanoTime() + options.lockTimeout.toNanos() / 2
        val refusedRetry =
            registry
                .resolveRefusedWriteRetryPeriod(
                    task.type,
                    options.refusedWriteRetryPeriod,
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
        ended: EndedRun,
        failure: Exception,
    ): RecordedRunOutcome<ID>? {
        log.error(
            "worker {} could not record outcome {} of task {}, recording the attempt without it",
            workerId,
            ended.outcome::class.simpleName,
            task.id,
            failure,
        )
        val now = clock.instant()
        val replacement = createFallbackRun(task, context, ended, failure, now)
        if (!finishDroppingRefusedProvenance(task, replacement.outcome, now)) return null
        val next = if (replacement.outcome is TaskRunOutcome.Failed) insertNextOccurrence(task, now) else null
        return RecordedRunOutcome(replacement, now, listOfNotNull(next).map { occurrence -> { occurrence.report(it) } })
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
            store.runInTransaction { store.finish(it, task.id, task.version, outcome, now) }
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
            store.runInTransaction { store.finish(it, task.id, task.version, bare, now) }
        }

    /**
     * What the second write records instead of [ended]. An attempt that had
     * failed already keeps the decision of its retry policy, and after a
     * refusal only the class name of its text. Any other outcome becomes a
     * failed attempt with an [OutcomeNotRecordedException], and the policy
     * is asked.
     */
    private fun createFallbackRun(
        task: ClaimedTask<ID>,
        context: TaskContext<ID>,
        ended: EndedRun,
        failure: Exception,
        now: Instant,
    ): EndedRun {
        val outcome = ended.outcome
        val provenance = outcome.provenance
        if (outcome is TaskRunOutcome.Retry || outcome is TaskRunOutcome.Failed) {
            if (!RefusedWriteDetector.isRefused(failure)) return ended
            // Of what this write contains, the text is what a constraint most likely refused: the class name fits
            val cause = checkNotNull(ended.cause) { "a failed attempt has a cause" }
            val name = cause.javaClass.name
            val retryAt = (outcome as? TaskRunOutcome.Retry)?.runAt
            val shortened =
                if (retryAt ==
                    null
                ) {
                    TaskRunOutcome.Failed(name, provenance)
                } else {
                    TaskRunOutcome.Retry(retryAt, name, provenance)
                }
            return EndedRun(shortened, cause)
        }
        val notRecorded = OutcomeNotRecordedException.of(outcome, failure)
        val error = registry.formatLastError(context, notRecorded)
        val next = registry.calculateNextAttemptTime(task, now, notRecorded)
        val failed =
            if (next ==
                null
            ) {
                TaskRunOutcome.Failed(error, provenance)
            } else {
                TaskRunOutcome.Retry(next, error, provenance)
            }
        return EndedRun(failed, notRecorded)
    }

    /** A failure is logged; the maintenance sweep inserts the occurrence later (ADR 0033). */
    @Suppress("TooGenericExceptionCaught") // the task has its outcome; the sweep covers whatever goes wrong here
    private suspend fun insertNextOccurrence(
        task: ClaimedTask<ID>,
        now: Instant,
    ): InsertedScheduleOccurrence<ID>? =
        try {
            store.runInTransaction { occurrences.ensureOpenOccurrenceAfterOutcome(it, task.createdBy, task.type, now) }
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
private fun createDeferralUntilBlockEnd(ended: EndedRun): EndedRun? {
    val block = ended.resourceBlock
    if (ended.outcome !is TaskRunOutcome.Blocked || block == null) return null
    val outcome = TaskRunOutcome.Deferred(block.blockedUntil, block.reason, ended.outcome.provenance)
    return EndedRun(outcome, ended.cause, block, ended.reason)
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
