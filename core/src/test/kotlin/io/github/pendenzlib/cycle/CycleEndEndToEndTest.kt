package io.github.pendenzlib.cycle

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.connection.DataSourceConnectionProvider
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schema.CycleColumnMapping
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.TaskColumnMapping
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.jdbc.CycleSql
import io.github.pendenzlib.store.jdbc.JdbcTaskStore
import io.github.pendenzlib.store.jdbc.PostgresSqlDialect
import io.github.pendenzlib.store.jdbc.SqlDialect
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.sql.Connection
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The end of a cycle against PostgreSQL (ADR 0068): the pass reports the cycles its transaction marked
 * FINISHED, after the commit, and a stop does not come between the commit and the event.
 */
class CycleEndEndToEndTest {
    data class Invoice(
        val invoiceId: Long,
        val customer: String,
    )

    private val columns = listOf(PayloadColumn("invoice_id", SqlType.BIGINT), PayloadColumn("customer", SqlType.TEXT))
    private val sendInvoiceType =
        TaskType.withColumnPayload(
            "send-invoice",
            columns,
            toColumnValues = { mapOf("invoice_id" to it.invoiceId, "customer" to it.customer) },
            toPayload = { Invoice(it.getLong("invoice_id"), it.getString("customer")) },
            retryPolicy = NoRetryPolicy,
        )

    private lateinit var suffix: String
    private lateinit var table: TaskTable<Long>
    private lateinit var cycleTable: CycleTable<Long>
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()
    private val held = mutableListOf<Connection>()
    private val ends = CopyOnWriteArrayList<FinishedCycle<Long>>()
    private val threeInvoices = listOf(Invoice(1, "Ada"), Invoice(2, "Bob"), Invoice(3, "Cleo"))

    private val recording =
        object : TaskListener<Long> {
            override fun onCycleFinished(cycle: FinishedCycle<Long>) {
                ends += cycle
            }
        }

    @BeforeEach
    fun createTables() {
        suffix = db.uniqueSuffix()
        table = TaskTable(name = "task_$suffix")
        cycleTable = CycleTable(name = "cycle_$suffix")
        db.sql(PostgresDdlGenerator.createTable(table, sendInvoiceType))
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
    }

    @AfterEach
    fun stopWorkersAndReleaseLocks() =
        runBlocking<Unit> {
            held.forEach { runCatching { it.rollback() }.also { _ -> it.close() } }
            workers.forEach { it.cancelAndJoin() }
        }

    /** A queue on the tables of the test whose invoice for Cleo cannot be sent, with [configure] on top. */
    private fun queue(
        onTable: TaskTable<Long> = table,
        configure: Pendenz.Builder<Long>.() -> Unit = {
            dataSource(db.dataSource)
            enableCycles(cycleTable)
        },
    ): Pendenz<Long> =
        Pendenz.create(onTable) {
            register(sendInvoiceType) { _, invoice -> check(invoice.customer != "Cleo") { "no address on file" } }
            listener(recording)
            configure()
        }

    private fun startWorker(pendenz: Pendenz<Long>): Job {
        val options =
            WorkerOptions(
                parallelism = 2,
                pollInterval = Duration.ofMillis(50),
                heartbeatInterval = Duration.ofMillis(100),
                lockTimeout = Duration.ofSeconds(5),
                maintenanceInterval = Duration.ZERO,
                cycleInterval = Duration.ofMillis(50),
            )
        return pendenz.startWorker(scope, options).also { workers += it }
    }

    private suspend fun Pendenz<Long>.cycleWithoutTasks(): Long =
        cycles.start(sendInvoiceType, CycleTaskDefinition.of(emptyList()))

    private fun statusOf(id: Long): String? = db.string("""SELECT status FROM "${cycleTable.name}" WHERE id = $id""")

    /** Locks the row of the cycle [id] on a connection of its own; released by a rollback or after the test. */
    private fun holdingTheRowOf(id: Long): Connection {
        val connection = db.dataSource.connection.also { held += it }
        connection.autoCommit = false
        connection.createStatement().use {
            it.execute(
                """SELECT 1 FROM "${cycleTable.name}" WHERE id = $id FOR UPDATE""",
            )
        }
        return connection
    }

