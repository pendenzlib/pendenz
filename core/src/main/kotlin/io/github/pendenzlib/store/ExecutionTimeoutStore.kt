package io.github.pendenzlib.store

import io.github.pendenzlib.ExecutionTimeoutSetting
import java.time.Duration

/**
 * The execution timeout table (ADR 0060): one row per task type. A poll
 * that has claimed reads the rows in its transaction and hands the tasks
 * their timeouts.
 */
public interface ExecutionTimeoutStore {
    /**
     * Inserts or updates the timeout of [taskType].
     *
     * @param timeout how long a run of the type may take; at least one millisecond, which the queue checks before the
     *   call.
     */
    public fun setTimeout(
        transaction: StoreTransaction,
        taskType: String,
        timeout: Duration,
    )

    /** Removes the row of [taskType]; returns whether a row went. */
    public fun removeTimeout(
        transaction: StoreTransaction,
        taskType: String,
    ): Boolean

    /** Every row, by type, also those a worker cannot use. */
    public fun readTimeouts(transaction: StoreTransaction): List<ExecutionTimeoutSetting>
}
