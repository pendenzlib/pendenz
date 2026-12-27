package io.github.pendenzlib.schema

import io.github.pendenzlib.ExponentialBackoffRetryPolicy
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.entry
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * Principle 2 taken at its word: a schema of the application's own, tables
 * and every column renamed, in mixed case and with reserved words. The
 * library quotes every name and uses it exactly as given (ADR 0028 for
 * the derived names).
 */
class CustomMappingEndToEndTest {
    @Serializable
    data class Invoice(
        val number: String,
    )

    private lateinit var schema: String
    private lateinit var table: TaskTable<Long>
    private lateinit var cycles: CycleTable<Long>
    private lateinit var limits: ResourceLimitTable

    @BeforeEach
    fun createSchema() {
        schema = "Billing_${db.uniqueSuffix()}"
        table = TaskTable(name = "$schema.Invoice Tasks", columnMapping = renamed)
        cycles =
            CycleTable(
                name = "$schema.Runs",
                columnMapping =
                    CycleColumnMapping(
                        "Nr",
                        "Kind",
                        "State",
                        "Note",
                        "Created",
                        "Creator",
                        "Done",
                        "Rev",
                        "From",
                        "Behind",
                        "BehindEnd",
                        "Begun",
                    ),
            )
        limits =
            ResourceLimitTable(name = "$schema.Limits", columnMapping = ResourceLimitColumnMapping("Target", "Most"))
        db.sql("""CREATE SCHEMA "$schema"""")
    }

    @Test
    fun `run with a retry - renamed tables and columns in their own schema - succeeds on the second attempt`() =
        runBlocking<Unit> {
            // Arrange
            val attempts = AtomicInteger()
            val immediately = ExponentialBackoffRetryPolicy(initialDelay = Duration.ZERO, jitter = 0.0)
            val sendType = TaskType.withJsonPayload<Invoice>("send", retryPolicy = immediately)
            createTables(sendType)
            val pendenz =
                queue {
                    register(sendType) { _, _ -> check(attempts.incrementAndGet() > 1) { "mail server down" } }
                }
            val id = pendenz.enqueue(sendType, Invoice("2026-0101")) { createdBy = "clerk" }

            // Act
            pendenz.runPending()

            // Assert
            val record = pendenz.find(id)!!
            assertThat(record.status).isEqualTo(TaskStatus.SUCCEEDED)
            assertThat(record.attempts).isEqualTo(2)
        }

    @Test
    fun `cycle under a limit, then operator SQL - renamed mapping - every generated statement finds its columns`() =
        runBlocking<Unit> {
            // Arrange
            val sendType =
                TaskType.withJsonPayload<Invoice>(
                    "send",
                    retryPolicy = NoRetryPolicy,
                    resource = TaskResourceAssignment.fixed("mail", maxRunning = 1),
                )
            createTables(sendType)
            db.sql(PostgresOperatorDdlGenerator.createViews(table))
            db.sql(PostgresOperatorDdlGenerator.createFunctions(table, cycles))
            db.sql(PostgresDdlGenerator.createCycleProgressView(table, cycles))
            val pendenz = queue { register(sendType) { _, _ -> error("rejected by the mail server") } }
            val cycle =
                pendenz.cycles.start(sendType, CycleTaskDefinition.of(listOf(Invoice("a"), Invoice("b")))) {
                    createdBy = "ops"
                }

            // Act
            pendenz.runPending()

            // Assert
            val t = "\"$schema\".\"Invoice Tasks\""
            val restart = "\"$schema\".\"Invoice Tasks_restart\""
            val hold = "\"$schema\".\"Invoice Tasks_hold\""
            val resume = "\"$schema\".\"Invoice Tasks_resume\""
            val first = db.long("""SELECT min("Nr") FROM $t""")
            val version = db.long("""SELECT "Rev" FROM $t WHERE "Nr" = $first""")
            assertThat(pendenz.cycles.readProgress(cycle)).containsEntry(TaskStatus.FAILED, 2)
            assertThat(db.count("""SELECT count(*) FROM "$schema"."Runs_progress"""")).isEqualTo(1)
            assertThat(db.count("""SELECT sum(task_count) FROM "$schema"."Invoice Tasks_failures"""")).isEqualTo(2)
            assertThat(db.long("""SELECT $restart($first, $version)::int""")).isEqualTo(1)
            assertThat(db.long("""SELECT $hold($first, ${version + 1}, 'held')::int""")).isEqualTo(1)
            assertThat(db.string("""SELECT "Why" FROM "$schema"."Invoice Tasks_on_hold"""")).isEqualTo("held")
            assertThat(db.long("""SELECT $resume($first, ${version + 2}, 'ops')::int""")).isEqualTo(1)
            assertThat(db.count("""SELECT count(*) FROM $t WHERE "Resumer" = 'ops'""")).isEqualTo(1)
        }

    @Test
    fun `planned cycle - renamed mapping - planned, changed, started and shown through the renamed columns`() =
        runBlocking<Unit> {
            // Arrange
            val sendType = TaskType.withJsonPayload<Invoice>("send")
            createTables(sendType)
            db.sql(PostgresDdlGenerator.createCycleProgressView(table, cycles))
            val pendenz =
                queue {
                    register(sendType) { _, _ -> }
                    cycleSource(sendType) { CycleTaskDefinition.of(listOf(Invoice("2026-0101"), Invoice("2026-0102"))) }
                }
            val first = pendenz.cycles.start(sendType, CycleTaskDefinition.of(listOf(Invoice("2026-0001"))))
            val second = pendenz.cycles.plan(sendType) { predecessorId = first }
            pendenz.cycles.replan(second, predecessorId = first, awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY)
            pendenz.cycles.cancel(first)

            // Act
            pendenz.runMaintenance()

            // Assert
            val runs = "\"$schema\".\"Runs\""
            val view = "\"$schema\".\"Runs_progress\""
            assertThat(pendenz.cycles.find(second)!!.status).isEqualTo(CycleStatus.ACTIVE)
            assertThat(db.long("""SELECT "Behind" FROM $runs WHERE "Nr" = $second""")).isEqualTo(first)
            assertThat(db.string("""SELECT "BehindEnd" FROM $runs WHERE "Nr" = $second""")).isEqualTo("ANY")
            assertThat(db.count("""SELECT count(*) FROM $runs WHERE "Begun" IS NOT NULL AND "From" IS NULL"""))
                .isEqualTo(2)
            assertThat(db.long("""SELECT task_count FROM $view WHERE "Nr" = $second AND "Begun" IS NOT NULL"""))
                .isEqualTo(2)
        }

    @Test
    fun `task functions - columns named like their parameters and variables - every function changes its row`() =
        runBlocking<Unit> {
            // Arrange: two failed tasks of a finished cycle
            val sendType = TaskType.withJsonPayload<Invoice>("send", retryPolicy = NoRetryPolicy)
            val pendenz = collidingQueue { register(sendType) { _, _ -> error("rejected by the mail server") } }
            pendenz.cycles.start(sendType, CycleTaskDefinition.of(listOf(Invoice("2026-0101"), Invoice("2026-0102"))))
            pendenz.runPending()
            val t = "\"$schema\".\"Named"
            val first = db.long("""SELECT min(task_id) FROM $t"""")
            val second = db.long("""SELECT max(task_id) FROM $t"""")

            fun version(id: Long) = db.long("""SELECT expected_version FROM $t" WHERE task_id = $id""")

            // Act: each call moves the row for the next
            val changed =
                mapOf(
                    "restart" to db.long("""SELECT ${t}_restart"($first, ${version(first)})::int"""),
                    "hold" to db.long("""SELECT ${t}_hold"($first, ${version(first)}, 'address unclear')::int"""),
                    "resume" to db.long("""SELECT ${t}_resume"($first, ${version(first)}, 'ops')::int"""),
                    "cancel" to db.long("""SELECT ${t}_cancel"($first, ${version(first)}, NULL)::int"""),
                    "complete" to db.long("""SELECT ${t}_complete"($second, ${version(second)})::int"""),
                )

            // Assert
            assertThat(changed)
                .isEqualTo(mapOf("restart" to 1L, "hold" to 1L, "resume" to 1L, "cancel" to 1L, "complete" to 1L))
            assertThat(pendenz.find(first)!!.status).isEqualTo(TaskStatus.CANCELLED)
            assertThat(pendenz.find(first)!!.resumedBy).isEqualTo("ops")
            assertThat(pendenz.find(second)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
        }

    @Test
    fun `cycle cancel function - columns named like its parameters - cancels the cycle and its open tasks`() =
        runBlocking<Unit> {
            // Arrange
            val sendType = TaskType.withJsonPayload<Invoice>("send")
            val pendenz = collidingQueue { register(sendType) { _, _ -> } }
            val cycle =
                pendenz.cycles.start(
                    sendType,
                    CycleTaskDefinition.of(listOf(Invoice("2026-0101"), Invoice("2026-0102"))),
                )
            val version = pendenz.cycles.find(cycle)!!.version

            // Act
            val changed = db.long("""SELECT "$schema"."NamedRuns_cancel"($cycle, $version)::int""")

            // Assert
            assertThat(changed).isEqualTo(1)
            assertThat(pendenz.cycles.find(cycle)!!.status).isEqualTo(CycleStatus.CANCELLED)
            assertThat(pendenz.cycles.readProgress(cycle)).containsExactly(entry(TaskStatus.CANCELLED, 2))
        }

    @Test
    fun `restart function - tables named like the function's label and alias - restarts the task`() =
        runBlocking<Unit> {
            // Arrange: the names only collide without a schema, so these two tables are in the default one
            // and are dropped first; no other test uses their names
            db.sql("DROP TABLE IF EXISTS move_var, move_task")
            db.sql(
                "DROP FUNCTION IF EXISTS move_var_restart, move_var_complete, move_var_cancel, move_var_hold, " +
                    "move_var_resume, move_task_cancel",
            )
            val tasks = TaskTable(name = "move_var")
            val runs = CycleTable(name = "move_task")
            db.sql(PostgresDdlGenerator.createTable(tasks))
            db.sql(PostgresDdlGenerator.createCycleTable(runs))
            db.sql(PostgresOperatorDdlGenerator.createFunctions(tasks, runs))
            val sendType = TaskType.withJsonPayload<Invoice>("send", retryPolicy = NoRetryPolicy)
            val pendenz =
                Pendenz.create(tasks) {
                    dataSource(db.dataSource)
                    enableCycles(runs)
                    register(sendType) { _, _ -> error("rejected by the mail server") }
                }
            val cycle = pendenz.cycles.start(sendType, CycleTaskDefinition.of(listOf(Invoice("2026-0101"))))
            pendenz.runPending()
            val failed = db.long("SELECT id FROM move_var")

            // Act
            val changed = db.long("SELECT move_var_restart($failed, ${pendenz.find(failed)!!.version})::int")

            // Assert
            assertThat(changed).isEqualTo(1)
            assertThat(pendenz.find(failed)!!.status).isEqualTo(TaskStatus.PENDING)
            assertThat(pendenz.cycles.find(cycle)!!.status).isEqualTo(CycleStatus.ACTIVE)
        }

    @Test
    fun `hold and cancel functions - status reason mapped to a column named reason - both write that column`() =
        runBlocking<Unit> {
            // Arrange: the functions have a parameter of the same name
            val named = TaskTable(name = "$schema.Named", columnMapping = TaskColumnMapping(statusReason = "reason"))
            db.sql(PostgresDdlGenerator.createTable(named))
            db.sql(PostgresOperatorDdlGenerator.createFunctions(named))
            val sendType = TaskType.withJsonPayload<Invoice>("send")
            val pendenz =
                Pendenz.create(named) {
                    dataSource(db.dataSource)
                    register(sendType) { _, _ -> }
                }
            val held = pendenz.enqueue(sendType, Invoice("2026-0101"))
            val cancelled = pendenz.enqueue(sendType, Invoice("2026-0102"))
            val t = "\"$schema\".\"Named"

            // Act
            val changed =
                listOf(
                    db.long("""SELECT ${t}_hold"($held, 0, 'address unclear')::int"""),
                    db.long("""SELECT ${t}_cancel"($cancelled, 0, 'not this month')::int"""),
                    db.long("""SELECT ${t}_cancel"($held, 1, NULL)::int"""),
                )

            // Assert
            assertThat(changed).containsOnly(1L)
            assertThat(pendenz.find(held)!!.statusReason).isEqualTo("address unclear")
            assertThat(pendenz.find(cancelled)!!.statusReason).isEqualTo("not this month")
        }

    @Test
    fun `notify trigger - tables of one name in two schemas - both install and announce on their own channels`() {
        // Arrange
        val other = "${schema}_other"
        db.sql("""CREATE SCHEMA "$other"""")
        val here = TaskTable(name = "$schema.task")
        val there = TaskTable(name = "$other.task")
        listOf(here, there).forEach { db.sql(PostgresDdlGenerator.createTable(it)) }

        // Act
        listOf(here, there).forEach { db.sql(PostgresDdlGenerator.createNotifyTrigger(it)) }

        // Assert
        assertThat(
            PostgresDdlGenerator.resolveNotifyChannel(here),
        ).isNotEqualTo(PostgresDdlGenerator.resolveNotifyChannel(there))
        val insert =
            """INSERT INTO "$other".task (task_type, status, run_at, payload) VALUES ('t', 'PENDING', now(), '{}')"""
        assertThat(db.sql(insert)).isEqualTo(1)
    }

    private fun createTables(vararg types: TaskType<*>) {
        db.sql(PostgresDdlGenerator.createTable(table, *types))
        db.sql(PostgresDdlGenerator.createCycleTable(cycles))
        db.sql(PostgresDdlGenerator.createResourceLimitTable(limits))
    }

    /**
     * A queue with cycles on tables whose columns carry the names of the parameters of the generated
     * functions (`task_id`, `expected_version`, `actor`, `cycle_id`) and of the variables of `_restart`
     * (`lane`, `cycle_id`, `cycle_status`), with the functions created.
     */
    private fun collidingQueue(configure: Pendenz.Builder<Long>.() -> Unit): Pendenz<Long> {
        val columns =
            TaskColumnMapping(
                id = "task_id",
                version = "expected_version",
                resumedBy = "actor",
                status = "cycle_status",
                correlationId = "cycle_id",
            )
        val named = TaskTable(name = "$schema.Named", columnMapping = columns)
        val runs =
            CycleTable(
                name = "$schema.NamedRuns",
                columnMapping =
                    CycleColumnMapping(
                        id = "cycle_id",
                        version = "expected_version",
                        status = "cycle_status",
                        description = "lane",
                    ),
            )
        db.sql(PostgresDdlGenerator.createTable(named))
        db.sql(PostgresDdlGenerator.createCycleTable(runs))
        db.sql(PostgresOperatorDdlGenerator.createFunctions(named, runs))
        return Pendenz.create(named) {
            dataSource(db.dataSource)
            enableCycles(runs)
            configure()
        }
    }

    private fun queue(configure: Pendenz.Builder<Long>.() -> Unit): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            enableCycles(cycles)
            enableResourceLimits(limits)
            configure()
        }

    companion object {
        /** Every concept under a name of its own: mixed case, a space-free reserved word, nothing like the defaults. */
        private val renamed =
            TaskColumnMapping(
                id = "Nr",
                type = "Kind",
                status = "State",
                runAt = "Due",
                attempts = "Tries",
                lastError = "Error",
                statusReason = "Why",
                lockedBy = "Holder",
                lockedUntil = "HeldUntil",
                version = "Rev",
                createdAt = "Created",
                idempotencyKey = "Key",
                createdBy = "Creator",
                payloadVersion = "Shape",
                finishedAt = "Done",
                lane = "Group",
                priority = "order",
                resource = "Target",
                resumedBy = "Resumer",
                resumedAt = "Resumed",
                parentId = "Parent",
                correlationId = "Matter",
                result = "Outcome",
                provenance = "Source",
                preview = "Summary",
            )

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
