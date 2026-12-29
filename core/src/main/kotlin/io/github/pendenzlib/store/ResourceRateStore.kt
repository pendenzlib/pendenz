package io.github.pendenzlib.store

import io.github.pendenzlib.resource.ResourceRate
import java.time.Instant

/**
 * The resource rate table and the start table (ADR 0040). The rates take
 * effect in the claims of [TaskStore]: the poll counts the starts once
 * under the claim lock of [ResourceLimitStore] and leaves resources that
 * used their rate out through [ResourceExclusion].
 *
 * Every operation runs in the transaction it is given and ends none: whoever opened it commits it or rolls it back.
 */
public interface ResourceRateStore {
    /** Inserts or updates the rate for [rate].name. */
    public fun setRate(
        transaction: StoreTransaction,
        rate: ResourceRate,
    )

    /**
     * Inserts the rate only where no row for its name exists; an operator's change survives a restart.
     *
     * @param rate the row to insert, by its name.
     */
    public fun seedRate(
        transaction: StoreTransaction,
        rate: ResourceRate,
    )

    /** Removes the rate for [name]; returns whether a row went. */
    public fun removeRate(
        transaction: StoreTransaction,
        name: String,
    ): Boolean

    /** Every rate, by name. */
    public fun readRates(transaction: StoreTransaction): List<ResourceRate>

    /**
     * The starts per resource value inside the window of the rate that
     * matches it, the longest name winning: those after `now - per`. Values
     * without a rate, or without starts inside their window, are left out.
     *
     * @param now the time each window is counted back from; a start recorded after it counts too.
     */
    public fun countStartsPerResource(
        transaction: StoreTransaction,
        now: Instant,
    ): Map<String, Int>

    /** Records one start at [now] per entry of [resources]; a value listed twice started twice. */
    public fun recordStarts(
        transaction: StoreTransaction,
        resources: List<String>,
        now: Instant,
    )

    /** Deletes the starts at or before [startedBefore]; returns how many. */
    public fun deleteStartsBefore(
        transaction: StoreTransaction,
        startedBefore: Instant,
    ): Int
}
