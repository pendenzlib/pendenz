package io.github.pendenzlib

import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.ExecutionTimeoutTable
import io.github.pendenzlib.schema.PauseTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.PostgresOperatorDdlGenerator
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.MarkdownSqlBlock
import io.github.pendenzlib.testing.MarkdownSqlReader
import io.github.pendenzlib.testing.PostgresDatabase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.sql.Connection

/**
 * Runs the statements of `docs/sql-recipes.md` as they are written, against
 * the tables, views and functions the generators create under their default
 * names. It shows that the database accepts each statement, not what the
 * statement returns or changes: the tables are empty. Where a recipe moves
 * tasks of many statuses at once, a test of its own checks the moves
 * against the status model.
 */
class SqlRecipesEndToEndTest {
    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()

        /** The tests run in the module's directory; the page is one level up. */
        private val page = File("../docs/sql-recipes.md")

        /** A page without a block fails the test: JUnit refuses a parameterised test without arguments. */
        @JvmStatic
        fun recipes(): List<MarkdownSqlBlock> = MarkdownSqlReader.read(page)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("recipes")
    fun `sql recipe - run as written against the generated default schema - the database accepts it`(
        recipe: MarkdownSqlBlock,
    ) {
        db.dataSource.connection.use { connection ->
            // Arrange
            connection.useAFreshDefaultSchema()

            // Act
            val refusal = runCatching { connection.createStatement().use { it.execute(recipe.sql) } }.exceptionOrNull()

            // Assert
            assertThat(refusal).describedAs("%s:%d\n%s", page.name, recipe.line, recipe.sql).isNull()
        }
    }

