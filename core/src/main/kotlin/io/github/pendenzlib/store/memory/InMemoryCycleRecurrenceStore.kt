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
 * @param requireOwnTransaction refuses a transaction handle of another store.
 * @param hasOpenCycle whether a cycle of the type and creator has not ended; called under the lock.
 */
internal class InMemoryCycleRecurrenceStore(
    private val lock: Any,
    private val requireOwnTransaction: (StoreTransaction) -> Unit,
    private val hasOpenCycle: (type: String, createdBy: String) -> Boolean,
) : CycleRecurrenceStore {
    private val rows = TreeMap<String, CycleRecurrenceSetting>()

    private inline fun <T> runLocked(
        transaction: StoreTransaction,
        block: () -> T,
    ): T {
        requireOwnTransaction(transaction)
        return synchronized(lock, block)
    }

    override fun setRecurrence(
        transaction: StoreTransaction,
        setting: CycleRecurrenceSetting,
    ): Unit = runLocked(transaction) { rows[setting.taskType] = setting }

    override fun seedRecurrence(
        transaction: StoreTransaction,
        setting: CycleRecurrenceSetting,
    ): Unit = runLocked(transaction) { rows.putIfAbsent(setting.taskType, setting) }

    override fun removeRecurrence(
        transaction: StoreTransaction,
        taskType: String,
    ): Boolean = runLocked(transaction) { rows.remove(taskType) != null }

    override fun readRecurrences(transaction: StoreTransaction): List<CycleRecurrenceSetting> =
        runLocked(transaction) {
            rows.values.toList()
        }

    override fun readTypesWithoutOpenCycle(
        transaction: StoreTransaction,
        taskTypes: Collection<String>,
        creatorPrefix: String,
    ): List<String> =
        runLocked(transaction) {
            rows.values
                .filter {
                    it.enabled && it.taskType in taskTypes &&
                        !hasOpenCycle(it.taskType, creatorPrefix + it.taskType)
                }.map { it.taskType }
        }

    override fun lockEnabledRecurrence(
        transaction: StoreTransaction,
        taskType: String,
    ): CycleRecurrenceSetting? = runLocked(transaction) { rows[taskType]?.takeIf { it.enabled } }

    override fun <T> runExclusivePlanning(
        transaction: StoreTransaction,
        taskType: String,
        plan: () -> T,
    ): T = runLocked(transaction) { plan() }
}
