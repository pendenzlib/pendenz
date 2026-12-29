package io.github.pendenzlib.schema

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.listener.LastErrorFormatter
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schema.SchemaFinding.Severity
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.sql.Connection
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

    /** Its resource seeds a limit and a rate under its name when a worker starts. */
    private val closeInvoiceType =
        TaskType.withJsonPayload<Invoice>(
            "close-invoice",
            resource =
                TaskResourceAssignment.fixed(
                    "mail-server",
                    maxRunning = 2,
                    maxStarts = 10,
                    period = Duration.ofMinutes(1),
                ),
        )

    /** A type without a resource, for the queues of a test that have the task table alone. */
    private val archiveInvoiceType = TaskType.withJsonPayload<Invoice>("archive-invoice")

    private lateinit var task: TaskTable<Long>
    private lateinit var cycles: CycleTable<Long>
    private lateinit var limits: ResourceLimitTable
    private lateinit var blocks: ResourceBlockTable
    private lateinit var rates: ResourceRateTable
    private lateinit var starts: ResourceStartTable

    @BeforeEach
    fun createTables() {
        task = db.createTable("checked", closeInvoiceType)
        cycles = CycleTable(IdType.BIGINT, db.uniqueName("checked_cycle"))
        limits = ResourceLimitTable(db.uniqueName("checked_limit"))
        blocks = ResourceBlockTable(db.uniqueName("checked_block"))
        rates = ResourceRateTable(db.uniqueName("checked_rate"))
        starts = ResourceStartTable(db.uniqueName("checked_start"))
        db.sql(PostgresDdlGenerator.createCycleTable(cycles))
        db.sql(PostgresDdlGenerator.createResourceLimitTable(limits))
        db.sql(PostgresDdlGenerator.createResourceBlockTable(blocks))
        db.sql(PostgresDdlGenerator.createResourceRateTable(rates))
        db.sql(PostgresDdlGenerator.createResourceStartTable(starts))
    }

    @Nested
    inner class Widths {
        @ParameterizedTest
        @CsvSource(
            "task, status, 9, ERROR",
            "task, task_type, 13, ERROR",
            "task, locked_by, 9, ERROR",
            "task, created_by, 22, ERROR",
            "task, idempotency_key, 43, ERROR",
            "task, lane, 26, ERROR",
            "task, resource, 11, ERROR",
            "task, last_error, 41, ERROR",
            "task, status_reason, 12, WARNING",
            "cycle, status, 9, ERROR",
            "cycle, task_type, 13, ERROR",
            "cycle, created_by, 22, WARNING",
            "cycle, awaited_predecessor_end, 8, ERROR",
            "limit, name, 11, ERROR",
            "block, name, 11, WARNING",
            "rate, name, 11, ERROR",
            "start, resource, 11, WARNING",
        )
        fun `check - a column one character too narrow for what the queue writes - a finding naming the column`(
            table: String,
            column: String,
            needed: Int,
            severity: Severity,
        ) {
            // Arrange
            val name = nameOf(table)
            db.sql("""ALTER TABLE "$name" ALTER COLUMN $column TYPE varchar(${needed - 1})""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings).describedAs("%s.%s at %s", table, column, needed - 1).hasSize(1)
            val finding = findings.single()
            assertThat(finding.severity).describedAs("%s.%s", table, column).isEqualTo(severity)
            assertThat(finding.tableName).isEqualTo(name)
            assertThat(finding.column).isEqualTo(column)
            assertThat(finding.message).contains(column, (needed - 1).toString(), needed.toString())
        }

        @ParameterizedTest
        @CsvSource(
            "task, status, 9",
            "task, task_type, 13",
            "task, locked_by, 9",
            "task, created_by, 22",
            "task, idempotency_key, 43",
            "task, lane, 26",
            "task, resource, 11",
            "task, last_error, 146",
            "task, status_reason, 12",
            "cycle, status, 9",
            "cycle, task_type, 13",
            "cycle, created_by, 22",
            "cycle, awaited_predecessor_end, 8",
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
        @CsvSource("PT24H, 43", "PT1.5S, 47")
        fun `check - idempotency_key one character too narrow for the fire times of the schedule - an error`(
            interval: Duration,
            needed: Int,
        ) {
            // Arrange: fire times of whole seconds have 20 characters, those with milliseconds 24
            db.sql("""ALTER TABLE "${task.name}" ALTER COLUMN idempotency_key TYPE varchar(${needed - 1})""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue(every = interval))

            // Assert
            assertThat(findings.map { it.severity to it.column })
                .describedAs("a schedule every %s", interval)
                .containsExactly(Severity.ERROR to "idempotency_key")
        }

        @Test
        fun `check - idempotency_key takes the fire times of a schedule every one and a half seconds - no finding`() {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" ALTER COLUMN idempotency_key TYPE varchar(47)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue(every = Duration.ofMillis(1500)))

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `check - narrow lane and no cycles - no finding`() {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" ALTER COLUMN lane TYPE varchar(10)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, single(task))

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `check - status_reason too narrow for the reason of a paused cycle, and no cycles - no finding`() {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" ALTER COLUMN status_reason TYPE varchar(11)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, single(task))

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `check - fixed resource without a limit or a rate, narrow limit and rate tables - no finding`() {
            // Arrange: nothing seeds the name into these tables
            val unlimitedType =
                TaskType.withJsonPayload<Invoice>(
                    "send-statement",
                    resource = TaskResourceAssignment.fixed("statement-printer"),
                )
            db.sql("""ALTER TABLE "${limits.name}" ALTER COLUMN name TYPE varchar(8)""")
            db.sql("""ALTER TABLE "${rates.name}" ALTER COLUMN name TYPE varchar(8)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue(type = unlimitedType, scheduled = false))

            // Assert
            assertThat(findings).isEmpty()
        }

        @ParameterizedTest
        @CsvSource("11, 1", "12, 0")
        fun `check - block name around the 12 characters of mail_server escaped - a warning below, none at it`(
            width: Int,
            expected: Int,
        ) {
            // Arrange: the resource itself has 11 characters and fits both widths
            val mailType =
                TaskType.withJsonPayload<Invoice>(
                    "mail-invoice",
                    resource = TaskResourceAssignment.fixed("mail_server"),
                )
            db.sql("""ALTER TABLE "${blocks.name}" ALTER COLUMN name TYPE varchar($width)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue(type = mailType, scheduled = false))

            // Assert
            assertThat(findings).describedAs("name at %s", width).hasSize(expected)
            assertThat(findings.map { it.severity }).describedAs("name at %s", width).allMatch {
                it == Severity.WARNING
            }
        }

        @Test
        fun `check - resource per payload seeds a limit under a pattern, limit table too narrow for it - an error`() {
            // Arrange
            val perCustomerType =
                TaskType.withJsonPayload<Invoice>(
                    "mail-invoice",
                    resource =
                        TaskResourceAssignment.FromPayload(
                            { "customer-mail:${it.number}" },
                            "customer-mail:%",
                            maxRunning = 2,
                        ),
                )
            db.sql("""ALTER TABLE "${limits.name}" ALTER COLUMN name TYPE varchar(14)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue(type = perCustomerType, scheduled = false))

            // Assert
            assertThat(findings.map { Triple(it.severity, it.tableName, it.column) })
                .containsExactly(Triple(Severity.ERROR, limits.name, "name"))
        }

        @ParameterizedTest
        @CsvSource("41", "145")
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
            val describing = queue { lastErrorFormatter(LastErrorFormatter { _, error -> error.javaClass.simpleName }) }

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
        @Test
        fun `check - period of the rate table is a bigint - one error naming the column and its type`() {
            // Arrange
            db.sql("ALTER TABLE \"${rates.name}\" DROP COLUMN period")
            db.sql("ALTER TABLE \"${rates.name}\" ADD COLUMN period bigint")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings.map { it.severity to it.column }).containsExactly(Severity.ERROR to "period")
            assertThat(findings.single().message).contains(rates.name, "bigint")
        }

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

        @Test
        fun `check - status of char(10), too narrow as well - one error, for the type`() {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" ALTER COLUMN status TYPE char(10)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings.map { it.severity to it.column }).containsExactly(Severity.ERROR to "status")
            assertThat(findings.single().message).contains("char(n)")
        }

        @ParameterizedTest
        @CsvSource(
            "task, run_at",
            "task, locked_until",
            "task, created_at",
            "task, finished_at",
            "task, resumed_at",
            "cycle, created_at",
            "cycle, finished_at",
            "cycle, starts_at",
            "cycle, started_at",
            "block, blocked_until",
            "block, blocked_at",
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
                    register(archiveInvoiceType) { _, _ -> }
                }

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, pendenz)

            // Assert
            val finding = findings.single()
            assertThat(finding.severity).isEqualTo(Severity.ERROR)
            assertThat(finding.tableName).isEqualTo(missing.name)
            assertThat(finding.column).isNull()
            assertThat(finding.message).contains(missing.name, "does not exist", "PostgresDdlGenerator.createTable")
        }

        @ParameterizedTest
        @CsvSource("limit, max_running", "block, reason", "rate, max_starts", "start, resource")
        fun `check - table of the resources without one of its columns - an error naming the column`(
            table: String,
            column: String,
        ) {
            // Arrange
            db.sql("""ALTER TABLE "${nameOf(table)}" DROP COLUMN $column""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings.map { Triple(it.severity, it.tableName, it.column) })
                .containsExactly(Triple(Severity.ERROR, nameOf(table), column))
        }

        @Test
        fun `check - connection it read the catalog on - is closed`() {
            // Arrange
            val opened = mutableListOf<Connection>()
            val recording =
                object : DataSource by db.dataSource {
                    override fun getConnection(): Connection = db.dataSource.connection.also { opened += it }
                }

            // Act
            PostgresSchemaCheck.check(recording, queue())

            // Assert
            assertThat(opened.map { it.isClosed }).isNotEmpty().containsOnly(true)
        }

        @Test
        fun `check - task table without the status reason column - an error naming the column`() {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" DROP COLUMN status_reason""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings.map { Triple(it.severity, it.tableName, it.column) })
                .containsExactly(Triple(Severity.ERROR, task.name, "status_reason"))
        }

        @Test
        fun `check - cycle table without the column of a pause - an error that names it`() {
            // Arrange: a cycle table as it was generated before ADR 0064
            db.sql("""ALTER TABLE "${cycles.name}" DROP COLUMN paused""")

            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            assertThat(findings.map { Triple(it.severity, it.tableName, it.column) })
                .containsExactly(Triple(Severity.ERROR, cycles.name, "paused"))
        }

        @Test
        fun `check - cycle table without the four columns of a plan - an error for each`() {
            // Arrange: a cycle table as it was generated before planned cycles (ADR 0057)
            listOf("starts_at", "predecessor_id", "awaited_predecessor_end", "started_at").forEach {
                db.sql("""ALTER TABLE "${cycles.name}" DROP COLUMN $it""")
            }

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings.map { Triple(it.severity, it.tableName, it.column) }).containsExactlyInAnyOrder(
                Triple(Severity.ERROR, cycles.name, "starts_at"),
                Triple(Severity.ERROR, cycles.name, "predecessor_id"),
                Triple(Severity.ERROR, cycles.name, "awaited_predecessor_end"),
                Triple(Severity.ERROR, cycles.name, "started_at"),
            )
        }

        @Test
        fun `check - predecessor column under its earlier name starts_after - an error for predecessor_id`() {
            // Arrange: a cycle table as it was generated before ADR 0073
            db.sql("""ALTER TABLE "${cycles.name}" RENAME COLUMN predecessor_id TO starts_after""")

            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            assertThat(findings.map { Triple(it.severity, it.tableName, it.column) })
                .containsExactly(Triple(Severity.ERROR, cycles.name, "predecessor_id"))
        }

        @Test
        fun `check - predecessor column mapped to its earlier name starts_after - no finding`() {
            // Arrange
            db.sql("""ALTER TABLE "${cycles.name}" RENAME COLUMN predecessor_id TO starts_after""")
            val mapping = CycleColumnMapping(predecessorId = "starts_after")
            val pendenz =
                Pendenz.create(task) {
                    dataSource(db.dataSource)
                    workerId("billing-1")
                    enableCycles(CycleTable(name = cycles.name, columnMapping = mapping))
                    register(archiveInvoiceType) { _, _ -> }
                }

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, pendenz)

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `check - two mapped columns dropped - an error for each`() {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" DROP COLUMN preview""")
            db.sql("""ALTER TABLE "${blocks.name}" DROP COLUMN blocked_at""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, queue())

            // Assert
            assertThat(findings.map { Triple(it.severity, it.tableName, it.column) }).containsExactlyInAnyOrder(
                Triple(Severity.ERROR, task.name, "preview"),
                Triple(Severity.ERROR, blocks.name, "blocked_at"),
            )
        }

        @Test
        fun `check - the payload column of a registered type dropped - an error naming it`() {
            // Arrange
            db.sql("""ALTER TABLE "${task.name}" DROP COLUMN payload""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, single(task))

            // Assert
            assertThat(findings.map { it.severity to it.column }).containsExactly(Severity.ERROR to "payload")
        }

        @Test
        fun `check - a table of which the user of the connection may use no column - every column is missing`() {
            // Arrange: a role without any privilege on the table, which exists for it all the same
            val role = db.uniqueName("stranger")
            db.sql("CREATE ROLE $role LOGIN PASSWORD 'stranger-secret'")
            val asRole = db.dataSourceAs(user = role, password = "stranger-secret")

            // Act
            val findings = PostgresSchemaCheck.check(asRole, single(task))

            // Assert
            assertThat(
                findings.map { it.column },
            ).containsExactlyInAnyOrderElementsOf(task.columnMapping.columnNames + "payload")
            assertThat(findings).allSatisfy { assertThat(it.message).doesNotContain("does not exist") }
        }

        @Test
        fun `check - a column the user of the connection has no privilege on - an error as for a missing one`() {
            // Arrange: a role that may read every column of the task table but one
            val role = db.uniqueName("auditor")
            db.sql("CREATE ROLE $role LOGIN PASSWORD 'auditor-secret'")
            val granted = task.columnMapping.columnNames.filterNot { it == "preview" } + "payload"
            db.sql("""GRANT SELECT (${granted.joinToString()}) ON "${task.name}" TO $role""")
            val asRole = db.dataSourceAs(user = role, password = "auditor-secret")
            val pendenz =
                Pendenz.create(task) {
                    dataSource(db.dataSource)
                    register(archiveInvoiceType) { _, _ -> }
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
                    register(archiveInvoiceType) { _, _ -> }
                }

            // Act
            val findings = PostgresSchemaCheck.check(unreachable(), inMemory)

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `check - the catalog cannot be read - throws the SQLException of the connection`() {
            val attempt = ThrowingCallable { PostgresSchemaCheck.check(unreachable(), queue()) }

            assertThatThrownBy(attempt).isInstanceOf(SQLException::class.java).hasMessage("connection refused")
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
            db.sql(PostgresDdlGenerator.createTable(qualified, archiveInvoiceType))
            db.sql("""ALTER TABLE $schema."Invoice_Task" ALTER COLUMN locked_by TYPE varchar(8)""")
            val pendenz = single(qualified)

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, pendenz)

            // Assert
            assertThat(findings.map { Triple(it.severity, it.tableName, it.column) })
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
                db.sql(
                    PostgresDdlGenerator.createTable(
                        TaskTable(name = "$schema.${unqualified.name}"),
                        archiveInvoiceType,
                    ),
                )
            }
            val schemaOfNarrow = if (narrowed == "first") first else second
            db.sql("""ALTER TABLE $schemaOfNarrow."${unqualified.name}" ALTER COLUMN locked_by TYPE varchar(8)""")
            val onThePath = db.dataSourceAs(searchPath = "$first,$second")

            // Act
            val findings = PostgresSchemaCheck.check(onThePath, single(unqualified))

            // Assert
            assertThat(findings).describedAs("locked_by narrowed in the %s schema", narrowed).hasSize(expected)
        }

        @Test
        fun `check - column that only the table of that name in a later schema has - an error for the column`() {
            // Arrange
            val (first, second) = listOf(db.uniqueName("first"), db.uniqueName("second"))
            val unqualified = TaskTable(name = db.uniqueName("shared_name"))
            listOf(first, second).forEach { schema ->
                db.sql("CREATE SCHEMA $schema")
                val qualified = TaskTable(name = "$schema.${unqualified.name}")
                db.sql(PostgresDdlGenerator.createTable(qualified, archiveInvoiceType))
            }
            db.sql("""ALTER TABLE $first."${unqualified.name}" DROP COLUMN preview""")
            val onThePath = db.dataSourceAs(searchPath = "$first,$second")

            // Act
            val findings = PostgresSchemaCheck.check(onThePath, single(unqualified))

            // Assert
            assertThat(findings.map { it.column }).containsExactly("preview")
        }
    }

    @Nested
    inner class PausesOfTheQueue {
        private val pauses = PauseTable(db.uniqueName("checked_pause"))

        private fun withPauses(): Pendenz<Long> = queue { enablePauses(pauses) }

        @Test
        fun `check - pause table as the generated DDL creates it - no finding`() {
            db.sql(PostgresDdlGenerator.createPauseTable(pauses))

            val findings = PostgresSchemaCheck.check(db.dataSource, withPauses())

            assertThat(findings).isEmpty()
        }

        @Test
        fun `check - pause table that does not exist - one error naming its DDL`() {
            val findings = PostgresSchemaCheck.check(db.dataSource, withPauses())

            // Assert
            assertThat(findings.map { it.severity }).containsExactly(Severity.ERROR)
            assertThat(findings.single().message).contains(pauses.name, "createPauseTable")
        }

        @Test
        fun `check - pause table without the reason column - one error naming the column`() {
            // Arrange
            db.sql(PostgresDdlGenerator.createPauseTable(pauses))
            db.sql("ALTER TABLE \"${pauses.name}\" DROP COLUMN reason")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, withPauses())

            // Assert
            assertThat(findings.map { it.severity }).containsExactly(Severity.ERROR)
            assertThat(findings.single().column).isEqualTo("reason")
        }
    }

    @Nested
    inner class ExecutionTimeouts {
        private val timeouts = ExecutionTimeoutTable(db.uniqueName("checked_timeout"))

        private fun withTimeouts(): Pendenz<Long> = queue { enableExecutionTimeouts(timeouts) }

        private fun alter(change: String) = db.sql("ALTER TABLE \"${timeouts.name}\" $change")

        @Test
        fun `check - timeout table as the generated DDL creates it - no finding`() {
            db.sql(PostgresDdlGenerator.createExecutionTimeoutTable(timeouts))

            val findings = PostgresSchemaCheck.check(db.dataSource, withTimeouts())

            assertThat(findings).isEmpty()
        }

        @Test
        fun `check - timeout table that does not exist - one error naming its DDL`() {
            val findings = PostgresSchemaCheck.check(db.dataSource, withTimeouts())

            // Assert
            assertThat(findings.map { it.severity }).containsExactly(Severity.ERROR)
            assertThat(findings.single().message).contains(timeouts.name, "createExecutionTimeoutTable")
        }

        @Test
        fun `check - timeout table without the timeout column - one error naming the column`() {
            // Arrange
            db.sql(PostgresDdlGenerator.createExecutionTimeoutTable(timeouts))
            alter("DROP COLUMN execution_timeout")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, withTimeouts())

            // Assert
            assertThat(findings.map { it.severity }).containsExactly(Severity.ERROR)
            assertThat(findings.single().column).isEqualTo("execution_timeout")
        }

        @ParameterizedTest
        @CsvSource("integer, integer", "bigint, bigint", "varchar(20), character varying")
        fun `check - timeout column that is no interval - one error naming the column and its type`(
            type: String,
            named: String,
        ) {
            // Arrange
            db.sql(PostgresDdlGenerator.createExecutionTimeoutTable(timeouts))
            alter("DROP COLUMN execution_timeout")
            alter("ADD COLUMN execution_timeout $type")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, withTimeouts())

            // Assert
            assertThat(findings.map { it.severity }).describedAs(type).containsExactly(Severity.ERROR)
            assertThat(findings.single().column).describedAs(type).isEqualTo("execution_timeout")
            assertThat(findings.single().message).describedAs(type).contains(named)
        }

        @Test
        fun `check - timeout column of a domain over interval - no finding`() {
            // Arrange
            val domain = db.uniqueName("timeout_length")
            db.sql("CREATE DOMAIN $domain AS interval")
            db.sql(PostgresDdlGenerator.createExecutionTimeoutTable(timeouts))
            alter("DROP COLUMN execution_timeout")
            alter("ADD COLUMN execution_timeout $domain")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, withTimeouts())

            assertThat(findings).isEmpty()
        }

        @ParameterizedTest
        @CsvSource("12, 1", "13, 0")
        fun `check - type column around the 13 characters of the registered type - a warning below, none at it`(
            width: Int,
            warnings: Int,
        ) {
            // Arrange
            db.sql(PostgresDdlGenerator.createExecutionTimeoutTable(timeouts))
            alter("ALTER COLUMN task_type TYPE varchar($width)")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, withTimeouts())

            // Assert
            assertThat(findings.map { it.severity }).describedAs("width $width").hasSize(warnings)
            assertThat(findings).describedAs("width $width").allMatch { it.severity == Severity.WARNING }
        }
    }

    @Nested
    inner class SuccessorCycles {
        /** The queue of the test with the rule that a cycle of archiving follows every cycle of closing. */
        private fun withARule(): Pendenz<Long> =
            queue {
                register(archiveInvoiceType) { _, _ -> }
                cycleSource(archiveInvoiceType) { CycleTaskDefinition.of(listOf(Invoice("2026-10"))) }
                cycleAfter(closeInvoiceType, archiveInvoiceType)
            }

        @ParameterizedTest
        @ValueSource(strings = ["task", "cycle"])
        fun `check - created_by one character too narrow for the creator of a rule - an error naming the rule`(
            table: String,
        ) {
            db.sql("""ALTER TABLE "${nameOf(table)}" ALTER COLUMN created_by TYPE varchar(22)""")

            val findings = PostgresSchemaCheck.check(db.dataSource, withARule())

            // Assert
            assertThat(findings.map { it.severity }).describedAs(table).containsExactly(Severity.ERROR)
            val finding = findings.single()
            assertThat(finding.tableName).isEqualTo(nameOf(table))
            assertThat(finding.column).isEqualTo("created_by")
            assertThat(finding.message).contains("successor:close-invoice", "cycleAfter", "22", "23")
        }

        @ParameterizedTest
        @ValueSource(strings = ["task", "cycle"])
        fun `check - created_by just wide enough for the creator of a rule - no finding`(table: String) {
            db.sql("""ALTER TABLE "${nameOf(table)}" ALTER COLUMN created_by TYPE varchar(23)""")

            val findings = PostgresSchemaCheck.check(db.dataSource, withARule())

            assertThat(findings).describedAs(table).isEmpty()
        }

        @Test
        fun `check - tables as the generated DDL creates them, queue with a rule - no finding`() {
            val findings = PostgresSchemaCheck.check(db.dataSource, withARule())

            assertThat(findings).isEmpty()
        }
    }

    @Nested
    inner class RecurringCycles {
        private val recurrences = CycleRecurrenceTable(db.uniqueName("checked_recurrence"))

        /** The queue of the test with a recurrence declared for its type, which the first worker seeds. */
        private fun recurring(): Pendenz<Long> =
            queue {
                enableRecurringCycles(recurrences)
                cycleSource(closeInvoiceType) { CycleTaskDefinition.of(listOf(Invoice("2026-10"))) }
                cycleRecurrence(closeInvoiceType, CycleRecurrence.afterEnd(Duration.ofHours(2)))
            }

        @Test
        fun `check - recurrence table as the generated DDL creates it - no finding`() {
            db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(recurrences))

            val findings = PostgresSchemaCheck.check(db.dataSource, recurring())

            assertThat(findings).isEmpty()
        }

        @Test
        fun `check - recurrence table that does not exist - one error naming its DDL`() {
            val findings = PostgresSchemaCheck.check(db.dataSource, recurring())

            // Assert
            assertThat(findings.map { it.severity }).containsExactly(Severity.ERROR)
            assertThat(findings.single().message).contains(recurrences.name, "createCycleRecurrenceTable")
        }

        @Test
        fun `check - interval of the recurrence table is a bigint - one error naming the column and its type`() {
            // Arrange
            db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(recurrences))
            db.sql("ALTER TABLE \"${recurrences.name}\" DROP COLUMN interval")
            db.sql("ALTER TABLE \"${recurrences.name}\" ADD COLUMN interval bigint")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, recurring())

            // Assert
            assertThat(findings.map { it.severity to it.column }).containsExactly(Severity.ERROR to "interval")
            assertThat(findings.single().message).contains(recurrences.name, "bigint")
        }

        @Test
        fun `check - recurrence table without the anchor column - one error naming the column`() {
            // Arrange
            db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(recurrences))
            db.sql("""ALTER TABLE "${recurrences.name}" DROP COLUMN anchor""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, recurring())

            // Assert
            assertThat(findings.map { it.severity }).containsExactly(Severity.ERROR)
            assertThat(findings.single().column).isEqualTo("anchor")
        }

        @Test
        fun `check - anchor of the recurrence table is a timestamp without time zone - one warning naming it`() {
            // Arrange
            db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(recurrences))
            db.sql("""ALTER TABLE "${recurrences.name}" ALTER COLUMN anchor TYPE timestamp""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, recurring())

            // Assert
            assertThat(findings.map { it.severity to it.column }).containsExactly(Severity.WARNING to "anchor")
        }

        @Test
        fun `check - recurrence table without the zone column - one error naming the column`() {
            // Arrange
            db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(recurrences))
            db.sql("""ALTER TABLE "${recurrences.name}" DROP COLUMN zone""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, recurring())

            // Assert
            assertThat(findings.map { it.severity }).containsExactly(Severity.ERROR)
            assertThat(findings.single().column).isEqualTo("zone")
        }

        @Test
        fun `check - type column one character too narrow for the declared recurrence - one error`() {
            // Arrange
            db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(recurrences))
            db.sql("""ALTER TABLE "${recurrences.name}" ALTER COLUMN task_type TYPE varchar(12)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, recurring())

            // Assert
            assertThat(findings.map { it.severity }).containsExactly(Severity.ERROR)
            assertThat(findings.single().column).isEqualTo("task_type")
        }

        @Test
        fun `check - no recurrence declared, type column too narrow for a type with a cycle source - one warning`() {
            // Arrange
            db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(recurrences))
            db.sql("""ALTER TABLE "${recurrences.name}" ALTER COLUMN task_type TYPE varchar(12)""")
            val pendenz =
                queue {
                    enableRecurringCycles(recurrences)
                    cycleSource(closeInvoiceType) { CycleTaskDefinition.of(listOf(Invoice("2026-10"))) }
                }

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, pendenz)

            // Assert
            assertThat(findings.map { it.severity }).containsExactly(Severity.WARNING)
            assertThat(findings.single().column).isEqualTo("task_type")
        }

        @ParameterizedTest
        @CsvSource("task, 23, 1", "task, 24, 0", "cycle, 23, 1", "cycle, 24, 0")
        fun `check - created_by around the 24 characters of a recurrence's creator - a warning below, none at it`(
            table: String,
            width: Int,
            expected: Int,
        ) {
            // Arrange
            db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(recurrences))
            db.sql("""ALTER TABLE "${nameOf(table)}" ALTER COLUMN created_by TYPE varchar($width)""")

            // Act
            val findings = PostgresSchemaCheck.check(db.dataSource, recurring())

            // Assert
            assertThat(findings).describedAs("%s.created_by at %s", table, width).hasSize(expected)
            assertThat(findings.map { it.severity }).describedAs("%s at %s", table, width).allMatch {
                it ==
                    Severity.WARNING
            }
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

    /** The queue on every table of the test; [type] has a schedule at this interval unless [scheduled] is false. */
    private fun queue(
        scheduled: Boolean = true,
        type: TaskType<Invoice> = closeInvoiceType,
        every: Duration = Duration.ofDays(1),
        configure: Pendenz.Builder<Long>.() -> Unit = {},
    ): Pendenz<Long> =
        Pendenz.create(task) {
            dataSource(db.dataSource)
            workerId("billing-1")
            enableCycles(cycles)
            enableResourceLimits(limits)
            enableResourceBlocks(blocks)
            enableResourceRates(rates, starts)
            register(type) { _, _ -> }
            if (scheduled) schedule("nightly-close", type, Invoice("all-open"), Schedule.every(every))
            configure()
        }

    /** A queue on this task table alone, with the worker id of the other tests. */
    private fun single(table: TaskTable<Long>): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            workerId("billing-1")
            register(archiveInvoiceType) { _, _ -> }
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
