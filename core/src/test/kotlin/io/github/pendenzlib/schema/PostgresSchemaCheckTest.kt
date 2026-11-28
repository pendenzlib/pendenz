package io.github.pendenzlib.schema

import io.github.pendenzlib.ErrorDescription
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Schedule
import io.github.pendenzlib.TaskResource
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.schema.SchemaFinding.Severity
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.sql.SQLException
import java.time.Duration
import javax.sql.DataSource

/**
 * The check of a queue's schema against what the queue will write
 * (ADR 0051), on PostgreSQL. The queue of the tests has every optional
 * table turned on, a task type with a fixed resource, a schedule and a
 * worker id, so that every value the check knows of is present; a test
 * narrows or changes one column and reads the findings.
 */
class PostgresSchemaCheckTest {
    @Serializable
    data class Invoice(
        val number: String,
    )

    private val closeInvoice = TaskType.json<Invoice>("close-invoice", resource = TaskResource.fixed("mail-server", 2))

    /** A type without a resource, for the queues of a test that have the task table alone. */
    private val archiveInvoice = TaskType.json<Invoice>("archive-invoice")

    private lateinit var task: TaskTable<Long>
    private lateinit var cycles: CycleTable<Long>
    private lateinit var limits: ResourceLimitTable
    private lateinit var blocks: ResourceBlockTable
    private lateinit var rates: ResourceRateTable
    private lateinit var starts: ResourceStartTable

    @BeforeEach
    fun createTables() {
        task = db.createTable("checked", closeInvoice)
        cycles = CycleTable(IdType.BIGINT, db.uniqueName("checked_cycle"))
        limits = ResourceLimitTable(db.uniqueName("checked_limit"))
        blocks = ResourceBlockTable(db.uniqueName("checked_block"))
        rates = ResourceRateTable(db.uniqueName("checked_rate"))
        starts = ResourceStartTable(db.uniqueName("checked_start"))
        db.sql(PostgresDdl.createCycleTable(cycles))
        db.sql(PostgresDdl.createResourceLimitTable(limits))
        db.sql(PostgresDdl.createResourceBlockTable(blocks))
        db.sql(PostgresDdl.createResourceRateTable(rates))
        db.sql(PostgresDdl.createResourceStartTable(starts))
    }

