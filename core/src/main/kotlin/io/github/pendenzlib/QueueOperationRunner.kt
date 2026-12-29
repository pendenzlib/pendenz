package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleEvent
import io.github.pendenzlib.listener.CallerContextProvider
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import java.sql.Connection

/** The events of one operation, held until its transaction has committed (ADR 0032). */
internal class ListenerEventBuffer<ID : Any> {
    private val pending = ArrayList<(TaskListener<ID>) -> Unit>()

    fun add(event: (TaskListener<ID>) -> Unit) {
        pending += event
    }

    /** A cycle operation other than a start, reported as `onCycleMoved`. */
    fun addCycleMoved(event: CycleEvent<ID>) = add { it.onCycleMoved(event) }

    fun deliver(listener: TaskListener<ID>) = pending.forEach { it(listener) }
}

/**
 * How an operation of the queue runs: in a transaction of the store or in the caller's, with its events
 * delivered once that is safe (ADR 0032), and with the caller's identity where a call leaves it out (ADR 0036).
 *
 * @param taskStore opens the transaction of an operation that is not given a connection.
 * @param taskListener gets the events once the transaction of the operation is committed, or at the end of the
 *   operation in a transaction of the caller.
 * @property callerContextProvider names actor and correlation id where a call leaves them out.
 */
internal class QueueOperationRunner<ID : Any>(
    private val taskStore: TaskStore<ID>,
    private val taskListener: TaskListener<ID>,
    val callerContextProvider: CallerContextProvider,
) {
    /** Runs [block] in a transaction of the store and reports its events once that has committed. */
    suspend fun <T> runWithEvents(block: (StoreTransaction, ListenerEventBuffer<ID>) -> T): T {
        val (result, events) =
            taskStore.runInTransaction { transaction ->
                ListenerEventBuffer<ID>().let { block(transaction, it) to it }
            }
        taskStore.runAfterCommit { events.deliver(taskListener) }
        return result
    }

    /** Runs [block] in the caller's transaction and reports its events on return; the caller commits later. */
    fun <T> runWithEventsOnConnection(
        connection: Connection,
        block: (StoreTransaction, ListenerEventBuffer<ID>) -> T,
    ): T {
        val events = ListenerEventBuffer<ID>()
        return block(taskStore.wrapConnection(connection), events).also { events.deliver(taskListener) }
    }

    /** [given], or the caller's identity from the defaults when it is null; read on the caller's thread. */
    fun resolveActor(given: String?): String? = given ?: callerContextProvider.resolveActor()

    fun resolveCorrelationId(given: String?): String? = given ?: callerContextProvider.resolveCorrelationId()
}
