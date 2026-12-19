package io.github.pendenzlib.worker

import io.github.pendenzlib.ExecutionTimeoutSetting
import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import org.slf4j.LoggerFactory
import java.time.Duration

/**
 * Reads the execution timeouts of the task types for one poll
 * (ADR 0060): the rows of the timeout table that this queue registers a
 * type for and that a worker can use. A row it cannot use is skipped,
 * so the timeout from code applies, and logged when it differs from what
 * was logged last for its type: once per wrong value, not once per poll.
 *
 * The one thing kept between polls is that last wrong value per type,
 * read and written by the coroutine that polls and bounded by the number
 * of registered types. No timeout is kept.
 */
internal class ExecutionTimeoutReader<ID : Any>(
    private val workerId: String,
    private val store: TaskStore<ID>,
    private val registry: TaskRegistry<ID>,
) {
    private val log = LoggerFactory.getLogger(ExecutionTimeoutReader::class.java)
    private val reported = HashMap<String, ExecutionTimeoutSetting>()

    /** The rows as the transaction of the poll sees them; empty for a store without the table. */
    fun read(transaction: StoreTransaction): List<ExecutionTimeoutSetting> =
        store.executionTimeouts?.readTimeouts(transaction).orEmpty()

    /**
     * The timeout per type name from [rows], after the transaction that read them. Called for a poll that
     * read only: what it finds decides which wrong rows count as reported.
     */
    fun filterUsable(rows: List<ExecutionTimeoutSetting>): Map<String, Duration> {
        val own = rows.filter { it.type in registry.typeNames }
        val (usable, wrong) = own.partition { it.isUsable }
        reported.keys.retainAll(wrong.map { it.type }.toSet())
        wrong.forEach { row ->
            val last = reported.put(row.type, row)
            if (last == null || last.timeout != row.timeout ||
                last.isCalendarBased != row.isCalendarBased
            ) {
                logUnusableRow(row)
            }
        }
        return usable.associate { it.type to it.timeout }
    }

    private fun logUnusableRow(row: ExecutionTimeoutSetting) {
        val why = if (row.isCalendarBased) "has months or years, which have no fixed length" else "is below 1 ms"
        log.warn(
            "worker {} skips the execution timeout of task type {} in the table: {} {}; the timeout from code applies",
            workerId,
            row.type,
            row.timeout,
            why,
        )
    }
}

/**
 * What one poll claimed, with the execution timeout the timeout table gives each task type at that moment
 * (ADR 0060); a type without an entry runs under the timeout from code.
 */
internal class PollClaimResult<ID : Any>(
    val tasks: List<ClaimedTask<ID>>,
    val timeouts: Map<String, Duration>,
) {
    companion object {
        fun <ID : Any> nothing(): PollClaimResult<ID> = PollClaimResult(emptyList(), emptyMap())
    }
}
