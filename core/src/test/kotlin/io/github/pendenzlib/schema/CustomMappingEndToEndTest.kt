package io.github.pendenzlib.schema

import io.github.pendenzlib.CycleStatus
import io.github.pendenzlib.CycleTasks
import io.github.pendenzlib.ExponentialBackoff
import io.github.pendenzlib.NoRetry
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskResource
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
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
        table = TaskTable(name = "$schema.Invoice Tasks", columns = renamed)
        cycles =
            CycleTable(
                name = "$schema.Runs",
                columns = CycleColumns("Nr", "Kind", "State", "Note", "Created", "Creator", "Done", "Rev"),
            )
        limits = ResourceLimitTable(name = "$schema.Limits", columns = ResourceLimitColumns("Target", "Most"))
        db.sql("""CREATE SCHEMA "$schema"""")
    }

    @Test
    fun `run with a retry - renamed tables and columns in their own schema - succeeds on the second attempt`() =
        runBlocking<Unit> {
            // Arrange
            val attempts = AtomicInteger()
            val immediately = ExponentialBackoff(initialDelay = Duration.ZERO, jitter = 0.0)
            val send = TaskType.json<Invoice>("send", retryPolicy = immediately)
            createTables(send)
            val pendenz =
                queue {
                    register(send) { _, _ -> check(attempts.incrementAndGet() > 1) { "mail server down" } }
                }
            val id = pendenz.enqueue(send, Invoice("2026-0101"), createdBy = "clerk")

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
            val send =
                TaskType.json<Invoice>(
                    "send",
                    retryPolicy = NoRetry,
                    resource = TaskResource.fixed("mail", maxRunning = 1),
                )
            createTables(send)
            db.sql(PostgresOperatorDdl.views(table))
            db.sql(PostgresOperatorDdl.functions(table, cycles))
            db.sql(PostgresDdl.cycleProgressView(table, cycles))
            val pendenz = queue { register(send) { _, _ -> error("rejected by the mail server") } }
            val cycle = pendenz.startCycle(send, CycleTasks.of(listOf(Invoice("a"), Invoice("b"))), createdBy = "ops")

            // Act
            pendenz.runPending()

            // Assert
            val t = "\"$schema\".\"Invoice Tasks\""
            val restart = "\"$schema\".\"Invoice Tasks_restart\""
            val hold = "\"$schema\".\"Invoice Tasks_hold\""
            val resume = "\"$schema\".\"Invoice Tasks_resume\""
            val first = db.long("""SELECT min("Nr") FROM $t""")
            val version = db.long("""SELECT "Rev" FROM $t WHERE "Nr" = $first""")
            assertThat(pendenz.cycleProgress(cycle)).containsEntry(TaskStatus.FAILED, 2)
            assertThat(db.count("""SELECT count(*) FROM "$schema"."Runs_progress"""")).isEqualTo(1)
            assertThat(db.count("""SELECT sum(tasks) FROM "$schema"."Invoice Tasks_failures"""")).isEqualTo(2)
            assertThat(db.long("""SELECT $restart($first, $version)::int""")).isEqualTo(1)
            assertThat(db.long("""SELECT $hold($first, ${version + 1}, 'held')::int""")).isEqualTo(1)
            assertThat(db.string("""SELECT "Why" FROM "$schema"."Invoice Tasks_on_hold"""")).isEqualTo("held")
            assertThat(db.long("""SELECT $resume($first, ${version + 2}, 'ops')::int""")).isEqualTo(1)
            assertThat(db.count("""SELECT count(*) FROM $t WHERE "Resumer" = 'ops'""")).isEqualTo(1)
        }

    @Test
    fun `operator functions - columns named like their parameters and variables - every function changes its row`() =
        runBlocking<Unit> {
            // Arrange: two failed tasks of a finished cycle, in tables whose columns carry the functions' names
            val columns =
                TaskColumns(id = "task_id", version = "expected_version", resumedBy = "actor", lane = "restart_lane")
            val named = TaskTable(name = "$schema.Named", columns = columns)
            val runs =
                CycleTable(
                    name = "$schema.NamedRuns",
                    columns = CycleColumns(id = "cycle_id", version = "expected_version", status = "restart_cycle"),
                )
            db.sql(PostgresDdl.createTable(named))
            db.sql(PostgresDdl.createCycleTable(runs))
            db.sql(PostgresOperatorDdl.functions(named, runs))
            val send = TaskType.json<Invoice>("send", retryPolicy = NoRetry)
            val pendenz =
                Pendenz.create(named) {
                    dataSource(db.dataSource)
                    enableCycles(runs)
                    register(send) { _, _ -> error("rejected by the mail server") }
                }
            val cycle = pendenz.startCycle(send, CycleTasks.of(listOf(Invoice("a"), Invoice("b"))), createdBy = "ops")
            pendenz.runPending()
            val t = "\"$schema\".\"Named"
            val first = db.long("""SELECT min(task_id) FROM $t"""")
            val second = db.long("""SELECT max(task_id) FROM $t"""")

            fun version(id: Long) = db.long("""SELECT expected_version FROM $t" WHERE task_id = $id""")

            // Act
            val changed =
                listOf(
                    db.long("""SELECT ${t}_restart"($first, ${version(first)})::int"""),
                    db.long("""SELECT ${t}_hold"($first, ${version(first)}, 'address unclear')::int"""),
                    db.long("""SELECT ${t}_resume"($first, ${version(first)}, 'ops')::int"""),
                    db.long("""SELECT ${t}_cancel"($first, ${version(first)}, NULL)::int"""),
                    db.long("""SELECT ${t}_complete"($second, ${version(second)})::int"""),
                    db.long("""SELECT ${t}Runs_cancel"($cycle, ${pendenz.findCycle(cycle)!!.version})::int"""),
                )

            // Assert
            assertThat(changed).containsOnly(1L)
            assertThat(pendenz.find(first)!!.status).isEqualTo(TaskStatus.CANCELLED)
            assertThat(pendenz.find(first)!!.resumedBy).isEqualTo("ops")
            assertThat(pendenz.find(second)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            assertThat(pendenz.findCycle(cycle)!!.status).isEqualTo(CycleStatus.CANCELLED)
        }

    @Test
    fun `hold and cancel functions - status reason mapped to a column named reason - both write that column`() =
        runBlocking<Unit> {
            // Arrange: the functions have a parameter of the same name
            val named = TaskTable(name = "$schema.Named", columns = TaskColumns(statusReason = "reason"))
            db.sql(PostgresDdl.createTable(named))
            db.sql(PostgresOperatorDdl.functions(named))
            val send = TaskType.json<Invoice>("send")
            val pendenz =
                Pendenz.create(named) {
                    dataSource(db.dataSource)
                    register(send) { _, _ -> }
                }
            val held = pendenz.enqueue(send, Invoice("2026-0101"))
            val cancelled = pendenz.enqueue(send, Invoice("2026-0102"))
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
        listOf(here, there).forEach { db.sql(PostgresDdl.createTable(it)) }

        // Act
        listOf(here, there).forEach { db.sql(PostgresDdl.notifyTrigger(it)) }

        // Assert
        assertThat(PostgresDdl.notifyChannel(here)).isNotEqualTo(PostgresDdl.notifyChannel(there))
        val insert =
            """INSERT INTO "$other".task (task_type, status, run_at, payload) VALUES ('t', 'PENDING', now(), '{}')"""
        assertThat(db.sql(insert)).isEqualTo(1)
    }

    private fun createTables(vararg types: TaskType<*>) {
        db.sql(PostgresDdl.createTable(table, *types))
        db.sql(PostgresDdl.createCycleTable(cycles))
        db.sql(PostgresDdl.createResourceLimitTable(limits))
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
            TaskColumns(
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
