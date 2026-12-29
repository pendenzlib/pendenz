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
 * @param requireOwn refuses a transaction handle of another store.
 */
internal class InMemoryPauseStore(
    private val requireOwn: (StoreTransaction) -> Unit,
) : PauseStore {
    private val rows = TreeMap<String, PauseSetting>()

    private inline fun <T> runLocked(
        transaction: StoreTransaction,
        block: () -> T,
    ): T {
        requireOwn(transaction)
        return synchronized(rows, block)
    }

    override fun pause(
        transaction: StoreTransaction,
        type: String,
        reason: String,
        pausedBy: String?,
        now: Instant,
    ): Boolean = runLocked(transaction) { rows.putIfAbsent(type, PauseSetting(type, reason, pausedBy, now)) == null }

    override fun resume(
        transaction: StoreTransaction,
        type: String,
    ): Boolean = runLocked(transaction) { rows.remove(type) != null }

    override fun readPauses(transaction: StoreTransaction): List<PauseSetting> =
        runLocked(transaction) { rows.values.toList() }

    override fun readPausedTypes(transaction: StoreTransaction): Set<String> =
        runLocked(transaction) { rows.keys.toSet() }
}
