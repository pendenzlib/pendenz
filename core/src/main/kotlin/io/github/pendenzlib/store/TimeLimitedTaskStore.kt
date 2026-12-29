package io.github.pendenzlib.store

import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.connection.TransactionTimeLimit
import kotlinx.coroutines.withContext

/**
 * [inner] as a worker uses it for its own transactions: each runs with [limit] in the coroutine context
 * (ADR 0084). The limit is set around the one call, so a handler and what it calls never see it.
 *
 * @param inner the store whose transactions are limited; every other call goes to it as it is.
 * @param limit how long a statement of such a transaction may take, a wait for a lock included.
 */
internal class TimeLimitedTaskStore<ID : Any> private constructor(
    private val inner: TaskStore<ID>,
    private val limit: TransactionTimeLimit,
) : TaskStore<ID> by inner {
    override suspend fun <T> runInTransaction(block: (StoreTransaction) -> T): T =
        withContext(limit) { inner.runInTransaction(block) }

    override suspend fun <T> runInReadTransaction(block: (StoreTransaction) -> T): T =
        withContext(limit) { inner.runInReadTransaction(block) }

    companion object {
        /** [store] with the limit [options] ask for; [store] itself when they turn it off. */
        fun <ID : Any> of(
            store: TaskStore<ID>,
            options: WorkerOptions,
        ): TaskStore<ID> = options.transactionTimeLimit?.let { TimeLimitedTaskStore(store, it) } ?: store
    }
}
