package io.github.pendenzlib.javaapi

import io.github.pendenzlib.connection.ConnectionProvider
import java.sql.Connection
import java.util.function.Function

/**
 * A [ConnectionProvider] Java code can implement: runs [runInTransaction]'s
 * block with a connection inside a transaction, blocking, and returns its
 * result. Register it with [PendenzJava.Builder.connectionProvider]. The
 * queue calls it on the thread that called the queue, so a provider may
 * look up a transaction bound to that thread.
 *
 * The queue is written for transactions at `READ COMMITTED`; a provider
 * that opens transactions of its own sets that level (ADR 0080).
 */
public interface BlockingConnectionProvider {
    @Throws(Exception::class)
    public fun <T> runInTransaction(block: Function<Connection, T>): T
}

/** The suspending provider the core takes, calling the blocking one on the caller's thread. */
internal fun BlockingConnectionProvider.asConnectionProvider(): ConnectionProvider =
    object : ConnectionProvider {
        override suspend fun <T> runInTransaction(block: (Connection) -> T): T =
            this@asConnectionProvider.runInTransaction { block(it) }
    }