    @Nested
    inner class Widths {
        @ParameterizedTest
        @CsvSource(
            "task, status, 17",
            "task, task_type, 13",
            "task, locked_by, 9",
            "task, created_by, 22",
            "task, idempotency_key, 53",
            "task, lane, 26",
            "task, resource, 11",
            "task, last_error, 41",
            "cycle, status, 9",
            "cycle, task_type, 13",
            "cycle, created_by, 22",
            "limit, name, 11",
            "block, name, 11",
            "rate, name, 11",
            "start, resource, 11",
        )
        fun `check - a column one character too narrow for what the queue writes - an error naming the column`(
            table: String,
            column: String,
            needed: Int,
        ) {
            // Arrange
            val name = nameOf(table)
            db.sql("""ALTER TABLE "$name" ALTER COLUMN $column TYPE varchar(${needed - 1})""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings).describedAs("%s.%s at %s", table, column, needed - 1).hasSize(1)
            val finding = findings.single()
            assertThat(finding.severity).isEqualTo(Severity.ERROR)
            assertThat(finding.table).isEqualTo(name)
            assertThat(finding.column).isEqualTo(column)
            assertThat(finding.message).contains(column, (needed - 1).toString(), needed.toString())
        }

        @ParameterizedTest
        @CsvSource(
            "task, status, 17",
            "task, task_type, 13",
            "task, locked_by, 9",
            "task, created_by, 22",
            "task, idempotency_key, 53",
            "task, lane, 26",
            "task, resource, 11",
            "task, last_error, 149",
            "cycle, status, 9",
            "cycle, task_type, 13",
            "cycle, created_by, 22",
            "limit, name, 11",
            "block, name, 11",
            "rate, name, 11",
            "start, resource, 11",
        )
        fun `check - a column just wide enough for what the queue writes - no finding`(
            table: String,
            column: String,
            needed: Int,
        ) {
            // Arrange
            db.sql("""ALTER TABLE "${nameOf(table)}" ALTER COLUMN $column TYPE varchar($needed)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings).describedAs("%s.%s at %s", table, column, needed).isEmpty()
        }

        @ParameterizedTest
        @CsvSource("41", "148")
        fun `check - last_error takes the class name of an expired lock and not its text - a warning`(width: Int) {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" ALTER COLUMN last_error TYPE varchar($width)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings.map { it.severity to it.column })
                .describedAs("last_error at %s", width)
                .containsExactly(Severity.WARNING to "last_error")
        }

        @Test
        fun `check - narrow last_error, the application describes errors itself - no warning`() {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" ALTER COLUMN last_error TYPE varchar(100)""")
            val describing = queue { errorDescription(ErrorDescription { _, error -> error.javaClass.simpleName }) }

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, describing)

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `check - narrow idempotency_key and no schedule registered - no finding`() {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" ALTER COLUMN idempotency_key TYPE varchar(20)""")
            val withoutSchedule = queue(scheduled = false)

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, withoutSchedule)

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `check - locked_by of a domain over varchar(8) - an error as for the plain type`() {
            // Arrange
            val domain = db.uniqueName("short_name")
            db.sql("CREATE DOMAIN $domain AS varchar(8)")
            db.sql("""ALTER TABLE "${task.name}" ALTER COLUMN locked_by TYPE $domain""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings.map { it.severity to it.column }).containsExactly(Severity.ERROR to "locked_by")
        }

        @Test
        fun `check - locked_by of char(8) - an error for its width`() {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" ALTER COLUMN locked_by TYPE char(8)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings.map { it.severity to it.column }).containsExactly(Severity.ERROR to "locked_by")
        }

        @Test
        fun `check - status and locked_by of type text - no finding`() {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" ALTER COLUMN status TYPE text""")
            db.sql("""ALTER TABLE "${task.name}" ALTER COLUMN locked_by TYPE text""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings).isEmpty()
        }
    }

    @Nested
    inner class ColumnTypes {
        @ParameterizedTest
        @CsvSource("task", "cycle")
        fun `check - status of char(32), wide enough for every status - an error for the type`(table: String) {
            // Arrange
            db.sql("""ALTER TABLE "${nameOf(table)}" ALTER COLUMN status TYPE char(32)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings.map { it.severity to it.column })
                .describedAs("status of the %s table", table)
                .containsExactly(Severity.ERROR to "status")
            assertThat(findings.single().message).contains("char(n)")
        }

        @ParameterizedTest
        @CsvSource(
            "task, run_at",
            "task, locked_until",
            "cycle, created_at",
            "block, blocked_until",
            "start, started_at",
        )
        fun `check - a time column of timestamp without time zone - a warning naming the column`(
            table: String,
            column: String,
        ) {
            // Arrange
            db.sql("""ALTER TABLE "${nameOf(table)}" ALTER COLUMN $column TYPE timestamp""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings.map { it.severity to it.column })
                .describedAs("%s.%s", table, column)
                .containsExactly(Severity.WARNING to column)
        }
    }

    @Nested
    inner class TablesAndColumns {
        @Test
        fun `check - every table as the generated DDL creates it - no finding`() {
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            assertThat(findings).isEmpty()
        }

        @Test
        fun `check - task table that does not exist - one error for the table, naming its DDL`() {
            // Arrange
            val missing = TaskTable(name = db.uniqueName("never_created"))
            val pendenz =
                Pendenz.create(missing) {
                    dataSource(db.dataSource)
                    register(archiveInvoice) { _, _ -> }
                }

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, pendenz)

            // Assert
            val finding = findings.single()
            assertThat(finding.severity).isEqualTo(Severity.ERROR)
            assertThat(finding.table).isEqualTo(missing.name)
            assertThat(finding.column).isNull()
            assertThat(finding.message).contains(missing.name, "does not exist", "PostgresDdl.createTable")
        }

        @Test
        fun `check - two mapped columns dropped - an error for each`() {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" DROP COLUMN preview""")
            db.sql("""ALTER TABLE "${blocks.name}" DROP COLUMN blocked_at""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings.map { Triple(it.severity, it.table, it.column) }).containsExactlyInAnyOrder(
                Triple(Severity.ERROR, task.name, "preview"),
                Triple(Severity.ERROR, blocks.name, "blocked_at"),
            )
        }

        @Test
        fun `check - a column the user of the connection has no privilege on - an error as for a missing one`() {
            // Arrange: a role that may read every column of the task table but one
            val role = db.uniqueName("auditor")
            db.sql("CREATE ROLE $role LOGIN PASSWORD 'auditor-secret'")
            val granted = task.columns.all.filterNot { it == "preview" } + "payload"
            db.sql("""GRANT SELECT (${granted.joinToString()}) ON "${task.name}" TO $role""")
            val asRole = db.dataSourceAs(user = role, password = "auditor-secret")
            val pendenz =
                Pendenz.create(task) {
                    dataSource(db.dataSource)
                    register(archiveInvoice) { _, _ -> }
                }

            // Act
            val findings = PostgresSchemaCheck.check(asRole, pendenz)

            // Assert
            assertThat(findings.map { it.severity to it.column }).containsExactly(Severity.ERROR to "preview")
        }

        @Test
        fun `check - queue in memory - no finding, the database is not asked`() {
            // Arrange
            val inMemory =
                Pendenz.create {
                    inMemory()
                    register(archiveInvoice) { _, _ -> }
                }

            // Act
            val findings = PostgresSchemaCheck.check(unreachable(), inMemory)

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `check - the catalog cannot be read - throws the SQLException of the connection`() {
            val attempt = { PostgresSchemaCheck.check(unreachable(), queue()) }

            assertThatThrownBy { attempt() }.isInstanceOf(SQLException::class.java).hasMessage("connection refused")
        }
    }

    @Nested
    inner class Resolution {
        @Test
        fun `check - table named with its schema, locked_by too narrow - an error for that table`() {
            // Arrange
            val schema = db.uniqueName("billing")
            db.sql("CREATE SCHEMA $schema")
            val qualified = TaskTable(name = "$schema.Invoice_Task")
            db.sql(PostgresDdl.createTable(qualified, archiveInvoice))
            db.sql("""ALTER TABLE $schema."Invoice_Task" ALTER COLUMN locked_by TYPE varchar(8)""")
            val pendenz = single(qualified)

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, pendenz)

            // Assert
            assertThat(findings.map { Triple(it.severity, it.table, it.column) })
                .containsExactly(Triple(Severity.ERROR, qualified.name, "locked_by"))
        }

        @ParameterizedTest
        @CsvSource("first, 1", "second, 0")
        fun `check - tables of one name in two schemas of the search path - the one in the first schema is checked`(
            narrowed: String,
            expected: Int,
        ) {
            // Arrange: the same table name in two schemas, locked_by too narrow in one of them
            val first = db.uniqueName("first")
            val second = db.uniqueName("second")
            val unqualified = TaskTable(name = db.uniqueName("shared_name"))
            listOf(first, second).forEach { schema ->
                db.sql("CREATE SCHEMA $schema")
                db.sql(PostgresDdl.createTable(TaskTable(name = "$schema.${unqualified.name}"), archiveInvoice))
            }
            val schemaOfNarrow = if (narrowed == "first") first else second
            db.sql("""ALTER TABLE $schemaOfNarrow."${unqualified.name}" ALTER COLUMN locked_by TYPE varchar(8)""")
            val onThePath = db.dataSourceAs(searchPath = "$first,$second")

            // Act
            val findings = PostgresSchemaCheck.check(onThePath, single(unqualified))

            // Assert
            assertThat(findings).describedAs("locked_by narrowed in the %s schema", narrowed).hasSize(expected)
        }
    }

    private fun nameOf(table: String): String =
        when (table) {
            "task" -> task.name
            "cycle" -> cycles.name
            "limit" -> limits.name
            "block" -> blocks.name
            "rate" -> rates.name
            else -> starts.name
        }

    /** The queue on every table of the test, with a schedule unless [scheduled] is false. */
    private fun queue(
        scheduled: Boolean = true,
        configure: Pendenz.Builder<Long>.() -> Unit = {},
    ): Pendenz<Long> =
        Pendenz.create(task) {
            dataSource(db.dataSource)
            workerId("billing-1")
            enableCycles(cycles)
            enableResourceLimits(limits)
            enableResourceBlocks(blocks)
            enableResourceRates(rates, starts)
            register(closeInvoice) { _, _ -> }
            if (scheduled) {
                schedule(
                    "nightly-close",
                    closeInvoice,
                    Invoice("all-open"),
                    Schedule.every(Duration.ofDays(1)),
                )
            }
            configure()
        }

    /** A queue on this task table alone, with the worker id of the other tests. */
    private fun single(table: TaskTable<Long>): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            workerId("billing-1")
            register(archiveInvoice) { _, _ -> }
        }

    /** A data source whose database does not answer. */
    private fun unreachable(): DataSource =
        object : DataSource by db.dataSource {
            override fun getConnection() = throw SQLException("connection refused")
        }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
