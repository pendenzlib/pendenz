package io.github.pendenzlib.store

import io.github.pendenzlib.ExecutionTimeoutSetting
import java.time.Duration

/**
 * The execution timeout table (ADR 0060): one row per task type. A poll
 * that has claimed reads the rows in its transaction and hands the tasks
 * their timeouts.
 */
public interface ExecutionTimeoutStore {
    /** Inserts or updates the timeout of [type]. */
    public fun setTimeout(
        transaction: StoreTransaction,
        type: String,
        timeout: Duration,
    )

    /** Removes the row of [type]; returns whether a row went. */
    public fun removeTimeout(
        transaction: StoreTransaction,
        type: String,
    ): Boolean

    /** Every row, by type, also those a worker cannot use. */
    public fun readTimeouts(transaction: StoreTransaction): List<ExecutionTimeoutSetting>
}