    @Nested
    inner class Report {
        @Test
        fun `worker - its pass finishes a cycle - the listener hears it once and reads the row as FINISHED`() =
            runBlocking<Unit> {
                // Arrange
                val readByTheListener = CopyOnWriteArrayList<String?>()
                val reading =
                    object : TaskListener<Long> {
                        override fun onCycleFinished(cycle: FinishedCycle<Long>) {
                            readByTheListener += statusOf(cycle.id)
                        }
                    }
                val pendenz =
                    queue {
                        dataSource(db.dataSource)
                        enableCycles(cycleTable)
                        listener(reading)
                    }
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(threeInvoices))

                // Act
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(ends).isNotEmpty()
                    assertThat(readByTheListener).isNotEmpty()
                }
                assertThat(
                    ends.map { Triple(it.id, it.type, it.failedTaskCount) },
                ).containsExactly(Triple(id, "send-invoice", 1))
                assertThat(readByTheListener).containsExactly("FINISHED")
            }

        @Test
        fun `pass - task and cycle tables with other column names - the event carries the failed tasks`() =
            runBlocking<Unit> {
                // Arrange
                val renamedTasks =
                    TaskColumnMapping
                        .builder()
                        .status("state")
                        .lane("track")
                        .build()
                val renamedCycles = CycleColumnMapping(id = "run_id", type = "kind", status = "state")
                val tasks = TaskTable(IdType.BIGINT, "task_renamed_$suffix", renamedTasks)
                val runs = CycleTable(IdType.BIGINT, "cycle_renamed_$suffix", renamedCycles)
                db.sql(PostgresDdlGenerator.createTable(tasks, sendInvoiceType))
                db.sql(PostgresDdlGenerator.createCycleTable(runs))
                val pendenz =
                    queue(tasks) {
                        dataSource(db.dataSource)
                        enableCycles(runs)
                    }
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(threeInvoices))
                pendenz.runPending()

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(
                    ends.map { Triple(it.id, it.type, it.failedTaskCount) },
                ).containsExactly(Triple(id, "send-invoice", 1))
            }

        @Test
        fun `pass - cycle row set to FINISHED with an UPDATE - reports nothing for it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycleWithoutTasks()
                db.sql("""UPDATE "${cycleTable.name}" SET status = 'FINISHED', finished_at = now() WHERE id = $id""")

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(ends).isEmpty()
            }
    }

    @Nested
    inner class RowHeldByAnotherTransaction {
        @Test
        fun `pass - the cycle's row is locked FOR UPDATE - reports nothing and the cycle stays ACTIVE`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycleWithoutTasks()
                holdingTheRowOf(id)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(ends).isEmpty()
                assertThat(statusOf(id)).isEqualTo("ACTIVE")
            }

        @Test
        fun `pass - the lock that a first pass met is released - reports the cycle once`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.cycleWithoutTasks()
                val holder = holdingTheRowOf(id)
                pendenz.runMaintenance()
                holder.rollback()

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(ends.map { it.id }).containsExactly(id)
                assertThat(statusOf(id)).isEqualTo("FINISHED")
            }
    }

    @Nested
    inner class Failure {
        @Test
        fun `pass - the database refuses the statement that reads the finished cycles - ACTIVE, nothing reported`() =
            runBlocking<Unit> {
                // Arrange
                val connections = DataSourceConnectionProvider(db.dataSource)
                val store = JdbcTaskStore(table, connections, columns, CountDividedByZero, cycleTable)
                val pendenz = queue { store(store) }
                val id = pendenz.cycleWithoutTasks()

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(ends).isEmpty()
                assertThat(statusOf(id)).isEqualTo("ACTIVE")
            }

        @Test
        fun `pass - a dialect's first statement locks a cycle with an open task too - reports the finished one only`() =
            runBlocking<Unit> {
                // Arrange
                val connections = DataSourceConnectionProvider(db.dataSource)
                val store = JdbcTaskStore(table, connections, columns, LocksEveryActiveCycle, cycleTable)
                val pendenz = queue { store(store) }
                val withoutTasks = pendenz.cycleWithoutTasks()
                val withOpenTasks = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(threeInvoices))

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(ends.map { it.id }).containsExactly(withoutTasks)
                assertThat(statusOf(withOpenTasks)).isEqualTo("ACTIVE")
            }
    }

    @Nested
    inner class Stop {
        private val beforeCommit = CountDownLatch(1)
        private val mayCommit = CountDownLatch(1)

        @AfterEach
        fun letTheCommitRun() = mayCommit.countDown()

        /** Holds the transaction that finished a cycle before its commit, until the test lets it go on. */
        private inner class WaitingBeforeTheCommitOfAFinish(
            private val inner: ConnectionProvider,
        ) : ConnectionProvider {
            override suspend fun <T> runInTransaction(block: (Connection) -> T): T =
                inner.runInTransaction { connection ->
                    block(connection).also { result ->
                        if ((result as? List<*>)?.firstOrNull() is FinishedCycle<*>) {
                            beforeCommit.countDown()
                            mayCommit.await(10, TimeUnit.SECONDS)
                        }
                    }
                }

            override suspend fun <T> runInReadTransaction(block: (Connection) -> T): T =
                inner.runInReadTransaction(block)

            override fun runAfterCommit(action: () -> Unit) = inner.runAfterCommit(action)
        }

        @Test
        fun `worker - stopped while the transaction of the finish waits for its commit - FINISHED and reported`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    queue {
                        connectionProvider(WaitingBeforeTheCommitOfAFinish(DataSourceConnectionProvider(db.dataSource)))
                        enableCycles(cycleTable)
                    }
                val id = pendenz.cycleWithoutTasks()
                val worker = startWorker(pendenz)
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(beforeCommit.count).isZero() }

                // Act
                worker.cancel()
                mayCommit.countDown()
                worker.join()

                // Assert
                assertThat(statusOf(id)).isEqualTo("FINISHED")
                assertThat(ends.map { it.id }).containsExactly(id)
            }
    }

    /** The PostgreSQL dialect with a statement for the finished cycles that the database refuses when it runs. */
    private object CountDividedByZero : SqlDialect by PostgresSqlDialect {
        override fun createCycleSql(
            taskTable: TaskTable<*>,
            cycleTable: CycleTable<*>,
        ): CycleSql {
            val s = PostgresSqlDialect.createCycleSql(taskTable, cycleTable)
            return s.with(finishedCycles = s.finishedCycles.replace("count(*)", "count(*) / 0"))
        }
    }

    /**
     * The PostgreSQL dialect with a first statement of the finish that locks every cycle a finish may start
     * from, also one with an open task. That is outside the contract of the statement; the test uses it to
     * reach a cycle that is locked and not marked without a second transaction.
     */
    private object LocksEveryActiveCycle : SqlDialect by PostgresSqlDialect {
        override fun createCycleSql(
            taskTable: TaskTable<*>,
            cycleTable: CycleTable<*>,
        ): CycleSql {
            val s = PostgresSqlDialect.createCycleSql(taskTable, cycleTable)
            val lockAll =
                s.lockFinishableCycles
                    .replace("NOT EXISTS (", "(true OR NOT EXISTS (")
                    .replace("FOR UPDATE", ") FOR UPDATE")
            return s.with(lockFinishableCycles = lockAll)
        }
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()

        /** These statements with the two of the finish that a test dialect changes replaced. */
        private fun CycleSql.with(
            lockFinishableCycles: String = this.lockFinishableCycles,
            finishedCycles: String = this.finishedCycles,
        ): CycleSql =
            CycleSql(
                insertCycle = insertCycle,
                insertCycleWithId = insertCycleWithId,
                insertTasksFromQuery = insertTasksFromQuery,
                findCycle = findCycle,
                searchCycles = searchCycles,
                lockCycle = lockCycle,
                lockPredecessor = lockPredecessor,
                updateCycleStatus = updateCycleStatus,
                readDueCycles = readDueCycles,
                lockDueCycle = lockDueCycle,
                startPlannedCycle = startPlannedCycle,
                replanCycle = replanCycle,
                updatePausedMark = updatePausedMark,
                holdLane = holdLane,
                resumeLaneAfterPause = resumeLaneAfterPause,
                cancelLane = cancelLane,
                countTasksByStatus = countTasksByStatus,
                lockFinishableCycles = lockFinishableCycles,
                finishCycles = finishCycles,
                finishedCycles = finishedCycles,
                lockExpiredCycles = lockExpiredCycles,
                deleteFinishedCycles = deleteFinishedCycles,
                callOffSuccessors = callOffSuccessors,
                findNewestCycle = findNewestCycle,
                findLatestCycleEnd = findLatestCycleEnd,
            )
    }
}
