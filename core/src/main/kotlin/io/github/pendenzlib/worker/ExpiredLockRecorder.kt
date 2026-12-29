package io.github.pendenzlib.worker

import io.github.pendenzlib.LockExpiredException
import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.ExpiredLock
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskRunOutcome
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.toContext
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * A lock of one of the worker's types that expired means its worker died
 * with the task: the attempt failed, and the type's retry policy decides
 * what comes next (ADR 0026). Types the worker does not handle are left
 * to a worker that does.
 *
 * The poll records expired locks in its own transaction. When a write
 * there throws, an [ExpiredLockPass] records them one by one, and a row
 * that cannot be recorded is set aside here (ADR 0049).
 *
 * @param workerId the worker that finds the expired locks, named in the log; the text of the failure names the worker
 *   whose lock expired.
 * @param taskStore finds and writes the rows.
 * @param taskRegistry the types whose locks are looked at, with their retry policies.
 * @param taskListener hears of each recorded row as a failed attempt.
 */
internal class ExpiredLockRecorder<ID : Any>(
    private val workerId: String,
    private val taskStore: TaskStore<ID>,
    private val taskRegistry: TaskRegistry<ID>,
    private val taskListener: TaskListener<ID>,
) {
    private val log = LoggerFactory.getLogger(ExpiredLockRecorder::class.java)

    /** Rows whose expired lock could not be recorded, and when each is tried again. */
    private val setAside = ConcurrentHashMap<ID, Instant>()

    /**
     * Records expired locks as failed attempts inside the poll's transaction;
     * report them after the commit. A write that throws ends the poll with
     * an [ExpiredLockWriteException].
     */
    fun recordExpiredLocks(
        transaction: StoreTransaction,
        now: Instant,
    ): List<RecordedExpiredLock<ID>> =
        lockTasksWithExpiredLock(transaction, now).mapNotNull { expired ->
            val decision = decideNextAttempt(expired, now)
            runWrappingFailure { recordFailedAttempt(transaction, expired.task, decision, now) }
        }

    fun report(recordedLocks: List<RecordedExpiredLock<ID>>) {
        recordedLocks.forEach { (task, cause, nextRunAt) ->
            log.warn("worker {} found the lock of task {} expired: {}", workerId, task.id, cause.message)
            if (nextRunAt == null) {
                taskListener.onFailed(task.toContext(), cause)
            } else {
                taskListener.onRetryScheduled(task.toContext(), cause, nextRunAt)
            }
        }
    }

    /**
     * Up to [limit] expired locks to record, oldest first, each read with
     * its row lock. The read leaves out the rows set aside, so they are
     * neither read nor locked and take no place of another (ADR 0050); a
     * row whose time aside has passed is among the returned ones.
     */
    fun lockTasksWithExpiredLock(
        transaction: StoreTransaction,
        now: Instant,
        limit: Int = MAX_RECORDED_PER_POLL,
    ): List<ExpiredLock<ID>> {
        setAside.values.removeIf { !it.isAfter(now) }
        return taskStore.lockTasksWithExpiredLock(
            transaction,
            taskRegistry.typeNames,
            now,
            limit,
            setAside.keys.toList(),
        )
    }

    /** Asks the retry policy and the last error formatter about [expiredLock]. */
    fun decideNextAttempt(
        expiredLock: ExpiredLock<ID>,
        now: Instant,
    ): NextAttemptPlan {
        val cause = LockExpiredException(expiredLock.lockedBy, expiredLock.lockedUntil)
        val nextAttemptTime = taskRegistry.calculateNextAttemptTime(expiredLock.task, now, cause)
        return NextAttemptPlan(
            cause,
            nextAttemptTime,
            taskRegistry.formatLastError(expiredLock.task.toContext(), cause),
        )
    }

    /** Writes the failed attempt of [task] as decided; null when the row moved on meanwhile. */
    fun recordFailedAttempt(
        transaction: StoreTransaction,
        task: ClaimedTask<ID>,
        decision: NextAttemptPlan,
        now: Instant,
    ): RecordedExpiredLock<ID>? {
        val nextAttemptTime = decision.attemptTime
        val outcome =
            if (nextAttemptTime ==
                null
            ) {
                TaskRunOutcome.Failed(decision.error)
            } else {
                TaskRunOutcome.Retry(nextAttemptTime, decision.error)
            }
        return if (taskStore.finish(
                transaction,
                task.id,
                task.version,
                outcome,
                now,
            )
        ) {
            RecordedExpiredLock(task, decision.cause, nextAttemptTime)
        } else {
            null
        }
    }

    /** Leaves the row with this [id] out of [lockTasksWithExpiredLock] until [setAsideUntil]. */
    fun setAside(
        id: ID,
        setAsideUntil: Instant,
    ) {
        setAside[id] = setAsideUntil
    }

    /** Marks what [write] throws as a failure of the expired locks, so the poll can tell it from its other steps. */
    @Suppress("TooGenericExceptionCaught")
    private inline fun <T> runWrappingFailure(write: () -> T): T =
        try {
            write()
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            throw ExpiredLockWriteException(exception)
        }

    /**
     * A task whose expired lock was recorded as a failed attempt, and when it runs again, if at all.
     *
     * @property task the task as it was before the write.
     * @property cause names the worker whose lock expired; it is what the listener gets as the error.
     * @property nextAttemptTime when the task runs again; null when the retry policy gave up and the task is FAILED.
     */
    data class RecordedExpiredLock<ID : Any>(
        val task: ClaimedTask<ID>,
        val cause: LockExpiredException,
        val nextAttemptTime: Instant?,
    )

    /**
     * What the retry policy and the description said about an expired lock.
     *
     * @property cause names the worker whose lock expired.
     * @property attemptTime when the task runs again; null when the retry policy gave up.
     * @property error the text for the error column.
     */
    data class NextAttemptPlan(
        val cause: LockExpiredException,
        val attemptTime: Instant?,
        val error: String,
    )

    companion object {
        /** How many expired locks one poll records at most, so a poll after a mass failure stays short. */
        const val MAX_RECORDED_PER_POLL = 100
    }
}

/**
 * A poll failed while it recorded expired locks; [failure] is what the store threw (ADR 0049).
 *
 * @property failure what the store threw.
 */
internal class ExpiredLockWriteException(
    val failure: Exception,
) : RuntimeException(failure) {
    companion object {
        private const val MAX_CAUSE_DEPTH = 20

        /** What the store threw for an expired lock, when [thrown] or one of its causes is the marker. */
        fun findFailure(thrown: Throwable): Exception? =
            generateSequence(thrown) { it.cause }
                .take(MAX_CAUSE_DEPTH)
                .filterIsInstance<ExpiredLockWriteException>()
                .firstOrNull()
                ?.failure
    }
}
