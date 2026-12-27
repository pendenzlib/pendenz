package io.github.pendenzlib.schema

import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.cycle.CycleQuery
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.store.jdbc.CycleSql
import io.github.pendenzlib.store.jdbc.PostgresSqlDialect
import io.github.pendenzlib.store.jdbc.TaskSql
import io.github.pendenzlib.testing.PostgresDatabase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * The statements a worker runs on every poll or maintenance pass use the
 * indexes the generated DDL creates (ADR 0028). Read from their plans, with
 * sequential scans disabled, so a small test table says what a large one
 * would get; the SQL text itself is not looked at.
 */
class IndexUseEndToEndTest {
    private lateinit var table: TaskTable<Long>
    private lateinit var sql: TaskSql
    private lateinit var cycleSql: CycleSql
    private val now = Instant.now()

    @BeforeEach
    fun createFilledTable() {
        table = db.createTable("indexed")
        sql = PostgresSqlDialect.createTaskSql(table, resolvePayloadColumns(emptyList()), null)
        cycleSql = PostgresSqlDialect.createCycleSql(table, CycleTable(IdType.BIGINT, name = "${table.name}_cycle"))
        // A mix of states, lanes and creators, analysed, so the planner has statistics to weigh the indexes by
        db.sql(
            """
            INSERT INTO "${table.name}" (task_type, status, run_at, payload, lane, created_by, finished_at, locked_until)
            SELECT 'greet', (ARRAY['PENDING', 'SCHEDULED', 'RUNNING', 'SUCCEEDED'])[1 + i % 4],
                   now() + (i % 7 - 3) * interval '1 hour', '{}'::jsonb,
                   CASE WHEN i % 3 = 0 THEN 'cycle:' || i % 10 END, 'agent-' || i % 50,
                   CASE WHEN i % 4 = 3 THEN now() - i * interval '1 minute' END,
                   CASE WHEN i % 4 = 2 THEN now() + interval '1 minute' END
            FROM generate_series(1, 5000) AS i
            """.trimIndent(),
        )
        db.sql("""ANALYZE "${table.name}"""")
    }

    @Test
    fun `claimFromLane - group with a lane - claim index with lane and priority as conditions, no sort`() {
        // Act
        val plan =
            plan(sql.claimFromLane, PENDING, now, "greet", "cycle:3", 0, 1, RUNNING, "w1", now.plusSeconds(60))

        // Assert
        assertThat(plan.indexes()).contains(index("_claim_idx"))
        assertThat(plan.indexConditions()).anySatisfy { assertThat(it).contains("lane", "priority") }
        assertThat(plan.nodeTypes()).doesNotContain("Seq Scan", "Sort")
    }

    @Test
    fun `claimWithoutLane - group of single tasks - claim index, no sort`() {
        // Act
        val plan = plan(sql.claimWithoutLane, PENDING, now, "greet", 0, 1, RUNNING, "w1", now.plusSeconds(60))

        // Assert
        assertThat(plan.indexes()).contains(index("_claim_idx"))
        assertThat(plan.nodeTypes()).doesNotContain("Seq Scan", "Sort")
    }

    @Test
    fun `readFirstDueGroups - every poll - claim index with status, type and lane as conditions, no sort in a step`() {
        // Act
        val plan = plan(checkNotNull(sql.readFirstDueGroups), PENDING, now, arrayOf("greet"), 251)

        // Assert: two steps for the lanes and two for the tasks without one; the one sort orders the result
        assertThat(plan.indexes()).hasSize(4).containsOnly(index("_claim_idx"))
        assertThat(plan.indexConditions()).allSatisfy { assertThat(it).contains("status", "task_type", "lane") }
        assertThat(plan.nodeTypes()).doesNotContain("Seq Scan", "Incremental Sort")
        assertThat(plan.nodeTypes().filter { it == "Sort" }).hasSize(1)
    }

    @Test
    fun `readFirstDueGroups - resource condition, vacuumed table - reads the claim index only`() {
        // Arrange
        val limits = ResourceLimitTable(name = "${table.name}_limit")
        val limited = PostgresSqlDialect.createTaskSql(table, resolvePayloadColumns(emptyList()), limits)
        db.sql("""VACUUM "${table.name}"""")
        val none = emptyArray<String>()

        // Act
        val plan =
            plan(
                checkNotNull(limited.readFirstDueGroups),
                PENDING,
                now,
                arrayOf("greet"),
                arrayOf("mail-server"),
                none,
                none,
                none,
                251,
            )

        // Assert
        assertThat(plan.indexes()).hasSize(4).containsOnly(index("_claim_idx"))
        assertThat(plan.nodeTypes()).contains("Index Only Scan").doesNotContain("Seq Scan", "Index Scan")
    }

    @Test
    fun `readFirstDueGroups - every due task on a full resource - claim index without a sort, plan is not compiled`() {
        // Arrange
        val limits = ResourceLimitTable(name = "${table.name}_limit")
        val limited = PostgresSqlDialect.createTaskSql(table, resolvePayloadColumns(emptyList()), limits)
        db.sql("""UPDATE "${table.name}" SET status = 'PENDING', run_at = now(), resource = 'mail-server'""")
        db.sql("""VACUUM ANALYZE "${table.name}"""")
        val full = arrayOf("mail-server")
        val none = emptyArray<String>()

        // Act
        val plan =
            plan(
                checkNotNull(limited.readFirstDueGroups),
                PENDING,
                now,
                arrayOf("greet"),
                full,
                none,
                none,
                none,
                251,
            )

        // Assert: a plan above `jit_above_cost` has a section "JIT"
        assertThat(plan.indexes()).hasSize(4).containsOnly(index("_claim_idx"))
        assertThat(plan.nodeTypes().filter { it == "Sort" }).hasSize(1)
        assertThat(plan).doesNotContain("\"JIT\"")
    }

    @Test
    fun `lockDueIds - every poll, no id to leave out - walks the due index in order, no sort`() {
        // Act
        val plan = plan(sql.lockDueIds, "SCHEDULED", now, emptyArray<Long>(), 100)

        // Assert
        assertThat(plan.indexes()).contains(index("_due_idx"))
        assertThat(plan.nodeTypes()).doesNotContain("Seq Scan", "Sort")
    }

    @Test
    fun `lockDueIds - three ids to leave out - walks the due index in order, no sort`() {
        // Act
        val plan = plan(sql.lockDueIds, "SCHEDULED", now, arrayOf(1L, 2L, 3L), 100)

        // Assert
        assertThat(plan.indexes()).contains(index("_due_idx"))
        assertThat(plan.nodeTypes()).doesNotContain("Seq Scan", "Sort")
    }

    @Test
    fun `promote - the ids of a batch - finds the rows by the primary key`() {
        // Act
        val plan = plan(sql.promote, PENDING, arrayOf(1L, 2L, 3L), "SCHEDULED", now)

        // Assert
        assertThat(plan.indexes()).contains(index("_pkey"))
        assertThat(plan.nodeTypes()).doesNotContain("Seq Scan")
    }

    @Test
    fun `lockTasksWithExpiredLock - every poll - the index of running tasks`() {
        // Act
        val plan = plan(sql.lockTasksWithExpiredLock, RUNNING, now, arrayOf("greet"), arrayOf(1L, 2L), 100)

        // Assert
        assertThat(plan.indexes()).contains(index("_running_idx"))
        assertThat(plan.nodeTypes()).doesNotContain("Seq Scan")
    }

    @Test
    fun `countRunningPerResource - every poll with limits - the running index and the index of held cancelled tasks`() {
        // Act
        val plan = plan(sql.countRunningPerResource, RUNNING, "CANCELLED", now)

        // Assert
        assertThat(plan.indexes()).contains(index("_running_idx"), index("_held_idx"))
        assertThat(plan.nodeTypes()).doesNotContain("Seq Scan")
    }

    @Test
    fun `unlockExpiredCancelled - maintenance sweep - the index of held cancelled tasks`() {
        // Act
        val plan = plan(sql.unlockExpiredCancelled, "CANCELLED", now)

        // Assert
        assertThat(plan.indexes()).contains(index("_held_idx"))
    }

    @Test
    fun `countTasksByStatus - cycle progress - the lane index`() {
        // Act
        val plan = plan(cycleSql.countTasksByStatus, "cycle:3")

        // Assert
        assertThat(plan.indexes()).contains(index("_lane_idx"))
    }

    @Test
    fun `readDueCycles - pass for cycles, 20 of 5000 cycles planned - the index of planned cycles`() {
        // Arrange
        val cycles = CycleTable(IdType.BIGINT, name = "${table.name}_cycle")
        db.sql(PostgresDdlGenerator.createCycleTable(cycles))
        db.sql(
            """
            INSERT INTO "${cycles.name}" (task_type, status, starts_at, predecessor_id, awaited_predecessor_end, finished_at)
            SELECT 'greet', CASE WHEN i % 250 = 0 THEN 'PLANNED' ELSE 'FINISHED' END,
                   CASE WHEN i % 500 = 0 THEN now() - interval '1 hour' END,
                   CASE WHEN i % 250 = 0 AND i % 500 <> 0 THEN i - 1 END,
                   CASE WHEN i % 250 = 0 AND i % 500 <> 0 THEN 'FINISHED' END,
                   CASE WHEN i % 250 <> 0 THEN now() END
            FROM generate_series(1, 5000) AS i
            """.trimIndent(),
        )
        db.sql("""ANALYZE "${cycles.name}"""")

        // Act
        val plan = plan(cycleSql.readDueCycles, arrayOf("greet"), now)

        // Assert
        assertThat(plan.indexes()).contains("${cycles.name}_planned_idx")
    }

    @Test
    fun `callOffSuccessors - pass for cycles, 20 of 5000 cycles planned - the index of planned cycles`() {
        // Arrange
        val cycles = CycleTable(IdType.BIGINT, name = "${table.name}_cycle")
        db.sql(PostgresDdlGenerator.createCycleTable(cycles))
        db.sql(
            """
            INSERT INTO "${cycles.name}" (task_type, status, created_by, predecessor_id, awaited_predecessor_end, finished_at)
            SELECT 'greet', CASE WHEN i % 250 = 0 THEN 'PLANNED' WHEN i % 250 = 249 THEN 'CANCELLED' ELSE 'FINISHED' END,
                   CASE WHEN i % 250 = 0 THEN 'successor:greet' END,
                   CASE WHEN i % 250 = 0 THEN i - 1 END,
                   CASE WHEN i % 250 = 0 THEN 'FINISHED' END,
                   CASE WHEN i % 250 <> 0 THEN now() END
            FROM generate_series(1, 5000) AS i
            """.trimIndent(),
        )
        db.sql("""ANALYZE "${cycles.name}"""")

        // Act
        val plan = plan(cycleSql.callOffSuccessors, "CANCELLED", now, "successor:")

        // Assert
        assertThat(plan.indexes()).contains("${cycles.name}_planned_idx")
    }

    @Test
    fun `searchCycles - PLANNED alone, 20 of 5000 cycles planned - the index of planned cycles`() {
        // Arrange
        val planned = setOf(CycleStatus.PLANNED)
        val cycles = CycleTable(IdType.BIGINT, name = "${table.name}_cycle")
        db.sql(PostgresDdlGenerator.createCycleTable(cycles))
        db.sql(
            """
            INSERT INTO "${cycles.name}" (task_type, status, created_by, predecessor_id, awaited_predecessor_end, finished_at)
            SELECT 'greet', CASE WHEN i % 250 = 0 THEN 'PLANNED' WHEN i % 250 = 249 THEN 'CANCELLED' ELSE 'FINISHED' END,
                   CASE WHEN i % 250 = 0 THEN 'successor:greet' END,
                   CASE WHEN i % 250 = 0 THEN i - 1 END,
                   CASE WHEN i % 250 = 0 THEN 'FINISHED' END,
                   CASE WHEN i % 250 <> 0 THEN now() END
            FROM generate_series(1, 5000) AS i
            """.trimIndent(),
        )
        db.sql("""ANALYZE "${cycles.name}"""")

        // Act
        val plan = plan(cycleSql.searchCycles(CycleQuery(statuses = planned)), arrayOf("PLANNED"), 50)

        // Assert
        assertThat(plan.indexes()).contains("${cycles.name}_planned_idx")
    }

    /**
     * Twenty planned cycles, each behind a cancelled one with a hundred cancelled tasks, two of which still
     * have the lock their handler runs under. Returns the id of one of the planned cycles.
     */
    private fun plannedBehindCancelledCycles(): Long {
        val cycles = CycleTable(IdType.BIGINT, name = "${table.name}_cycle")
        db.sql(PostgresDdlGenerator.createCycleTable(cycles))
        db.sql(
            """
            INSERT INTO "${cycles.name}" (id, task_type, status, predecessor_id, awaited_predecessor_end, finished_at)
            SELECT 1000 + i, 'greet', CASE WHEN i <= 20 THEN 'CANCELLED' ELSE 'PLANNED' END,
                   CASE WHEN i > 20 THEN 1000 + i - 20 END, CASE WHEN i > 20 THEN 'ANY' END,
                   CASE WHEN i <= 20 THEN now() END
            FROM generate_series(1, 40) AS i
            """.trimIndent(),
        )
        db.sql(
            """
            INSERT INTO "${table.name}" (task_type, status, run_at, payload, lane, finished_at, locked_by, locked_until)
            SELECT 'greet', 'CANCELLED', now(), '{}'::jsonb, 'cycle:' || (1001 + i % 20), now(),
                   CASE WHEN i <= 2 THEN 'worker-1' END, CASE WHEN i <= 2 THEN now() + interval '1 minute' END
            FROM generate_series(1, 2000) AS i
            """.trimIndent(),
        )
        db.sql("""ANALYZE "${cycles.name}"""")
        db.sql("""ANALYZE "${table.name}"""")
        return 1021
    }

    @Test
    fun `readDueCycles - planned cycles behind cancelled ones with 2000 cancelled tasks - the held index`() {
        // Arrange
        plannedBehindCancelledCycles()

        // Act
        val plan = plan(cycleSql.readDueCycles, arrayOf("greet"), now)

        // Assert
        assertThat(plan.indexes()).contains(index("_held_idx")).doesNotContain(index("_lane_idx"))
    }

    @Test
    fun `lockDueCycle - planned cycle behind a cancelled one with 100 cancelled tasks - the held index`() {
        // Arrange
        val planned = plannedBehindCancelledCycles()

        // Act
        val plan = plan(cycleSql.lockDueCycle, planned, now)

        // Assert
        assertThat(plan.indexes()).contains(index("_held_idx")).doesNotContain(index("_lane_idx"))
    }

    @Test
    fun `deleteFinished - retention pass - the retention index`() {
        // Arrange
        val cutOff = now.minusSeconds(3600)

        // Act
        val plan = plan(sql.deleteFinished, "greet", arrayOf("SUCCEEDED", "FAILED", "CANCELLED"), cutOff, cutOff, 1000)

        // Assert
        assertThat(plan.indexes()).contains(index("_retention_idx"))
    }

    @Test
    fun `deleteStartsBefore - maintenance sweep, 100 of 5000 starts old - the index on the start time`() {
        // Arrange
        val starts = ResourceStartTable(name = "${table.name}_start")
        db.sql(PostgresDdlGenerator.createResourceStartTable(starts))
        db.sql(
            """
            INSERT INTO "${starts.name}" (resource, started_at)
            SELECT 'mail-server', now() - i * interval '1 minute' FROM generate_series(1, 5000) AS i
            """.trimIndent(),
        )
        db.sql("""ANALYZE "${starts.name}"""")
        val rateSql = PostgresSqlDialect.createResourceRateSql(ResourceRateTable(name = "${table.name}_rate"), starts)

        // Act
        val plan = plan(rateSql.deleteStartsBefore, now.minusSeconds(4900 * 60))

        // Assert
        assertThat(plan.indexes()).contains("${starts.name}_started_idx")
    }

    @Test
    fun `search - tasks of one creator - the creator index in order, no sort`() {
        // Act
        val plan = plan(sql.search(TaskQuery(createdBy = "agent-7")), "agent-7", 20)

        // Assert
        assertThat(plan.indexes()).contains(index("_creator_idx"))
        assertThat(plan.nodeTypes()).doesNotContain("Seq Scan", "Sort")
    }

    private fun index(suffix: String) = table.name + suffix

    /** The JSON plan of [statement] with [values] bound in order, sequential scans disabled. */
    private fun plan(
        statement: String,
        vararg values: Any,
    ): String =
        db.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("SET enable_seqscan = off") }
            connection.prepareStatement("EXPLAIN (FORMAT JSON) $statement").use { explain ->
                values.forEachIndexed { i, value ->
                    val array = value as? Array<*>
                    val arrayType = if (array?.isArrayOf<Long>() == true) "bigint" else "text"
                    when (value) {
                        is Instant -> explain.setObject(i + 1, OffsetDateTime.ofInstant(value, ZoneOffset.UTC))
                        is Array<*> -> explain.setArray(i + 1, connection.createArrayOf(arrayType, value))
                        else -> explain.setObject(i + 1, value)
                    }
                }
                explain.executeQuery().use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }

    private fun String.values(key: String): List<String> =
        Regex("\"$key\": \"((?:[^\"\\\\]|\\\\.)*)\"").findAll(this).map { it.groupValues[1] }.toList()

    private fun String.indexes() = values("Index Name")

    private fun String.indexConditions() = values("Index Cond")

    private fun String.nodeTypes() = values("Node Type")

    companion object {
        private val PENDING = TaskStatus.PENDING.name
        private val RUNNING = TaskStatus.RUNNING.name

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
