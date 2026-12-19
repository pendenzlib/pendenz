package io.github.pendenzlib.javaapi.testing

import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.StoreClaimRequest
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskRunOutcome
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import kotlinx.coroutines.runBlocking
import java.sql.SQLException
import java.time.Instant

/**
 * An in-memory store for the Java tests whose tasks a worker can die with,
 * and which takes no failed attempt: what a table does whose trigger refuses
 * the row of an expired lock (ADR 0049).
 */
class DeadWorkerStore private constructor(
    private val inner: InMemoryTaskStore<Long>,
) : TaskStore<Long> by inner {
    constructor() : this(InMemoryTaskStore(IdType.BIGINT))

    override fun finish(
        transaction: StoreTransaction,
        id: Long,
        expectedVersion: Long,
        outcome: TaskRunOutcome,
        now: Instant,
    ): Boolean {
        if (outcome is TaskRunOutcome.Failed ||
            outcome is TaskRunOutcome.Retry
        ) {
            throw SQLException("this row is closed", "P0001")
        }
        return inner.finish(transaction, id, expectedVersion, outcome, now)
    }

    /** Claims the next due task of [type] at [now] as a worker that dies right after. */
    fun claimAndDie(
        type: String,
        now: Instant,
    ) {
        runBlocking {
            inner.runInTransaction { inner.claim(it, setOf(type), 1, StoreClaimRequest("dead-worker", now, now)) }
        }
    }
}
