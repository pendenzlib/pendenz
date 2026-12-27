package io.github.pendenzlib.cycle

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.connection.DataSourceConnectionProvider
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Recurring cycles against PostgreSQL (ADR 0059, ADR 0069): the lock of a recurrence's row, the pass of a
 * worker, rows that operators write with SQL, and the generated table.
 */
class RecurringCycleEndToEndTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val sendReminderType = TaskType.withJsonPayload<Invoice>("send-reminder")
    private val invoices = (1..3).map { Invoice(it) }
    private val clock = MutableClock(Instant.parse("2026-10-19T12:00:00Z"))
    private val atThree = CycleRecurrence.cron("0 3 * * *")
    private val twoHours = CycleRecurrence.afterEnd(Duration.ofHours(2))

    private lateinit var table: TaskTable<Long>
    private lateinit var cycleTable: CycleTable<Long>
    private lateinit var recurrenceTable: CycleRecurrenceTable
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()
    private val held = mutableListOf<Connection>()

    @BeforeEach
    fun createTables() {
        table = db.createTable()
        cycleTable = CycleTable(name = "${table.name}_cycle")
        recurrenceTable = CycleRecurrenceTable("${table.name}_recurrence")
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(recurrenceTable))
    }

    @AfterEach
    fun stopWorkersAndReleaseLocks() =
        runBlocking<Unit> {
            held.forEach { runCatching { it.rollback() }.also { _ -> it.close() } }
            workers.forEach { it.cancelAndJoin() }
        }

    /** A queue on the tables of the test with both types and a source of three invoices for each. */
    private fun queue(
        clock: Clock = this.clock,
        connections: ConnectionProvider = DataSourceConnectionProvider(db.dataSource),
    ): Pendenz<Long> =
        Pendenz.create(table) {
            connectionProvider(connections)
            enableCycles(cycleTable)
            enableRecurringCycles(recurrenceTable)
            clock(clock)
            register(sendInvoiceType) { _, _ -> }
            register(sendReminderType) { _, _ -> }
            cycleSource(sendInvoiceType) { CycleTaskDefinition.of(invoices) }
            cycleSource(sendReminderType) { CycleTaskDefinition.of(invoices) }
        }

    private fun cycles(where: String = "true"): Long =
        db.count("""SELECT count(*) FROM "${cycleTable.name}" WHERE $where""")

    private fun cyclesOf(type: TaskType<*>): Long = cycles("task_type = '${type.name}'")

    /** The recurrence table of the test without its check constraints, as an application may have written it. */
    private fun withoutChecks() {
        db.sql("""DROP TABLE "${recurrenceTable.name}"""")
        db.sql(
            """
            CREATE TABLE "${recurrenceTable.name}" (
                task_type varchar(200) PRIMARY KEY, enabled boolean NOT NULL DEFAULT true,
                interval interval, cron varchar(200), zone varchar(64), anchor timestamptz
            )
            """.trimIndent(),
        )
    }

    private fun insertRow(values: String) = db.sql("""INSERT INTO "${recurrenceTable.name}" VALUES ($values)""")

    @Nested
    inner class SeveralQueues {
        @Test
        fun `pass - four queues run it 32 times at once on one table - one cycle is planned`() =
            runBlocking<Unit> {
                // Arrange
                val queues = List(4) { queue() }
                queues.first().cycles.setRecurrence(sendInvoiceType, atThree)
                val together = CountDownLatch(1)

                // Act
                val passes =
                    (1..32).map { run ->
                        scope.async(Dispatchers.IO) {
                            together.await()
                            queues[run % 4].runMaintenance()
                        }
                    }
                together.countDown()
                passes.awaitAll()

                assertThat(cycles()).isEqualTo(1)
            }

        @Test
        fun `pass - another transaction holds the row of the recurrence - skips it and plans for the other type`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                pendenz.cycles.setRecurrence(sendInvoiceType, atThree)
                pendenz.cycles.setRecurrence(sendReminderType, atThree)
                val other = db.dataSource.connection.also { held += it }
                other.autoCommit = false
                val lockRow = """SELECT 1 FROM "${recurrenceTable.name}" WHERE task_type = 'send-invoice' FOR UPDATE"""
                other.createStatement().use { it.execute(lockRow) }

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(cyclesOf(sendInvoiceType)).isZero()
                assertThat(cyclesOf(sendReminderType)).isEqualTo(1)
            }

        @Test
        fun `pass - the row of the recurrence is free again - plans the cycle that was skipped`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                pendenz.cycles.setRecurrence(sendInvoiceType, atThree)
                val other = db.dataSource.connection.also { held += it }
                other.autoCommit = false
                val lockRow = """SELECT 1 FROM "${recurrenceTable.name}" WHERE task_type = 'send-invoice' FOR UPDATE"""
                other.createStatement().use { it.execute(lockRow) }
                pendenz.runMaintenance()
                other.rollback()

                // Act
                pendenz.runMaintenance()

                assertThat(cyclesOf(sendInvoiceType)).isEqualTo(1)
            }

        /**
         * The second queue has read that no cycle is open, then the first one plans. The lock statement of the
         * second, the first of its transaction, takes its snapshot before the first commits and gets the row
         * after it. A lock on the table, taken by the first queue after its insert, holds the statement between
         * the two; without it the same order is a matter of a moment.
         */
        @ParameterizedTest
        @ValueSource(
            ints = [
                Connection.TRANSACTION_READ_COMMITTED,
                Connection.TRANSACTION_REPEATABLE_READ,
                Connection.TRANSACTION_SERIALIZABLE,
            ],
        )
        fun `pass - another queue commits its plan while the row is being locked - one cycle is planned`(level: Int) =
            runBlocking<Unit> {
                // Arrange
                queue().cycles.setRecurrence(sendInvoiceType, atThree)
                val firstHasPlanned = CountDownLatch(1)
                val secondHasWaited = AtomicBoolean()
                val first =
                    queue(
                        connections =
                            IsolatedConnections(level, beforeCommit = { connection ->
                                if (firstHasPlanned.count > 0 && seesCycle(connection)) {
                                    connection.createStatement().use { it.execute("LOCK TABLE $quotedRecurrences") }
                                    firstHasPlanned.countDown()
                                    awaitWaitingForRecurrences()
                                    secondHasWaited.set(true)
                                }
                            }),
                    )
                var firstPass: Deferred<Int>? = null
                val second =
                    queue(
                        connections =
                            IsolatedConnections(level, afterRead = {
                                if (firstPass == null) {
                                    firstPass = scope.async(Dispatchers.IO) { first.runMaintenance() }
                                    val planned = firstHasPlanned.await(10, TimeUnit.SECONDS)
                                    check(planned) { "the first queue did not plan" }
                                }
                            }),
                    )

                // Act
                second.runMaintenance()
                firstPass!!.await()

                // Assert
                assertThat(secondHasWaited).describedAs("the second queue waited for the first").isTrue()
                assertThat(cycles()).isEqualTo(1)
            }

        private val quotedRecurrences get() = "\"${recurrenceTable.name}\""

        private fun seesCycle(connection: Connection): Boolean =
            connection.createStatement().use { statement ->
                statement.executeQuery("""SELECT 1 FROM "${cycleTable.name}"""").use { it.next() }
            }

        private fun awaitWaitingForRecurrences() {
            val waiting =
                "SELECT count(*) FROM pg_locks WHERE relation = '$quotedRecurrences'::regclass AND NOT granted"
            await atMost Duration.ofSeconds(10) untilAsserted { assertThat(db.count(waiting)).isEqualTo(1) }
        }
    }

    /** Runs every transaction at the isolation [level], with a hook before each commit and after each read. */
    private class IsolatedConnections(
        private val level: Int,
        private val beforeCommit: (Connection) -> Unit = {},
        private val afterRead: () -> Unit = {},
    ) : ConnectionProvider {
        override suspend fun <T> runInTransaction(block: (Connection) -> T): T =
            withContext(Dispatchers.IO) {
                db.dataSource.connection.use { connection ->
                    connection.transactionIsolation = level
                    connection.autoCommit = false
                    // A connection that is closed without a commit rolls back
                    block(connection).also {
                        beforeCommit(connection)
                        connection.commit()
                    }
                }
            }

        override suspend fun <T> runInReadTransaction(block: (Connection) -> T): T =
            runInTransaction(block).also { afterRead() }
    }

    @Nested
    inner class Worker {
        @Test
        fun `worker - cycle interval of 50 ms, recurrence 100 ms after the end - plans, starts and finishes again`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(Clock.systemUTC())
                pendenz.cycles.setRecurrence(sendInvoiceType, CycleRecurrence.afterEnd(Duration.ofMillis(100)))
                val options =
                    WorkerOptions(
                        pollInterval = Duration.ofMillis(20),
                        maintenanceInterval = Duration.ofHours(1),
                        cycleInterval = Duration.ofMillis(50),
                    )

                // Act
                workers += pendenz.startWorker(scope, options)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(cycles("status = 'FINISHED' AND created_by = 'recurrence:send-invoice'"))
                        .isGreaterThanOrEqualTo(3)
                }
                val unfinished = """SELECT count(*) FROM "${cycleTable.name}" WHERE status IN ('PLANNED', 'ACTIVE')"""
                assertThat(db.count(unfinished)).isLessThanOrEqualTo(1)
            }

        @Test
        fun `worker - recurrence declared on the builder - the start inserts its row`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableCycles(cycleTable)
                        enableRecurringCycles(recurrenceTable)
                        register(sendInvoiceType) { _, _ -> }
                        cycleSource(sendInvoiceType) { CycleTaskDefinition.of(invoices) }
                        cycleRecurrence(sendInvoiceType, atThree)
                    }

                // Act
                workers += pendenz.startWorker(scope, WorkerOptions(pollInterval = Duration.ofMillis(20)))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(db.string("""SELECT cron FROM "${recurrenceTable.name}"""")).isEqualTo("0 3 * * *")
                }
            }
    }

    @Nested
    inner class Reporting {
        private val events = CopyOnWriteArrayList<String>()

        private fun listening(): Pendenz<Long> =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                enableCycles(cycleTable)
                enableRecurringCycles(recurrenceTable)
                clock(clock)
                register(sendInvoiceType) { _, _ -> }
                register(sendReminderType) { _, _ -> }
                cycleSource(sendInvoiceType) { CycleTaskDefinition.of(invoices) }
                cycleSource(sendReminderType) { CycleTaskDefinition.of(invoices) }
                listener(
                    object : TaskListener<Long> {
                        override fun onCycleMoved(event: CycleEvent<Long>) {
                            events += "${event.operation} ${event.type} ${event.toStatus} by ${event.actor}"
                        }
                    },
                )
            }

        @Test
        fun `pass - recurrence plans a cycle - the listener hears PLAN_CYCLE with the recurrence as actor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = listening()
                pendenz.cycles.setRecurrence(sendInvoiceType, atThree)

                // Act
                pendenz.runMaintenance()

                assertThat(events).containsExactly("PLAN_CYCLE send-invoice PLANNED by recurrence:send-invoice")
            }

        @Test
        fun `pass - stopped while the insert of the first of two cycles waits - that one is planned and reported`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = listening()
                pendenz.cycles.setRecurrence(sendInvoiceType, atThree)
                pendenz.cycles.setRecurrence(sendReminderType, atThree)
                val inserts = db.dataSource.connection.also { held += it }
                inserts.autoCommit = false
                inserts.createStatement().use { it.execute("""LOCK TABLE "${cycleTable.name}" IN SHARE MODE""") }
                val pass = scope.launch { pendenz.runMaintenance() }
                val onCycles = """relation = '"${cycleTable.name}"'::regclass"""
                val waiting = "SELECT count(*) FROM pg_locks WHERE $onCycles AND NOT granted"
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(db.count(waiting)).isEqualTo(1) }

                // Act
                pass.cancel()
                inserts.rollback()
                pass.join()

                // Assert
                assertThat(cyclesOf(sendInvoiceType)).isEqualTo(1)
                assertThat(cyclesOf(sendReminderType)).isZero()
                assertThat(events).containsExactly("PLAN_CYCLE send-invoice PLANNED by recurrence:send-invoice")
            }

        /** A queue that declares a recurrence for the invoices and has a source for the reminders as well. */
        private fun declaring(): Pendenz<Long> =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                enableCycles(cycleTable)
                enableRecurringCycles(recurrenceTable)
                register(sendInvoiceType) { _, _ -> }
                register(sendReminderType) { _, _ -> }
                cycleSource(sendInvoiceType) { CycleTaskDefinition.of(invoices) }
                cycleSource(sendReminderType) { CycleTaskDefinition.of(invoices) }
                cycleRecurrence(sendInvoiceType, atThree)
            }

        @Test
        fun `runMaintenance - recurrence declared, its table missing - returns and starts the planned cycle`() =
            runBlocking<Unit> {
                // Arrange
                db.sql("""DROP TABLE "${recurrenceTable.name}"""")
                val pendenz = declaring()
                val reminders = pendenz.cycles.plan(sendReminderType)

                // Act
                pendenz.runMaintenance()

                assertThat(pendenz.cycles.find(reminders)!!.status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `runMaintenance - the missing recurrence table exists at the next call - inserts the declared row`() =
            runBlocking<Unit> {
                // Arrange
                db.sql("""DROP TABLE "${recurrenceTable.name}"""")
                val pendenz = declaring()
                pendenz.runMaintenance()
                db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(recurrenceTable))

                // Act
                pendenz.runMaintenance()

                assertThat(db.string("""SELECT cron FROM "${recurrenceTable.name}"""")).isEqualTo("0 3 * * *")
            }

        @Test
        fun `setRecurrence - queue without enableRecurringCycles - IllegalStateException naming that method`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableCycles(cycleTable)
                        register(sendInvoiceType) { _, _ -> }
                        cycleSource(sendInvoiceType) { CycleTaskDefinition.of(invoices) }
                    }

                val refused = runCatching { pendenz.cycles.setRecurrence(sendInvoiceType, twoHours) }

                assertThat(refused.exceptionOrNull())
                    .isInstanceOf(IllegalStateException::class.java)
                    .hasMessageContaining("enableRecurringCycles()")
            }
    }

    @Nested
    inner class RowsWrittenWithSql {
        @Test
        fun `setRecurrence - two hours after the end - stored in the interval column`() =
            runBlocking<Unit> {
                val pendenz = queue()

                pendenz.cycles.setRecurrence(sendInvoiceType, CycleRecurrence.afterEnd(Duration.ofHours(2)))

                val stored = db.string("""SELECT interval::text FROM "${recurrenceTable.name}"""")
                assertThat(stored).isEqualTo("02:00:00")
            }

        @Test
        fun `pass - row inserted with a type and an interval of one day - the next cycle is 24 hours after the end`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                db.sql(
                    """INSERT INTO "${recurrenceTable.name}" (task_type, interval) VALUES ('send-invoice', '1 day')""",
                )
                pendenz.runMaintenance()
                pendenz.runPending()

                // Act
                pendenz.runMaintenance()

                // Assert
                val startsAt = "extract(epoch FROM starts_at)::bigint"
                val planned = db.long("""SELECT $startsAt FROM "${cycleTable.name}" WHERE status = 'PLANNED'""")
                assertThat(Instant.ofEpochSecond(planned)).isEqualTo(Instant.parse("2026-10-20T12:00:00Z"))
            }

        @Test
        fun `pass - enabled set to false with SQL - the planned cycle runs and none follows it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours)
                pendenz.runMaintenance()
                pendenz.runPending()
                pendenz.runMaintenance()
                db.sql("""UPDATE "${recurrenceTable.name}" SET enabled = false""")
                clock.advance(Duration.ofHours(2))
                pendenz.runMaintenance()
                pendenz.runPending()

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(cycles("status = 'FINISHED'")).isEqualTo(2)
                assertThat(cycles()).isEqualTo(2)
            }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "'send-invoice', true, interval '2 hours', '0 3 * * *', NULL",
                "'send-invoice', true, NULL, NULL, NULL",
                "'send-invoice', true, interval '1 month', NULL, NULL",
                "'send-invoice', true, interval '1 year', NULL, NULL",
                "'send-invoice', true, NULL, 'every night', NULL",
                "'send-invoice', true, NULL, '0 3 * * *', 'Mars/Olympus'",
                "'send-invoice', true, interval '-2 hours', NULL, NULL",
                "'send-invoice', true, interval '0 seconds', NULL, NULL",
                "'send-invoice', true, NULL, '0 3 * * *', NULL, '2027-01-04 03:00+00'",
            ],
        )
        fun `pass - table without checks, row no rule can be read from - plans for the other type alone`(row: String) =
            runBlocking<Unit> {
                // Arrange
                withoutChecks()
                val pendenz = queue()
                insertRow(row)
                pendenz.cycles.setRecurrence(sendReminderType, atThree)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(cyclesOf(sendInvoiceType)).describedAs(row).isZero()
                assertThat(cyclesOf(sendReminderType)).describedAs(row).isEqualTo(1)
            }

        @Test
        fun `readRecurrences - table without checks, interval of one month - marked as one by the calendar`() =
            runBlocking<Unit> {
                // Arrange
                withoutChecks()
                insertRow("'send-invoice', true, interval '1 month', NULL, NULL")

                val listed = queue().cycles.readRecurrences()

                assertThat(listed.single().isIntervalCalendarBased).isTrue()
            }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "'send-invoice', true, interval '2 hours', '0 3 * * *', NULL",
                "'send-invoice', true, NULL, NULL, NULL",
                "'send-invoice', true, interval '1 month', NULL, NULL",
                "'send-invoice', true, interval '1 year', NULL, NULL",
                "'send-invoice', true, interval '0 seconds', NULL, NULL",
                "'send-invoice', true, interval '2 hours', NULL, 'Europe/Berlin'",
            ],
        )
        fun `insert - generated table, row with both rules, none, a calendar interval or a stray zone - refused`(
            row: String,
        ) {
            assertThatThrownBy { insertRow(row) }
                .describedAs(row)
                .isInstanceOf(SQLException::class.java)
                .hasMessageContaining("violates check constraint")
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "'send-invoice', true, interval '1 millisecond', NULL, NULL",
                "'send-invoice', false, interval '36 hours', NULL, NULL",
                "'send-invoice', true, NULL, '0 3 * * *', NULL",
                "'send-invoice', true, NULL, '0 3 * * *', 'Europe/Berlin'",
                "'send-invoice', true, interval '14 days', NULL, NULL, '2027-01-04 03:00+00'",
            ],
        )
        fun `insert - generated table, row with one rule - accepted`(row: String) {
            val inserted = insertRow(row)

            assertThat(inserted).describedAs(row).isEqualTo(1)
        }
    }

    /** The rule at a fixed interval and the column of its anchor (ADR 0069). */
    @Nested
    inner class AtAFixedInterval {
        private val name get() = recurrenceTable.name
        private val monday = Instant.parse("2027-01-04T03:00:00Z")
        private val everySecondMonday = CycleRecurrence.atInterval(Duration.ofDays(14), monday)

        /** The recurrence table as it was before the anchor: dropping the column drops its check with it. */
        private fun withoutTheAnchor() = db.sql("""ALTER TABLE "$name" DROP COLUMN anchor""")

        private fun anchorOfTheRow(): String? = db.string("""SELECT anchor::text FROM "$name"""")

        /** A queue with both types and a recurrence declared on its builder, which a worker and `runPending` seed. */
        private fun declaring(): Pendenz<Long> =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                enableCycles(cycleTable)
                enableRecurringCycles(recurrenceTable)
                clock(clock)
                register(sendInvoiceType) { _, _ -> }
                register(sendReminderType) { _, _ -> }
                cycleSource(sendInvoiceType) { CycleTaskDefinition.of(invoices) }
                cycleSource(sendReminderType) { CycleTaskDefinition.of(invoices) }
                cycleRecurrence(sendInvoiceType, atThree)
            }

        @Test
        fun `worker - cycle interval of 50 ms, grid of 300 ms - every start lies on the grid`() =
            runBlocking<Unit> {
                // Arrange
                val anchor = Instant.ofEpochMilli(Instant.now().toEpochMilli())
                val pendenz = queue(Clock.systemUTC())
                pendenz.cycles.setRecurrence(
                    sendInvoiceType,
                    CycleRecurrence.atInterval(Duration.ofMillis(300), anchor),
                )
                val options =
                    WorkerOptions(
                        pollInterval = Duration.ofMillis(20),
                        maintenanceInterval = Duration.ofHours(1),
                        cycleInterval = Duration.ofMillis(50),
                    )

                // Act
                workers += pendenz.startWorker(scope, options)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(cycles("status = 'FINISHED'")).isGreaterThanOrEqualTo(3)
                }
                val sinceAnchor = "round(extract(epoch FROM starts_at - timestamptz '$anchor') * 1000)::bigint"
                assertThat(cycles("$sinceAnchor % 300 <> 0 OR $sinceAnchor < 0")).isZero()
                // One statement: the worker goes on planning between two
                val twice = """SELECT count(*) - count(DISTINCT starts_at) FROM "${cycleTable.name}""""
                assertThat(db.long(twice)).isZero()
            }

        @Test
        fun `pass - anchor set with SQL while a cycle runs - the next cycle is planned for the anchor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours)
                pendenz.runMaintenance()
                db.sql("""UPDATE "$name" SET anchor = '2026-10-20 03:00+00'""")
                pendenz.runPending()

                // Act
                pendenz.runMaintenance()

                // Assert
                val startsAt = "extract(epoch FROM starts_at)::bigint"
                val planned = db.long("""SELECT $startsAt FROM "${cycleTable.name}" WHERE status = 'PLANNED'""")
                assertThat(Instant.ofEpochSecond(planned)).isEqualTo(Instant.parse("2026-10-20T03:00:00Z"))
            }

        @Test
        fun `pass - table without checks, anchor infinity - plans for the other type alone`() =
            runBlocking<Unit> {
                // Arrange
                withoutChecks()
                val pendenz = queue()
                insertRow("'send-invoice', true, interval '2 hours', NULL, NULL, 'infinity'")
                pendenz.cycles.setRecurrence(sendReminderType, atThree)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(cyclesOf(sendInvoiceType)).isZero()
                assertThat(cyclesOf(sendReminderType)).isEqualTo(1)
            }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "'send-invoice', true, NULL, '0 3 * * *', NULL, '2027-01-04 03:00+00'",
                "'send-invoice', true, NULL, NULL, NULL, '2027-01-04 03:00+00'",
                "'send-invoice', true, interval '14 days', NULL, NULL, 'infinity'",
                "'send-invoice', true, interval '14 days', NULL, NULL, '-infinity'",
            ],
        )
        fun `insert - generated table, anchor beside a cron, alone or infinite - refused`(row: String) {
            assertThatThrownBy { insertRow(row) }
                .describedAs(row)
                .isInstanceOf(SQLException::class.java)
                .hasMessageContaining("violates check constraint")
        }

        @Test
        fun `update - generated table, row with an anchor changed to a cron, anchor left - refused`() =
            runBlocking<Unit> {
                // Arrange
                queue().cycles.setRecurrence(sendInvoiceType, everySecondMonday)

                // Act
                val refused = runCatching { db.sql("""UPDATE "$name" SET interval = NULL, cron = '0 3 * * *'""") }

                // Assert
                assertThat(refused.exceptionOrNull())
                    .isInstanceOf(SQLException::class.java)
                    .hasMessageContaining("violates check constraint")
            }

        @Test
        fun `update - generated table, row with an anchor changed to a cron, anchor cleared - accepted`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                pendenz.cycles.setRecurrence(sendInvoiceType, everySecondMonday)

                // Act
                db.sql("""UPDATE "$name" SET interval = NULL, anchor = NULL, cron = '0 3 * * *'""")

                // Assert
                assertThat(
                    pendenz.cycles
                        .readRecurrences()
                        .single()
                        .toRecurrence(),
                ).isEqualTo(atThree)
            }

        @Test
        fun `setRecurrence - cron over a row with an anchor - the anchor of the row is cleared`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                pendenz.cycles.setRecurrence(sendInvoiceType, everySecondMonday)

                // Act
                pendenz.cycles.setRecurrence(sendInvoiceType, atThree)

                // Assert
                assertThat(anchorOfTheRow()).isNull()
            }

        @Test
        fun `runPending - table without the anchor column, recurrence declared - throws naming the column`() =
            runBlocking<Unit> {
                // Arrange
                withoutTheAnchor()
                val pendenz = declaring()

                // Act
                val thrown = runCatching { pendenz.runPending() }

                // Assert
                assertThat(thrown.exceptionOrNull()).hasStackTraceContaining("anchor")
            }

        @Test
        fun `worker - table without the anchor column, recurrence declared - ends with a failure naming the column`() =
            runBlocking<Unit> {
                // Arrange
                withoutTheAnchor()
                val pendenz = declaring()
                val failures = CopyOnWriteArrayList<Throwable>()
                val failing =
                    CoroutineScope(scope.coroutineContext + CoroutineExceptionHandler { _, e -> failures += e })

                // Act
                workers += pendenz.startWorker(failing, WorkerOptions(pollInterval = Duration.ofMillis(20)))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(failures).hasSize(1) }
                assertThat(failures.single()).hasStackTraceContaining("anchor")
            }

        @Test
        fun `runMaintenance - table without the anchor column, recurrence declared - starts a cycle planned by hand`() =
            runBlocking<Unit> {
                // Arrange
                withoutTheAnchor()
                val pendenz = declaring()
                val reminders = pendenz.cycles.plan(sendReminderType)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.cycles.find(reminders)!!.status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `runPending - table without the anchor column, no recurrence declared - runs the task`() =
            runBlocking<Unit> {
                // Arrange
                withoutTheAnchor()
                val pendenz = queue()
                pendenz.enqueue(sendInvoiceType, Invoice(7))

                // Act
                pendenz.runPending()

                // Assert
                val succeeded = """SELECT count(*) FROM "${table.name}" WHERE status = 'SUCCEEDED'"""
                assertThat(db.count(succeeded)).isEqualTo(1)
            }

        @Test
        fun `alter table - table with every and no anchor, statements of the guide - keeps an anchor`() =
            runBlocking<Unit> {
                // Arrange
                withoutTheAnchor()
                db.sql("""ALTER TABLE "$name" RENAME COLUMN interval TO every""")
                val pendenz = queue()

                // Act
                db.sql("""ALTER TABLE "$name" RENAME COLUMN every TO interval""")
                db.sql(
                    """ALTER TABLE "$name" ADD COLUMN anchor timestamptz, """ +
                        "ADD CHECK (anchor IS NULL OR (interval IS NOT NULL AND isfinite(anchor)))",
                )
                pendenz.cycles.setRecurrence(sendInvoiceType, everySecondMonday)

                assertThat(
                    pendenz.cycles
                        .readRecurrences()
                        .single()
                        .toRecurrence(),
                ).isEqualTo(everySecondMonday)
            }
    }

    /** The next cycle of a recurrence waits for handlers of the last one that go on after a cancel (ADR 0061). */
    @Nested
    inner class HandlersOfTheLastCycle {
        private val running = CountDownLatch(1)
        private val released = CountDownLatch(1)

        @AfterEach
        fun letTheHandlerReturn() = released.countDown()

        /**
         * A recurrence one millisecond after the end whose first cycle was cancelled while its handler, which
         * ignores the cancellation, was running; the next cycle is planned behind it and its start time has
         * come. Returns the id of that next cycle.
         */
        private suspend fun nextCycleBehindACancelledOneWithARunningHandler(pendenz: Pendenz<Long>): Long {
            pendenz.cycles.setRecurrence(sendInvoiceType, CycleRecurrence.afterEnd(Duration.ofMillis(1)))
            val options =
                WorkerOptions(
                    pollInterval = Duration.ofMillis(20),
                    maintenanceInterval = Duration.ofHours(1),
                    cycleInterval = Duration.ofMillis(50),
                )
            workers += pendenz.startWorker(scope, options)
            check(running.await(10, TimeUnit.SECONDS)) { "the handler did not start" }
            val first = db.long("""SELECT id FROM "${cycleTable.name}" WHERE status = 'ACTIVE'""")
            pendenz.cycles.cancel(first)
            val next = """FROM "${cycleTable.name}" WHERE status = 'PLANNED' AND predecessor_id = $first"""
            await atMost Duration.ofSeconds(10) untilAsserted {
                assertThat(db.count("SELECT count(*) $next AND starts_at <= now()")).isEqualTo(1)
            }
            return db.long("SELECT id $next")
        }

        private fun queueWithAHandlerThatGoesOn(): Pendenz<Long> =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                enableCycles(cycleTable)
                enableRecurringCycles(recurrenceTable)
                register(sendInvoiceType) { _, _ ->
                    running.countDown()
                    released.await(10, TimeUnit.SECONDS)
                }
                cycleSource(sendInvoiceType) { CycleTaskDefinition.of(listOf(Invoice(1))) }
            }

        @Test
        fun `pass - cycle of a recurrence cancelled while its handler goes on - the next cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueWithAHandlerThatGoesOn()
                val next = nextCycleBehindACancelledOneWithARunningHandler(pendenz)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(cycles("id = $next AND status = 'PLANNED'")).isEqualTo(1)
            }

        @Test
        fun `pass - handler of the cancelled cycle of a recurrence returns - the next cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueWithAHandlerThatGoesOn()
                val next = nextCycleBehindACancelledOneWithARunningHandler(pendenz)

                // Act
                released.countDown()

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(cycles("id = $next AND status <> 'PLANNED'")).isEqualTo(1)
                }
            }
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
