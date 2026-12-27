package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.awaitStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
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
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** Holding and resuming against PostgreSQL (ADR 0054): a polling worker, the columns, a cycle resumed as a whole. */
class HoldEndToEndTest {
    @Serializable
    data class Refund(
        val customer: String,
        val amount: Int,
    )

    private val refundType =
        TaskType.withJsonPayload<Refund>(
            "refund",
            holdOnEnqueueRule = HoldOnEnqueueRule.always(SECOND_PAIR_OF_EYES),
        )
    private val bigRefundType =
        TaskType.withJsonPayload<Refund>(
            "big-refund",
            holdOnEnqueueRule =
                HoldOnEnqueueRule.of { _, payload ->
                    "more than 1000".takeIf {
                        payload == null ||
                            payload.amount > 1000
                    }
                },
        )
    private val payoutType = TaskType.withJsonPayload<Refund>("payout")

    private lateinit var table: TaskTable<Long>
    private lateinit var cycleTable: CycleTable<Long>
    private val refunded = CopyOnWriteArrayList<Refund>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @BeforeEach
    fun createTables() {
        table = db.createTable("refund")
        cycleTable = CycleTable(name = "cycle_${db.uniqueSuffix()}")
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        db.sql(PostgresDdlGenerator.createCycleProgressView(table, cycleTable))
    }

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    @Nested
    inner class SingleTask {
        @Test
        fun `worker - type that holds - the row is ON_HOLD with the reason and is not claimed`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                startWorker(pendenz)

                // Act
                val id = pendenz.enqueue(refundType, Refund("acme", 50)) { createdBy = "ada" }

                // Assert
                delay(500) // fixed wait on purpose: the worker polls meanwhile and must leave the task alone
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo(SECOND_PAIR_OF_EYES)
                assertThat(record.lockedBy).isNull()
                assertThat(refunded).isEmpty()
            }

        @Test
        fun `resume - while a worker polls - the row names who resumed, has no reason, and the handler runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                startWorker(pendenz)
                val id = pendenz.enqueue(refundType, Refund("acme", 50)) { createdBy = "ada" }

                // Act
                val resumed = pendenz.resume(id, actor = "bob")

                // Assert
                assertThat(resumed).isTrue()
                val record = awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                assertThat(record.resumedBy).isEqualTo("bob")
                assertThat(record.resumedAt).isNotNull()
                assertThat(record.statusReason).isNull()
                assertThat(refunded).containsExactly(Refund("acme", 50))
                assertThat(
                    db.count("""SELECT count(*) FROM "${table.name}" WHERE resumed_by = 'bob'"""),
                ).isEqualTo(1)
            }

        @Test
        fun `resume - run time still ahead - SCHEDULED with that run time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id =
                    pendenz.enqueue(refundType, Refund("acme", 50)) {
                        runAt = Instant.now().plus(Duration.ofHours(1))
                    }
                val runAt = pendenz.find(id)!!.runAt

