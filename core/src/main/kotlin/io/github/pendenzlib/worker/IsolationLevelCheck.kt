package io.github.pendenzlib.worker

import io.github.pendenzlib.CancellationUtils.rethrowWhenStopped
import io.github.pendenzlib.store.TaskStore
import org.slf4j.LoggerFactory
import java.sql.Connection

/**
 * Reads the isolation level a worker's transactions have, once at its start, and warns when it keeps one
 * snapshot for the whole transaction (ADR 0080). It never stops the worker.
 *
 * @param workerId names the worker in the log.
 * @param taskStore opens the transaction whose level is read; a store without a database has none.
 */
internal class IsolationLevelCheck(
    private val workerId: String,
    private val taskStore: TaskStore<*>,
) {
    private val log = LoggerFactory.getLogger(IsolationLevelCheck::class.java)

    /** Asks in a transaction that may write, the path of a poll. A store that names no level is not checked. */
    @Suppress("TooGenericExceptionCaught") // whatever the database throws, the worker goes on; the poll reports it
    suspend fun check() {
        val level =
            try {
                taskStore.runInTransaction { taskStore.readIsolationLevel(it) }
            } catch (exception: Exception) {
                // Only the worker's own stop ends its start; a timeout of the store is a failure like any other
                rethrowWhenStopped(exception)
                log.debug("worker {} could not read the isolation level of its transactions", workerId, exception)
                null
            }
        when (level) {
            Connection.TRANSACTION_REPEATABLE_READ -> warn("REPEATABLE READ", REPEATABLE_READ_EFFECT)
            Connection.TRANSACTION_SERIALIZABLE -> warn("SERIALIZABLE", SERIALIZABLE_EFFECT)
        }
    }

    private fun warn(
        levelName: String,
        effect: String,
    ) {
        log.warn(
            "the transactions of worker {} run at {}, the queue is written for READ COMMITTED: a step that waits " +
                "for a lock can then read what is out of date; {} (ADR 0080)",
            workerId,
            levelName,
            effect,
        )
    }

    private companion object {
        const val REPEATABLE_READ_EFFECT =
            "resource limits and rates can be exceeded, and a cycle can be finished while a restarted task is open"
        const val SERIALIZABLE_EFFECT =
            "beside a queue at READ COMMITTED resource limits and rates can be exceeded, a cycle can be finished " +
                "while a restarted task is open, and a poll can fail with a serialization failure and is tried again"
    }
}
