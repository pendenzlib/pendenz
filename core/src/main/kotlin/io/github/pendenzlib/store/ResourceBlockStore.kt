package io.github.pendenzlib.store

import io.github.pendenzlib.resource.ResourceBlock
import java.time.Instant

/**
 * The resource block table (ADR 0035). The blocks take effect in the
 * claims of [TaskStore]: the poll reads the active ones once and leaves
 * their resources out through [ResourceExclusion].
 *
 * Every operation runs in the transaction it is given and ends none: whoever opened it commits it or rolls it back.
 */
public interface ResourceBlockStore {
    /**
     * Blocks [name], a resource or a `LIKE` pattern, until [blockedUntil] with [reason], stamped [now]. An existing
     * block of the name that lasts longer stays as it is, so that two reports leave the later time and its reason.
     */
    public fun block(
        transaction: StoreTransaction,
        name: String,
        blockedUntil: Instant,
        reason: String,
        now: Instant,
    )

    /** Removes the block of [name]; returns whether a row went. */
    public fun unblock(
        transaction: StoreTransaction,
        name: String,
    ): Boolean

    /** Every block, expired or not, by name. */
    public fun readBlocks(transaction: StoreTransaction): List<ResourceBlock>

    /** The names of the blocks that last beyond [now]. */
    public fun readActiveBlocks(
        transaction: StoreTransaction,
        now: Instant,
    ): List<String>

    /** Deletes the blocks that ended at or before [now]; returns how many. */
    public fun deleteExpired(
        transaction: StoreTransaction,
        now: Instant,
    ): Int
}
