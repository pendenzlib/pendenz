package io.github.pendenzlib.store.jdbc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.connection.DataSourceConnectionProvider
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.TaskColumnMapping
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.ResourceExclusion
import io.github.pendenzlib.store.StoreClaimRequest
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.createJdbcStore
import io.github.pendenzlib.testing.readDueGroups
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.time.Instant
import javax.sql.DataSource

/**
 * Which of its two statements the JDBC store reads the due groups with (ADR 0076). Both give the same groups,
 * so a test shows the choice with a dialect in which the other statement fails.
 */
class JdbcDueGroupReaderTest {
    private val now = Instant.parse("2026-12-25T09:00:00Z")

    @Nested
    inner class NumberOfGroups {
        @Test
        fun `readDueGroups - 250 lanes - the walk alone lists them`() =
            runBlocking<Unit> {
                // Arrange
                val table = db.createTable()
                val store = table.createStore { toBuilder().readDueGroups(FAILING).build() }
                store.insertInLanes(250)

                val groups = store.readGroups()

                assertThat(groups).hasSize(250)
            }

        @Test
        fun `readDueGroups - 251 lanes - the second statement lists them`() =
            runBlocking<Unit> {
                // Arrange
                val table = db.createTable()
                val store = table.createStore { toBuilder().readDueGroups(FAILING).build() }
                store.insertInLanes(251)

                val thrown = catchThrowable { runBlocking { store.readGroups() } }

                assertThat(thrown).isInstanceOf(SQLException::class.java)
            }
    }

