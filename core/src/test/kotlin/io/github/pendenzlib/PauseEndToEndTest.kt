package io.github.pendenzlib

import io.github.pendenzlib.claim.ClaimContext
import io.github.pendenzlib.claim.ClaimRequest
import io.github.pendenzlib.claim.ClaimStrategy
import io.github.pendenzlib.claim.FairClaimStrategy
import io.github.pendenzlib.connection.DataSourceConnectionProvider
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.PauseTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.jdbc.JdbcTaskStore
import io.github.pendenzlib.testing.LogRecorder
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.awaitStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The pause table against PostgreSQL (ADR 0087): rows written with SQL, workers that poll beside them, and the
 * recipe of the guide that brings a queue to rest.
 */
class PauseEndToEndTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    @JvmField
    @RegisterExtension
    val log = LogRecorder()

    private val tenSeconds = Duration.ofSeconds(10)
    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice", retryPolicy = NoRetryPolicy)
    private val sendReminderType = TaskType.withJsonPayload<Invoice>("send-reminder", retryPolicy = NoRetryPolicy)
    private val released = CompletableDeferred<Unit>()
    private lateinit var table: TaskTable<Long>
    private lateinit var cycleTable: CycleTable<Long>
    private lateinit var pauseTable: PauseTable
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @BeforeEach
    fun createTables() {
        table = db.createTable()
        cycleTable = CycleTable(name = "${table.name}_cycle")
        pauseTable = PauseTable("${table.name}_pause")
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        db.sql(PostgresDdlGenerator.createPauseTable(pauseTable))
    }

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            released.complete(Unit)
            workers.forEach { it.cancelAndJoin() }
        }

    /** A queue whose handler of `send-invoice` runs until the test completes [released]. */
    private fun queue(configure: Pendenz.Builder<Long>.() -> Unit = {}): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            enableCycles(cycleTable)
            enablePauses(pauseTable)
            register(sendInvoiceType) { _, _ -> released.await() }
            register(sendReminderType) { _, _ -> }
            configure()
        }

    private fun startWorker(
        pendenz: Pendenz<Long>,
        claimStrategy: ClaimStrategy = FairClaimStrategy(),
    ) {
        val options = WorkerOptions(pollInterval = Duration.ofMillis(20), claimStrategy = claimStrategy)
        workers += pendenz.startWorker(scope, options)
    }

    private fun insertPause(type: String) =
        db.sql("""INSERT INTO "${pauseTable.name}" (task_type, reason) VALUES ('$type', 'migration')""")

    private fun deletePauses() = db.sql("""DELETE FROM "${pauseTable.name}"""")

    private fun awaitLogEntries(
        text: String,
        count: Int = 1,
    ) {
        await atMost tenSeconds untilAsserted
            { assertThat(log.getEntries(text)).describedAs(text).hasSizeGreaterThanOrEqualTo(count) }
    }

    @Nested
    inner class Workers {
        @Test
        fun `pause of the queue with SQL - two workers - the running task ends, a new one waits for the resume`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                repeat(2) { startWorker(pendenz) }
                val running = pendenz.enqueue(sendInvoiceType, Invoice(1))
                awaitStatus(pendenz, running, TaskStatus.RUNNING)

                // Act
                insertPause("*")
                awaitLogEntries("claims no tasks: the queue is paused", 2)
                val waiting = pendenz.enqueue(sendReminderType, Invoice(2))
                released.complete(Unit)

                // Assert
                awaitStatus(pendenz, running, TaskStatus.SUCCEEDED)
                delay(200) // ten poll intervals of both workers, to show that neither claims
                assertThat(pendenz.find(waiting)!!.status).isEqualTo(TaskStatus.PENDING)
                deletePauses()
                awaitStatus(pendenz, waiting, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `worker - started while the queue is paused - claims nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                val waiting = pendenz.enqueue(sendReminderType, Invoice(1))
                insertPause("*")

                // Act
                startWorker(pendenz)

                // Assert
                awaitLogEntries("claims no tasks: the queue is paused")
                delay(200) // ten poll intervals, to show that none of them claims
                assertThat(pendenz.find(waiting)!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `poll - type paused and resumed, polls in between - one log line for each change`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                startWorker(pendenz)
                val paused = "claims no tasks of the paused types [send-invoice]"
                val resumed = "claims again"

                // Act
                insertPause("send-invoice")
                awaitLogEntries(paused)
                repeat(3) {
                    val id = pendenz.enqueue(sendReminderType, Invoice(it))
                    awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                }
                deletePauses()
                awaitLogEntries(resumed)

                // Assert
                assertThat(log.getEntries(paused)).hasSize(1)
                assertThat(log.getEntries(resumed)).hasSize(1)
            }

        @Test
        fun `poll - type paused while the queue is - a second log line that names the type`() =
            runBlocking<Unit> {
                // Arrange
                startWorker(queue())
                insertPause("*")
                awaitLogEntries("claims no tasks: the queue is paused")

                // Act
                insertPause("send-invoice")

                // Assert
                awaitLogEntries("the queue is paused, and the types [send-invoice] have a pause of their own")
                assertThat(log.getEntries("claims no tasks: the queue is paused")).hasSize(2)
            }

        @Test
        fun `runPending - queue paused, the claim lock of the limits held elsewhere - returns without waiting`() =
            runBlocking<Unit> {
                // Arrange
                val limitTable = ResourceLimitTable("${table.name}_limit")
                db.sql(PostgresDdlGenerator.createResourceLimitTable(limitTable))
                val pendenz = queue { enableResourceLimits(limitTable) }
                pendenz.enqueue(sendReminderType, Invoice(1))
                insertPause("*")
                val provider = DataSourceConnectionProvider(db.dataSource)
                val other = JdbcTaskStore(table, provider, emptyList(), limitTable = limitTable)
                db.dataSource.connection.use { holder ->
                    holder.autoCommit = false
                    other.resourceLimits!!.acquireClaimLock(other.wrapConnection(holder))

                    // Act: a poll that waits for the lock throws at its time limit
                    val count = pendenz.runPending(WorkerOptions(transactionTimeout = Duration.ofSeconds(2)))

                    // Assert
                    assertThat(count).isZero()
                    holder.rollback()
                }
            }

        @Test
        fun `poll - pause table renamed, then named back - claims nothing until it can read the table`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue()
                db.sql("""ALTER TABLE "${pauseTable.name}" RENAME TO "${pauseTable.name}_old"""")
                val id = pendenz.enqueue(sendReminderType, Invoice(1))

                // Act
                startWorker(pendenz)
                awaitLogEntries("could not poll")
                val statusWithoutTable = pendenz.find(id)!!.status
                db.sql("""ALTER TABLE "${pauseTable.name}_old" RENAME TO "${pauseTable.name}"""")

                // Assert
                assertThat(statusWithoutTable).isEqualTo(TaskStatus.PENDING)
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }
    }

    @Nested
    inner class Schedules {
        @Test
        fun `schedule - three fire times pass while the queue is paused - one occurrence waits`() =
            runBlocking<Unit> {
                // Arrange
                val clock = MutableClock()
                val hourly = Schedule.every(Duration.ofHours(1))
                val pendenz =
                    queue {
                        clock(clock)
                        schedule("hourly-reminder", sendReminderType, Invoice(1), hourly)
                    }
                pendenz.runMaintenance()
                insertPause("*")

                // Act
                repeat(3) {
                    clock.advance(Duration.ofHours(1))
                    pendenz.runPending()
                    pendenz.runMaintenance()
                }

                // Assert
                assertThat(db.count("""SELECT count(*) FROM "${table.name}"""")).isEqualTo(1)
                assertThat(db.string("""SELECT status FROM "${table.name}"""")).isEqualTo("PENDING")
            }
    }

    @Nested
    inner class Cycles {
        @Test
        fun `pass - pause committed while the first of two due cycles starts - the second stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange: only the first start inserts the pause, a second insert would fail that start by itself
                val importType = TaskType.withJsonPayload<Invoice>("import")
                val isPaused = AtomicBoolean()
                val pendenz =
                    queue {
                        register(importType) { _, _ -> }
                        cycleSource(importType) {
                            if (isPaused.compareAndSet(false, true)) insertPause("import")
                            CycleTaskDefinition.of(listOf(Invoice(1)))
                        }
                    }
                val ids = List(2) { pendenz.cycles.plan(importType) }

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(ids.map { pendenz.cycles.find(it)!!.status })
                    .containsExactlyInAnyOrder(CycleStatus.ACTIVE, CycleStatus.PLANNED)
            }
    }

    @Nested
    inner class RecipeForAQueueAtRest {
        /** The first half of the recipe on a connection named [name]. */
        private fun lockPauseTable(
            name: String,
            lockTimeout: String,
        ) = db.dataSource.connection.use { connection ->
            connection.autoCommit = false
            connection.createStatement().use {
                it.execute("SET LOCAL application_name = '$name'")
                it.execute("SET LOCAL lock_timeout = '$lockTimeout'")
                it.execute("""LOCK TABLE "${pauseTable.name}" IN ACCESS EXCLUSIVE MODE""")
            }
            connection.commit()
        }

        /** The second half: the ids of the tasks that still have a worker. */
        private fun readRemainingTasks(): List<Long> =
            db.dataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement
                        .executeQuery(
                            """
                            SELECT id FROM "${table.name}"
                            WHERE status = 'RUNNING' OR (status = 'CANCELLED' AND locked_by IS NOT NULL)
                            ORDER BY locked_until
                            """,
                        ).use { rows -> buildList { while (rows.next()) add(rows.getLong(1)) } }
                }
            }

        @Test
        fun `table lock - poll held between its read of the pauses and its claim - waits, then the task is listed`() =
            runBlocking<Unit> {
                // Arrange
                val pollHasRead = CountDownLatch(1)
                val pollMayClaim = CountDownLatch(1)
                val held =
                    object : ClaimStrategy {
                        override fun <ID : Any> claim(
                            claimContext: ClaimContext<ID>,
                            request: ClaimRequest,
                        ): List<ClaimedTask<ID>> {
                            pollHasRead.countDown()
                            pollMayClaim.await(10, TimeUnit.SECONDS)
                            return claimContext.claimOldest(request.limit)
                        }
                    }
                val pendenz = queue()
                val id = pendenz.enqueue(sendInvoiceType, Invoice(1))
                startWorker(pendenz, held)
                assertThat(pollHasRead.await(10, TimeUnit.SECONDS)).isTrue()
                insertPause("*")
                val name = db.uniqueName("recipe")

                // Act
                val lock = CompletableFuture.runAsync { lockPauseTable(name, "5s") }
                await atMost tenSeconds untilAsserted {
                    val waiting = "application_name = '$name' AND wait_event_type = 'Lock'"
                    assertThat(db.count("SELECT count(*) FROM pg_stat_activity WHERE $waiting")).isEqualTo(1)
                }
                pollMayClaim.countDown()
                lock.get(10, TimeUnit.SECONDS)

                assertThat(readRemainingTasks()).containsExactly(id)
            }

        @Test
        fun `table lock - start of a cycle whose source is held - times out, granted once the cycle is ACTIVE`() =
            runBlocking<Unit> {
                // Arrange
                val sourceIsAsked = CountDownLatch(1)
                val sourceMayAnswer = CountDownLatch(1)
                val pendenz =
                    queue {
                        cycleSource(sendReminderType) {
                            sourceIsAsked.countDown()
                            sourceMayAnswer.await(10, TimeUnit.SECONDS)
                            CycleTaskDefinition.of(listOf(Invoice(1)))
                        }
                    }
                val cycle = pendenz.cycles.plan(sendReminderType)
                val pass = scope.launch { pendenz.runMaintenance() }
                assertThat(sourceIsAsked.await(10, TimeUnit.SECONDS)).isTrue()
                insertPause("*")

                // Act
                val refusal =
                    catchThrowableOfType(SQLException::class.java) { lockPauseTable("recipe-early", "200ms") }
                sourceMayAnswer.countDown()
                lockPauseTable("recipe-repeated", "5s")

                // Assert
                assertThat(refusal.sqlState).isEqualTo(LOCK_NOT_AVAILABLE)
                assertThat(pendenz.cycles.find(cycle)!!.status).isEqualTo(CycleStatus.ACTIVE)
                pass.join()
            }

        @Test
        fun `query - expired tasks of a registered and of an unknown type, after a poll - only the unknown one`() =
            runBlocking<Unit> {
                // Arrange
                val archiveType = TaskType.withJsonPayload<Invoice>("archive")
                val known = queue().enqueue(sendReminderType, Invoice(1))
                val unknown = queue { register(archiveType) { _, _ -> } }.enqueue(archiveType, Invoice(2))
                db.sql(
                    """UPDATE "${table.name}" SET status = 'RUNNING', attempts = 1, locked_by = 'crashed', """ +
                        "locked_until = now() - interval '1 minute'",
                )
                insertPause("*")
                val listedBefore = readRemainingTasks()

                // Act
                queue().runPending()

                // Assert
                assertThat(listedBefore).containsExactlyInAnyOrder(known, unknown)
                assertThat(readRemainingTasks()).containsExactly(unknown)
            }
    }

    @Nested
    inner class WithoutTheTable {
        @Test
        fun `pauseQueue - queue without enablePauses - throws IllegalStateException naming the builder call`() {
            // Arrange
            val pendenz =
                Pendenz.create(table) {
                    dataSource(db.dataSource)
                    register(sendReminderType) { _, _ -> }
                }

            // Act
            val refusal = catchThrowable { runBlocking { pendenz.pauses.pauseQueue("migration") } }

            // Assert
            assertThat(refusal)
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessage("pauses are not enabled; call enablePauses() on the builder")
        }
    }

    companion object {
        private const val LOCK_NOT_AVAILABLE = "55P03"

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
