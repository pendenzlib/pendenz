package io.github.pendenzlib.worker

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.connection.DataSourceConnectionProvider
import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.LogRecorder
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.awaitStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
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
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** What a worker inserts at its start, under faults of the database and beside a second worker (ADR 0086). */
class WorkerStartEndToEndTest {
    @Serializable
    data class Reminder(
        val customer: String,
    )

    /** Refuses connections while [isRefusing], as a database that restarts does. */
    private class RefusingDataSource(
        private val inner: DataSource,
    ) : DataSource by inner {
        @Volatile
        var isRefusing = false
        val refusedCount = AtomicInteger()

        override fun getConnection(): Connection {
            if (isRefusing) {
                refusedCount.incrementAndGet()
                throw SQLException("connection refused", "08001")
            }
            return inner.connection
        }
    }

    /** A provider of an application that opens every transaction at `REPEATABLE READ`. */
    private class RepeatableReadProvider(
        private val dataSource: DataSource,
    ) : ConnectionProvider {
        @Suppress("TooGenericExceptionCaught") // rolled back and thrown on, whatever it is
        override suspend fun <T> runInTransaction(block: (Connection) -> T): T =
            withContext(Dispatchers.IO) {
                dataSource.connection.use { connection ->
                    connection.autoCommit = false
                    connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
                    try {
                        block(connection).also { connection.commit() }
                    } catch (exception: Throwable) {
                        connection.rollback()
                        throw exception
                    }
                }
            }
    }

    @JvmField
    @RegisterExtension
    val log = LogRecorder()