    @Nested
    inner class ClaimIndex {
        @Test
        fun `readDueGroups - generated table with a name that is shortened and quoted - walks the index`() =
            runBlocking<Unit> {
                // Arrange
                val table = TaskTable(name = db.uniqueName("Billing's task of the accounting department"))
                db.sql(PostgresDdlGenerator.createTable(table))

                assertWalks(table)
            }

        @Test
        fun `readDueGroups - renamed columns and a table in its own schema - walks the index`() =
            runBlocking<Unit> {
                // Arrange
                val schema = db.uniqueName("billing")
                db.sql("""CREATE SCHEMA "$schema"""")
                val columns = TaskColumnMapping(type = "Kind", status = "state", lane = "tenant", priority = "rank")
                val table = TaskTable(name = "$schema.job", columnMapping = columns)
                db.sql(PostgresDdlGenerator.createTable(table))

                assertWalks(table)
            }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "(task_type, status, lane, priority, run_at, id)",
                "(status, task_type, lane, priority)",
            ],
        )
        fun `readDueGroups - index in another form the walk can use - walks the index`(columns: String) =
            runBlocking<Unit> {
                // Arrange
                val table = createTableWithClaimIndex(columns)

                assertWalks(table)
            }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "(status, task_type, lane, priority, run_at, id) WHERE status = 'PENDING'",
                "(status, task_type, lane DESC, priority, run_at, id)",
                "(status, task_type, lane, priority DESC, run_at, id)",
                "(status, task_type, lane NULLS FIRST, priority, run_at, id)",
                "(status, task_type, run_at, lane, priority)",
                "(status, task_type, lane) INCLUDE (priority)",
                "(status, task_type, lower(lane), priority)",
                "(status, task_type, lane text_pattern_ops, priority)",
                "(status, task_type, lane COLLATE \"C\", priority)",
            ],
        )
        fun `readDueGroups - index the walk cannot use - reads every due task`(columns: String) =
            runBlocking<Unit> {
                // Arrange
                val table = createTableWithClaimIndex(columns)

                assertReadsEveryDueTask(table)
            }

        @Test
        fun `readDueGroups - index a failed concurrent build left invalid - reads every due task`() =
            runBlocking<Unit> {
                // Arrange
                val table = db.createTable()
                val index = "\"${table.name}_claim_idx\""
                db.sql("UPDATE pg_index SET indisvalid = false WHERE indexrelid = '$index'::regclass")

                assertReadsEveryDueTask(table)
            }

        @Test
        fun `readDueGroups - no claim index, 251 lanes - lists every lane`() =
            runBlocking<Unit> {
                // Arrange
                val table = createTableWithoutClaimIndex()
                val store = table.createStore()
                store.insertInLanes(251)

                val groups = store.readGroups()

                assertThat(groups).hasSize(251)
            }

        @ParameterizedTest
        @ValueSource(booleans = [true, false])
        fun `readDueGroups - with and without the claim index - lists the groups with a task that may run, in order`(
            hasIndex: Boolean,
        ) = runBlocking<Unit> {
            // Arrange
            val table = if (hasIndex) db.createTable() else createTableWithoutClaimIndex()
            val store = db.createJdbcStore(table)
            val exclusion =
                ResourceExclusion(
                    fullResources = setOf("mail-server"),
                    pausedPatterns = listOf("partner:%"),
                    otherPatterns = listOf("p%", "partner:vip-%"),
                    blockedPatterns = listOf("ledger:%"),
                )
            store.runInTransaction { transaction ->
                store.insertAll(
                    transaction,
                    listOf(
                        task("b"),
                        task("b"),
                        task("a"),
                        task(null),
                        task("a", priority = 5),
                        task(null, priority = 5),
                        task("a", type = "remind"),
                        task(null, type = "remind", priority = 5),
                        task("not asked for", type = "invoice"),
                        task(null, type = "invoice", priority = 9),
                        task("not due", runAt = now.plusSeconds(60)),
                        task("finished", status = TaskStatus.SUCCEEDED),
                        task("full", resource = "mail-server"),
                        task("paused", resource = "partner:acme"),
                        task("blocked", resource = "ledger:2026"),
                        task("c", resource = "partner:vip-1"),
                        task("d", resource = "search-index"),
                    ),
                )
            }

            val groups =
                store.runInTransaction {
                    val request = StoreClaimRequest("w1", now, now.plusSeconds(60), exclusion)
                    store.readDueGroups(it, listOf("remind", "greet"), request)
                }

            assertThat(groups).containsExactly(
                ClaimGroup(5, "greet", "a"),
                ClaimGroup(5, "greet", null),
                ClaimGroup(5, "remind", null),
                ClaimGroup(0, "greet", "a"),
                ClaimGroup(0, "greet", "b"),
                ClaimGroup(0, "greet", "c"),
                ClaimGroup(0, "greet", "d"),
                ClaimGroup(0, "greet", null),
                ClaimGroup(0, "remind", "a"),
            )
        }

        @Test
        fun `readDueGroups - no claim index, read twice - one INFO entry that names the table and the columns`() =
            runBlocking<Unit> {
                // Arrange
                val table = createTableWithoutClaimIndex()
                val store = table.createStore()
                val appender = ListAppender<ILoggingEvent>().apply { start() }
                val logger = LoggerFactory.getLogger(JdbcDueGroupReader::class.java) as Logger
                logger.addAppender(appender)

                // Act
                repeat(2) { store.readGroups() }
                logger.detachAppender(appender)

                // Assert: tests of other tables may log at the same time
                val entry = appender.list.single { table.name in it.formattedMessage }
                assertThat(entry.level).isEqualTo(Level.INFO)
                assertThat(entry.formattedMessage).contains("(status, task_type, lane, priority)")
            }

        @Test
        fun `readDueGroups - query for the index failed on the first read - the next read asks again and walks`() =
            runBlocking<Unit> {
                // Arrange: the query reads a table that does not exist yet
                val table = db.createTable()
                val answers = "${table.name}_answer"
                val store =
                    table.createStore {
                        toBuilder().readDueGroups(FAILING).findClaimIndex("""SELECT name FROM "$answers"""").build()
                    }
                store.insertInLanes(1)
                val first = catchThrowable { runBlocking { store.readGroups() } }
                db.sql("""CREATE TABLE "$answers" AS SELECT 'claim' AS name""")

                val groups = store.readGroups()

                // Assert
                assertThat(first).isInstanceOf(SQLException::class.java)
                assertThat(groups).containsExactly(ClaimGroup(0, "greet", "tenant-1"))
            }
    }

    @Nested
    inner class TableDefinition {
        @ParameterizedTest
        @ValueSource(strings = ["args", "handled", "lanes", "singles", "found", "step", "candidate"])
        fun `readDueGroups - table named like a part of the walk, no schema given - walks the index`(name: String) =
            runBlocking<Unit> {
                // Arrange: a schema of its own on the search path, because the name is a fixed one
                val schema = db.uniqueName("walk")
                db.sql("""CREATE SCHEMA "$schema"""")
                val dataSource = db.dataSourceAs(searchPath = schema)
                val table = TaskTable(name = name)
                dataSource.execute(PostgresDdlGenerator.createTable(table))

                assertWalks(table, dataSource)
            }

        @Test
        fun `readDueGroups - status column of an enum type - reads every due task`() =
            runBlocking<Unit> {
                // Arrange
                val enum = db.uniqueName("status")
                db.sql("CREATE TYPE $enum AS ENUM (${TaskStatus.entries.joinToString { "'${it.name}'" }})")
                val table = createTable { it.replace("\"status\" varchar(32)", "\"status\" $enum") }

                assertReadsEveryDueTask(table, db.dataSourceAs(untypedStrings = true))
            }

        @Test
        fun `readDueGroups - type column of type char - reads every due task`() =
            runBlocking<Unit> {
                // Arrange
                val table = createTable { it.replace("\"task_type\" varchar(200)", "\"task_type\" char(5)") }

                assertReadsEveryDueTask(table)
            }

        @Test
        fun `readDueGroups - table created after a first read that failed - the next read walks the index`() =
            runBlocking<Unit> {
                // Arrange
                val table = TaskTable(name = db.uniqueName("late"))
                val store = table.createStore { toBuilder().readDueGroups(FAILING).build() }
                val first = catchThrowable { runBlocking { store.readGroups() } }
                db.sql(PostgresDdlGenerator.createTable(table))
                store.insertInLanes(1)

                val groups = store.readGroups()

                // Assert
                assertThat(first).isInstanceOf(SQLException::class.java)
                assertThat(groups).containsExactly(ClaimGroup(0, "greet", "tenant-1"))
            }

        /** A task table whose generated DDL is changed before it runs. */
        private fun createTable(change: (String) -> String): TaskTable<Long> {
            val table = TaskTable(name = db.uniqueName("changed"))
            val generated = PostgresDdlGenerator.createTable(table)
            val changed = change(generated)
            check(changed != generated) { "the generated DDL has no such column" }
            db.sql(changed)
            return table
        }

        private fun DataSource.execute(ddl: String) =
            connection.use { connection -> connection.createStatement().use { it.execute(ddl) } }
    }

    @Nested
    inner class Dialect {
        @Test
        fun `readDueGroups - dialect without the walk - lists every group`() =
            runBlocking<Unit> {
                // Arrange
                val store = db.createTable().createStore { toBuilder().readFirstDueGroups(null).build() }
                store.insertInLanes(2)

                val groups = store.readGroups()

                assertThat(groups.map { it.lane }).containsExactly("tenant-1", "tenant-2")
            }

        @Test
        fun `readDueGroups - dialect without the query for the index - lists every group without the walk`() =
            runBlocking<Unit> {
                // Arrange
                val store =
                    db.createTable().createStore {
                        toBuilder()
                            .readFirstDueGroups(
                                FAILING,
                            ).findClaimIndex(null)
                            .build()
                    }
                store.insertInLanes(2)

                val groups = store.readGroups()

                assertThat(groups.map { it.lane }).containsExactly("tenant-1", "tenant-2")
            }
    }

    private suspend fun assertWalks(
        table: TaskTable<Long>,
        dataSource: DataSource = db.dataSource,
    ) {
        val store = table.createStore(dataSource) { toBuilder().readDueGroups(FAILING).build() }
        store.insertInLanes(2)
        assertThat(store.readGroups().map { it.lane }).containsExactly("tenant-1", "tenant-2")
    }

    private suspend fun assertReadsEveryDueTask(
        table: TaskTable<Long>,
        dataSource: DataSource = db.dataSource,
    ) {
        val store = table.createStore(dataSource) { toBuilder().readFirstDueGroups(FAILING).build() }
        store.insertInLanes(2)
        assertThat(store.readGroups().map { it.lane }).containsExactly("tenant-1", "tenant-2")
    }

    private fun createTableWithoutClaimIndex(): TaskTable<Long> =
        db.createTable().also { db.sql("""DROP INDEX "${it.name}_claim_idx"""") }

    private fun createTableWithClaimIndex(columns: String): TaskTable<Long> =
        createTableWithoutClaimIndex().also { db.sql("""CREATE INDEX ON "${it.name}" $columns""") }

    private fun TaskTable<Long>.createStore(
        dataSource: DataSource = db.dataSource,
        change: TaskSql.() -> TaskSql = { this },
    ): JdbcTaskStore<Long> =
        JdbcTaskStore(this, DataSourceConnectionProvider(dataSource), payloadColumns, ChangedDialect(change))

    @Suppress("LongParameterList") // one parameter per column a group depends on
    private fun task(
        lane: String?,
        type: String = "greet",
        priority: Int = 0,
        resource: String? = null,
        runAt: Instant = now,
        status: TaskStatus = TaskStatus.PENDING,
    ) = NewTask<Long>(
        null,
        type,
        mapOf("payload" to "{}"),
        runAt,
        status,
        now,
        lane = lane,
        priority = priority,
        resource = resource,
    )

    private suspend fun JdbcTaskStore<Long>.insertInLanes(count: Int) {
        val payload = mapOf("payload" to """{"name":"Ada"}""")
        val tasks =
            (1..count).map { NewTask<Long>(null, "greet", payload, now, TaskStatus.PENDING, now, lane = "tenant-$it") }
        runInTransaction { insertAll(it, tasks) }
    }

    private suspend fun JdbcTaskStore<Long>.readGroups(): List<ClaimGroup> =
        runInTransaction { readDueGroups(it, setOf("greet"), now) }

    /** The PostgreSQL dialect with some statements for the tasks replaced. */
    private class ChangedDialect(
        private val change: TaskSql.() -> TaskSql,
    ) : SqlDialect by PostgresSqlDialect {
        override fun createTaskSql(
            taskTable: TaskTable<*>,
            payloadColumns: List<PayloadColumn>,
            limitTable: ResourceLimitTable?,
            blockTable: ResourceBlockTable?,
        ): TaskSql = PostgresSqlDialect.createTaskSql(taskTable, payloadColumns, limitTable, blockTable).change()
    }

    companion object {
        private const val FAILING = "this statement is not to be run"
        private val payloadColumns = listOf(PayloadColumn("payload", SqlType.JSONB))

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
