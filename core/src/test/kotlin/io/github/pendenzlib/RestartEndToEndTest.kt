package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.PostgresOperatorDdlGenerator
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.SessionDefaultDataSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * The restart of a finished task against PostgreSQL (ADR 0053): beside
 * retention, the cancel of a cycle and the finishing sweep, each with a
 * second connection that holds a row, and beside a handler that has not
 * returned.
 */
class RestartEndToEndTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    /** Invoice 3 cannot be printed: its task fails on the first attempt. */
    private val sendType = TaskType.withJsonPayload<Invoice>("send-invoice", retryPolicy = NoRetryPolicy)

    /** Finished rows of this type are due for retention at once. */
    private val fleetingType =
        TaskType.withJsonPayload<Invoice>(
            "fleeting-invoice",
            retention = Retention.delete(Duration.ZERO),
        )
    private val vettedType =
        TaskType.withJsonPayload<Invoice>(
            "vetted-invoice",
            holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
        )

    private lateinit var suffix: String
    private lateinit var table: TaskTable<Long>
    private lateinit var cycleTable: CycleTable<Long>
    private lateinit var pendenz: Pendenz<Long>
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workers = mutableListOf<Job>()
    private val held = mutableListOf<Connection>()

    @BeforeEach
    fun createTables() {
        suffix = db.uniqueSuffix()
        table = TaskTable(name = "task_$suffix")
        cycleTable = CycleTable(name = "cycle_$suffix")
        db.sql(PostgresDdlGenerator.createTable(table, sendType, fleetingType, vettedType))
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        db.sql(PostgresOperatorDdlGenerator.createFunctions(table, cycleTable))
        pendenz = queue(table) { _, invoice -> check(invoice.number != 3) { "printer jam" } }
    }

    @AfterEach
    fun release() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
            held.forEach { if (!it.isClosed) it.close() }
        }

    @Nested
    inner class BesideRetention {
        @Test
        fun `restart - row that retention has removed in an open transaction - waits, then returns false`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(fleetingType, Invoice(1))
                pendenz.runPending()
                val retention = holding("""DELETE FROM "${table.name}" WHERE id = $id""")
                val restart = async(Dispatchers.IO) { pendenz.restart(id) }
                awaitWaitingForALock()

                // Act
                retention.commit()

                // Assert
                assertThat(restart.await()).isFalse()
                assertThat(pendenz.find(id)).isNull()
            }

        @Test
        fun `runMaintenance - expired row a restart holds in an open transaction - skips it, the task is PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(fleetingType, Invoice(1))
                pendenz.runPending()
                val restart = holding(restartBySql(table, id))

                // Act
                val removed = pendenz.runMaintenance()

                // Assert
                restart.commit()
                assertThat(removed).isZero()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
            }
    }

    @Nested
    inner class BesideTheCancelOfACycle {
        @Test
        fun `restart - cycle another transaction is cancelling - waits, then false and the task stays FAILED`() =
            runBlocking<Unit> {
                // Arrange
                val cycle = cycleWithAFailure()
                val failed = failedTaskOf(cycle)
                val version = pendenz.cycles.find(cycle)!!.version
                val cancel = holding("""SELECT "${cycleTable.name}_cancel"($cycle, $version)""")
                val restart = async(Dispatchers.IO) { pendenz.restart(failed) }
                awaitWaitingForALock()

                // Act
                cancel.commit()

                // Assert
                assertThat(restart.await()).isFalse()
                assertThat(pendenz.cycles.find(cycle)!!.status).isEqualTo(CycleStatus.CANCELLED)
                assertThat(pendenz.cycles.readProgress(cycle))
                    .containsExactlyInAnyOrderEntriesOf(mapOf(TaskStatus.SUCCEEDED to 2, TaskStatus.FAILED to 1))
            }

        @Test
        fun `cancel - a restart holds the cycle row - waits, then cancels the restarted task too`() =
            runBlocking<Unit> {
                // Arrange
                val cycle = cycleWithAFailure()
                val restart = holding(restartBySql(table, failedTaskOf(cycle)))
                val cancel = async(Dispatchers.IO) { pendenz.cycles.cancel(cycle) }
                awaitWaitingForALock()

                // Act
                restart.commit()

                // Assert
                assertThat(cancel.await()).isTrue()
                assertThat(pendenz.cycles.find(cycle)!!.status).isEqualTo(CycleStatus.CANCELLED)
                assertThat(pendenz.cycles.readProgress(cycle))
                    .containsExactlyInAnyOrderEntriesOf(mapOf(TaskStatus.SUCCEEDED to 2, TaskStatus.CANCELLED to 1))
            }
    }

    @Nested
    inner class BesideTheSweep {
        @Test
        fun `runMaintenance - a restart holds the row of a cycle with finished tasks only - the cycle stays ACTIVE`() =
            runBlocking<Unit> {
                // Arrange
                val cycle = cycleWithAFailure()
                val restart = holding(restartBySql(table, failedTaskOf(cycle)))

                // Act
                pendenz.runMaintenance()

                // Assert
                restart.commit()
                assertThat(pendenz.cycles.find(cycle)!!.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.cycles.readProgress(cycle)).containsEntry(TaskStatus.PENDING, 1)
            }

        @ParameterizedTest
        @ValueSource(ints = [Connection.TRANSACTION_REPEATABLE_READ, Connection.TRANSACTION_SERIALIZABLE])
        fun `runMaintenance - sessions above READ COMMITTED, a restart commits first - cycle stays ACTIVE`(level: Int) =
            runBlocking<Unit> {
                // Arrange: the lock on the table holds the sweep between its snapshot and the row of the cycle. The
                // queue has no type with retention, whose statement would wait for the table before the sweep does
                val cycle = cycleWithAFailure()
                val restart = holding(restartBySql(table, failedTaskOf(cycle)))
                restart.createStatement().use { it.execute("""LOCK TABLE "${cycleTable.name}"""") }
                val sweeping =
                    Pendenz.create(table) {
                        dataSource(SessionDefaultDataSource(db.dataSource, level))
                        enableCycles(cycleTable)
                        register(sendType) { _, _ -> }
                    }
                val sweep = async(Dispatchers.IO) { sweeping.runMaintenance() }
                awaitWaitingForALock()

                // Act
                restart.commit()
                sweep.await()

                // Assert
                assertThat(pendenz.cycles.find(cycle)!!.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.cycles.readProgress(cycle)).containsEntry(TaskStatus.PENDING, 1)
            }

        @Test
        fun `restart - the sweep finishes the cycle in an open transaction - waits, then makes the cycle ACTIVE`() =
            runBlocking<Unit> {
                // Arrange: the sweep's update, written out so that its transaction can be kept open
                val cycle = cycleWithAFailure()
                val failed = failedTaskOf(cycle)
                val sweep =
                    holding(
                        """
                        UPDATE "${cycleTable.name}" SET status = 'FINISHED', finished_at = now(), version = version + 1
                        WHERE id = $cycle
                        """.trimIndent(),
                    )
                val restart = async(Dispatchers.IO) { pendenz.restart(failed) }
                awaitWaitingForALock()

                // Act
                sweep.commit()

                // Assert
                assertThat(restart.await()).isTrue()
                val reopened = pendenz.cycles.find(cycle)!!
                assertThat(reopened.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(reopened.finishedAt).isNull()
                assertThat(pendenz.find(failed)!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `runMaintenance - cycle whose row was held during the sweep before - is FINISHED by this one`() =
            runBlocking<Unit> {
                // Arrange
                val cycle = cycleWithAFailure()
                val other = holding("""SELECT id FROM "${cycleTable.name}" WHERE id = $cycle FOR UPDATE""")
                pendenz.runMaintenance()
                val whileHeld = pendenz.cycles.find(cycle)!!.status
                other.commit()

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(whileHeld).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.cycles.find(cycle)!!.status).isEqualTo(CycleStatus.FINISHED)
            }

        @Test
        fun `restart - failed task of a cycle the sweep has finished - the cycle is ACTIVE, then FINISHED again`() =
            runBlocking<Unit> {
                // Arrange
                val cycle = cycleWithAFailure()
                pendenz.runMaintenance()
                val finished = pendenz.cycles.find(cycle)!!.status
                db.sql("""UPDATE "${table.name}" SET payload = '{"number":4}' WHERE id = ${failedTaskOf(cycle)}""")

                // Act
                pendenz.restart(failedTaskOf(cycle))

                // Assert
                assertThat(finished).isEqualTo(CycleStatus.FINISHED)
                assertThat(pendenz.cycles.find(cycle)!!.status).isEqualTo(CycleStatus.ACTIVE)
                pendenz.runPending()
                pendenz.runMaintenance()
                assertThat(pendenz.cycles.find(cycle)!!.status).isEqualTo(CycleStatus.FINISHED)
                assertThat(
                    pendenz.cycles.readProgress(cycle),
                ).containsExactlyEntriesOf(mapOf(TaskStatus.SUCCEEDED to 3))
            }
    }

    @Nested
    inner class BesideARunningHandler {
        private val entered = CompletableDeferred<Unit>()
        private val mayReturn = CompletableDeferred<Unit>()
        private val running = AtomicInteger()
        private val mostAtOnce = AtomicInteger()
        private val runs = AtomicInteger()

        /** A queue whose handler waits on its first run until the test lets it return. */
        private fun blockingQueue(): Pendenz<Long> =
            queue(table) { _, _ ->
                mostAtOnce.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                try {
                    if (runs.incrementAndGet() == 1) {
                        entered.complete(Unit)
                        mayReturn.await()
                    }
                } finally {
                    running.decrementAndGet()
                }
            }

        private suspend fun cancelledWhileItRuns(blocking: Pendenz<Long>): Long {
            val id = blocking.enqueue(sendType, Invoice(1))
            startWorker(blocking)
            entered.await()
            check(blocking.cancel(id, actor = "ops@example.com"))
            return id
        }

        @Test
        fun `restart - task cancelled while its handler has not returned - returns false, the task stays CANCELLED`() =
            runBlocking<Unit> {
                // Arrange
                val blocking = blockingQueue()
                val id = cancelledWhileItRuns(blocking)

                // Act
                val restarted = blocking.restart(id)

                // Assert
                assertThat(restarted).isFalse()
                assertThat(blocking.find(id)!!.status).isEqualTo(TaskStatus.CANCELLED)
                mayReturn.complete(Unit)
            }

        @Test
        fun `restart - cancelled task whose handler has returned - runs again, never two handlers at once`() =
            runBlocking<Unit> {
                // Arrange
                val blocking = blockingQueue()
                val id = cancelledWhileItRuns(blocking)
                mayReturn.complete(Unit)
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { blocking.find(id)!!.lockedBy }).isNull()
                }

                // Act
                val restarted = blocking.restart(id)

                // Assert
                assertThat(restarted).isTrue()
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { blocking.find(id)!!.status }).isEqualTo(TaskStatus.SUCCEEDED)
                }
                assertThat(runs.get()).isEqualTo(2)
                assertThat(mostAtOnce.get()).isEqualTo(1)
            }
    }

    @Nested
    inner class CancelledWhileHeld {
        @Test
        fun `restart - held task that was cancelled - returns true and the task runs without a resume`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(vettedType, Invoice(1)) { createdBy = "ada" }
                pendenz.cancel(id, actor = "bob", reason = "not this month")

                // Act
                val restarted = pendenz.restart(id, actor = "ops@example.com")
                pendenz.runPending()

                // Assert
                assertThat(restarted).isTrue()
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(task.resumedBy).isNull()
            }
    }

    @Nested
    inner class SameRowAsTheApi {
        /** What a restart writes, with times reduced to whether they are set or ahead. */
        private suspend fun written(
            queue: Pendenz<Long>,
            id: Long,
        ): List<Any?> {
            val task = queue.find(id)!!
            return listOf(
                task.status,
                task.lastError,
                task.statusReason,
                task.lockedBy,
                task.lockedUntil,
                task.finishedAt != null,
                task.runAt.isAfter(Instant.now()),
                task.attempts,
                task.version,
            )
        }

        private suspend fun cycleRow(id: Long): List<Any?> {
            val cycle = pendenz.cycles.find(id)!!
            return listOf(cycle.status, cycle.finishedAt != null, cycle.version)
        }

        @ParameterizedTest
        @EnumSource(TaskStatus::class, names = ["SUCCEEDED", "FAILED", "CANCELLED"])
        fun `restart function - finished task outside a cycle - leaves the row the API leaves`(status: TaskStatus) =
            runBlocking<Unit> {
                // Arrange
                val reference = taskIn(pendenz, status)
                val id = taskIn(pendenz, status)
                check(pendenz.restart(reference))

                // Act
                val changed = db.long(restartBySql(table, id))

                // Assert
                assertThat(changed).isEqualTo(1)
                assertThat(written(pendenz, id)).isEqualTo(written(pendenz, reference))
            }

        @ParameterizedTest
        @CsvSource("SUCCEEDED, FINISHED", "FAILED, FINISHED", "CANCELLED, FINISHED", "FAILED, PAUSED", "FAILED, ACTIVE")
        fun `restart function - finished task in a cycle - leaves the task and the cycle the API leaves`(
            status: TaskStatus,
            cycleStatus: CycleStatus,
        ) = runBlocking<Unit> {
            // Arrange
            val (referenceCycle, reference) = cycleWithOneTaskIn(status, cycleStatus)
            val (cycle, id) = cycleWithOneTaskIn(status, cycleStatus)
            check(pendenz.restart(reference))

            // Act
            val changed = db.long(restartBySql(table, id))

            // Assert
            assertThat(changed).isEqualTo(1)
            assertThat(written(pendenz, id)).isEqualTo(written(pendenz, reference))
            assertThat(cycleRow(cycle)).isEqualTo(cycleRow(referenceCycle))
        }

        @Test
        fun `restart function - failed task of a CANCELLED cycle - returns false, task and cycle unchanged`() =
            runBlocking<Unit> {
                // Arrange
                val cycle = cycleWithAFailure()
                val failed = failedTaskOf(cycle)
                pendenz.cycles.cancel(cycle)
                val task = written(pendenz, failed)
                val cancelled = cycleRow(cycle)

                // Act
                val changed = db.long(restartBySql(table, failed))

                // Assert
                assertThat(changed).isZero()
                assertThat(written(pendenz, failed)).isEqualTo(task)
                assertThat(cycleRow(cycle)).isEqualTo(cancelled)
            }

        @Test
        fun `restart function - failed task whose lane has no id after the cycle prefix - PENDING, as by the API`() =
            runBlocking<Unit> {
                // Arrange: a lane only SQL can write; the API reads it as no cycle's lane
                val id = taskIn(pendenz, TaskStatus.FAILED)
                db.sql("""UPDATE "${table.name}" SET lane = 'cycle:october' WHERE id = $id""")

                // Act
                val changed = db.long(restartBySql(table, id))

                // Assert
                assertThat(changed).isEqualTo(1)
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `restart function - cancelled task that still has its lock - returns false and the row is unchanged`() =
            runBlocking<Unit> {
                // Arrange: claimed by a worker that vanished, then cancelled
                val id = pendenz.enqueue(sendType, Invoice(1))
                db.sql(
                    """
                    UPDATE "${table.name}" SET status = 'RUNNING', locked_by = 'w1', locked_until = now() + interval '1 hour'
                    WHERE id = $id
                    """.trimIndent(),
                )
                pendenz.cancel(id)
                val cancelled = written(pendenz, id)

                // Act
                val changed = db.long(restartBySql(table, id))

                // Assert
                assertThat(changed).isZero()
                assertThat(written(pendenz, id)).isEqualTo(cancelled)
            }

        @ParameterizedTest
        @EnumSource(TaskStatus::class, names = ["SUCCEEDED", "FAILED", "CANCELLED"])
        fun `restart function - generated without a cycle table - leaves the row the API leaves`(status: TaskStatus) =
            runBlocking<Unit> {
                // Arrange
                val plain = TaskTable(name = "plain_$suffix")
                db.sql(PostgresDdlGenerator.createTable(plain, sendType))
                db.sql(PostgresOperatorDdlGenerator.createFunctions(plain))
                val queue = queue(plain, cycles = false) { _, invoice -> check(invoice.number != 3) { "printer jam" } }
                val reference = taskIn(queue, status)
                val id = taskIn(queue, status)
                check(queue.restart(reference))

                // Act
                val changed = db.long(restartBySql(plain, id))

                // Assert
                assertThat(changed).isEqualTo(1)
                assertThat(written(queue, id)).isEqualTo(written(queue, reference))
            }

        /** A cycle of one task in [status], and the cycle in [cycleStatus]; the ids of both. */
        private suspend fun cycleWithOneTaskIn(
            status: TaskStatus,
            cycleStatus: CycleStatus,
        ): Pair<Long, Long> {
            val invoice = Invoice(if (status == TaskStatus.FAILED) 3 else 1)
            val cycle = pendenz.cycles.start(sendType, CycleTaskDefinition.of(listOf(invoice)))
            val id = pendenz.readTasks(TaskQuery(lane = "cycle:$cycle")).single().id
            if (status == TaskStatus.CANCELLED) pendenz.cancel(id) else pendenz.runPending()
            when (cycleStatus) {
                CycleStatus.FINISHED -> pendenz.runMaintenance()
                CycleStatus.PAUSED -> pendenz.cycles.pause(cycle)
                else -> Unit
            }
            check(pendenz.cycles.find(cycle)!!.status == cycleStatus)
            return cycle to id
        }
    }

    /** A task of [queue] outside a cycle, brought to the finished [status]. */
    private suspend fun taskIn(
        queue: Pendenz<Long>,
        status: TaskStatus,
    ): Long {
        val id = queue.enqueue(sendType, Invoice(if (status == TaskStatus.FAILED) 3 else 1))
        if (status == TaskStatus.CANCELLED) queue.cancel(id) else queue.runPending()
        check(queue.find(id)!!.status == status)
        return id
    }

    /** A cycle of three invoices that ran: two SUCCEEDED, the third FAILED, the cycle not yet swept. */
    private suspend fun cycleWithAFailure(): Long {
        val cycle = pendenz.cycles.start(sendType, CycleTaskDefinition.of((1..3).map { Invoice(it) }))
        pendenz.runPending()
        return cycle
    }

    private suspend fun failedTaskOf(cycle: Long): Long =
        pendenz.readTasks(TaskQuery(lane = "cycle:$cycle", statuses = setOf(TaskStatus.FAILED))).single().id

    /** The generated restart function for the row as it is now, returning 1 when it changed the row. */
    private suspend fun restartBySql(
        of: TaskTable<Long>,
        id: Long,
    ): String {
        val version = db.long("""SELECT version FROM "${of.name}" WHERE id = $id""")
        return """SELECT "${of.name}_restart"($id, $version)::int"""
    }

    /** Runs [statement] on a connection of its own and leaves the transaction open; closed after the test. */
    private fun holding(statement: String): Connection {
        val connection = db.dataSource.connection.also { held += it }
        connection.autoCommit = false
        connection.createStatement().use { it.execute(statement) }
        return connection
    }

    /** Waits until a statement on this test's tables waits for a lock another transaction holds. */
    private fun awaitWaitingForALock() {
        await atMost Duration.ofSeconds(10) untilAsserted {
            val waiting =
                db.count(
                    """
                    SELECT count(*) FROM pg_stat_activity
                    WHERE wait_event_type = 'Lock' AND query LIKE '%$suffix%' AND pid <> pg_backend_pid()
                    """.trimIndent(),
                )
            assertThat(waiting).isEqualTo(1)
        }
    }

    private fun queue(
        of: TaskTable<Long>,
        cycles: Boolean = true,
        handler: TaskHandler<Long, Invoice>,
    ): Pendenz<Long> =
        Pendenz.create(of) {
            dataSource(db.dataSource)
            if (cycles) enableCycles(cycleTable)
            register(sendType, handler)
            register(fleetingType, handler)
            register(vettedType, handler)
        }

    private fun startWorker(queue: Pendenz<Long>) {
        val options =
            WorkerOptions(
                pollInterval = Duration.ofMillis(50),
                heartbeatInterval = Duration.ofMillis(100),
                lockTimeout = Duration.ofSeconds(5),
            )
        workers += queue.startWorker(scope, options)
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