    private val reminderType = limitedType("send-reminder", "mail-server")
    private lateinit var table: TaskTable<Long>
    private lateinit var limits: String
    private lateinit var rates: String
    private lateinit var starts: String
    private lateinit var cycles: String
    private lateinit var recurrences: String
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @BeforeEach
    fun createTables() {
        table = db.createTable("worker_start")
        limits = "${table.name}_limit"
        rates = "${table.name}_rate"
        starts = "${table.name}_start"
        cycles = "${table.name}_cycle"
        recurrences = "${table.name}_recurrence"
        db.sql(PostgresDdlGenerator.createResourceLimitTable(ResourceLimitTable(limits)))
        db.sql(PostgresDdlGenerator.createResourceRateTable(ResourceRateTable(rates)))
        db.sql(PostgresDdlGenerator.createResourceStartTable(ResourceStartTable(starts)))
        db.sql(PostgresDdlGenerator.createCycleTable(CycleTable(cycles)))
        db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(CycleRecurrenceTable(recurrences)))
    }

    @AfterEach
    fun stopWorkers() = runBlocking<Unit> { workers.forEach { it.cancelAndJoin() } }

    private fun limitedType(
        name: String,
        resource: String,
        maxRunning: Int = 2,
    ): TaskType<Reminder> =
        TaskType.withJsonPayload<Reminder>(
            name,
            resource = TaskResourceAssignment.fixed(resource, maxRunning = maxRunning),
        )

    private fun queue(
        types: List<TaskType<Reminder>> = listOf(reminderType),
        connections: ConnectionProvider = DataSourceConnectionProvider(db.dataSource),
        handler: suspend () -> Unit = {},
    ): Pendenz<Long> =
        Pendenz.create(table) {
            connectionProvider(connections)
            enableResourceLimits(ResourceLimitTable(limits))
            enableResourceRates(ResourceRateTable(rates), ResourceStartTable(starts))
            types.forEach { type -> register(type) { _, _ -> handler() } }
        }

    /** A queue that declares one limit and one recurrence. */
    private fun queueWithRecurrence(): Pendenz<Long> = queueWithRecurrences(listOf(reminderType))

    private fun queueWithRecurrences(types: List<TaskType<Reminder>>): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            enableResourceLimits(ResourceLimitTable(limits))
            enableCycles(CycleTable(cycles))
            enableRecurringCycles(CycleRecurrenceTable(recurrences))
            types.forEach { type ->
                register(type) { _, _ -> }
                cycleSource(type) { CycleTaskDefinition.of(listOf(Reminder("Ada"))) }
                cycleRecurrence(type, CycleRecurrence.cron("0 3 * * *"))
            }
        }

    /** Its transactions wait 500 ms for a lock, half of their limit. */
    private val options =
        WorkerOptions(
            pollInterval = Duration.ofMillis(20),
            maintenanceInterval = Duration.ZERO,
            transactionTimeout = Duration.ofSeconds(1),
        )

    private fun startWorker(pendenz: Pendenz<Long>): Job = pendenz.startWorker(scope, options).also { workers += it }

    private fun rowsOf(name: String): Long = db.count("SELECT count(*) FROM $name")

    private fun awaitFailures(count: Int) {
        await atMost Duration.ofSeconds(10) untilAsserted {
            assertThat(log.getEntries("could not insert")).hasSizeGreaterThanOrEqualTo(count)
        }
    }

    private suspend fun runBehindLock(
        name: String,
        block: suspend () -> Unit,
    ) = db.dataSource.connection.use { session ->
        session.autoCommit = false
        session.createStatement().use { it.execute("LOCK TABLE $name IN ACCESS EXCLUSIVE MODE") }
        try {
            block()
        } finally {
            session.rollback()
        }
    }

    private fun awaitWaitFor(name: String) {
        await atMost Duration.ofSeconds(10) untilAsserted {
            assertThat(db.count("SELECT count(*) FROM pg_locks WHERE relation = '$name'::regclass AND NOT granted"))
                .isPositive()
        }
    }

    /** The database refuses to insert the limit of [resource] until the returned action is run. */
    private fun refuseLimitOf(resource: String): () -> Unit {
        val function = db.uniqueName("refuse")
        db.sql(
            "CREATE FUNCTION $function() RETURNS trigger LANGUAGE plpgsql AS " +
                "'BEGIN RAISE EXCEPTION ''limits are closed''; END'",
        )
        db.sql(
            "CREATE TRIGGER refuse BEFORE INSERT ON $limits FOR EACH ROW " +
                "WHEN (NEW.name = '$resource') EXECUTE FUNCTION $function()",
        )
        return { db.sql("DROP TRIGGER refuse ON $limits") }
    }

    @Nested
    inner class LimitsAndRates {
        @Test
        fun `start - connections refused at first - the limit is inserted later and the task runs`() =
            runBlocking<Unit> {
                // Arrange
                val dataSource = RefusingDataSource(db.dataSource)
                val pendenz = queue(connections = DataSourceConnectionProvider(dataSource))
                val id = pendenz.enqueue(reminderType, Reminder("Ada"))
                dataSource.isRefusing = true

                // Act
                startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(dataSource.refusedCount).hasValueGreaterThan(2)
                }
                dataSource.isRefusing = false
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                assertThat(rowsOf(limits)).isEqualTo(1)
            }

        @Test
        fun `start - the limit table is away and comes back - the poll is open and the task waits, then it runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.enqueue(reminderType, Reminder("Ada"))
                db.sql("ALTER TABLE $limits RENAME TO ${limits}_away")

                // Act
                val worker = startWorker(pendenz)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(
                        pendenz.getWorkerStates().single().openPollDuration,
                    ).isGreaterThan(Duration.ofMillis(500))
                }
                assertThat(worker.isActive).isTrue()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
                db.sql("ALTER TABLE ${limits}_away RENAME TO $limits")
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `start - limit of 2 refused at first, ten due tasks - never more than 2 run at once`() =
            runBlocking<Unit> {
                // Arrange
                val allow = refuseLimitOf("mail-server")
                val running = AtomicInteger()
                val seen = CopyOnWriteArrayList<Int>()
                val pendenz =
                    queue {
                        seen += running.incrementAndGet()
                        delay(50)
                        running.decrementAndGet()
                    }
                val ids = (1..10).map { pendenz.enqueue(reminderType, Reminder("Ada $it")) }

                // Act
                startWorker(pendenz)

                // Assert
                awaitFailures(1)
                allow()
                ids.forEach { awaitStatus(pendenz, it, TaskStatus.SUCCEEDED) }
                assertThat(seen).hasSize(10).allMatch { it <= 2 }
            }

        @Test
        fun `start - one limit of two is refused - neither is inserted and nothing runs, then both and the task`() =
            runBlocking<Unit> {
                // Arrange
                val allow = refuseLimitOf("mail-server")
                val printType = limitedType("print-letter", "a-printer")
                val pendenz = queue(listOf(printType, reminderType))
                val id = pendenz.enqueue(printType, Reminder("Ada"))

                // Act
                startWorker(pendenz)

                // Assert
                awaitFailures(1)
                assertThat(rowsOf(limits)).isZero()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
                allow()
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                assertThat(rowsOf(limits)).isEqualTo(2)
            }

        @Test
        fun `start - the limit table is locked beyond the time limit - tried again, and the task runs afterwards`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val id = pendenz.enqueue(reminderType, Reminder("Ada"))

                // Act
                runBehindLock(limits) {
                    val worker = startWorker(pendenz)
                    awaitFailures(1)
                    assertThat(worker.isActive).isTrue()
                }

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `start - two types declare a limit for one resource - that of the type registered first is inserted`() =
            runBlocking<Unit> {
                // Arrange
                val types = listOf(limitedType("z-first", "mail-server", 7), limitedType("a-second", "mail-server", 3))

                // Act
                queue(types).runPending()

                // Assert
                assertThat(db.long("SELECT max_running FROM $limits")).isEqualTo(7)
            }

        @Test
        fun `runPending - the limit table is locked beyond the time limit - throws 55P03`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()

                runBehindLock(limits) {
                    // Act
                    val thrown = runCatching { pendenz.runPending(options) }.exceptionOrNull()

                    // Assert
                    val answer = generateSequence(thrown) { it.cause }.filterIsInstance<SQLException>().first()
                    assertThat(answer.sqlState).isEqualTo("55P03")
                }
            }
    }

    @Nested
    inner class Recurrences {
        @Test
        fun `start - the recurrence table lacks a column - the task runs, and the row follows with the column`() =
            runBlocking<Unit> {
                // Arrange
                db.sql("ALTER TABLE $recurrences DROP COLUMN anchor")
                val pendenz = queueWithRecurrence()
                val id = pendenz.enqueue(reminderType, Reminder("Ada"))

                // Act
                startWorker(pendenz)

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                awaitFailures(1)
                assertThat(rowsOf(recurrences)).isZero()
                db.sql("ALTER TABLE $recurrences ADD COLUMN anchor timestamptz")
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(rowsOf(recurrences)).isEqualTo(1) }
            }

        @Test
        fun `start - the recurrence table is locked beyond the time limit - the task runs, and the row follows`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueWithRecurrence()
                val id = pendenz.enqueue(reminderType, Reminder("Ada"))

                // Act
                runBehindLock(recurrences) {
                    startWorker(pendenz)

                    // Assert
                    awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                    awaitFailures(1)
                }
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(rowsOf(recurrences)).isEqualTo(1) }
            }

        @Test
        fun `start - runMaintenance of the same queue waits for the recurrence table - the task runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueWithRecurrence()
                val id = pendenz.enqueue(reminderType, Reminder("Ada"))
                // The default limit, so that the call still waits when the task has run
                val patient = WorkerOptions(maintenanceInterval = Duration.ZERO)

                runBehindLock(recurrences) {
                    val maintenance = async(Dispatchers.Default) { pendenz.runMaintenance(patient) }
                    awaitWaitFor(recurrences)

                    // Act
                    startWorker(pendenz)

                    // Assert
                    awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                    assertThat(maintenance.isActive).isTrue()
                }
            }

        @Test
        fun `runMaintenance - the recurrence table is locked beyond the time limit - returns`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueWithRecurrence()

                runBehindLock(recurrences) {
                    // Act
                    val removed = pendenz.runMaintenance(options)

                    // Assert
                    assertThat(removed).isZero()
                    assertThat(log.getEntries("recurrences of cycles could not be inserted")).hasSize(1)
                }
            }
    }

    /** Pairs of queues that declare the same new names and start at once; with 20 names every pair overlaps. */
    @Nested
    inner class TwoWorkersAtOnce {
        private val names = (1..20).map { "resource-$it" }

        private fun startAtOnce(
            first: Pendenz<Long>,
            second: Pendenz<Long>,
            name: String,
        ) = runBlocking<Unit> {
            val pair = listOf(first, second).map { startWorker(it) }
            await atMost Duration.ofSeconds(10) untilAsserted {
                assertThat(rowsOf(name)).isEqualTo(20)
                assertThat(listOf(first, second)).allMatch { queue ->
                    queue.getWorkerStates().single().lastPollSucceededAt != null
                }
            }
            pair.forEach { it.cancelAndJoin() }
            db.sql("TRUNCATE $name")
        }

        @Test
        fun `start - the same limits in opposite orders - both are inserted without a failure`() {
            // Arrange
            val types = names.map { limitedType("send-$it", it) }

            // Act
            repeat(5) { startAtOnce(queue(types), queue(types.reversed()), limits) }

            // Assert
            assertThat(log.getEntries("could not insert")).isEmpty()
        }

        @Test
        fun `start - the same rates in opposite orders - both are inserted without a failure`() {
            // Arrange
            val types =
                names.map {
                    TaskType.withJsonPayload<Reminder>(
                        "send-$it",
                        resource = TaskResourceAssignment.fixed(it, maxStarts = 100, period = Duration.ofMinutes(1)),
                    )
                }

            // Act
            repeat(5) { startAtOnce(queue(types), queue(types.reversed()), rates) }

            // Assert
            assertThat(log.getEntries("could not insert")).isEmpty()
        }

        @Test
        fun `start - the same recurrences in opposite orders - both are inserted without a failure`() {
            // Arrange
            val types = names.map { TaskType.withJsonPayload<Reminder>("send-$it") }

            // Act
            repeat(5) {
                startAtOnce(queueWithRecurrences(types), queueWithRecurrences(types.reversed()), recurrences)
            }

            // Assert
            assertThat(log.getEntries("could not insert")).isEmpty()
        }

        @Test
        fun `start - transactions at REPEATABLE READ - both workers run and every limit is inserted`() {
            // Arrange
            val types = names.map { limitedType("send-$it", it) }
            val provider = RepeatableReadProvider(db.dataSource)

            // Act
            repeat(5) { startAtOnce(queue(types, provider), queue(types, provider), limits) }

            // Assert: the wait for the other transaction ends with 40001 here, whatever the order is
            assertThat(log.getEntries("could not insert")).isNotEmpty()
        }
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
