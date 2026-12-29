package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.schema.CycleRecurrenceColumnMapping
import io.github.pendenzlib.store.CycleRecurrenceStore
import io.github.pendenzlib.store.StoreTransaction
import java.sql.ResultSet
import java.time.Duration

/**
 * The [CycleRecurrenceStore] half of [JdbcTaskStore] (ADR 0059).
 *
 * @param sql the statements of the dialect for the table.
 * @param columns the names of the table's columns, to read them from a result.
 */
internal class JdbcCycleRecurrenceStore(
    private val sql: CycleRecurrenceSql,
    private val columns: CycleRecurrenceColumnMapping,
) : CycleRecurrenceStore {
    override fun setRecurrence(
        transaction: StoreTransaction,
        setting: CycleRecurrenceSetting,
    ) {
        transaction.jdbc.update(sql.setRecurrence) { bind -> bindSetting(bind, setting) }
    }

    override fun seedRecurrence(
        transaction: StoreTransaction,
        setting: CycleRecurrenceSetting,
    ) {
        transaction.jdbc.update(sql.seedRecurrence) { bind -> bindSetting(bind, setting) }
    }

    private fun bindSetting(
        bind: SqlParameterBinder,
        setting: CycleRecurrenceSetting,
    ) {
        bind.setString(setting.taskType)
        bind.setBoolean(setting.enabled)
        bind.setLong(setting.interval?.toMillis())
        bind.setString(setting.cron)
        bind.setString(setting.zone)
        bind.setInstant(setting.anchor)
    }

    override fun removeRecurrence(
        transaction: StoreTransaction,
        taskType: String,
    ): Boolean = transaction.jdbc.update(sql.removeRecurrence) { bind -> bind.setString(taskType) } == 1

    override fun readRecurrences(transaction: StoreTransaction): List<CycleRecurrenceSetting> =
        transaction.jdbc.runQuery(sql.readRecurrences, {
        }) { resultSet -> buildList { while (resultSet.next()) add(resultSet.readSetting()) } }

    override fun readTypesWithoutOpenCycle(
        transaction: StoreTransaction,
        taskTypes: Collection<String>,
        creatorPrefix: String,
    ): List<String> {
        if (taskTypes.isEmpty()) return emptyList()
        val connection = transaction.jdbc
        return connection.runQuery(sql.readTypesWithoutOpenCycle, { bind ->
            bind.setStringArray(connection, taskTypes)
            bind.setString(creatorPrefix)
        }) { resultSet -> buildList { while (resultSet.next()) add(resultSet.getString(columns.type)) } }
    }

    override fun lockEnabledRecurrence(
        transaction: StoreTransaction,
        taskType: String,
    ): CycleRecurrenceSetting? =
        transaction.jdbc.runQuery(
            sql.lockEnabledRecurrence,
            { bind -> bind.setString(taskType) },
        ) { resultSet -> if (resultSet.next()) resultSet.readSetting() else null }

    private fun ResultSet.readSetting(): CycleRecurrenceSetting {
        val millis = getLong(CycleRecurrenceSql.INTERVAL_MILLIS_ALIAS)
        val interval = if (wasNull()) null else Duration.ofMillis(millis)
        return CycleRecurrenceSetting(
            taskType = getString(columns.type),
            enabled = getBoolean(columns.enabled),
            interval = interval,
            cron = getString(columns.cron),
            zone = getString(columns.zone),
            isIntervalCalendarBased = getInt(CycleRecurrenceSql.INTERVAL_MONTHS_ALIAS) != 0,
            anchor = getInstant(columns.anchor),
        )
    }
}
