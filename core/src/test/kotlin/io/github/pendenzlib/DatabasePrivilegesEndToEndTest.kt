package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.ExecutionTimeoutTable
import io.github.pendenzlib.schema.PauseTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * The privileges the user of a queue needs on its tables, as `docs/guide.md` lists them: every test runs the
 * queue as a role that owns nothing and has exactly the privileges the guide names for what the test does.
 */
class DatabasePrivilegesEndToEndTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val mailServer = TaskResourceAssignment.fixed("mail-server")
    private val shortly = Duration.ofMillis(100)

    private lateinit var table: TaskTable<Long>
    private lateinit var cycleTable: CycleTable<Long>
    private lateinit var recurrenceTable: CycleRecurrenceTable
    private lateinit var limitTable: ResourceLimitTable
    private lateinit var rateTable: ResourceRateTable
    private lateinit var startTable: ResourceStartTable
    private lateinit var blockTable: ResourceBlockTable
    private lateinit var timeoutTable: ExecutionTimeoutTable
    private lateinit var pauseTable: PauseTable
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @BeforeEach
    fun createTables() {
        table = db.createTable()
        cycleTable = CycleTable(name = "${table.name}_cycle")
        recurrenceTable = CycleRecurrenceTable("${table.name}_recurrence")
        limitTable = ResourceLimitTable("${table.name}_limit")
        rateTable = ResourceRateTable("${table.name}_rate")
        startTable = ResourceStartTable("${table.name}_start")
        blockTable = ResourceBlockTable("${table.name}_block")
        timeoutTable = ExecutionTimeoutTable("${table.name}_timeout")
        pauseTable = PauseTable("${table.name}_pause")
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(recurrenceTable))
        db.sql(PostgresDdlGenerator.createResourceLimitTable(limitTable))
        db.sql(PostgresDdlGenerator.createResourceRateTable(rateTable))
        db.sql(PostgresDdlGenerator.createResourceStartTable(startTable))
        db.sql(PostgresDdlGenerator.createResourceBlockTable(blockTable))
        db.sql(PostgresDdlGenerator.createExecutionTimeoutTable(timeoutTable))
        db.sql(PostgresDdlGenerator.createPauseTable(pauseTable))
    }

    @AfterEach
    fun stopWorkers() = runBlocking<Unit> { workers.forEach { it.cancelAndJoin() } }

    /** A data source for a new role that owns nothing and has the [grants], each a table and its privileges. */
    private fun roleWith(vararg grants: Pair<String, String>): DataSource {
        val role = db.uniqueName("queue")
        db.sql("CREATE ROLE $role LOGIN PASSWORD 'queue-secret'")
        grants.forEach { (table, privileges) -> db.sql("""GRANT $privileges ON "$table" TO $role""") }
        return db.dataSourceAs(user = role, password = "queue-secret")
    }

    private fun queue(
        asRole: DataSource,
        configure: Pendenz.Builder<Long>.() -> Unit,
    ): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(asRole)
            configure()
        }

    /** A worker that polls, sweeps and runs the pass for cycles every 50 ms. */
    private fun startWorker(pendenz: Pendenz<Long>) {
        val fast = Duration.ofMillis(50)
        workers += pendenz.startWorker(scope, WorkerOptions(pollInterval = fast, maintenanceInterval = fast))
    }

    private fun rows(
        table: String,
        where: String = "true",
    ): Long = db.count("""SELECT count(*) FROM "$table" WHERE $where""")

    @Nested
    inner class Tasks {
        @Test
        fun `worker - role with SELECT, INSERT and UPDATE on the task table - runs an enqueued task to SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val asRole = roleWith(table.name to "SELECT, INSERT, UPDATE")
                val pendenz = queue(asRole) { register(sendInvoiceType) { _, _ -> } }

                // Act
                val id = pendenz.enqueue(sendInvoiceType, Invoice(4711))
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(rows(table.name, "id = $id AND status = 'SUCCEEDED'")).isEqualTo(1)
                }
            }

        @Test
        fun `retention that deletes - role that may also DELETE from the task table - removes the finished task`() =
            runBlocking<Unit> {
                // Arrange
                val fleetingType =
                    TaskType.withJsonPayload<Invoice>(
                        "send-invoice",
                        retention = Retention.delete(shortly),
                    )
                val asRole = roleWith(table.name to "SELECT, INSERT, UPDATE, DELETE")
                val handled = AtomicBoolean()
                val pendenz = queue(asRole) { register(fleetingType) { _, _ -> handled.set(true) } }

                // Act
                pendenz.enqueue(fleetingType, Invoice(4711))
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(handled).isTrue()
                    assertThat(rows(table.name)).isZero()
                }
            }

        @Test
        fun `retention into an archive - role that may also INSERT into the archive - moves the finished task there`() =
            runBlocking<Unit> {
                // Arrange
                val archive = "${table.name}_archive"
                db.sql("""CREATE TABLE "$archive" (LIKE "${table.name}" INCLUDING ALL EXCLUDING INDEXES)""")
                val keptType =
                    TaskType.withJsonPayload<Invoice>(
                        "send-invoice",
                        retention = Retention.archive(shortly, archive),
                    )
                val asRole = roleWith(table.name to "SELECT, INSERT, UPDATE, DELETE", archive to "INSERT")
                val pendenz = queue(asRole) { register(keptType) { _, _ -> } }

                // Act
                val id = pendenz.enqueue(keptType, Invoice(4711))
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(rows(archive, "id = $id AND status = 'SUCCEEDED'")).isEqualTo(1)
                }
                assertThat(rows(table.name)).isZero()
            }
    }

    @Nested
    inner class Cycles {
        private val invoices = (1..3).map { Invoice(it) }

        @Test
        fun `recurrence - role with the privileges of the pass for cycles - runs one cycle and plans the next`() =
            runBlocking<Unit> {
                // Arrange: the recurrence is a row an operator wrote, the role may only read and lock it
                db.sql(
                    """INSERT INTO "${recurrenceTable.name}" (task_type, interval) """ +
                        "VALUES ('send-invoice', '2 hours')",
                )
                val asRole =
                    roleWith(
                        table.name to "SELECT, INSERT, UPDATE",
                        cycleTable.name to "SELECT, INSERT, UPDATE",
                        recurrenceTable.name to "SELECT, UPDATE",
                    )
                val pendenz =
                    queue(asRole) {
                        enableCycles(cycleTable)
                        enableRecurringCycles(recurrenceTable)
                        register(sendInvoiceType) { _, _ -> }
                        cycleSource(sendInvoiceType) { CycleTaskDefinition.of(invoices) }
                    }

                // Act
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(rows(cycleTable.name, "status = 'FINISHED'")).isEqualTo(1)
                    assertThat(rows(cycleTable.name, "status = 'PLANNED'")).isEqualTo(1)
                }
                assertThat(rows(table.name, "status = 'SUCCEEDED'")).isEqualTo(3)
            }

        @Test
        fun `retention - role that may also DELETE from the cycle table - removes the finished cycle with its tasks`() =
            runBlocking<Unit> {
                // Arrange
                val fleetingType =
                    TaskType.withJsonPayload<Invoice>(
                        "send-invoice",
                        retention = Retention.delete(shortly),
                    )
                val asRole =
                    roleWith(
                        table.name to "SELECT, INSERT, UPDATE, DELETE",
                        cycleTable.name to "SELECT, INSERT, UPDATE, DELETE",
                    )
                val pendenz =
                    queue(asRole) {
                        enableCycles(cycleTable)
                        register(fleetingType) { _, _ -> }
                    }

                // Act
                val cycleId = pendenz.cycles.start(fleetingType, CycleTaskDefinition.of(invoices))
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(rows(cycleTable.name, "id = $cycleId")).isZero()
                }
                assertThat(rows(table.name)).isZero()
            }
    }

    @Nested
    inner class Resources {
        private val sendMailType = TaskType.withJsonPayload<Invoice>("send-mail", resource = mailServer)

        private fun Pendenz.Builder<Long>.enableResources() {
            enableResourceLimits(limitTable)
            enableResourceRates(rateTable, startTable)
            enableResourceBlocks(blockTable)
        }

        @Test
        fun `worker - role with the privileges of a poll with resources - runs the task and clears what expired`() =
            runBlocking<Unit> {
                // Arrange: a rate an operator set, and a start and a block from last week
                db.sql("""INSERT INTO "${rateTable.name}" VALUES ('mail-server', 100, '1 hour')""")
                db.sql("""INSERT INTO "${startTable.name}" VALUES ('mail-server', now() - interval '7 days')""")
                db.sql(
                    """
                    INSERT INTO "${blockTable.name}" (name, blocked_until, reason)
                    VALUES ('print-shop', now() - interval '7 days', 'paper jam')
                    """.trimIndent(),
                )
                val asRole =
                    roleWith(
                        table.name to "SELECT, INSERT, UPDATE",
                        limitTable.name to "SELECT",
                        rateTable.name to "SELECT",
                        startTable.name to "SELECT, INSERT, DELETE",
                        blockTable.name to "SELECT, DELETE",
                    )
                val pendenz =
                    queue(asRole) {
                        enableResources()
                        register(sendMailType) { _, _ -> }
                    }

                // Act
                val id = pendenz.enqueue(sendMailType, Invoice(4711))
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(rows(table.name, "id = $id AND status = 'SUCCEEDED'")).isEqualTo(1)
                    assertThat(rows(startTable.name, "started_at < now() - interval '1 day'")).isZero()
                    assertThat(rows(blockTable.name)).isZero()
                }
                assertThat(rows(startTable.name)).isEqualTo(1)
            }

        @Test
        fun `handler reports its resource unavailable - role that may also INSERT and UPDATE blocks - a block`() =
            runBlocking<Unit> {
                // Arrange
                val asRole =
                    roleWith(
                        table.name to "SELECT, INSERT, UPDATE",
                        limitTable.name to "SELECT",
                        rateTable.name to "SELECT",
                        startTable.name to "SELECT, INSERT, DELETE",
                        blockTable.name to "SELECT, INSERT, UPDATE, DELETE",
                    )
                val inAnHour = Instant.now().plus(Duration.ofHours(1))
                val pendenz =
                    queue(asRole) {
                        enableResources()
                        register(
                            sendMailType,
                        ) { _, _ -> throw ResourceUnavailableException(inAnHour, "mail server down") }
                    }

                // Act
                pendenz.enqueue(sendMailType, Invoice(4711))
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(rows(blockTable.name, "name = 'mail-server' AND reason = 'mail server down'"))
                        .isEqualTo(1)
                }
            }

        @Test
        fun `limit declared on a task type - role that may also INSERT limits - the limit is in the table`() =
            runBlocking<Unit> {
                // Arrange
                val limitedType =
                    TaskType.withJsonPayload<Invoice>(
                        "send-mail",
                        resource = TaskResourceAssignment.fixed("mail-server", maxRunning = 2),
                    )
                val asRole =
                    roleWith(
                        table.name to "SELECT, INSERT, UPDATE",
                        limitTable.name to "SELECT, INSERT",
                    )
                val pendenz =
                    queue(asRole) {
                        enableResourceLimits(limitTable)
                        register(limitedType) { _, _ -> }
                    }

                // Act
                val id = pendenz.enqueue(limitedType, Invoice(4711))
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(rows(table.name, "id = $id AND status = 'SUCCEEDED'")).isEqualTo(1)
                }
                assertThat(rows(limitTable.name, "name = 'mail-server' AND max_running = 2")).isEqualTo(1)
            }
    }

    @Nested
    inner class ExecutionTimeouts {
        @Test
        fun `worker - role with SELECT on the timeout table - runs an enqueued task to SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val asRole = roleWith(table.name to "SELECT, INSERT, UPDATE", timeoutTable.name to "SELECT")
                val pendenz =
                    queue(asRole) {
                        enableExecutionTimeouts(timeoutTable)
                        register(sendInvoiceType) { _, _ -> }
                    }

                // Act
                val id = pendenz.enqueue(sendInvoiceType, Invoice(4711))
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(rows(table.name, "id = $id AND status = 'SUCCEEDED'")).isEqualTo(1)
                }
            }
    }

    @Nested
    inner class Pauses {
        @Test
        fun `worker - role that may SELECT from the pause table - runs an enqueued task to SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val asRole = roleWith(table.name to "SELECT, INSERT, UPDATE", pauseTable.name to "SELECT")
                val pendenz =
                    queue(asRole) {
                        enablePauses(pauseTable)
                        register(sendInvoiceType) { _, _ -> }
                    }

                // Act
                val id = pendenz.enqueue(sendInvoiceType, Invoice(4711))
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(rows(table.name, "id = $id AND status = 'SUCCEEDED'")).isEqualTo(1)
                }
            }

        @Test
        fun `table lock of the recipe for a queue at rest - role that may resume a pause - is granted`() {
            // Arrange
            val asRole = roleWith(pauseTable.name to REMOVE)

            // Act
            val refusal =
                catchThrowable {
                    asRole.connection.use { connection ->
                        connection.autoCommit = false
                        connection.createStatement().use {
                            it.execute("""LOCK TABLE "${pauseTable.name}" IN ACCESS EXCLUSIVE MODE""")
                        }
                        connection.commit()
                    }
                }

            assertThat(refusal).isNull()
        }
    }

    /** The tables of one test, for the calls of [SettingsCall]. */
    class Settings(
        val limits: String,
        val rates: String,
        val blocks: String,
        val timeouts: String,
        val recurrences: String,
        val pauses: String,
    )

    /**
     * A call that writes a setting: the table it writes, the privileges it needs there, the row an operator
     * wrote before it, the call, and how many rows the table holds after it.
     */
    enum class SettingsCall(
        val table: (Settings) -> String,
        val privileges: String,
        val before: String?,
        val rowsAfter: Long,
        val call: suspend (Pendenz<Long>, TaskType<*>) -> Unit,
    ) {
        SET_RESOURCE_LIMIT({ it.limits }, SET, null, 1, { queue, _ -> queue.resources.setLimit("mail-server", 2) }),
        REMOVE_RESOURCE_LIMIT(
            { it.limits },
            REMOVE,
            "('mail-server', 2)",
            0,
            { queue, _ -> queue.resources.removeLimit("mail-server") },
        ),
        SET_RESOURCE_RATE(
            { it.rates },
            SET,
            null,
            1,
            { queue, _ -> queue.resources.setRate("mail-server", 100, Duration.ofHours(1)) },
        ),
        REMOVE_RESOURCE_RATE(
            { it.rates },
            REMOVE,
            "('mail-server', 100, '1 hour')",
            0,
            { queue, _ -> queue.resources.removeRate("mail-server") },
        ),
        BLOCK_RESOURCE(
            { it.blocks },
            SET,
            null,
            1,
            {
                queue,
                _,
                ->
                queue.resources.block("mail-server", Instant.now().plus(Duration.ofHours(1)), "maintenance")
            },
        ),
        UNBLOCK_RESOURCE(
            { it.blocks },
            REMOVE,
            "('mail-server', now() + interval '1 hour', 'maintenance')",
            0,
            { queue, _ -> queue.resources.unblock("mail-server") },
        ),
        SET_EXECUTION_TIMEOUT(
            { it.timeouts },
            SET,
            null,
            1,
            { queue, type -> queue.setExecutionTimeout(type, Duration.ofMinutes(5)) },
        ),
        REMOVE_EXECUTION_TIMEOUT(
            { it.timeouts },
            REMOVE,
            "('send-invoice', '5 minutes')",
            0,
            { queue, _ -> queue.removeExecutionTimeout("send-invoice") },
        ),
        PAUSE_QUEUE({ it.pauses }, INSERT, null, 1, { queue, _ -> queue.pauses.pauseQueue("migration") }),
        RESUME_QUEUE({ it.pauses }, REMOVE, "('*', 'migration')", 0, { queue, _ -> queue.pauses.resumeQueue() }),
        SET_CYCLE_RECURRENCE(
            { it.recurrences },
            SET,
            null,
            1,
            { queue, type -> queue.cycles.setRecurrence(type, CycleRecurrence.afterEnd(Duration.ofHours(2))) },
        ),
        REMOVE_CYCLE_RECURRENCE(
            { it.recurrences },
            REMOVE,
            "('send-invoice', true, '2 hours')",
            0,
            { queue, _ -> queue.cycles.removeRecurrence("send-invoice") },
        ),
    }

    @Nested
    inner class SettingsCalls {
        @ParameterizedTest
        @EnumSource(SettingsCall::class)
        fun `call that writes a setting - role with the privileges the guide names for it - the row is written`(
            case: SettingsCall,
        ) = runBlocking<Unit> {
            // Arrange
            val settings =
                Settings(
                    limitTable.name,
                    rateTable.name,
                    blockTable.name,
                    timeoutTable.name,
                    recurrenceTable.name,
                    pauseTable.name,
                )
            val written = case.table(settings)
            case.before?.let { db.sql("""INSERT INTO "$written" VALUES $it""") }
            val asRole = roleWith(written to case.privileges)
            val pendenz =
                queue(asRole) {
                    enableCycles(cycleTable)
                    enableRecurringCycles(recurrenceTable)
                    enableResourceLimits(limitTable)
                    enableResourceRates(rateTable, startTable)
                    enableResourceBlocks(blockTable)
                    enableExecutionTimeouts(timeoutTable)
                    enablePauses(pauseTable)
                    register(sendInvoiceType) { _, _ -> }
                    cycleSource(sendInvoiceType) { CycleTaskDefinition.of(listOf(Invoice(4711))) }
                }

            // Act
            case.call(pendenz, sendInvoiceType)

            // Assert
            assertThat(rows(written)).describedAs(case.name).isEqualTo(case.rowsAfter)
        }
    }

    private companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()

        const val SET = "SELECT, INSERT, UPDATE"
        const val INSERT = "SELECT, INSERT"
        const val REMOVE = "SELECT, DELETE"
    }
}
