package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.schema.CycleRecurrenceColumnMapping
import io.github.pendenzlib.store.CycleRecurrenceStore
import io.github.pendenzlib.store.StoreTransaction
import java.sql.ResultSet
import java.time.Duration

/** The [CycleRecurrenceStore] half of [JdbcTaskStore] (ADR 0059). */
internal class JdbcCycleRecurrenceStore(
    private val sql: CycleRecurrenceSql,
    private val columns: CycleRecurrenceColumnMapping,
) : CycleRecurrenceStore {
    override fun setRecurrence(
        tx: StoreTransaction,
        setting: CycleRecurrenceSetting,
    ) {
        tx.jdbc.update(sql.setRecurrence) { bind -> bindSetting(bind, setting) }
    }

    override fun seedRecurrence(
        tx: StoreTransaction,
        setting: CycleRecurrenceSetting,
    ) {
        tx.jdbc.update(sql.seedRecurrence) { bind -> bindSetting(bind, setting) }
    }

    private fun bindSetting(
        bind: Binder,
        setting: CycleRecurrenceSetting,
    ) {
        bind.string(setting.type)
        bind.boolean(setting.enabled)
        bind.long(setting.every?.toMillis())
        bind.string(setting.cron)
        bind.string(setting.zone)
        bind.instant(setting.anchor)
    }

    override fun removeRecurrence(
        tx: StoreTransaction,
        type: String,
    ): Boolean = tx.jdbc.update(sql.removeRecurrence) { bind -> bind.string(type) } == 1

    override fun recurrences(tx: StoreTransaction): List<CycleRecurrenceSetting> =
        tx.jdbc.query(sql.recurrences, {}) { rs -> buildList { while (rs.next()) add(rs.setting()) } }

    override fun typesToPlanFor(
        tx: StoreTransaction,
        types: Collection<String>,
        creatorPrefix: String,
    ): List<String> {
        if (types.isEmpty()) return emptyList()
        val connection = tx.jdbc
        return connection.query(sql.typesToPlanFor, { bind ->
            bind.stringArray(connection, types)
            bind.string(creatorPrefix)
        }) { rs -> buildList { while (rs.next()) add(rs.getString(columns.type)) } }
    }

    override fun lockEnabled(
        tx: StoreTransaction,
        type: String,
    ): CycleRecurrenceSetting? =
        tx.jdbc.query(sql.lockEnabled, { bind -> bind.string(type) }) { rs -> if (rs.next()) rs.setting() else null }

    private fun ResultSet.setting(): CycleRecurrenceSetting {
        val millis = getLong(CycleRecurrenceSql.EVERY_MILLIS)
        val every = if (wasNull()) null else Duration.ofMillis(millis)
        return CycleRecurrenceSetting(
            type = getString(columns.type),
            enabled = getBoolean(columns.enabled),
            every = every,
            cron = getString(columns.cron),
            zone = getString(columns.zone),
            everyByCalendar = getInt(CycleRecurrenceSql.EVERY_MONTHS) != 0,
            anchor = instant(columns.anchor),
        )
    }
}
