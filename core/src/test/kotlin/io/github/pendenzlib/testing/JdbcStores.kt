package io.github.pendenzlib.testing

import io.github.pendenzlib.connection.DataSourceConnectionProvider
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.ExecutionTimeoutTable
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.PauseTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.jdbc.JdbcTaskStore
import javax.sql.DataSource

/**
 * A [JdbcTaskStore] on [table] with every sub-store, for the contract tests of the stores. Creates the table of
 * each sub-store beside [table], named after it with the suffix `_limit`, `_cycle`, `_block`, `_rate`, `_start`,
 * `_recurrence`, `_timeout` or `_pause`. The store takes its connections from [storeDataSource].
 */
fun PostgresDatabase.createJdbcStore(
    table: TaskTable<Long> = createTable(),
    payloadColumns: List<PayloadColumn> = listOf(PayloadColumn("payload", SqlType.JSONB)),
    storeDataSource: DataSource = dataSource,
): JdbcTaskStore<Long> {
    val limits = ResourceLimitTable(name = "${table.name}_limit")
    val cycles = CycleTable(IdType.BIGINT, "${table.name}_cycle")
    sql(PostgresDdlGenerator.createResourceLimitTable(limits))
    sql(PostgresDdlGenerator.createCycleTable(cycles))
    val blocks = ResourceBlockTable(name = "${table.name}_block")
    sql(PostgresDdlGenerator.createResourceBlockTable(blocks))
    val rates = ResourceRateTable(name = "${table.name}_rate")
    val starts = ResourceStartTable(name = "${table.name}_start")
    sql(PostgresDdlGenerator.createResourceRateTable(rates))
    sql(PostgresDdlGenerator.createResourceStartTable(starts))
    val recurrences = CycleRecurrenceTable(name = "${table.name}_recurrence")
    sql(PostgresDdlGenerator.createCycleRecurrenceTable(recurrences))
    val timeouts = ExecutionTimeoutTable(name = "${table.name}_timeout")
    sql(PostgresDdlGenerator.createExecutionTimeoutTable(timeouts))
    val pauses = PauseTable(name = "${table.name}_pause")
    sql(PostgresDdlGenerator.createPauseTable(pauses))
    return JdbcTaskStore(
        table,
        DataSourceConnectionProvider(storeDataSource),
        payloadColumns,
        limitTable = limits,
        cycleTable = cycles,
        blockTable = blocks,
        rateTable = rates,
        startTable = starts,
        recurrenceTable = recurrences,
        timeoutTable = timeouts,
        pauseTable = pauses,
    )
}
