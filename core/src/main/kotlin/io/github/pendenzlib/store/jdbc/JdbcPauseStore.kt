package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.PauseSetting
import io.github.pendenzlib.schema.PauseColumnMapping
import io.github.pendenzlib.store.PauseStore
import io.github.pendenzlib.store.StoreTransaction
import java.time.Instant

/**
 * The [PauseStore] half of [JdbcTaskStore] (ADR 0087).
 *
 * @param sql the statements of the dialect for the table.
 * @param columns the names of the table's columns, to read them from a result.
 */
internal class JdbcPauseStore(
    private val sql: PauseSql,
    private val columns: PauseColumnMapping,
) : PauseStore {
    override fun pause(
        transaction: StoreTransaction,
        taskType: String,
        reason: String,
        pausedBy: String?,
        now: Instant,
    ): Boolean =
        transaction.jdbc.update(sql.pause) { bind ->
            bind.setString(taskType)
            bind.setString(reason)
            bind.setString(pausedBy)
            bind.setInstant(now)
        } == 1

    override fun resume(
        transaction: StoreTransaction,
        taskType: String,
    ): Boolean = transaction.jdbc.update(sql.resume) { bind -> bind.setString(taskType) } == 1

    override fun readPauses(transaction: StoreTransaction): List<PauseSetting> =
        transaction.jdbc.runQuery(sql.readPauses, {}) { resultSet ->
            buildList {
                while (resultSet.next()) {
                    add(
                        PauseSetting(
                            resultSet.getString(columns.type),
                            resultSet.getString(columns.reason),
                            resultSet.getString(columns.pausedBy),
                            checkNotNull(resultSet.getInstant(columns.pausedAt)),
                        ),
                    )
                }
            }
        }

    override fun readPausedTypes(transaction: StoreTransaction): Set<String> =
        transaction.jdbc.runQuery(sql.readPausedTypes, {}) { resultSet ->
            buildSet { while (resultSet.next()) add(resultSet.getString(columns.type)) }
        }
}
