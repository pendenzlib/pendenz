package io.github.pendenzlib

import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import java.time.Instant

/**
 * Moves due `SCHEDULED` and `RETRY_PENDING` tasks to `PENDING` at the
 * start of a poll, a batch at a time: the ids are read, the longest due
 * first, and then written (ADR 0050). The promotion covers the whole
 * table, not the task types of the worker.
 */
internal class Promotion<ID : Any>(
    private val store: TaskStore<ID>,
    private val batchSize: Int,
) {
    /**
     * Promotes one batch inside the poll's transaction. Returns whether the
     * batch was full, which means more may be due than this poll moved.
     */
    fun promote(
        tx: StoreTransaction,
        now: Instant,
    ): Boolean {
        val ids = store.dueIds(tx, now, batchSize, emptyList())
        if (ids.isEmpty()) return false
        store.promote(tx, ids, now)
        return ids.size == batchSize
    }
}
