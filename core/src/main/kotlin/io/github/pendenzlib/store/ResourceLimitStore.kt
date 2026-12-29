package io.github.pendenzlib.store

import io.github.pendenzlib.resource.ResourceLimit

/**
 * The resource limit table (ADR 0017) and the lock that makes limits exact
 * across workers. The limits themselves take effect inside the claim
 * statements of [TaskStore], which read the table.
 *
 * Every operation runs in the transaction it is given and ends none: whoever opened it commits it or rolls it back.
 */
public interface ResourceLimitStore {
    /** Inserts or updates the limit for [limit].name. */
    public fun setLimit(
        transaction: StoreTransaction,
        limit: ResourceLimit,
    )

    /**
     * Inserts the limit only where no row for its name exists; an operator's change survives a restart.
     *
     * @param limit the row to insert, by its name.
     */
    public fun seedLimit(
        transaction: StoreTransaction,
        limit: ResourceLimit,
    )

    /** Removes the limit for [name]; returns whether a row went. */
    public fun removeLimit(
        transaction: StoreTransaction,
        name: String,
    ): Boolean

    /** Every limit, by name. */
    public fun readLimits(transaction: StoreTransaction): List<ResourceLimit>

    /**
     * Serialises claims across workers for the rest of the transaction, so
     * that two polls cannot both count below a limit and both claim.
     */
    public fun acquireClaimLock(transaction: StoreTransaction)
}
