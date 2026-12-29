package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.ExecutionTimeoutSetting
import io.github.pendenzlib.schema.ExecutionTimeoutColumnMapping
import io.github.pendenzlib.store.ExecutionTimeoutStore
import io.github.pendenzlib.store.StoreTransaction
import java.time.Duration
import java.time.temporal.ChronoUnit

/**
 * The [ExecutionTimeoutStore] half of [JdbcTaskStore] (ADR 0060).
 *
 * @param sql the statements of the dialect for the table.
 * @param columns the names of the table's columns, to read them from a result.
 */
internal class JdbcExecutionTimeoutStore(
    private val sql: ExecutionTimeoutSql,
    private val columns: ExecutionTimeoutColumnMapping,
) : ExecutionTimeoutStore {
    override fun setTimeout(
        transaction: StoreTransaction,
        taskType: String,
        timeout: Duration,
    ) {
        val micros = Math.multiplyExact(timeout.seconds, MICROS_PER_SECOND) + timeout.nano / NANOS_PER_MICRO
        transaction.jdbc.update(sql.setTimeout) { bind ->
            bind.setString(taskType)
            bind.setLong(micros)
        }
    }

    override fun removeTimeout(
        transaction: StoreTransaction,
        taskType: String,
    ): Boolean = transaction.jdbc.update(sql.removeTimeout) { bind -> bind.setString(taskType) } == 1

    override fun readTimeouts(transaction: StoreTransaction): List<ExecutionTimeoutSetting> =
        transaction.jdbc.runQuery(sql.readTimeouts, {}) { resultSet ->
            buildList {
                while (resultSet.next()) {
                    val timeout =
                        Duration.of(
                            resultSet.getLong(ExecutionTimeoutSql.TIMEOUT_MICROS_ALIAS),
                            ChronoUnit.MICROS,
                        )
                    val byCalendar = resultSet.getInt(ExecutionTimeoutSql.TIMEOUT_MONTHS_ALIAS) != 0
                    add(ExecutionTimeoutSetting(resultSet.getString(columns.type), timeout, byCalendar))
                }
            }
        }

    private companion object {
        const val MICROS_PER_SECOND = 1_000_000L
        const val NANOS_PER_MICRO = 1_000
    }
}
