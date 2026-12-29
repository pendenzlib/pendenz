package io.github.pendenzlib.schema

import io.github.pendenzlib.testing.PostgresDatabase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.sql.SQLException

/**
 * What the generated tables refuse when a row is written by hand. The
 * library checks its values itself; an operator's SQL has only the table.
 */
class PostgresDdlGeneratorEndToEndTest {
    private lateinit var names: Map<String, String>

    /** Every table with one row that it accepts. */
    @BeforeEach
    fun createTables() {
        val suffix = db.uniqueSuffix()
        names = TABLES.associateWith { "${it}_$suffix" }
        val ddl =
            listOf(
                PostgresDdlGenerator.createTable(TaskTable(name = names.getValue("task"))),
                PostgresDdlGenerator.createCycleTable(CycleTable(name = names.getValue("cycle"))),
                PostgresDdlGenerator.createResourceLimitTable(ResourceLimitTable(names.getValue("limit"))),
                PostgresDdlGenerator.createResourceBlockTable(ResourceBlockTable(names.getValue("block"))),
                PostgresDdlGenerator.createResourceRateTable(ResourceRateTable(names.getValue("rate"))),
                PostgresDdlGenerator.createResourceStartTable(ResourceStartTable(names.getValue("start"))),
                PostgresDdlGenerator.createExecutionTimeoutTable(ExecutionTimeoutTable(names.getValue("timeout"))),
                PostgresDdlGenerator.createPauseTable(PauseTable(names.getValue("pause"))),
                PostgresDdlGenerator.createCycleRecurrenceTable(CycleRecurrenceTable(names.getValue("recurrence"))),
            )
        ddl.forEach(db::sql)
        insert("task", "(task_type, status, run_at) VALUES ('greet', 'PENDING', now())")
        insert("cycle", "(task_type, status) VALUES ('invoice-run', 'ACTIVE')")
        insert("limit", "(name, max_running) VALUES ('mail-server', 0)")
        insert("block", "(name, blocked_until, reason, blocked_at) VALUES ('crm', now(), 'quota', now())")
        insert("rate", "(name, max_starts, period) VALUES ('partner-api', 1, '1 millisecond')")
        insert("start", "(resource, started_at) VALUES ('partner-api', now())")
        insert("timeout", "(task_type, execution_timeout) VALUES ('greet', '1 minute')")
        insert("pause", "(task_type, reason) VALUES ('greet', 'migration')")
        insert("recurrence", "(task_type, \"interval\") VALUES ('invoice-run', '1 day')")
    }

    @ParameterizedTest
    @CsvSource(
        "task, task_type",
        "task, status",
        "task, run_at",
        "task, attempts",
        "task, version",
        "task, created_at",
        "task, payload_version",
        "task, priority",
        "cycle, task_type",
        "cycle, status",
        "cycle, created_at",
        "cycle, version",
        "cycle, paused",
        "limit, max_running",
        "block, blocked_until",
        "block, reason",
        "block, blocked_at",
        "rate, max_starts",
        "rate, period",
        "start, resource",
        "start, started_at",
        "timeout, execution_timeout",
        "pause, reason",
        "pause, paused_at",
        "recurrence, enabled",
    )
    fun `generated table - column the queue always writes set to NULL - the database refuses it`(
        table: String,
        column: String,
    ) {
        val refusal = refusalOf("UPDATE \"${names[table]}\" SET \"$column\" = NULL")

        assertThat(refusal?.sqlState).describedAs("%s.%s", table, column).isEqualTo(NOT_NULL_VIOLATION)
    }

    @ParameterizedTest
    @CsvSource(
        "task, status, WAITING",
        "cycle, status, RUNNING",
        "limit, max_running, -1",
        "rate, max_starts, 0",
        "rate, period, 999 microseconds",
    )
    fun `generated table - value the queue cannot use - the database refuses it`(
        table: String,
        column: String,
        value: String,
    ) {
        val refusal = refusalOf("UPDATE \"${names[table]}\" SET \"$column\" = '$value'")

        assertThat(refusal?.sqlState).describedAs("%s.%s", table, column).isEqualTo(CHECK_VIOLATION)
    }

    private fun insert(
        table: String,
        values: String,
    ) {
        db.sql("INSERT INTO \"${names[table]}\" $values")
    }

    /** The exception the database answers [statement] with, null when it accepts it. */
    private fun refusalOf(statement: String): SQLException? =
        catchThrowableOfType(SQLException::class.java) { db.sql(statement) }

    companion object {
        private val TABLES =
            listOf("task", "cycle", "limit", "block", "rate", "start", "timeout", "pause", "recurrence")
        private const val NOT_NULL_VIOLATION = "23502"
        private const val CHECK_VIOLATION = "23514"

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
