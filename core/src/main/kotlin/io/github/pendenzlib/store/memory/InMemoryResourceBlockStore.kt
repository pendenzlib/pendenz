package io.github.pendenzlib.store.memory

import io.github.pendenzlib.resource.ResourceBlock
import io.github.pendenzlib.store.ResourceBlockStore
import io.github.pendenzlib.store.ResourceExclusion
import io.github.pendenzlib.store.StoreTransaction
import java.time.Instant
import java.util.TreeMap

/**
 * The block half of [InMemoryTaskStore] (ADR 0035). The claims do not read
 * it: the poll reads the active blocks and hands them to the claims in
 * their [ResourceExclusion], as with the database.
 *
 * @param requireOwnTransaction refuses a transaction handle of another store.
 */
internal class InMemoryResourceBlockStore(
    private val requireOwnTransaction: (StoreTransaction) -> Unit,
) : ResourceBlockStore {
    private val rows = TreeMap<String, ResourceBlock>()

    private inline fun <T> runLocked(
        transaction: StoreTransaction,
        block: () -> T,
    ): T {
        requireOwnTransaction(transaction)
        return synchronized(rows, block)
    }

    override fun block(
        transaction: StoreTransaction,
        name: String,
        blockedUntil: Instant,
        reason: String,
        now: Instant,
    ): Unit =
        runLocked(transaction) {
            val existing = rows[name]
            if (existing == null || !existing.blockedUntil.isAfter(blockedUntil)) {
                rows[name] = ResourceBlock(name, blockedUntil, reason, now)
            }
        }

    override fun unblock(
        transaction: StoreTransaction,
        name: String,
    ): Boolean = runLocked(transaction) { rows.remove(name) != null }

    override fun readBlocks(transaction: StoreTransaction): List<ResourceBlock> =
        runLocked(transaction) {
            rows.values.toList()
        }

    override fun readActiveBlocks(
        transaction: StoreTransaction,
        now: Instant,
    ): List<String> = runLocked(transaction) { rows.values.filter { it.blockedUntil.isAfter(now) }.map { it.name } }

    override fun deleteExpired(
        transaction: StoreTransaction,
        now: Instant,
    ): Int =
        runLocked(transaction) {
            val expiredBlockNames = rows.values.filterNot { it.blockedUntil.isAfter(now) }.map { it.name }
            expiredBlockNames.forEach { rows.remove(it) }
            expiredBlockNames.size
        }
}
