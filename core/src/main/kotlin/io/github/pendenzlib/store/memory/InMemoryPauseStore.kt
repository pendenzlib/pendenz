package io.github.pendenzlib.store.memory

import io.github.pendenzlib.PauseSetting
import io.github.pendenzlib.store.PauseStore
import io.github.pendenzlib.store.StoreTransaction
import java.time.Instant
import java.util.TreeMap

/**
 * The pause half of [InMemoryTaskStore] (ADR 0087). It has a lock of its own: a poll that has read the pauses can
 * still claim after a pause was written, as on a database.
 *
 * @param requireOwnTransaction refuses a transaction handle of another store.
 */
internal class InMemoryPauseStore(
    private val requireOwnTransaction: (StoreTransaction) -> Unit,
) : PauseStore {
    private val rows = TreeMap<String, PauseSetting>()

    private inline fun <T> runLocked(
        transaction: StoreTransaction,
        block: () -> T,
    ): T {
        requireOwnTransaction(transaction)
        return synchronized(rows, block)
    }

    override fun pause(
        transaction: StoreTransaction,
        taskType: String,
        reason: String,
        pausedBy: String?,
        now: Instant,
    ): Boolean =
        runLocked(transaction) {
            rows.putIfAbsent(taskType, PauseSetting(taskType, reason, pausedBy, now)) ==
                null
        }

    override fun resume(
        transaction: StoreTransaction,
        taskType: String,
    ): Boolean = runLocked(transaction) { rows.remove(taskType) != null }

    override fun readPauses(transaction: StoreTransaction): List<PauseSetting> =
        runLocked(transaction) { rows.values.toList() }

    override fun readPausedTypes(transaction: StoreTransaction): Set<String> =
        runLocked(transaction) { rows.keys.toSet() }
}
