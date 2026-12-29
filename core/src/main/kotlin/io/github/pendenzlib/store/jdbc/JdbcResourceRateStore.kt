package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.resource.ResourceRate
import io.github.pendenzlib.schema.ResourceRateColumnMapping
import io.github.pendenzlib.schema.ResourceStartColumnMapping
import io.github.pendenzlib.store.ResourceRateStore
import io.github.pendenzlib.store.StoreTransaction
import java.time.Duration
import java.time.Instant

/**
 * The [ResourceRateStore] half of [JdbcTaskStore] (ADR 0040).
 *
 * @param sql the statements of the dialect for the two tables.
 * @param columns the names of the rate table's columns, to read them from a result.
 * @param startColumns the names of the start table's columns, to read them from a result.
 */
internal class JdbcResourceRateStore(
    private val sql: ResourceRateSql,
    private val columns: ResourceRateColumnMapping,
    private val startColumns: ResourceStartColumnMapping,
) : ResourceRateStore {
    override fun setRate(
        transaction: StoreTransaction,
        rate: ResourceRate,
    ) {
        transaction.jdbc.update(sql.setRate) { bind -> bindRate(bind, rate) }
    }

    override fun seedRate(
        transaction: StoreTransaction,
        rate: ResourceRate,
    ) {
        transaction.jdbc.update(sql.seedRate) { bind -> bindRate(bind, rate) }
    }

    private fun bindRate(
        bind: SqlParameterBinder,
        rate: ResourceRate,
    ) {
        bind.setString(rate.name)
        bind.setInt(rate.maxStarts)
        bind.setLong(rate.period.toMillis())
    }

    override fun removeRate(
        transaction: StoreTransaction,
        name: String,
    ): Boolean = transaction.jdbc.update(sql.removeRate) { bind -> bind.setString(name) } == 1

    override fun readRates(transaction: StoreTransaction): List<ResourceRate> =
        transaction.jdbc.runQuery(sql.readRates, {}) { resultSet ->
            buildList {
                while (resultSet.next()) {
                    val period = Duration.ofMillis(resultSet.getLong(ResourceRateSql.PERIOD_MILLIS_ALIAS))
                    add(ResourceRate(resultSet.getString(columns.name), resultSet.getInt(columns.maxStarts), period))
                }
            }
        }

    override fun countStartsPerResource(
        transaction: StoreTransaction,
        now: Instant,
    ): Map<String, Int> =
        transaction.jdbc.runQuery(
            sql.countStartsPerResource,
            { bind ->
                bind.setInstant(now)
                bind.setInstant(now)
            },
        ) { resultSet ->
            buildMap {
                while (resultSet.next()) {
                    put(
                        resultSet.getString(startColumns.resource),
                        resultSet.getInt(ResourceRateSql.STARTS_COUNT_ALIAS),
                    )
                }
            }
        }

    override fun recordStarts(
        transaction: StoreTransaction,
        resources: List<String>,
        now: Instant,
    ) {
        if (resources.isEmpty()) return
        val connection = transaction.jdbc
        connection.update(sql.recordStarts) { bind ->
            bind.setStringArray(connection, resources)
            bind.setInstant(now)
        }
    }

    override fun deleteStartsBefore(
        transaction: StoreTransaction,
        startedBefore: Instant,
    ): Int = transaction.jdbc.update(sql.deleteStartsBefore) { bind -> bind.setInstant(startedBefore) }
}
