package io.github.pendenzlib.worker

import io.github.pendenzlib.CancellationUtils.rethrowWhenStopped
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.temporal.ChronoUnit

/**
 * Compares the clock of a queue with the time of its database (ADR 0058).
 *
 * @param taskStore asked for the time of its database; the in-memory store has none to give.
 * @param clock the clock of the queue, read before and after the question.
 * @param onWritePath whether the database is asked in a transaction that may write, the path of a poll, and
 *   not in a read transaction. A worker asks there: its start then waits for nothing its first poll would not
 *   wait for, and every worker of a table measures against the same database.
 */
internal class DatabaseClockReader(
    private val taskStore: TaskStore<*>,
    private val clock: Clock,
    private val onWritePath: Boolean = false,
) {
    /**
     * What two readings of the clock around one answer of the database prove: positive when the clock is
     * ahead, negative when it is behind, zero when the answer lies between the readings, null when the store
     * gives no time. A slow answer widens the span between the readings and so never shows as a difference.
     */
    suspend fun measureDifference(): Duration? =
        if (onWritePath) {
            taskStore.runInTransaction(
                ::measureInTransaction,
            )
        } else {
            taskStore.runInReadTransaction(::measureInTransaction)
        }

    /**
     * Both readings are taken inside the transaction, right around the statement: the wait for a connection
     * is not part of the span, so it cannot hide a difference.
     */
    private fun measureInTransaction(transaction: StoreTransaction): Duration? {
        // Cut to what a timestamptz holds: a clock that reads nanoseconds is not ahead by the part the database drops
        val before = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val database = taskStore.readDatabaseTime(transaction) ?: return null
        val after = clock.instant().truncatedTo(ChronoUnit.MICROS)
        return when {
            database.isBefore(before) -> Duration.between(database, before)
            database.isAfter(after) -> Duration.between(database, after)
            else -> Duration.ZERO
        }
    }
}

/**
 * The comparison as a worker runs it: at its start and every [interval], with one log line when a difference
 * beyond [tolerance] begins and one when it ends. It never stops the worker (ADR 0058).
 *
 * @param workerId names the worker in the log.
 * @param clockReader measures the difference.
 * @param tolerance the largest difference, in either direction, that is not logged.
 * @param interval the time between two comparisons; zero leaves only the one at the start.
 */
internal class DatabaseClockMonitor(
    private val workerId: String,
    private val clockReader: DatabaseClockReader,
    private val tolerance: Duration,
    private val interval: Duration,
) {
    private val log = LoggerFactory.getLogger(DatabaseClockMonitor::class.java)

    /** Whether the last comparison that gave a value was beyond the tolerance; one coroutine at a time uses it. */
    @Volatile
    private var wasBeyondTolerance = false

    /** Compares every [interval] until cancelled; zero means the comparison at the start is the only one. */
    suspend fun runRegularly() {
        if (interval.isZero) return
        while (true) {
            delay(interval.toMillis())
            check()
        }
    }

    /** One comparison. A store without a time and a comparison that fails change nothing. */
    @Suppress("TooGenericExceptionCaught") // whatever the database throws, the worker goes on; the poll reports it
    suspend fun check() {
        val difference =
            try {
                clockReader.measureDifference()
            } catch (exception: Exception) {
                // Only the worker's own stop ends the comparison; a timeout of the store is a failure like any other
                rethrowWhenStopped(exception)
                log.debug("worker {} could not compare its clock with the database's", workerId, exception)
                null
            } ?: return
        val nowBeyond = difference.abs() > tolerance
        if (nowBeyond && !wasBeyondTolerance) {
            log.warn(
                "the clock of worker {} is {} {} the database's, more than the tolerance of {}; a task may run " +
                    "twice when the clocks of workers differ by more than their lock timeout allows (ADR 0058)",
                workerId,
                difference.abs(),
                if (difference.isNegative) "behind" else "ahead of",
                tolerance,
            )
        } else if (!nowBeyond && wasBeyondTolerance) {
            log.info("the clock of worker {} is within {} of the database's again", workerId, tolerance)
        }
        wasBeyondTolerance = nowBeyond
    }
}