                // Act
                pendenz.resume(id, actor = "bob")

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.runAt).isEqualTo(runAt)
            }

        @Test
        fun `cancel - held task with a reason - CANCELLED with the reason, the handler never runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                startWorker(pendenz)
                val id = pendenz.enqueue(refundType, Refund("acme", 50)) { createdBy = "ada" }

                // Act
                val cancelled = pendenz.cancel(id, actor = "bob", reason = "duplicate claim")

                // Assert
                assertThat(cancelled).isTrue()
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.statusReason).isEqualTo("duplicate claim")
                assertThat(record.finishedAt).isNotNull()
                assertThat(refunded).isEmpty()
            }

        @Test
        fun `enqueue - rule over the payload - the small refund runs, the large one is held`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                startWorker(pendenz)

                // Act
                val small = pendenz.enqueue(bigRefundType, Refund("acme", 10))
                val large = pendenz.enqueue(bigRefundType, Refund("acme", 5000))

                // Assert
                awaitStatus(pendenz, small, TaskStatus.SUCCEEDED)
                assertThat(pendenz.find(large)!!.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(refunded).containsExactly(Refund("acme", 10))
            }

        @Test
        fun `enqueueAll - type that holds - every row is ON_HOLD with the reason`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()

                // Act
                val ids =
                    pendenz.enqueueAll(
                        listOf(
                            EnqueueRequest(refundType, Refund("acme", 50)),
                            EnqueueRequest(refundType, Refund("initech", 70)),
                        ),
                    )

                // Assert
                assertThat(ids).hasSize(2)
                assertThat(
                    db.count(
                        """SELECT count(*) FROM "${table.name}"
                           WHERE status = 'ON_HOLD' AND status_reason = '$SECOND_PAIR_OF_EYES'""",
                    ),
                ).isEqualTo(2)
            }

        @Test
        fun `hold - pending task while no worker runs - ON_HOLD with the reason, and a worker leaves it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(payoutType, Refund("acme", 50))

                // Act
                val held = pendenz.hold(id, reason = "address unclear", actor = "bob")
                startWorker(pendenz)

                // Assert
                assertThat(held).isTrue()
                delay(500) // fixed wait on purpose: the worker polls meanwhile and must leave the task alone
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo("address unclear")
                assertThat(refunded).isEmpty()
            }

        @Test
        fun `handler - throws HandOverException - the row is ON_HOLD with its reason and no finish time`() =
            runBlocking<Unit> {
                // Arrange
                val manualType = TaskType.withJsonPayload<Refund>("manual-refund")
                val pendenz = pendenz { register(manualType) { _, _ -> throw HandOverException("IBAN looks wrong") } }
                startWorker(pendenz)

                // Act
                val id = pendenz.enqueue(manualType, Refund("acme", 50))

                // Assert
                val record = awaitStatus(pendenz, id, TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo("IBAN looks wrong")
                assertThat(record.finishedAt).isNull()
                assertThat(record.lockedBy).isNull()
            }
    }

    @Nested
    inner class Cycles {
        @Test
        fun `resumeHeldTasks - cycle of a type that holds - one call resumes all, the worker runs them`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                startWorker(pendenz)
                val payloads = List(5) { Refund("customer-$it", 10) }
                val cycle = pendenz.cycles.start(refundType, CycleTaskDefinition.of(payloads)) { createdBy = "ada" }

                // Act
                val resumed = pendenz.cycles.resumeHeldTasks(cycle, SECOND_PAIR_OF_EYES, actor = "bob")

                // Assert
                assertThat(resumed).isEqualTo(5)
                await atMost Duration.ofSeconds(10) untilAsserted {
                    val progress = runBlocking { pendenz.cycles.readProgress(cycle) }
                    assertThat(progress).containsExactlyEntriesOf(mapOf(TaskStatus.SUCCEEDED to 5))
                }
                assertThat(
                    db.count("""SELECT count(*) FROM "${table.name}" WHERE resumed_by = 'bob'"""),
                ).isEqualTo(5)
            }

        @Test
        fun `resumeHeldTasks - another reason - returns 0 and the rows stay ON_HOLD`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cycle =
                    pendenz.cycles.start(
                        refundType,
                        CycleTaskDefinition.of(List(3) { Refund("customer-$it", 10) }),
                    )

                // Act
                val resumed = pendenz.cycles.resumeHeldTasks(cycle, "address unclear", actor = "bob")

                // Assert
                assertThat(resumed).isZero()
                assertThat(pendenz.cycles.readProgress(cycle)).containsExactlyEntriesOf(mapOf(TaskStatus.ON_HOLD to 3))
            }

        @Test
        fun `resume - type that holds, paused and resumed - the rows keep the reason of the rule`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cycle =
                    pendenz.cycles.start(
                        refundType,
                        CycleTaskDefinition.of(List(3) { Refund("customer-$it", 10) }),
                    )
                pendenz.cycles.pause(cycle)

                // Act
                pendenz.cycles.resume(cycle)

                // Assert
                assertThat(
                    db.count(
                        """SELECT count(*) FROM "${table.name}"
                           WHERE status = 'ON_HOLD' AND status_reason = '$SECOND_PAIR_OF_EYES'""",
                    ),
                ).isEqualTo(3)
            }

        @Test
        fun `progress view - cycle with held tasks - counts them in the column on_hold`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()

                // Act
                val cycle =
                    pendenz.cycles.start(
                        refundType,
                        CycleTaskDefinition.of(List(3) { Refund("customer-$it", 10) }),
                    )

                // Assert
                assertThat(
                    db.long("""SELECT on_hold_count FROM "${cycleTable.name}_progress" WHERE id = $cycle"""),
                ).isEqualTo(3)
            }
    }

    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit = {}): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            enableCycles(cycleTable)
            register(refundType) { _, r -> refunded += r }
            register(bigRefundType) { _, r -> refunded += r }
            register(payoutType) { _, r -> refunded += r }
            configure()
        }

    private fun startWorker(pendenz: Pendenz<Long>): Job {
        val options = WorkerOptions(parallelism = 2, pollInterval = Duration.ofMillis(50))
        return pendenz.startWorker(scope, options).also { workers += it }
    }

    companion object {
        const val SECOND_PAIR_OF_EYES = "second pair of eyes"

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
