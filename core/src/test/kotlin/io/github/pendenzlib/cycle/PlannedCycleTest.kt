package io.github.pendenzlib.cycle

import io.github.pendenzlib.HoldOnEnqueueRule
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.NewCycle
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Planned cycles (ADR 0057) through the in-memory mode: a cycle is planned, the pass of `runMaintenance`
 * starts it from the source of its type when its start time has come and its predecessor has ended.
 */
class PlannedCycleTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val ran = CopyOnWriteArrayList<String>()
    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val sendReminderType = TaskType.withJsonPayload<Invoice>("send-reminder")
    private val archiveType = TaskType.withJsonPayload<Invoice>("archive")
    private val invoices = (1..3).map { Invoice(it) }
    private val oneHour = Duration.ofHours(1)

    /** A queue with three task types, each with a source of three payloads, and whatever [configure] adds. */
    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit = {}): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(sendInvoiceType) { _, invoice -> ran += "invoice ${invoice.number}" }
            register(sendReminderType) { _, invoice -> ran += "reminder ${invoice.number}" }
            register(archiveType) { _, invoice -> ran += "archive ${invoice.number}" }
            cycleSource(sendInvoiceType) { CycleTaskDefinition.of(invoices) }
            cycleSource(sendReminderType) { CycleTaskDefinition.of(invoices) }
            cycleSource(archiveType) { CycleTaskDefinition.of(invoices) }
            configure()
        }

    /** A queue whose one task type takes the tasks of its planned cycles from [source]. */
    private fun pendenzWith(
        type: TaskType<Invoice> = sendInvoiceType,
        source: CycleSource<Long, Invoice>,
    ): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(type) { _, invoice -> ran += "invoice ${invoice.number}" }
            register(sendReminderType) { _, invoice -> ran += "reminder ${invoice.number}" }
            cycleSource(type, source)
            cycleSource(sendReminderType) { CycleTaskDefinition.of(invoices) }
        }

    private suspend fun Pendenz<Long>.statusOf(id: Long): CycleStatus = cycles.find(id)!!.status

    /** Runs the tasks that are due, then one pass: a cycle whose tasks have all run is finished by it. */
    private suspend fun Pendenz<Long>.runAndPass() {
        runPending()
        runMaintenance()
    }

    /** A cycle of [type] that was started, ran and is FINISHED. */
    private suspend fun Pendenz<Long>.finishedCycle(type: TaskType<Invoice> = sendInvoiceType): Long {
        val id = cycles.start(type, CycleTaskDefinition.of(invoices))
        runAndPass()
        return id
    }

    @Nested
    inner class Start {
        @Test
        fun `plan - no conditions - the cycle is PLANNED without tasks`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val id =
                    pendenz.cycles.plan(sendInvoiceType) {
                        description = "January invoices"
                        createdBy = "billing-run"
                    }

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.description).isEqualTo("January invoices")
                assertThat(cycle.createdBy).isEqualTo("billing-run")
                assertThat(cycle.createdAt).isEqualTo(clock.now)
                assertThat(store.getTasks()).isEmpty()
            }

        @Test
        fun `pass - planned cycle without conditions - ACTIVE with the source's tasks, its creator and lane`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { createdBy = "billing-run" }

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.PENDING to 3))
                assertThat(store.getTasks()).hasSize(3).allSatisfy { task ->
                    assertThat(task.type).isEqualTo("send-invoice")
                    assertThat(task.lane).isEqualTo("cycle:$id")
                    assertThat(task.createdBy).isEqualTo("billing-run")
                    assertThat(task.parentId).isNull()
                    assertThat(task.correlationId).isNull()
                }
            }

        @Test
        fun `pass - start time a millisecond ahead - the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { startsAt = clock.now.plusMillis(1) }

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                assertThat(store.getTasks()).isEmpty()
            }

        @Test
        fun `pass - the clock has reached the start time - the cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { startsAt = clock.now.plus(oneHour) }
                pendenz.runMaintenance()
                clock.advance(oneHour)

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - planned after an ACTIVE cycle - the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val running = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                val id = pendenz.cycles.plan(sendReminderType) { predecessorId = running }

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - the predecessor's last task has run - finishes it and starts the successor in the same pass`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val running = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                val id = pendenz.cycles.plan(sendReminderType) { predecessorId = running }
                pendenz.runPending()

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(running)).isEqualTo(CycleStatus.FINISHED)
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - start time reached, predecessor still ACTIVE - the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val running = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                val id =
                    pendenz.cycles.plan(sendReminderType) {
                        startsAt = clock.now.plus(oneHour)
                        predecessorId = running
                    }
                clock.advance(oneHour)

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - predecessor FINISHED, start time ahead - the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val finished = pendenz.finishedCycle()
                val id =
                    pendenz.cycles.plan(sendReminderType) {
                        startsAt = clock.now.plus(oneHour)
                        predecessorId = finished
                    }

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - predecessor FINISHED and start time reached - the cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val finished = pendenz.finishedCycle()
                val id =
                    pendenz.cycles.plan(sendReminderType) {
                        startsAt = clock.now.plus(oneHour)
                        predecessorId = finished
                    }
                clock.advance(oneHour)

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - a second pass over a started cycle - inserts no further task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType)
                pendenz.runMaintenance()

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.PENDING to 3))
                assertThat(store.getTasks()).hasSize(3)
            }

        @Test
        fun `pass - source of the type - is asked with the record of the planned cycle`() =
            runBlocking<Unit> {
                // Arrange
                val asked = AtomicReference<CycleRecord<Long>>()
                val pendenz =
                    pendenzWith { cycle ->
                        asked.set(cycle)
                        CyclePlan(CycleTaskDefinition.of(invoices))
                    }
                val startsAt = clock.now
                val id =
                    pendenz.cycles.plan(
                        sendInvoiceType,
                        PlanOptions(startsAt = startsAt, description = "January", createdBy = "billing-run"),
                    )

                pendenz.runMaintenance()

                // Assert
                val cycle = asked.get()
                assertThat(cycle.id).isEqualTo(id)
                assertThat(cycle.taskType).isEqualTo("send-invoice")
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.description).isEqualTo("January")
                assertThat(cycle.createdBy).isEqualTo("billing-run")
                assertThat(cycle.startsAt).isEqualTo(startsAt)
            }

        @Test
        fun `pass - plan with a priority and a resource - every task carries both`() =
            runBlocking<Unit> {
                // Arrange
                val plan =
                    CyclePlan(
                        CycleTaskDefinition.of(invoices),
                        priority = 2,
                        resource = CycleResource.fixed("mail-server"),
                    )
                val pendenz = pendenzWith { plan }
                pendenz.cycles.plan(sendInvoiceType)

                pendenz.runMaintenance()

                // Assert
                assertThat(store.getTasks()).hasSize(3).allSatisfy { task ->
                    assertThat(task.priority).isEqualTo(2)
                    assertThat(task.resource).isEqualTo("mail-server")
                }
            }

        @Test
        fun `pass - source without tasks - the cycle is ACTIVE without tasks`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenzWith { CyclePlan(CycleTaskDefinition.of(emptyList())) }
                val id = pendenz.cycles.plan(sendInvoiceType)

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(store.getTasks()).isEmpty()
            }

        @Test
        fun `pass - ACTIVE cycle without tasks - the next pass finishes it and starts its successor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenzWith { CyclePlan(CycleTaskDefinition.of(emptyList())) }
                val empty = pendenz.cycles.plan(sendInvoiceType)
                val successor = pendenz.cycles.plan(sendReminderType) { predecessorId = empty }
                pendenz.runMaintenance()

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(empty)).isEqualTo(CycleStatus.FINISHED)
                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - type that holds its tasks - the tasks of the cycle are ON_HOLD with the rule's reason`() =
            runBlocking<Unit> {
                // Arrange
                val refundType =
                    TaskType.withJsonPayload<Invoice>(
                        "refund",
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                    )
                val pendenz = pendenzWith(refundType) { CyclePlan(CycleTaskDefinition.of(invoices)) }
                val id = pendenz.cycles.plan(refundType)

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.ON_HOLD to 3))
                assertThat(store.getTasks()).allSatisfy { assertThat(it.statusReason).isEqualTo("second pair of eyes") }
            }
    }

    @Nested
    inner class Chains {
        @Test
        fun `pass - three cycles of three types planned behind each other - run in that order`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val first = pendenz.cycles.plan(sendInvoiceType)
                val second = pendenz.cycles.plan(sendReminderType) { predecessorId = first }
                pendenz.cycles.plan(archiveType) { predecessorId = second }

                // One pass starts a cycle, the run ends its tasks, the next pass finishes it and starts the next
                repeat(4) { pendenz.runAndPass() }

                // Assert
                val types = ran.map { it.substringBefore(' ') }
                assertThat(types).containsExactly(
                    "invoice",
                    "invoice",
                    "invoice",
                    "reminder",
                    "reminder",
                    "reminder",
                    "archive",
                    "archive",
                    "archive",
                )
            }

        @Test
        fun `pass - two cycles planned after the same cycle - both start`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val finished = pendenz.finishedCycle()
                val reminders = pendenz.cycles.plan(sendReminderType) { predecessorId = finished }
                val archived = pendenz.cycles.plan(archiveType) { predecessorId = finished }

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(reminders)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.statusOf(archived)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - planned after a FINISHED cycle - starts with the next pass`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val finished = pendenz.finishedCycle()
                val id = pendenz.cycles.plan(sendReminderType) { predecessorId = finished }

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - planned after a cycle with a FAILED task - starts once that cycle is FINISHED`() =
            runBlocking<Unit> {
                // Arrange
                val fragileType = TaskType.withJsonPayload<Invoice>("send-invoice", retryPolicy = NoRetryPolicy)
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(fragileType) { _, invoice -> check(invoice.number != 2) { "printer jam" } }
                        register(sendReminderType) { _, _ -> }
                        cycleSource(sendReminderType) { CycleTaskDefinition.of(invoices) }
                    }
                val failing = pendenz.cycles.start(fragileType, CycleTaskDefinition.of(invoices))
                val id = pendenz.cycles.plan(sendReminderType) { predecessorId = failing }

                pendenz.runAndPass()

                // Assert
                assertThat(pendenz.cycles.readProgress(failing)).containsEntry(TaskStatus.FAILED, 1)
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }
    }

    @Nested
    inner class EndOfThePredecessor {
        private suspend fun Pendenz<Long>.cancelledCycle(): Long =
            cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices)).also { cycles.cancel(it) }

        /** A planned row as an `INSERT` writes it that names [after] and leaves `awaited_predecessor_end` out. */
        private suspend fun plannedWithoutAnEnd(after: Long): Long =
            store.runInTransaction { transaction ->
                val row =
                    NewCycle(
                        id = null,
                        taskType = "send-reminder",
                        description = null,
                        createdAt = clock.now,
                        createdBy = null,
                        status = CycleStatus.PLANNED,
                        startsAt = null,
                        predecessorId = after,
                        awaitedPredecessorEnd = null,
                        startedAt = null,
                        paused = false,
                    )
                store.insertCycle(transaction, row)
            }

        @Test
        fun `pass - FINISHED asked for, predecessor CANCELLED - the cycle stays PLANNED over further passes`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cancelled = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                val id = pendenz.cycles.plan(sendReminderType) { predecessorId = cancelled }
                pendenz.cycles.cancel(cancelled)

                repeat(3) { pendenz.runMaintenance() }

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                assertThat(store.getTasks().filter { it.type == "send-reminder" }).isEmpty()
            }

        @Test
        fun `pass - ANY asked for, predecessor CANCELLED - the cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cancelled = pendenz.cancelledCycle()
                val id =
                    pendenz.cycles.plan(sendReminderType) {
                        predecessorId = cancelled
                        awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY
                    }

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - ANY asked for, predecessor still ACTIVE - the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val running = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                val id =
                    pendenz.cycles.plan(sendReminderType) {
                        predecessorId = running
                        awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY
                    }

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - FINISHED and ANY asked for, predecessor FINISHED - both cycles start`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val finished = pendenz.finishedCycle()
                val chained = pendenz.cycles.plan(sendReminderType) { predecessorId = finished }
                val apart =
                    pendenz.cycles.plan(archiveType) {
                        predecessorId = finished
                        awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY
                    }

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(chained)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.statusOf(apart)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `plan - a predecessor and no end given - stores FINISHED as the end asked for`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val running = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))

                val id = pendenz.cycles.plan(sendReminderType) { predecessorId = running }

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.predecessorId).isEqualTo(running)
                assertThat(cycle.awaitedPredecessorEnd).isEqualTo(AwaitedPredecessorEnd.FINISHED)
            }

        @Test
        fun `pass - row without an end asked for, predecessor FINISHED - the cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = plannedWithoutAnEnd(after = pendenz.finishedCycle())

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - row without an end asked for, predecessor CANCELLED - the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = plannedWithoutAnEnd(after = pendenz.cancelledCycle())

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }
    }

    /** A planned cycle waits for handlers of its predecessor that go on after a cancel (ADR 0061). */
    @Nested
    inner class HandlersOfAPredecessor {
        private val running = CountDownLatch(1)
        private val released = CountDownLatch(1)

        @AfterEach
        fun letTheHandlerReturn() = released.countDown()

        private fun queueWithAHandlerThatGoesOn(): Pendenz<Long> =
            Pendenz.create {
                store(store)
                clock(clock)
                register(sendInvoiceType) { _, _ ->
                    running.countDown()
                    released.await(10, TimeUnit.SECONDS)
                }
                register(sendReminderType) { _, invoice -> ran += "reminder ${invoice.number}" }
                cycleSource(sendReminderType) { CycleTaskDefinition.of(invoices) }
            }

        /**
         * A cycle of one invoice that was cancelled from this thread while `runPending` on [runner] ran its
         * handler, and a cycle planned behind it. Returns the id of the planned cycle.
         */
        private suspend fun Pendenz<Long>.successorOfACycleCancelledWhileItRuns(runner: AtomicReference<Thread>): Long {
            val predecessor = cycles.start(sendInvoiceType, CycleTaskDefinition.of(listOf(Invoice(1))))
            val successor =
                cycles.plan(sendReminderType) {
                    predecessorId = predecessor
                    awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY
                }
            runner.set(thread { runBlocking<Unit> { runPending() } })
            check(running.await(10, TimeUnit.SECONDS)) { "the handler did not start" }
            cycles.cancel(predecessor)
            return successor
        }

        @Test
        fun `pass - cancel from another thread while runPending runs the handler - the successor stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueWithAHandlerThatGoesOn()
                val successor = pendenz.successorOfACycleCancelledWhileItRuns(AtomicReference())

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - the handler of the cancelled predecessor has returned - the successor starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueWithAHandlerThatGoesOn()
                val runner = AtomicReference<Thread>()
                val successor = pendenz.successorOfACycleCancelledWhileItRuns(runner)
                released.countDown()
                runner.get().join(10_000)

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.ACTIVE)
            }
    }

    @Nested
    inner class CallOff {
        @Test
        fun `cancel - PLANNED cycle - is CANCELLED with a finish time and never starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType)

                val cancelled = pendenz.cycles.cancel(id)

                // Assert
                pendenz.runMaintenance()
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cancelled).isTrue()
                assertThat(cycle.status).isEqualTo(CycleStatus.CANCELLED)
                assertThat(cycle.finishedAt).isEqualTo(clock.now)
                assertThat(store.getTasks()).isEmpty()
            }

        @Test
        fun `resume - PLANNED cycle - returns false and the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { startsAt = clock.now.plus(oneHour) }

                val resumed = pendenz.cycles.resume(id)

                // Assert
                assertThat(resumed).isFalse()
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }
    }

    @Nested
    inner class RefusedPlans {
        private fun planning(plan: suspend () -> Unit): Throwable? = catchThrowable { runBlocking { plan() } }

        @Test
        fun `plan - type that is not registered - throws IllegalArgumentException, no row`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val unknownType = TaskType.withJsonPayload<Invoice>("send-statement")

                val thrown = planning { pendenz.cycles.plan(unknownType) }

                // Assert
                assertThat(
                    thrown,
                ).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("not registered")
                assertThat(pendenz.cycles.find(1L)).isNull()
            }

        @Test
        fun `plan - registered type without a cycle source - throws IllegalArgumentException, no row`() =
            runBlocking<Unit> {
                // Arrange
                val statementType = TaskType.withJsonPayload<Invoice>("send-statement")
                val pendenz = pendenz { register(statementType) { _, _ -> } }

                val thrown = planning { pendenz.cycles.plan(statementType) }

                // Assert
                assertThat(
                    thrown,
                ).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("cycle source")
                assertThat(pendenz.cycles.find(1L)).isNull()
            }

        @Test
        fun `plan - predecessor that does not exist - throws IllegalArgumentException, no row`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val thrown = planning { pendenz.cycles.plan(sendReminderType) { predecessorId = 99L } }

                // Assert
                assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("99")
                assertThat(pendenz.cycles.find(1L)).isNull()
            }

        @Test
        fun `plan - CANCELLED predecessor, FINISHED asked for - throws IllegalArgumentException, no row`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cancelled = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                pendenz.cycles.cancel(cancelled)

                val thrown = planning { pendenz.cycles.plan(sendReminderType) { predecessorId = cancelled } }

                // Assert
                assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("CANCELLED")
                assertThat(pendenz.cycles.find(cancelled + 1)).isNull()
            }

        @Test
        fun `plan - CANCELLED predecessor, ANY asked for - the plan is taken`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cancelled = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                pendenz.cycles.cancel(cancelled)

                val id =
                    pendenz.cycles.plan(sendReminderType) {
                        predecessorId = cancelled
                        awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY
                    }

                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `plan - an end asked for without a predecessor - throws IllegalArgumentException, no row`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val thrown =
                    planning {
                        pendenz.cycles.plan(sendInvoiceType) {
                            awaitedPredecessorEnd =
                                AwaitedPredecessorEnd.ANY
                        }
                    }

                // Assert
                assertThat(
                    thrown,
                ).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("predecessorId")
                assertThat(pendenz.cycles.find(1L)).isNull()
            }
    }

    @Nested
    inner class SourceRegistration {
        @Test
        fun `cycleSource - second source for a type - throws IllegalArgumentException`() {
            val building =
                catchThrowable { pendenz { cycleSource(sendInvoiceType) { CycleTaskDefinition.of(invoices) } } }

            assertThat(building).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("send-invoice")
        }

        @Test
        fun `build - cycle source on a store without cycles - throws IllegalArgumentException`() {
            // Arrange
            val noCycles =
                object : TaskStore<Long> by store {
                    override val cycles: CycleStore<Long>? = null
                }

            val building =
                catchThrowable {
                    Pendenz.create {
                        store(noCycles)
                        register(sendInvoiceType) { _, _ -> }
                        cycleSource(sendInvoiceType) { CycleTaskDefinition.of(invoices) }
                    }
                }

            assertThat(building).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("enableCycles")
        }

        @Test
        fun `build - cycle source for a type that is not registered - throws IllegalArgumentException`() {
            val building =
                catchThrowable {
                    Pendenz.create {
                        store(store)
                        cycleSource(sendInvoiceType) { CycleTaskDefinition.of(invoices) }
                    }
                }

            assertThat(building)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("send-invoice")
                .hasMessageContaining("register the instance the source was given for")
        }
    }

    @Nested
    inner class FailedStarts {
        @Test
        fun `pass - source that throws - its cycle stays PLANNED and the next due cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenzWith { error("no connection to the ledger") }
                val failing = pendenz.cycles.plan(sendInvoiceType)
                val next = pendenz.cycles.plan(sendReminderType)

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(failing)).isEqualTo(CycleStatus.PLANNED)
                assertThat(pendenz.statusOf(next)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(store.getTasks().map { it.type }).containsOnly("send-reminder")
            }

        @Test
        fun `pass - source that threw and is corrected - the next pass starts the cycle`() =
            runBlocking<Unit> {
                // Arrange
                val broken = AtomicBoolean(true)
                val pendenz =
                    pendenzWith {
                        check(!broken.get()) { "no connection to the ledger" }
                        CyclePlan(CycleTaskDefinition.of(invoices))
                    }
                val id = pendenz.cycles.plan(sendInvoiceType)
                pendenz.runMaintenance()
                broken.set(false)

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.PENDING to 3))
            }

        @Test
        fun `pass - stopped after the tasks of a start were stored - no task stays, the cycle is PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pass = AtomicReference<Job>()
                val pendenz =
                    pendenzWith {
                        // The stop arrives while the source answers; the pass asks for it after the inserts
                        pass.get().cancel()
                        CyclePlan(CycleTaskDefinition.of(invoices))
                    }
                val id = pendenz.cycles.plan(sendInvoiceType)
                pass.set(launch(start = CoroutineStart.LAZY) { pendenz.runMaintenance() })

                pass.get().join()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                assertThat(store.getTasks()).isEmpty()
            }

        @Test
        fun `pass - a second pass while the source of the first answers - waits, and the tasks exist once`() =
            runBlocking<Unit> {
                // Arrange
                val calls = AtomicInteger()
                val firstAnswers = CountDownLatch(1)
                val mayAnswer = CountDownLatch(1)
                val pendenz =
                    pendenzWith {
                        if (calls.incrementAndGet() == 1) {
                            firstAnswers.countDown()
                            mayAnswer.await(10, TimeUnit.SECONDS)
                        }
                        CyclePlan(CycleTaskDefinition.of(invoices))
                    }
                val id = pendenz.cycles.plan(sendInvoiceType)
                val first = thread { runBlocking { pendenz.runMaintenance() } }
                firstAnswers.await(10, TimeUnit.SECONDS)
                val second = thread { runBlocking { pendenz.runMaintenance() } }
                // The second pass waits for the store, or, without the lock over a start, has run to its end
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(second.state).isIn(Thread.State.BLOCKED, Thread.State.TERMINATED)
                }

                // Act
                mayAnswer.countDown()
                first.join()
                second.join()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(store.getTasks()).hasSize(3)
            }

        @Test
        fun `pass - source that returns a query, store without a database - the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenzWith { CyclePlan(CycleTaskDefinition.query("SELECT number FROM invoice")) }
                val id = pendenz.cycles.plan(sendInvoiceType)

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
                assertThat(store.getTasks()).isEmpty()
            }
    }

    @Nested
    inner class CallsFromTheSource {
        /**
         * Plans a cycle of invoices and runs a pass whose source makes [call] with the queue and the id of
         * the cycle it is asked about. Returns what [call] threw, null when it returned.
         */
        private fun thrownInTheSource(call: suspend (Pendenz<Long>, Long) -> Unit): Throwable? {
            val queue = AtomicReference<Pendenz<Long>>()
            val thrown = AtomicReference<Throwable?>()
            val pendenz =
                pendenzWith { cycle ->
                    thrown.set(catchThrowable { runBlocking { call(queue.get(), cycle.id) } })
                    CyclePlan(CycleTaskDefinition.of(invoices))
                }
            queue.set(pendenz)
            runBlocking {
                pendenz.cycles.plan(sendInvoiceType)
                pendenz.runMaintenance()
            }
            return thrown.get()
        }

        @Test
        fun `replan - from the source of the cycle that is being started - throws IllegalStateException`() {
            val thrown = thrownInTheSource { queue, id -> queue.cycles.replan(id, startsAt = clock.now.plus(oneHour)) }

            assertThat(thrown).isInstanceOf(IllegalStateException::class.java).hasMessageContaining("cycles.replan")
        }

        @Test
        fun `cancel - from the source of the cycle that is being started - throws IllegalStateException`() {
            val thrown = thrownInTheSource { queue, id -> queue.cycles.cancel(id) }

            assertThat(thrown).isInstanceOf(IllegalStateException::class.java).hasMessageContaining("cycles.cancel")
        }

        @Test
        fun `plan - from a source, behind the cycle that is being started - throws IllegalStateException`() {
            val thrown =
                thrownInTheSource {
                    queue,
                    id,
                    ->
                    queue.cycles.plan(sendReminderType, PlanOptions(predecessorId = id))
                }

            assertThat(thrown).isInstanceOf(IllegalStateException::class.java).hasMessageContaining("cycles.plan")
        }

        @Test
        fun `replan - from a source, another cycle behind the one being started - throws IllegalStateException`() {
            val thrown =
                thrownInTheSource { queue, id ->
                    val other = queue.cycles.plan(sendReminderType) { startsAt = clock.now.plus(oneHour) }
                    queue.cycles.replan(other, predecessorId = id)
                }

            assertThat(thrown).isInstanceOf(IllegalStateException::class.java).hasMessageContaining("behind it")
        }

        @Test
        fun `replan - from a source, for a cycle that is not being started - changes that cycle`() =
            runBlocking<Unit> {
                // Arrange
                val other = AtomicReference<CycleRecord<Long>>()

                val thrown =
                    thrownInTheSource { queue, _ ->
                        val id = queue.cycles.plan(sendReminderType) { startsAt = clock.now.plus(oneHour) }
                        queue.cycles.replan(id, startsAt = clock.now.plus(Duration.ofDays(1)))
                        other.set(queue.cycles.find(id))
                    }

                // Assert
                assertThat(thrown).isNull()
                assertThat(other.get().startsAt).isEqualTo(clock.now.plus(Duration.ofDays(1)))
            }

        @Test
        fun `runMaintenance - from the source of the cycle that is being started - leaves that cycle alone`() =
            runBlocking<Unit> {
                // Arrange
                val queue = AtomicReference<Pendenz<Long>>()
                val asked = AtomicInteger()
                val pendenz =
                    pendenzWith {
                        // Bounded, so that a pass that asks again ends: without the bound it would not
                        if (asked.incrementAndGet() <= 3) runBlocking { queue.get().runMaintenance() }
                        CyclePlan(CycleTaskDefinition.of(invoices))
                    }
                queue.set(pendenz)
                val id = pendenz.cycles.plan(sendInvoiceType)

                pendenz.runMaintenance()

                // Assert
                assertThat(asked.get()).isEqualTo(1)
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(store.getTasks()).hasSize(3)
            }

        @Test
        fun `replan - after a pass whose source was asked on this thread - the started cycle is not refused`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType)
                pendenz.runMaintenance()

                val replanned = pendenz.cycles.replan(id, startsAt = clock.now.plus(oneHour))

                assertThat(replanned).isFalse()
            }
    }

    @Nested
    inner class Replan {
        /**
         * Plans a cycle, lets a pass ask its source, which answers with [answer], and sends a `cycles.replan`
         * to tomorrow from another thread while the source has not answered yet. Returns what the replan
         * returned and the cycle as it is after both have ended.
         */
        private fun replannedDuringTheStart(answer: () -> CyclePlan<Invoice>): Pair<Boolean, CycleRecord<Long>> {
            val sourceAsked = CountDownLatch(1)
            val mayAnswer = CountDownLatch(1)
            val replanned = AtomicReference<Boolean>()
            val pendenz =
                pendenzWith {
                    sourceAsked.countDown()
                    mayAnswer.await(10, TimeUnit.SECONDS)
                    answer()
                }
            val id = runBlocking { pendenz.cycles.plan(sendInvoiceType) }
            val pass = thread { runBlocking { pendenz.runMaintenance() } }
            sourceAsked.await(10, TimeUnit.SECONDS)
            val tomorrow = clock.now.plus(Duration.ofDays(1))
            val replan = thread { replanned.set(runBlocking { pendenz.cycles.replan(id, startsAt = tomorrow) }) }
            // The replan waits for the store, or, without the lock over a start, has returned
            await atMost Duration.ofSeconds(10) untilAsserted {
                assertThat(replan.state).isIn(Thread.State.BLOCKED, Thread.State.TERMINATED)
            }
            mayAnswer.countDown()
            pass.join()
            replan.join()
            return replanned.get() to runBlocking { pendenz.cycles.find(id)!! }
        }

        @Test
        fun `replan - sent while the cycle's start runs, the start succeeds - returns false, the plan stays`() {
            val (replanned, cycle) = replannedDuringTheStart { CyclePlan(CycleTaskDefinition.of(invoices)) }

            // Assert
            assertThat(replanned).isFalse()
            assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
            assertThat(cycle.startsAt).isNull()
        }

        @Test
        fun `replan - sent while the cycle's start runs, the start fails - returns true, the plan is written`() {
            val (replanned, cycle) = replannedDuringTheStart { error("no connection to the ledger") }

            // Assert
            assertThat(replanned).isTrue()
            assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
            assertThat(cycle.startsAt).isEqualTo(clock.now.plus(Duration.ofDays(1)))
        }

        @Test
        fun `replan - later start time for a due cycle - the pass leaves it PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType)
                val later = clock.now.plus(oneHour)

                val changed = pendenz.cycles.replan(id, startsAt = later)

                // Assert
                pendenz.runMaintenance()
                val cycle = pendenz.cycles.find(id)!!
                assertThat(changed).isTrue()
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.startsAt).isEqualTo(later)
            }

        @Test
        fun `replan - no conditions for a cycle that waits - the next pass starts it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val running = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                val id =
                    pendenz.cycles.plan(sendReminderType) {
                        startsAt = clock.now.plus(oneHour)
                        predecessorId = running
                    }

                val changed = pendenz.cycles.replan(id)

                // Assert
                pendenz.runMaintenance()
                assertThat(changed).isTrue()
                assertThat(pendenz.statusOf(id)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `replan - a start time alone - removes the predecessor and the end asked of it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val running = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                val id =
                    pendenz.cycles.plan(sendReminderType) {
                        predecessorId = running
                        awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY
                    }
                val startsAt = clock.now.plus(oneHour)

                pendenz.cycles.replan(id, startsAt = startsAt)

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.startsAt).isEqualTo(startsAt)
                assertThat(cycle.predecessorId).isNull()
                assertThat(cycle.awaitedPredecessorEnd).isNull()
            }

        @Test
        fun `replan - another predecessor with ANY - the row names it and the end asked for`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val first = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                val second = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                val id = pendenz.cycles.plan(sendReminderType) { predecessorId = first }

                pendenz.cycles.replan(id, predecessorId = second, awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY)

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.predecessorId).isEqualTo(second)
                assertThat(cycle.awaitedPredecessorEnd).isEqualTo(AwaitedPredecessorEnd.ANY)
            }

        @Test
        fun `replan - ACTIVE cycle - returns false and writes no plan`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                val before = pendenz.cycles.find(id)!!

                val changed = pendenz.cycles.replan(id, startsAt = clock.now.plus(oneHour))

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(changed).isFalse()
                assertThat(cycle.startsAt).isNull()
                assertThat(cycle.version).isEqualTo(before.version)
            }

        @Test
        fun `replan - planned cycle that was CANCELLED - returns false and keeps its plan`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val startsAt = clock.now.plus(oneHour)
                val id = pendenz.cycles.plan(sendInvoiceType, PlanOptions(startsAt = startsAt))
                pendenz.cycles.cancel(id)

                val changed = pendenz.cycles.replan(id)

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(changed).isFalse()
                assertThat(cycle.status).isEqualTo(CycleStatus.CANCELLED)
                assertThat(cycle.startsAt).isEqualTo(startsAt)
            }

        @Test
        fun `replan - cycle that does not exist - returns false`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val changed = pendenz.cycles.replan(99L, startsAt = clock.now)

                assertThat(changed).isFalse()
            }

        @Test
        fun `replan - predecessor that does not exist - throws IllegalArgumentException, plan unchanged`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { startsAt = clock.now.plus(oneHour) }

                val thrown = catchThrowable { runBlocking { pendenz.cycles.replan(id, predecessorId = 99L) } }

                // Assert
                assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("99")
                assertThat(pendenz.cycles.find(id)!!.predecessorId).isNull()
            }

        @Test
        fun `replan - the cycle itself as predecessor - throws IllegalArgumentException`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { startsAt = clock.now.plus(oneHour) }

                val thrown = catchThrowable { runBlocking { pendenz.cycles.replan(id, predecessorId = id) } }

                // Assert
                assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("itself")
                assertThat(pendenz.cycles.find(id)!!.predecessorId).isNull()
            }

        @Test
        fun `replan - predecessor that waits for the cycle over a second one - throws, plan unchanged`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val first = pendenz.cycles.plan(sendInvoiceType) { startsAt = clock.now.plus(oneHour) }
                val second = pendenz.cycles.plan(sendReminderType) { predecessorId = first }
                val third = pendenz.cycles.plan(archiveType) { predecessorId = second }

                val thrown = catchThrowable { runBlocking { pendenz.cycles.replan(first, predecessorId = third) } }

                // Assert
                assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("wait")
                assertThat(pendenz.cycles.find(first)!!.predecessorId).isNull()
            }

        @Test
        fun `replan - predecessor that waits for a third cycle - the plan is taken`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val first = pendenz.cycles.plan(sendInvoiceType) { startsAt = clock.now.plus(oneHour) }
                val second = pendenz.cycles.plan(sendReminderType) { predecessorId = first }
                val third = pendenz.cycles.plan(archiveType) { startsAt = clock.now.plus(oneHour) }

                val changed = pendenz.cycles.replan(third, predecessorId = second)

                // Assert
                assertThat(changed).isTrue()
                assertThat(pendenz.cycles.find(third)!!.predecessorId).isEqualTo(second)
            }
    }

    @Nested
    inner class StartTime {
        @Test
        fun `start - any cycle - startedAt is the time of the clock`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))

                assertThat(pendenz.cycles.find(id)!!.startedAt).isEqualTo(clock.now)
            }

        @Test
        fun `plan - any plan - startedAt is null`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val id = pendenz.cycles.plan(sendInvoiceType)

                assertThat(pendenz.cycles.find(id)!!.startedAt).isNull()
            }

        @Test
        fun `pass - clock moved between plan and start - startedAt is the time of the pass, createdAt the plan's`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val plannedAt: Instant = clock.now
                val id = pendenz.cycles.plan(sendInvoiceType)
                clock.advance(oneHour)

                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.startedAt).isEqualTo(plannedAt.plus(oneHour))
                assertThat(cycle.createdAt).isEqualTo(plannedAt)
            }

        @Test
        fun `cancel - PLANNED cycle - startedAt stays null`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType)

                pendenz.cycles.cancel(id)

                assertThat(pendenz.cycles.find(id)!!.startedAt).isNull()
            }

        @Test
        fun `restart - task of a FINISHED cycle, an hour after its start - startedAt is unchanged`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val startedAt = clock.now
                val id = pendenz.finishedCycle()
                clock.advance(oneHour)

                pendenz.restart(store.getTasks().first().id)

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.startedAt).isEqualTo(startedAt)
            }
    }

    @Nested
    inner class PredecessorThatRetentionRemoves {
        /** The store of the test; retention removes the finished invoice cycles right after a plan read one. */
        private val sweepsAfterTheRead =
            object : TaskStore<Long> by store {
                override val cycles: CycleStore<Long> =
                    object : CycleStore<Long> by store.cycles {
                        override fun lockPredecessor(
                            transaction: StoreTransaction,
                            id: Long,
                        ): CycleRecord<Long>? =
                            store.cycles.lockPredecessor(transaction, id).also {
                                store.cycles.deleteFinishedCycles(
                                    transaction,
                                    "send-invoice",
                                    clock.now.plusSeconds(1),
                                    10,
                                )
                            }
                    }
            }

        private fun pendenz(): Pendenz<Long> =
            Pendenz.create {
                store(sweepsAfterTheRead)
                clock(clock)
                register(sendInvoiceType) { _, _ -> }
                register(sendReminderType) { _, _ -> }
                cycleSource(sendReminderType) { CycleTaskDefinition.of(invoices) }
            }

        @Test
        fun `plan - retention removes the predecessor after the plan read it - refuses the cycle`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val finished = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(emptyList()))
                pendenz.runMaintenance()

                val planning =
                    catchThrowable {
                        runBlocking {
                            pendenz.cycles.plan(
                                sendReminderType,
                            ) { predecessorId = finished }
                        }
                    }

                assertThat(planning).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("no cycle")
            }

        @Test
        fun `replan - retention removes the predecessor after the plan read it - refuses, the plan stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val finished = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(emptyList()))
                pendenz.runMaintenance()
                val planned = pendenz.cycles.plan(sendReminderType) { startsAt = clock.now.plus(oneHour) }

                val planning =
                    catchThrowable { runBlocking { pendenz.cycles.replan(planned, predecessorId = finished) } }

                // Assert
                assertThat(planning).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("no cycle")
                assertThat(pendenz.cycles.find(planned)!!.startsAt).isEqualTo(clock.now.plus(oneHour))
            }
    }

    @Nested
    inner class CycleRetention {
        private val weeklyType =
            TaskType.withJsonPayload<Invoice>(
                "send-invoice",
                retention = Retention.delete(Duration.ofDays(7)),
            )

        private fun pendenz(): Pendenz<Long> =
            Pendenz.create {
                store(store)
                clock(clock)
                register(weeklyType) { _, _ -> }
                register(sendReminderType) { _, _ -> }
                cycleSource(sendReminderType) { CycleTaskDefinition.of(invoices) }
            }

        @Test
        fun `retention - FINISHED cycle past its period that a planned cycle names - its row stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val finished = pendenz.cycles.start(weeklyType, CycleTaskDefinition.of(invoices))
                pendenz.runAndPass()
                pendenz.cycles.plan(sendReminderType) {
                    startsAt = clock.now.plus(Duration.ofDays(30))
                    predecessorId = finished
                }
                clock.advance(Duration.ofDays(8))

                pendenz.runMaintenance()

                // Assert
                assertThat(store.getTasks()).isEmpty()
                assertThat(pendenz.statusOf(finished)).isEqualTo(CycleStatus.FINISHED)
            }

        @Test
        fun `retention - the planned cycle that named it has started - the row goes with the next sweep`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val finished = pendenz.cycles.start(weeklyType, CycleTaskDefinition.of(invoices))
                pendenz.runAndPass()
                val waiting =
                    pendenz.cycles.plan(sendReminderType) {
                        startsAt = clock.now.plus(Duration.ofDays(8))
                        predecessorId = finished
                    }
                clock.advance(Duration.ofDays(8))
                pendenz.runMaintenance() // the sweep keeps the row, then the pass starts the cycle that named it

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(waiting)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.cycles.find(finished)).isNull()
            }

        @Test
        fun `retention - PLANNED cycle a year old - is not removed`() =
            runBlocking<Unit> {
                // Arrange
                val planned =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(weeklyType) { _, _ -> }
                        cycleSource(weeklyType) { CycleTaskDefinition.of(invoices) }
                    }
                val id = planned.cycles.plan(weeklyType) { startsAt = clock.now.plus(Duration.ofDays(500)) }
                clock.advance(Duration.ofDays(365))

                planned.runMaintenance()

                assertThat(planned.statusOf(id)).isEqualTo(CycleStatus.PLANNED)
            }
    }

    @Nested
    inner class ListenerEvents {
        private val events = CopyOnWriteArrayList<String>()

        private val recording =
            object : TaskListener<Long> {
                override fun onCycleStarted(event: CycleEvent<Long>) {
                    events +=
                        "started #${event.id} ${event.taskType} ${event.fromStatus} -> ${event.toStatus}: " +
                        "${event.taskCount} tasks"
                }

                override fun onCycleMoved(event: CycleEvent<Long>) {
                    events +=
                        "${event.operation} #${event.id} ${event.fromStatus} -> ${event.toStatus} by ${event.actor}"
                }
            }

        private fun pendenz(): Pendenz<Long> = pendenz { listener(recording) }

        @Test
        fun `listener - plan - hears one PLAN_CYCLE from nothing to PLANNED with the creator`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val id = pendenz.cycles.plan(sendInvoiceType) { createdBy = "billing-run" }

                assertThat(events).containsExactly("PLAN_CYCLE #$id null -> PLANNED by billing-run")
            }

        @Test
        fun `listener - replan that changes the plan - hears one REPLAN_CYCLE`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType)
                events.clear()

                pendenz.cycles.replan(id, startsAt = clock.now.plus(oneHour))

                assertThat(events).containsExactly("REPLAN_CYCLE #$id PLANNED -> PLANNED by null")
            }

        @Test
        fun `listener - replan that returns false - hears nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                events.clear()

                pendenz.cycles.replan(id, startsAt = clock.now.plus(oneHour))

                assertThat(events).isEmpty()
            }

        @Test
        fun `listener - pass that starts a planned cycle - hears one start from PLANNED with three tasks`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType)
                events.clear()

                pendenz.runMaintenance()

                assertThat(events).containsExactly("started #$id send-invoice PLANNED -> ACTIVE: 3 tasks")
            }

        @Test
        fun `listener - pass whose source throws - hears no start`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        listener(recording)
                        register(sendInvoiceType) { _, _ -> }
                        cycleSource(sendInvoiceType, CycleSource { error("no connection to the ledger") })
                    }
                pendenz.cycles.plan(sendInvoiceType)
                events.clear()

                pendenz.runMaintenance()

                assertThat(events).isEmpty()
            }
    }
}
