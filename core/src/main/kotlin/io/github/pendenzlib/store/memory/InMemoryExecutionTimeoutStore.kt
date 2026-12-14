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
 * @param requireOwn refuses a transaction handle of another store.
 */
internal class InMemoryExecutionTimeoutStore(
    private val requireOwn: (StoreTransaction) -> Unit,
) : ExecutionTimeoutStore {
    private val rows = TreeMap<String, Duration>()

    private inline fun <T> locked(
        tx: StoreTransaction,
        block: () -> T,
    ): T {
        requireOwn(tx)
        return synchronized(rows, block)
    }

    override fun setTimeout(
        tx: StoreTransaction,
        type: String,
        timeout: Duration,
    ): Unit = locked(tx) { rows[type] = timeout }

    override fun removeTimeout(
        tx: StoreTransaction,
        type: String,
    ): Boolean = locked(tx) { rows.remove(type) != null }

    override fun timeouts(tx: StoreTransaction): List<ExecutionTimeoutSetting> =
        locked(tx) { rows.map { (type, timeout) -> ExecutionTimeoutSetting(type, timeout) } }
}
