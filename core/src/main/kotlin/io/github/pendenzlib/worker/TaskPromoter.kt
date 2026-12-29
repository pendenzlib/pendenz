package io.github.pendenzlib.worker

import io.github.pendenzlib.RefusedWriteDetector
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Moves due `SCHEDULED` tasks to `PENDING` at the
 * start of a poll, a batch at a time: the ids are read, the longest due
 * first, and then written (ADR 0050). The promotion covers the whole
 * table, not the task types of the worker.
 *
 * When the write throws, a [PromotionRepairPassFactory] looks for the rows it is due
 * to. A row whose promotion throws is set aside here: it keeps its status
 * and is left out of the batches for [setAsideFor].
 *
 * @param workerId names the worker in the log.
 * @param taskStore reads and promotes the due rows.
 * @param batchSize how many rows one poll promotes at most, [io.github.pendenzlib.WorkerOptions.promotionBatchSize].
 * @param setAsideFor how long a row whose promotion threw is left out of the batches.
 */
internal class TaskPromoter<ID : Any>(
    private val workerId: String,
    private val taskStore: TaskStore<ID>,
    private val batchSize: Int,
    private val setAsideFor: Duration,
) {
    private val log = LoggerFactory.getLogger(TaskPromoter::class.java)

    /** Rows whose promotion threw, and when each is part of a batch again. */
    private val setAside = ConcurrentHashMap<ID, Instant>()

    /** Rows that were set aside, kept one time aside longer: one that refuses again is logged without its trace. */
    private val refusedAtById = ConcurrentHashMap<ID, Instant>()

    /** The ids of the batch whose write threw last, for the pass that follows. */
    @Volatile
    private var failedBatchIds: List<ID> = emptyList()

    /** When a poll that ran into a statement timeout was last logged with its stack trace. */
    @Volatile
    private var timeoutTraceLoggedAt: Instant? = null

    /** Whether the worker has as many rows set aside as it may; no further pass starts then. */
    val isAtBound: Boolean get() = setAside.size >= MAX_SET_ASIDE

    /**
     * Promotes one batch inside the poll's transaction. Returns whether it
     * moved a full batch, which means more may be due than this poll took.
     * What counts is the number of rows the store changed, not the number
     * it read: a store that reads a batch and moves nothing gives the
     * worker no reason to poll again at once. A write that throws ends the
     * poll with a [PromotionWriteException].
     */
    @Suppress("TooGenericExceptionCaught") // whatever the store throws, the poll must know it failed here
    fun promote(
        transaction: StoreTransaction,
        now: Instant,
    ): Boolean {
        setAside.values.removeIf { !it.isAfter(now) }
        refusedAtById.values.removeIf { !it.isAfter(now) }
        val ids = taskStore.lockDueIds(transaction, now, batchSize, setAside.keys.toList())
        if (ids.isEmpty()) return false
        val promotedRowCount =
            try {
                taskStore.promote(transaction, ids, now)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                failedBatchIds = ids
                throw PromotionWriteException(exception)
            }
        return promotedRowCount == batchSize
    }

    /**
     * The ids of the batch whose write threw in the last poll, the longest
     * due first. They are handed out once and not kept: a batch is up to
     * [batchSize] ids.
     */
    fun takeFailedBatch(): List<ID> = failedBatchIds.also { failedBatchIds = emptyList() }

    /**
     * Leaves the row with this [id] out of the batches for [setAsideFor].
     * The first refusal is logged with its stack trace, a refusal after the
     * row came back with the message of the database alone.
     */
    fun setAside(
        id: ID,
        now: Instant,
        error: Exception,
    ) {
        val until = now.plus(setAsideFor)
        setAside[id] = until
        if (refusedAtById.put(id, until.plus(setAsideFor)) == null) {
            log.error(
                "worker {} could not promote task {}, leaving it as it is and trying again after {}",
                workerId,
                id,
                setAsideFor,
                error,
            )
        } else {
            log.error(
                "worker {} could not promote task {} again, trying again after {}: {}",
                workerId,
                id,
                setAsideFor,
                RefusedWriteDetector.resolveDatabaseFailure(error).toString(),
            )
        }
    }

    /**
     * Lets the time aside of these rows begin at [now], the end of a pass:
     * a pass, or several in a row after one poll, can take longer than a
     * short [setAsideFor], and the rows set aside first would be back in
     * the batch of the very poll that follows.
     */
    fun restartTimeAside(
        ids: Collection<ID>,
        now: Instant,
    ) {
        val until = now.plus(setAsideFor)
        ids.forEach { id ->
            setAside[id] = until
            refusedAtById[id] = until.plus(setAsideFor)
        }
    }

    /**
     * Logs the poll that failed at the promotion, before its pass. A
     * statement that was cancelled names the option to lower, and carries
     * its stack trace once per [setAsideFor]: a timeout shorter than a batch
     * takes meets every poll.
     */
    fun logFailedPoll(
        failure: Exception,
        batch: Int,
        now: Instant,
    ) {
        if (!RefusedWriteDetector.hasSqlState(failure, QUERY_CANCELLED_SQL_STATE)) {
            log.warn("worker {} could not promote due tasks in its poll, promoting them in halves", workerId, failure)
            return
        }
        val message =
            "worker {} had the promotion of {} due tasks cancelled, promoting them in halves; " +
                "a smaller WorkerOptions.promotionBatchSize keeps a batch below the statement timeout"
        val lastLoggedAt = timeoutTraceLoggedAt
        if (lastLoggedAt == null || !lastLoggedAt.plus(setAsideFor).isAfter(now)) {
            timeoutTraceLoggedAt = now
            log.warn(message, workerId, batch, failure)
        } else {
            log.warn("$message: {}", workerId, batch, RefusedWriteDetector.resolveDatabaseFailure(failure).toString())
        }
    }

    companion object {
        /** How many rows one pass sets aside at most (ADR 0050). */
        const val MAX_PROMOTED_PER_PASS = 100

        /** How many rows a worker has set aside at most (ADR 0050). */
        const val MAX_SET_ASIDE = 1000

        /** How many passes follow each other without a poll interval between them (ADR 0050). */
        const val MAX_PASSES_IN_A_ROW = 10

        /** The SQL state of a statement the database cancelled, for example at a statement timeout. */
        private const val QUERY_CANCELLED_SQL_STATE = "57014"
    }
}

/**
 * A poll failed while it promoted due tasks; [failure] is what the store threw (ADR 0050).
 *
 * @property failure what the store threw.
 */
internal class PromotionWriteException(
    val failure: Exception,
) : RuntimeException(failure) {
    companion object {
        private const val MAX_CAUSE_DEPTH = 20

        /** What the store threw for the promotion, when [thrown] or one of its causes is the marker. */
        fun findFailure(thrown: Throwable): Exception? =
            generateSequence(thrown) { it.cause }
                .take(MAX_CAUSE_DEPTH)
                .filterIsInstance<PromotionWriteException>()
                .firstOrNull()
                ?.failure
    }
}

/**
 * A poll failed at the promotion while the worker had [TaskPromoter.MAX_SET_ASIDE] rows set aside (ADR 0050).
 *
 * @param cause what the store threw.
 */
internal class PromotionLimitException(
    cause: Exception,
) : RuntimeException(
        "the promotion of due tasks failed, and ${TaskPromoter.MAX_SET_ASIDE} rows that refuse their promotion are " +
            "set aside already; no further row is set aside until the time aside of the first has passed",
        cause,
    )
