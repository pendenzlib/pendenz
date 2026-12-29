package io.github.pendenzlib.store

import io.github.pendenzlib.PauseSetting
import java.time.Instant

/**
 * The pause table (ADR 0087): one row per paused task type, and one named [PauseSetting.WHOLE_QUEUE] while the
 * whole queue is paused. Every poll reads the paused types before it claims, and so does every start of a planned
 * cycle.
 *
 * Every operation runs in the transaction it is given and ends none: whoever opened it commits it or rolls it back.
 */
public interface PauseStore {
    /**
     * Inserts the pause of [taskType], stamped [now]; returns whether a row was inserted. An existing row stays as it
     * is.
     *
     * @param reason why the type is paused, for people.
     * @param pausedBy who paused it; null when nobody is named.
     */
    public fun pause(
        transaction: StoreTransaction,
        taskType: String,
        reason: String,
        pausedBy: String?,
        now: Instant,
    ): Boolean

    /** Removes the pause of [taskType]; returns whether a row went. */
    public fun resume(
        transaction: StoreTransaction,
        taskType: String,
    ): Boolean

    /** Every pause, by type. */
    public fun readPauses(transaction: StoreTransaction): List<PauseSetting>

    /** The type of every row, [PauseSetting.WHOLE_QUEUE] among them while the queue is paused. */
    public fun readPausedTypes(transaction: StoreTransaction): Set<String>
}
