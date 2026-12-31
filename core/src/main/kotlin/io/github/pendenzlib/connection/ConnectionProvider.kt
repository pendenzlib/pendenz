package io.github.pendenzlib.connection

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/**
 * Hands the library a connection inside a transaction.
 *
 * The default implementation opens a connection from a [DataSource], runs the
 * block with auto-commit off and commits or rolls back. Applications whose
 * transactions are managed elsewhere, for example by Spring, implement this
 * interface to return the connection bound to the current transaction.
 *
 * For every operation that takes no explicit connection, the queue calls
 * [runInTransaction] on the thread of the calling coroutine, without switching
 * dispatchers first. A provider may therefore look up a transaction bound
 * to that thread, as Spring binds its transactions; whether it then moves
 * the blocking work elsewhere is its own decision. See ADR 0023.
 *
 * The queue is written for transactions at `READ COMMITTED`. At
 * `REPEATABLE READ` or `SERIALIZABLE` a step that waits for a lock can read
 * what is out of date: resource limits and rates can be exceeded, at
 * `SERIALIZABLE` beside a queue at another level. A provider that opens
 * transactions of its own sets the level; see ADR 0080.
 *
 * A worker limits how long its own transactions wait for the database. A
 * provider that opens transactions of its own finds the limit as
 * [TransactionTimeLimit] in the coroutine context; one that does not look
 * for it works without a limit.
 *
 * A limit of the provider's own belongs on the connection or its statements.
 * A `withTimeout` around the whole transaction does not interrupt a blocking
 * driver: it can throw after the commit, and the caller then takes a
 * transaction that was committed for one that failed. A worker writes the
 * outcome of a run again in that case, finds the row changed and reports
 * [io.github.pendenzlib.listener.TaskListener.onOutcomeDropped].
 */
public interface ConnectionProvider {
    /** Runs [block] with a connection inside a transaction and returns its result. */
    public suspend fun <T> runInTransaction(block: (Connection) -> T): T

    /**
     * Like [runInTransaction] for a [block] that only reads, so a provider may
     * join a read-only transaction it would refuse a write in. The same as
     * [runInTransaction] unless a provider says otherwise.
     */
    public suspend fun <T> runInReadTransaction(block: (Connection) -> T): T = runInTransaction(block)

    /**
     * Runs [action] once the transaction [runInTransaction] has just returned
     * from is committed, and never when it rolls back. The queue calls it
     * right after [runInTransaction] returns, on the same thread. The default
     * runs it at once, which is right for a provider that commits before
     * [runInTransaction] returns; one that joins a transaction it does not
     * commit defers it to that commit (ADR 0032).
     */
    public fun runAfterCommit(action: () -> Unit) {
        action()
    }
}

/**
 * Puts auto-commit back. The connection is closed right after, so a failure here must not hide what
 * happened in the transaction; a pool resets the flag on return anyway. A connection that is closed
 * already, as the driver does when its network timeout is over, has nothing to put back.
 */
private fun restoreAutoCommit(
    connection: Connection,
    autoCommit: Boolean,
) {
    try {
        if (!connection.isClosed) connection.autoCommit = autoCommit
    } catch (exception: SQLException) {
        LoggerFactory
            .getLogger(
                DataSourceConnectionProvider::class.java,
            ).warn("could not restore auto-commit", exception)
    }
}

/** As many threads as `Dispatchers.IO` has by default. */
private const val CONNECTION_THREAD_COUNT = 64

/**
 * Threads of their own beside those of `Dispatchers.IO`: handlers that block all of those would otherwise keep
 * the heartbeats of their own tasks from the database (ADR 0005).
 */
private val CONNECTION_DISPATCHER = Dispatchers.IO.limitedParallelism(CONNECTION_THREAD_COUNT)

/** The first statement of a transaction the library opens; it holds for that transaction only (ADR 0080). */
private const val SET_READ_COMMITTED_SQL = "SET TRANSACTION ISOLATION LEVEL READ COMMITTED"

/**
 * Opens a fresh connection per call and manages the transaction itself. Every
 * transaction runs at `READ COMMITTED`, whatever the default of the
 * connection is; the connection goes back with the level it had (ADR 0080).
 *
 * The transaction has begun when the block runs, so
 * [Connection.setTransactionIsolation] and [Connection.setReadOnly] throw
 * there. A provider that wraps this one runs `SET TRANSACTION ISOLATION
 * LEVEL` or `SET TRANSACTION READ ONLY` as its first statement instead.
 *
 * With a [TransactionTimeLimit] in the coroutine context it sets
 * `statement_timeout`, `idle_in_transaction_session_timeout` and
 * `lock_timeout` for the transaction and [Connection.setNetworkTimeout] until
 * its end. Shorter values of the session and of the connection stay.
 *
 * @param dataSource gives one connection per transaction; the connection is closed at the end, which returns it to a
 *   pool.
 * @param dispatcher where the transactions run; by default up to 64 threads that handlers on
 *   `Dispatchers.IO` do not take. On a dispatcher whose threads handlers can block, a heartbeat
 *   waits for them, and the lock of a running task can expire.
 */
public class DataSourceConnectionProvider
    @JvmOverloads
    constructor(
        private val dataSource: DataSource,
        private val dispatcher: CoroutineDispatcher = CONNECTION_DISPATCHER,
    ) : ConnectionProvider {
        private val timeLimiter = ConnectionTimeLimiter()

        // Anything thrown by the block must roll back the transaction before it propagates.
        @Suppress("TooGenericExceptionCaught")
        override suspend fun <T> runInTransaction(block: (Connection) -> T): T =
            withContext(dispatcher) {
                val limit = currentCoroutineContext()[TransactionTimeLimit]
                dataSource.connection.use { connection ->
                    // Before the first statement, so that it, the commit and the rollback are limited as well
                    val previousNetworkTimeout = limit?.let { timeLimiter.applyNetworkTimeout(connection, it) }
                    val previousAutoCommit = connection.autoCommit
                    connection.autoCommit = false
                    var lockWaitEndsAt: Long? = null
                    try {
                        if (limit == null) {
                            connection.createStatement().use { it.execute(SET_READ_COMMITTED_SQL) }
                        } else {
                            lockWaitEndsAt =
                                timeLimiter.startLimitedTransaction(connection, SET_READ_COMMITTED_SQL, limit)
                        }
                        val result = block(connection)
                        connection.commit()
                        result
                    } catch (exception: Throwable) {
                        lockWaitEndsAt?.let { timeLimiter.markLockWaitAtLimit(exception, it) }
                        // The block's failure is the one to report; a failed rollback travels along with it
                        try {
                            connection.rollback()
                        } catch (rollback: SQLException) {
                            exception.addSuppressed(rollback)
                        }
                        throw exception
                    } finally {
                        restoreAutoCommit(connection, previousAutoCommit)
                        previousNetworkTimeout?.let { timeLimiter.restoreNetworkTimeout(connection, it) }
                    }
                }
            }
    }
