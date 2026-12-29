package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.resource.ResourceLimit
import io.github.pendenzlib.schema.ResourceLimitColumnMapping
import io.github.pendenzlib.store.ResourceLimitStore
import io.github.pendenzlib.store.StoreTransaction

/**
 * The [ResourceLimitStore] half of [JdbcTaskStore].
 *
 * @param sql the statements of the dialect for the table.
 * @param columns the names of the table's columns, to read them from a result.
 */
internal class JdbcResourceLimitStore(
    private val sql: ResourceLimitSql,
    private val columns: ResourceLimitColumnMapping,
) : ResourceLimitStore {
    override fun setLimit(
        transaction: StoreTransaction,
        limit: ResourceLimit,
    ) {
        transaction.jdbc.update(sql.setLimit) { bind ->
            bind.setString(limit.name)
            bind.setInt(limit.maxRunning)
        }
    }

    override fun seedLimit(
        transaction: StoreTransaction,
        limit: ResourceLimit,
    ) {
        transaction.jdbc.update(sql.seedLimit) { bind ->
            bind.setString(limit.name)
            bind.setInt(limit.maxRunning)
        }
    }

    override fun removeLimit(
        transaction: StoreTransaction,
        name: String,
    ): Boolean = transaction.jdbc.update(sql.removeLimit) { bind -> bind.setString(name) } == 1

    override fun readLimits(transaction: StoreTransaction): List<ResourceLimit> =
        transaction.jdbc.runQuery(sql.readLimits, {}) { resultSet ->
            buildList {
                while (resultSet.next()) {
                    add(
                        ResourceLimit(resultSet.getString(columns.name), resultSet.getInt(columns.maxRunning)),
                    )
                }
            }
        }

    override fun acquireClaimLock(transaction: StoreTransaction) {
        transaction.jdbc.runQuery(sql.acquireClaimLock, {}) { resultSet -> resultSet.next() }
    }
}
