package io.github.pendenzlib.store.memory

import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.store.CycleRecurrenceStore
import io.github.pendenzlib.store.StoreTransaction
import java.util.TreeMap

/**
 * The recurrence half of [InMemoryTaskStore] (ADR 0059). It shares the
 * lock of the store, which stands in for the lock of a row: the planning
 * of a cycle holds it from the read of the row to the insert of the cycle.
 *
 * @param lock the lock of the store.
 * @param requireOwn refuses a transaction handle of another store.
 * @param hasOpenCycle whether a cycle of the type and creator has not ended; called under the lock.
 */
internal class InMemoryCycleRecurrenceStore(
    private val lock: Any,
    private val requireOwn: (StoreTransaction) -> Unit,
    private val hasOpenCycle: (type: String, createdBy: String) -> Boolean,
) : CycleRecurrenceStore {
    private val rows = TreeMap<String, CycleRecurrenceSetting>()

    private inline fun <T> runLocked(
        transaction: StoreTransaction,
        block: () -> T,
    ): T {
        requireOwn(transaction)
        return synchronized(lock, block)
    }

    override fun setRecurrence(
        transaction: StoreTransaction,
        setting: CycleRecurrenceSetting,
    ): Unit = runLocked(transaction) { rows[setting.type] = setting }

    override fun seedRecurrence(
        transaction: StoreTransaction,
        setting: CycleRecurrenceSetting,
    ): Unit = runLocked(transaction) { rows.putIfAbsent(setting.type, setting) }

    override fun removeRecurrence(
        transaction: StoreTransaction,
        type: String,
    ): Boolean = runLocked(transaction) { rows.remove(type) != null }

    override fun readRecurrences(transaction: StoreTransaction): List<CycleRecurrenceSetting> =
        runLocked(transaction) {
            rows.values.toList()
        }

    override fun readTypesWithoutOpenCycle(
        transaction: StoreTransaction,
        types: Collection<String>,
        creatorPrefix: String,
    ): List<String> =
        runLocked(transaction) {
            rows.values
                .filter { it.enabled && it.type in types && !hasOpenCycle(it.type, creatorPrefix + it.type) }
                .map { it.type }
        }

    override fun lockEnabledRecurrence(
        transaction: StoreTransaction,
        type: String,
    ): CycleRecurrenceSetting? = runLocked(transaction) { rows[type]?.takeIf { it.enabled } }

    override fun <T> runExclusivePlanning(
        transaction: StoreTransaction,
        type: String,
        plan: () -> T,
    ): T = runLocked(transaction) { plan() }
}
