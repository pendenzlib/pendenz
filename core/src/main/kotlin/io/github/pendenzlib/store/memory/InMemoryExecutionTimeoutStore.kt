package io.github.pendenzlib.store.memory

import io.github.pendenzlib.ExecutionTimeoutSetting
import io.github.pendenzlib.store.ExecutionTimeoutStore
import io.github.pendenzlib.store.StoreTransaction
import java.time.Duration
import java.util.TreeMap

/**
 * The timeout half of [InMemoryTaskStore] (ADR 0060). Nothing of the
 * claims rests on it: the poll reads the rows after it has claimed.
 *
 * @param requireOwnTransaction refuses a transaction handle of another store.
 */
internal class InMemoryExecutionTimeoutStore(
    private val requireOwnTransaction: (StoreTransaction) -> Unit,
) : ExecutionTimeoutStore {
    private val rows = TreeMap<String, Duration>()

    private inline fun <T> runLocked(
        transaction: StoreTransaction,
        block: () -> T,
    ): T {
        requireOwnTransaction(transaction)
        return synchronized(rows, block)
    }

    override fun setTimeout(
        transaction: StoreTransaction,
        taskType: String,
        timeout: Duration,
    ): Unit = runLocked(transaction) { rows[taskType] = timeout }

    override fun removeTimeout(
        transaction: StoreTransaction,
        taskType: String,
    ): Boolean = runLocked(transaction) { rows.remove(taskType) != null }

    override fun readTimeouts(transaction: StoreTransaction): List<ExecutionTimeoutSetting> =
        runLocked(transaction) { rows.map { (type, timeout) -> ExecutionTimeoutSetting(type, timeout) } }
}
