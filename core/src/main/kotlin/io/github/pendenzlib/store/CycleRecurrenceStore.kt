package io.github.pendenzlib.store

import io.github.pendenzlib.cycle.CycleRecurrenceSetting

/**
 * The recurrence table of the cycles (ADR 0059): one row per task type.
 * The pass for cycles reads the rows that are switched on and plans the
 * next cycle of each under the lock of its row.
 *
 * Every operation runs in the transaction it is given and ends none: whoever opened it commits it or rolls it back.
 */
public interface CycleRecurrenceStore {
    /**
     * Inserts or updates the row of [setting].type. The row then holds every value of [setting], the ones that are null
     * included: a setting without an anchor clears the anchor of a row that had one. A store that keeps the anchor of
     * the old row turns a rule that counts from the end of a cycle into one at a fixed interval, and a store that keeps
     * no anchor at all turns every rule at a fixed interval into one that counts from the end (ADR 0069).
     */
    public fun setRecurrence(
        transaction: StoreTransaction,
        setting: CycleRecurrenceSetting,
    )

    /**
     * Inserts the row only where its type has none; an operator's change survives a restart.
     *
     * @param setting the row to insert, by the name of its task type.
     */
    public fun seedRecurrence(
        transaction: StoreTransaction,
        setting: CycleRecurrenceSetting,
    )

    /** Removes the row of [taskType]; returns whether a row went. */
    public fun removeRecurrence(
        transaction: StoreTransaction,
        taskType: String,
    ): Boolean

    /** Every row, by type. */
    public fun readRecurrences(transaction: StoreTransaction): List<CycleRecurrenceSetting>

    /**
     * Those of [taskTypes] that a pass has to plan for, by name: their row is switched on, and no cycle of the
     * type with the creator [creatorPrefix] plus the type is PLANNED, ACTIVE or PAUSED. Locks nothing; the
     * planning reads again under the lock of the row.
     */
    public fun readTypesWithoutOpenCycle(
        transaction: StoreTransaction,
        taskTypes: Collection<String>,
        creatorPrefix: String,
    ): List<String>

    /**
     * Locks the row of [taskType] until the transaction ends and returns it, when it is switched on, read under
     * the lock; null for a row that is switched off or gone, and null without waiting when another
     * transaction holds the row. In a transaction that keeps one snapshot, as under `REPEATABLE READ`, it
     * throws when another transaction has locked the row through this function and committed since that
     * snapshot: the caller would not see the cycle the other one planned.
     */
    public fun lockEnabledRecurrence(
        transaction: StoreTransaction,
        taskType: String,
    ): CycleRecurrenceSetting?

    /**
     * Runs [plan], the planning of the next cycle of [taskType], as one step: [lockEnabledRecurrence], the read of the
     * newest cycle and the insert of the planned one. No other planning for the type runs in between.
     *
     * A store on a database needs nothing for that: the lock of the row keeps others out until the
     * transaction of the caller ends, which is what the default relies on. A store without transactions,
     * as the in-memory store, holds its lock over [plan].
     */
    public fun <T> runExclusivePlanning(
        transaction: StoreTransaction,
        taskType: String,
        plan: () -> T,
    ): T = plan()
}
