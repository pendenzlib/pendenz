package io.github.pendenzlib.spring

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.connection.DataSourceConnectionProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.springframework.jdbc.datasource.DataSourceUtils
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import javax.sql.DataSource

/**
 * A [ConnectionProvider] for applications whose transactions Spring
 * manages. See ADR 0023.
 *
 * - Called inside a Spring transaction, it runs the block on the calling
 *   thread with that transaction's connection. It neither commits nor
 *   rolls back nor marks the transaction rollback-only: an exception
 *   propagates, and the caller decides what becomes of the transaction.
 * - Inside a read-only transaction it joins for reading, such as
 *   [Pendenz.find] and [Pendenz.readTasks], and throws
 *   [IllegalStateException] for anything that writes. Inside a transaction that holds no connection of this data
 *   source it throws as well, instead of working beside the caller's
 *   transaction.
 * - Outside a transaction, as on a worker, it runs a JDBC transaction of
 *   its own on [dispatcher], bypassing the transaction manager, as the
 *   core's [DataSourceConnectionProvider] does. The time limit of a worker
 *   (ADR 0084) holds there and not in a transaction it joins.
 * - Listener events of an operation that joined a Spring transaction are
 *   delivered after that transaction commits, and dropped when it rolls
 *   back (ADR 0032).
 *
 * The constructor checks that [transactionManager] manages [dataSource].
 *
 * On PostgreSQL a failed statement aborts the whole transaction, so a
 * database error during an enqueue still ends the caller's transaction.
 * The task type and the payload are checked before the first statement.
 *
 * @param dataSource the data source of the queue's tables; a transaction is joined only when its connection comes from
 *   here.
 * @param transactionManager the manager whose transactions are joined; it is not asked to open one.
 * @param dispatcher where the transactions of its own run; by default up to 64 threads that handlers on
 *   `Dispatchers.IO` do not take, as in [DataSourceConnectionProvider].
 * @throws IllegalStateException when [transactionManager] is no
 *   `DataSourceTransactionManager`, `JdbcTransactionManager` or
 *   `JpaTransactionManager` over [dataSource], so that joining its
 *   transactions could fail silently. JTA is refused.
 */
public class SpringConnectionProvider
    @JvmOverloads
    constructor(
        dataSource: DataSource,
        transactionManager: PlatformTransactionManager,
        dispatcher: CoroutineDispatcher = CONNECTION_DISPATCHER,
    ) : ConnectionProvider {
        /** The key the transaction manager binds its connection under. */
        private val transactionalDataSource: DataSource = TransactionManagerCheck.check(dataSource, transactionManager)
        private val dataSourceConnectionProvider =
            DataSourceConnectionProvider(unwrapTransactionAwareness(dataSource), dispatcher)

        override suspend fun <T> runInTransaction(block: (Connection) -> T): T =
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                check(!TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
                    "the current transaction is read-only; Pendenz cannot write a task in it. " +
                        "Enqueue in a transaction that is not read-only"
                }
                runInActiveTransaction(block)
            } else {
                dataSourceConnectionProvider.runInTransaction(block)
            }

        override suspend fun <T> runInReadTransaction(block: (Connection) -> T): T =
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                runInActiveTransaction(block)
            } else {
                dataSourceConnectionProvider.runInTransaction(block)
            }

        override fun runAfterCommit(action: () -> Unit) {
            // Only a joined transaction is still open here; an own one has committed already
            if (TransactionSynchronizationManager.isActualTransactionActive() &&
                TransactionSynchronizationManager.isSynchronizationActive()
            ) {
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun afterCommit() = action()
                    },
                )
            } else {
                action()
            }
        }

        private fun <T> runInActiveTransaction(block: (Connection) -> T): T {
            check(TransactionSynchronizationManager.hasResource(transactionalDataSource)) {
                "a transaction is active on this thread but holds no connection of Pendenz' data source; " +
                    "it belongs to another transaction manager or data source, and Pendenz does not write beside it. " +
                    "Give Pendenz that transaction manager and its data source, or enqueue outside this transaction"
            }
            val connection = DataSourceUtils.getConnection(transactionalDataSource)
            try {
                return block(connection)
            } finally {
                DataSourceUtils.releaseConnection(connection, transactionalDataSource)
            }
        }

        private companion object {
            /** Own transactions commit themselves; a transaction-aware proxy would hand out a joined connection. */
            fun unwrapTransactionAwareness(dataSource: DataSource): DataSource =
                (dataSource as? TransactionAwareDataSourceProxy)?.targetDataSource ?: dataSource
        }
    }

/** As many threads as `Dispatchers.IO` has by default. */
private const val CONNECTION_THREAD_COUNT = 64

/** Threads of their own beside those of `Dispatchers.IO`, for the reason the core's provider has them (ADR 0005). */
private val CONNECTION_DISPATCHER = Dispatchers.IO.limitedParallelism(CONNECTION_THREAD_COUNT)
