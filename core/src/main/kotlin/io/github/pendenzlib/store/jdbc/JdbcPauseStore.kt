package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.PauseSetting
import io.github.pendenzlib.schema.PauseColumnMapping
import io.github.pendenzlib.store.PauseStore
import io.github.pendenzlib.store.StoreTransaction
import java.time.Instant

/** The [PauseStore] half of [JdbcTaskStore] (ADR 0087). */
internal class JdbcPauseStore(
    private val sql: PauseSql,
    private val columns: PauseColumnMapping,
) : PauseStore {
    override fun pause(
        transaction: StoreTransaction,
        type: String,
        reason: String,
        pausedBy: String?,
        now: Instant,
    ): Boolean =
        transaction.jdbc.update(sql.pause) { bind ->
            bind.setString(type)
            bind.setString(reason)
            bind.setString(pausedBy)
            bind.setInstant(now)
        } == 1

    override fun resume(
        transaction: StoreTransaction,
        type: String,
    ): Boolean = transaction.jdbc.update(sql.resume) { bind -> bind.setString(type) } == 1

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
