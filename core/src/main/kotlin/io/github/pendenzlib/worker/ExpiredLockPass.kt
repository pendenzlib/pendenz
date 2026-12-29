package io.github.pendenzlib.worker

import io.github.pendenzlib.LockExpiredException
import io.github.pendenzlib.RefusedWriteDetector
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.toContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Records expired locks after a poll that failed at them (ADR 0049): each
 * row is read again and written in a transaction of its own. A write the
 * database refuses is followed by one with the class name as the text. A
 * row that still cannot be written stays RUNNING, is set aside for
 * [setAsideFor] and reported to the listener. The time aside counts from
 * the end of the pass, so that a pass longer than a short [setAsideFor]
 * does not bring its first rows back into the poll that follows it.
 *
 * @param workerId names the worker in the log.
 * @param taskStore opens a transaction for every row.
 * @param expiredLockRecorder decides about a row and keeps the ones that are set aside.
 * @param taskListener hears of every row that could not be recorded; [expiredLockRecorder] reports the others.
 * @param setAsideFor how long a row that could not be recorded is left out of the polls.
 * @param clock gives the end of the pass, from which the time aside counts; which locks have expired is decided by the
 *   time given to [run].
 */
internal class ExpiredLockPass<ID : Any>(
    private val workerId: String,
    private val taskStore: TaskStore<ID>,
    private val expiredLockRecorder: ExpiredLockRecorder<ID>,
    private val taskListener: TaskListener<ID>,
    private val setAsideFor: Duration,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(ExpiredLockPass::class.java)

    /** The rows the pass in progress has set aside; their time aside begins anew when it ends. */
    private val setAsideInPass = ArrayList<ID>()

    /**
     * Returns false when the worker is stopping and rows were left for
     * another poll. Throws what the store threw when the database did not
     * answer or a transaction failed without a row to blame: the poll that
     * started the pass then fails like any other.
     */
    suspend fun run(now: Instant): Boolean {
        setAsideInPass.clear()
        try {
            var rows = 0
            while (rows++ < ExpiredLockRecorder.MAX_RECORDED_PER_POLL) {
                if (!currentCoroutineContext().isActive) return false
                if (!recordNextExpiredLock(now)) break
            }
            return true
        } finally {
            val until = clock.instant().plus(setAsideFor)
            setAsideInPass.forEach { expiredLockRecorder.setAside(it, until) }
        }
    }

    /**
     * Records the oldest expired lock that is not set aside and decides
     * what follows a write that throws. Returns false when no row is left.
     */
    @Suppress("TooGenericExceptionCaught") // whatever the store throws, the pass must decide what to do with the row
    private suspend fun recordNextExpiredLock(now: Instant): Boolean {
        var read: DecidedExpiredLock<ID>? = null
        try {
            val recordedLock =
                runInTransaction { transaction ->
                    read =
                        expiredLockRecorder
                            .lockTasksWithExpiredLock(
                                transaction,
                                now,
                                limit = 1,
                            ).firstOrNull()
                            ?.let { DecidedExpiredLock(it.task, expiredLockRecorder.decideNextAttempt(it, now)) }
                    read?.let { expiredLockRecorder.recordFailedAttempt(transaction, it.task, it.nextAttempt, now) }
                }
            recordedLock?.let { expiredLockRecorder.report(listOf(it)) }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            val row = read
            when {
                row == null || !RefusedWriteDetector.isRowError(exception) -> throw exception
                RefusedWriteDetector.isRefused(exception) -> recordErrorClassOnly(row, now, exception)
                else -> setAside(row.task, now, exception)
            }
        }
        return read != null
    }

    /**
     * The database refused the failed attempt of [row]: the same decision is
     * written with the class name as the text, which is what a constraint on
     * the text most likely takes. A second answer of the database sets the
     * row aside.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun recordErrorClassOnly(
        row: DecidedExpiredLock<ID>,
        now: Instant,
        refusal: Exception,
    ) {
        // The message alone: the poll that failed has logged the same refusal with its stack trace
        log.warn(
            "worker {} could not record the expired lock of task {}, writing the class name instead of the text: {}",
            workerId,
            row.task.id,
            RefusedWriteDetector.resolveDatabaseFailure(refusal).toString(),
        )
        val nameOnly = row.nextAttempt.copy(error = LockExpiredException::class.java.name)
        try {
            val recordedLock =
                runInTransaction { transaction ->
                    // Still the oldest row that is not set aside, unless it moved on meanwhile
                    expiredLockRecorder
                        .lockTasksWithExpiredLock(
                            transaction,
                            now,
                            limit = 1,
                        ).firstOrNull { it.task.id == row.task.id }
                        ?.let {
                            expiredLockRecorder.recordFailedAttempt(transaction, it.task, nameOnly, now)
                        }
                }
            recordedLock?.let { expiredLockRecorder.report(listOf(it)) }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            if (!RefusedWriteDetector.isRowError(exception)) throw exception
            setAside(row.task, now, exception)
        }
    }

    private fun setAside(
        task: ClaimedTask<ID>,
        now: Instant,
        error: Exception,
    ) {
        expiredLockRecorder.setAside(task.id, now.plus(setAsideFor))
        setAsideInPass += task.id
        log.error(
            "worker {} could not record the expired lock of task {}, leaving it RUNNING and trying again after {}",
            workerId,
            task.id,
            setAsideFor,
            error,
        )
        taskListener.onExpiredLockNotRecorded(task.toContext(), error)
    }

    /** The transaction runs to its end even when the worker is being cancelled, like the poll's. */
    private suspend fun <T> runInTransaction(block: (StoreTransaction) -> T): T =
        withContext(NonCancellable) { taskStore.runInTransaction(block) }

    /**
     * A row as the pass read it, with what the retry policy and the description said about it.
     *
     * @property task the task as it was read, with its lock still expired.
     * @property nextAttempt when the task runs again and the text of the failure.
     */
    private class DecidedExpiredLock<ID : Any>(
        val task: ClaimedTask<ID>,
        val nextAttempt: ExpiredLockRecorder.NextAttemptPlan,
    )
}
