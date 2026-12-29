package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.resource.ResourceBlock
import io.github.pendenzlib.schema.ResourceBlockColumnMapping
import io.github.pendenzlib.store.ResourceBlockStore
import io.github.pendenzlib.store.StoreTransaction
import java.time.Instant

/**
 * The [ResourceBlockStore] half of [JdbcTaskStore] (ADR 0035).
 *
 * @param sql the statements of the dialect for the table.
 * @param columns the names of the table's columns, to read them from a result.
 */
internal class JdbcResourceBlockStore(
    private val sql: ResourceBlockSql,
    private val columns: ResourceBlockColumnMapping,
) : ResourceBlockStore {
    override fun block(
        transaction: StoreTransaction,
        name: String,
        blockedUntil: Instant,
        reason: String,
        now: Instant,
    ) {
        transaction.jdbc.update(sql.block) { bind ->
            bind.setString(name)
            bind.setInstant(blockedUntil)
            bind.setString(reason)
            bind.setInstant(now)
        }
    }

    override fun unblock(
        transaction: StoreTransaction,
        name: String,
    ): Boolean = transaction.jdbc.update(sql.unblock) { bind -> bind.setString(name) } == 1

    override fun readBlocks(transaction: StoreTransaction): List<ResourceBlock> =
        transaction.jdbc.runQuery(sql.readBlocks, {}) { resultSet ->
            buildList {
                while (resultSet.next()) {
                    add(
                        ResourceBlock(
                            resultSet.getString(columns.name),
                            checkNotNull(resultSet.getInstant(columns.blockedUntil)),
                            resultSet.getString(columns.reason),
                            checkNotNull(resultSet.getInstant(columns.blockedAt)),
                        ),
                    )
                }
            }
        }

    override fun readActiveBlocks(
        transaction: StoreTransaction,
        now: Instant,
    ): List<String> =
        transaction.jdbc.runQuery(sql.readActiveBlocks, { bind -> bind.setInstant(now) }) { resultSet ->
            buildList { while (resultSet.next()) add(resultSet.getString(columns.name)) }
        }

    override fun deleteExpired(
        transaction: StoreTransaction,
        now: Instant,
    ): Int = transaction.jdbc.update(sql.deleteExpired) { bind -> bind.setInstant(now) }
}
