package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.ExecutionTimeoutSetting
import io.github.pendenzlib.schema.ExecutionTimeoutColumnMapping
import io.github.pendenzlib.store.ExecutionTimeoutStore
import io.github.pendenzlib.store.StoreTransaction
import java.time.Duration
import java.time.temporal.ChronoUnit

/** The [ExecutionTimeoutStore] half of [JdbcTaskStore] (ADR 0060). */
internal class JdbcExecutionTimeoutStore(
    private val sql: ExecutionTimeoutSql,
    private val columns: ExecutionTimeoutColumnMapping,
) : ExecutionTimeoutStore {
    override fun setTimeout(
        tx: StoreTransaction,
        type: String,
        timeout: Duration,
    ) {
        val micros = Math.multiplyExact(timeout.seconds, MICROS_PER_SECOND) + timeout.nano / NANOS_PER_MICRO
        tx.jdbc.update(sql.setTimeout) { bind ->
            bind.string(type)
            bind.long(micros)
        }
    }

    override fun removeTimeout(
        tx: StoreTransaction,
        type: String,
    ): Boolean = tx.jdbc.update(sql.removeTimeout) { bind -> bind.string(type) } == 1

    override fun timeouts(tx: StoreTransaction): List<ExecutionTimeoutSetting> =
        tx.jdbc.query(sql.timeouts, {}) { rs ->
            buildList {
                while (rs.next()) {
                    val timeout = Duration.of(rs.getLong(ExecutionTimeoutSql.TIMEOUT_MICROS), ChronoUnit.MICROS)
                    val byCalendar = rs.getInt(ExecutionTimeoutSql.TIMEOUT_MONTHS) != 0
                    add(ExecutionTimeoutSetting(rs.getString(columns.type), timeout, byCalendar))
                }
            }
        }

    private companion object {
        const val MICROS_PER_SECOND = 1_000_000L
        const val NANOS_PER_MICRO = 1_000
    }
}