    @Test
    fun `cancel a cycle recipe - a task of the cycle in each status - cancels exactly the cancellable ones`() {
        db.dataSource.connection.use { connection ->
            // Arrange
            connection.useAFreshDefaultSchema()
            val finishedAt = "2026-10-01T12:00:00Z"
            connection.createStatement().use { statement ->
                statement.execute(
                    "INSERT INTO pendenz_cycle (id, task_type, status) VALUES (7, 'send-invoice', 'ACTIVE')",
                )
                TaskStatus.entries.forEach { status ->
                    statement.execute(
                        "INSERT INTO pendenz_task (task_type, status, run_at, lane, finished_at) " +
                            "VALUES ('${status.name}', '${status.name}', now(), 'cycle:7', '$finishedAt')",
                    )
                }
            }
            val recipe = recipes().single { it.section == "Cancel a cycle" }

            // Act
            connection.createStatement().use { it.execute(recipe.sql) }

            // Assert
            val query = "SELECT task_type, status, finished_at = '$finishedAt' AS kept FROM pendenz_task"
            val statusByOriginal =
                connection.createStatement().use { statement ->
                    statement.executeQuery(query).use { rows ->
                        buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2) to rows.getBoolean(3)) }
                    }
                }
            TaskStatus.entries.forEach { status ->
                val isCancellable = status in TaskStatusTransitionUtils.cancellableStatuses
                val expected = if (isCancellable) "CANCELLED" to false else status.name to true
                assertThat(statusByOriginal[status.name]).describedAs("a task that was %s", status).isEqualTo(expected)
            }
        }
    }

    @Test
    fun `lift a block recipe - deferred, retried and foreign tasks - makes only the resource's deferred ones due`() {
        db.dataSource.connection.use { connection ->
            // Arrange
            connection.useAFreshDefaultSchema()
            connection.createStatement().use { statement ->
                statement.execute(
                    "INSERT INTO pendenz_task (task_type, status, run_at, resource, status_reason) VALUES " +
                        "('deferred', 'SCHEDULED', now() + interval '1 hour', 'partner-api', 'closed until 14:30'), " +
                        "('retried', 'SCHEDULED', now() + interval '1 hour', 'partner-api', NULL), " +
                        "('held', 'ON_HOLD', now(), 'partner-api', 'needs approval'), " +
                        "('foreign', 'SCHEDULED', now() + interval '1 hour', 'ledger', 'closed until 14:30')",
                )
            }
            val recipe = recipes().last { it.section == "Lift or set a block" }

            // Act
            connection.createStatement().use { it.execute(recipe.sql) }

            // Assert
            val query = "SELECT task_type FROM pendenz_task WHERE status = 'PENDING' AND run_at <= now()"
            val due =
                connection.createStatement().executeQuery(query).use { rows ->
                    buildList { while (rows.next()) add(rows.getString(1)) }
                }
            assertThat(due).containsExactly("deferred")
        }
    }

    @Test
    fun `open transactions recipe - idle ones with and without a snapshot - lists those that hold back a vacuum`() {
        val name = db.uniqueName("idle")
        val idle =
            listOf(
                openTransaction("$name-began", Connection.TRANSACTION_READ_COMMITTED, "SET LOCAL lock_timeout = '1s'"),
                openTransaction("$name-repeatable-read", Connection.TRANSACTION_REPEATABLE_READ, "SELECT 1"),
                openTransaction("$name-wrote", Connection.TRANSACTION_READ_COMMITTED, "SELECT pg_current_xact_id()"),
            )
        try {
            // Arrange
            val recipe = recipes().first { it.section == "Which open transactions hold back a vacuum?" }

            // Act
            val listed = readApplicationNames(recipe.sql)

            // Assert: other tests have sessions on the same database
            assertThat(listed.filter { it.startsWith(name) }).containsExactly("$name-repeatable-read", "$name-wrote")
        } finally {
            idle.forEach { it.close() }
        }
    }

    private fun readApplicationNames(sql: String): List<String> =
        db.dataSource.connection.use { connection ->
            connection.createStatement().executeQuery(sql).use { rows ->
                buildList { while (rows.next()) add(rows.getString("application_name")) }
            }
        }

    /** A session named [applicationName] that has run [sql] in a transaction and left the transaction open. */
    private fun openTransaction(
        applicationName: String,
        isolation: Int,
        sql: String,
    ): Connection =
        db.dataSource.connection.apply {
            createStatement().use { it.execute("SET application_name = '$applicationName'") }
            transactionIsolation = isolation
            autoCommit = false
            createStatement().use { it.execute(sql) }
        }

    /**
     * A schema of its own with everything the generators create, under the names the page uses, and what
     * the page's examples take from an application: two payload columns and the tables a task is made from.
     */
    private fun Connection.useAFreshDefaultSchema() {
        val schema = db.uniqueName("recipes")
        val task = TaskTable()
        val cycle = CycleTable()
        val generated =
            listOf(
                PostgresDdlGenerator.createTable(task),
                PostgresDdlGenerator.createCycleTable(cycle),
                PostgresDdlGenerator.createCycleRecurrenceTable(CycleRecurrenceTable()),
                PostgresDdlGenerator.createResourceLimitTable(ResourceLimitTable()),
                PostgresDdlGenerator.createResourceBlockTable(ResourceBlockTable()),
                PostgresDdlGenerator.createResourceRateTable(ResourceRateTable()),
                PostgresDdlGenerator.createResourceStartTable(ResourceStartTable()),
                PostgresDdlGenerator.createExecutionTimeoutTable(ExecutionTimeoutTable()),
                PostgresDdlGenerator.createPauseTable(PauseTable()),
                PostgresDdlGenerator.createCycleProgressView(task, cycle),
                PostgresOperatorDdlGenerator.createViews(task),
                PostgresOperatorDdlGenerator.createFunctions(task, cycle),
            )
        val ofTheApplication =
            listOf(
                "ALTER TABLE pendenz_task ADD COLUMN invoice_id bigint, ADD COLUMN customer text",
                "CREATE TABLE customer (id bigint PRIMARY KEY, name text NOT NULL)",
                "CREATE TABLE invoice (id bigint PRIMARY KEY, customer_id bigint NOT NULL, sent_at timestamptz)",
            )
        createStatement().use { statement ->
            statement.execute("CREATE SCHEMA $schema")
            statement.execute("SET search_path = $schema")
            (generated + ofTheApplication).forEach { statement.execute(it) }
        }
    }
}
