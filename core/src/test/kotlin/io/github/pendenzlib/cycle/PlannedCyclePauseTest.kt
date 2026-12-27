package io.github.pendenzlib.cycle

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Pausing a planned cycle (ADR 0064) through the in-memory mode: the cycle stays PLANNED and carries a mark,
 * and the pass of `runMaintenance` does not start it until it is resumed.
 */
class PlannedCyclePauseTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val ran = CopyOnWriteArrayList<String>()
    private val events = CopyOnWriteArrayList<String>()
    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val sendReminderType = TaskType.withJsonPayload<Invoice>("send-reminder")
    private val archiveType = TaskType.withJsonPayload<Invoice>("archive")
    private val invoices = (1..3).map { Invoice(it) }
    private val oneHour = Duration.ofHours(1)

    private val recording =
        object : TaskListener<Long> {
            override fun onCycleMoved(event: CycleEvent<Long>) {
                events += "${event.operation} #${event.id} ${event.fromStatus} -> ${event.toStatus} " +
                    "by ${event.actor}, ${event.taskCount} tasks"
            }
        }

    /** A queue with three task types, each with a source of three payloads; [invoiceSource] replaces the first. */
    private fun pendenz(
        invoiceSource: CycleSource<Long, Invoice> = CycleSource { CyclePlan(CycleTaskDefinition.of(invoices)) },
    ) = Pendenz.create {
        store(store)
        clock(clock)
        register(sendInvoiceType) { _, _ -> ran += "invoice" }
        register(sendReminderType) { _, _ -> ran += "reminder" }
        register(archiveType) { _, _ -> ran += "archive" }
        cycleSource(sendInvoiceType, invoiceSource)
        cycleSource(sendReminderType) { CycleTaskDefinition.of(invoices) }
        cycleSource(archiveType) { CycleTaskDefinition.of(invoices) }
        listener(recording)
    }

    private suspend fun Pendenz<Long>.cycle(id: Long): CycleRecord<Long> = cycles.find(id)!!

    /** Runs the tasks that are due, then one pass: a cycle whose tasks have all run is finished by it. */
    private suspend fun Pendenz<Long>.runAndPass() {
        runPending()
        runMaintenance()
    }

    @Nested
    inner class Plan {
        @Test
        fun `plan - paused in the block, then a pass - PLANNED with the mark and without tasks`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()

                // Act
                val id = pendenz.cycles.plan(sendInvoiceType) { paused = true }
                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.cycle(id)
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.paused).isTrue()
                assertThat(pendenz.cycles.readProgress(id)).isEmpty()
            }

        @Test
        fun `plan - paused in an options object - PLANNED with the mark, the listener hears PLAN_CYCLE`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val id = pendenz.cycles.plan(sendInvoiceType, PlanOptions(paused = true, createdBy = "billing-run"))

                assertThat(pendenz.cycle(id).paused).isTrue()
                assertThat(events).containsExactly("PLAN_CYCLE #$id null -> PLANNED by billing-run, 0 tasks")
            }

        @Test
        fun `plan - without the option, then a pass - not marked and started`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()

                // Act
                val id = pendenz.cycles.plan(sendInvoiceType)
                val marked = pendenz.cycle(id).paused
                pendenz.runMaintenance()

                // Assert
                assertThat(marked).isFalse()
                assertThat(pendenz.cycle(id).status).isEqualTo(CycleStatus.ACTIVE)
            }
    }

    @Nested
    inner class PauseAndResume {
        @Test
        fun `resume - cycle planned paused, then a pass - ACTIVE with its tasks and without the mark`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { paused = true }
                pendenz.runMaintenance()

                // Act
                val resumed = pendenz.cycles.resume(id)
                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.cycle(id)
                assertThat(resumed).isTrue()
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.paused).isFalse()
                assertThat(pendenz.cycles.readProgress(id)).containsEntry(TaskStatus.PENDING, 3)
            }

        @Test
        fun `pause - planned cycle whose time is ahead - true, PLANNED with the mark and its start time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val later = clock.now.plus(oneHour)
                val id = pendenz.cycles.plan(sendInvoiceType) { startsAt = later }

                val paused = pendenz.cycles.pause(id)

                // Assert
                val cycle = pendenz.cycle(id)
                assertThat(paused).isTrue()
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.paused).isTrue()
                assertThat(cycle.startsAt).isEqualTo(later)
            }

        @Test
        fun `pause - planned cycle that is paused already - false`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { paused = true }

                val paused = pendenz.cycles.pause(id)

                assertThat(paused).isFalse()
                assertThat(pendenz.cycle(id).paused).isTrue()
            }

        @Test
        fun `resume - a second time - false`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { paused = true }
                pendenz.cycles.resume(id)

                val resumed = pendenz.cycles.resume(id)

                assertThat(resumed).isFalse()
            }

        @Test
        fun `resume - planned cycle that was never paused - false, stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { startsAt = clock.now.plus(oneHour) }

                val resumed = pendenz.cycles.resume(id)

                assertThat(resumed).isFalse()
                assertThat(pendenz.cycle(id).status).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pause - cycle that has started - PAUSED with its tasks ON_HOLD, no mark`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType)
                pendenz.runMaintenance()

                val paused = pendenz.cycles.pause(id)

                // Assert
                val cycle = pendenz.cycle(id)
                assertThat(paused).isTrue()
                assertThat(cycle.status).isEqualTo(CycleStatus.PAUSED)
                assertThat(cycle.paused).isFalse()
                assertThat(pendenz.cycles.readProgress(id)).containsEntry(TaskStatus.ON_HOLD, 3)
            }

        @Test
        fun `pause - no cycle with that id - false`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val paused = pendenz.cycles.pause(4711)

                assertThat(paused).isFalse()
            }
    }

    @Nested
    inner class Chains {
        @Test
        fun `pass - chain of three, the first paused - starts none`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val first = pendenz.cycles.plan(sendInvoiceType) { paused = true }
                val second = pendenz.cycles.plan(sendReminderType) { predecessorId = first }
                val third = pendenz.cycles.plan(archiveType) { predecessorId = second }

                repeat(2) { pendenz.runAndPass() }

                assertThat(listOf(first, second, third).map { pendenz.cycle(it).status })
                    .containsOnly(CycleStatus.PLANNED)
                assertThat(ran).isEmpty()
            }

        @Test
        fun `resume - first of a paused chain of three - the cycles run one after the other`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val first = pendenz.cycles.plan(sendInvoiceType) { paused = true }
                val second = pendenz.cycles.plan(sendReminderType) { predecessorId = first }
                val third = pendenz.cycles.plan(archiveType) { predecessorId = second }

                // Act
                pendenz.cycles.resume(first)
                pendenz.runMaintenance()
                val afterTheFirstPass = listOf(first, second, third).map { pendenz.cycle(it).status }
                repeat(4) { pendenz.runAndPass() }

                // Assert
                assertThat(afterTheFirstPass)
                    .containsExactly(CycleStatus.ACTIVE, CycleStatus.PLANNED, CycleStatus.PLANNED)
                assertThat(listOf(first, second, third).map { pendenz.cycle(it).status })
                    .containsOnly(CycleStatus.FINISHED)
                assertThat(
                    ran.toList(),
                ).isEqualTo(List(3) { "invoice" } + List(3) { "reminder" } + List(3) { "archive" })
            }
    }

    @Nested
    inner class OtherOperations {
        @Test
        fun `replan - paused cycle gets a start time - keeps the mark, and a pass after the time starts nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { paused = true }
                val later = clock.now.plus(oneHour)

                // Act
                val replanned = pendenz.cycles.replan(id, startsAt = later)
                clock.now = later.plusSeconds(1)
                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.cycle(id)
                assertThat(replanned).isTrue()
                assertThat(cycle.paused).isTrue()
                assertThat(cycle.startsAt).isEqualTo(later)
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `resume - paused cycle whose start time is ahead - starts when the time has come and not before`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val later = clock.now.plus(oneHour)
                val id =
                    pendenz.cycles.plan(sendInvoiceType) {
                        paused = true
                        startsAt = later
                    }

                // Act
                pendenz.cycles.resume(id)
                pendenz.runMaintenance()
                val beforeTheTime = pendenz.cycle(id).status
                clock.now = later
                pendenz.runMaintenance()

                // Assert
                assertThat(beforeTheTime).isEqualTo(CycleStatus.PLANNED)
                assertThat(pendenz.cycle(id).status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `replan - paused cycle, no conditions, then a pass - true and still PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id =
                    pendenz.cycles.plan(sendInvoiceType) {
                        paused = true
                        startsAt = clock.now.plus(oneHour)
                    }

                // Act
                val replanned = pendenz.cycles.replan(id)
                pendenz.runMaintenance()

                // Assert
                assertThat(replanned).isTrue()
                assertThat(pendenz.cycle(id).status).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `cancel - paused planned cycle - CANCELLED, keeps the mark, and a cycle behind it with ANY starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val first = pendenz.cycles.plan(sendInvoiceType) { paused = true }
                val second =
                    pendenz.cycles.plan(sendReminderType) {
                        predecessorId = first
                        awaitedPredecessorEnd =
                            AwaitedPredecessorEnd.ANY
                    }

                // Act
                val cancelled = pendenz.cycles.cancel(first)
                pendenz.runMaintenance()

                // Assert
                assertThat(cancelled).isTrue()
                assertThat(pendenz.cycle(first).status).isEqualTo(CycleStatus.CANCELLED)
                assertThat(pendenz.cycle(first).paused).isTrue()
                assertThat(pendenz.cycle(second).status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `plan - behind a paused cycle - accepted and PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val first = pendenz.cycles.plan(sendInvoiceType) { paused = true }

                val second = pendenz.cycles.plan(sendReminderType) { predecessorId = first }

                assertThat(pendenz.cycle(second).predecessorId).isEqualTo(first)
            }
    }

    @Nested
    inner class ListenerEvents {
        @Test
        fun `listener - pause of a planned cycle - hears PAUSE_CYCLE from PLANNED to PLANNED with the actor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { startsAt = clock.now.plus(oneHour) }
                events.clear()

                pendenz.cycles.pause(id, actor = "ada")

                assertThat(events).containsExactly("PAUSE_CYCLE #$id PLANNED -> PLANNED by ada, 0 tasks")
            }

        @Test
        fun `listener - resume of a paused planned cycle - hears RESUME_CYCLE from PLANNED to PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType) { paused = true }
                events.clear()

                pendenz.cycles.resume(id, actor = "ada")

                assertThat(events).containsExactly("RESUME_CYCLE #$id PLANNED -> PLANNED by ada, 0 tasks")
            }

        @Test
        fun `listener - pause and resume that return false - hears nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val paused = pendenz.cycles.plan(sendInvoiceType) { paused = true }
                val waiting = pendenz.cycles.plan(sendReminderType) { startsAt = clock.now.plus(oneHour) }
                events.clear()

                // Act
                pendenz.cycles.pause(paused)
                pendenz.cycles.resume(waiting)

                assertThat(events).isEmpty()
            }

        @Test
        fun `listener - pause of a cycle that has started - hears PAUSE_CYCLE from ACTIVE with its tasks`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType)
                pendenz.runMaintenance()
                events.clear()

                pendenz.cycles.pause(id, actor = "ada")

                assertThat(events).containsExactly("PAUSE_CYCLE #$id ACTIVE -> PAUSED by ada, 3 tasks")
            }
    }

    @Nested
    inner class CallsFromTheSource {
        private val queue = AtomicReference<Pendenz<Long>>()

        /** A queue whose source for invoices makes [call] with the queue and the id of the cycle it is asked about. */
        private fun pendenzCalling(call: suspend (Pendenz<Long>, Long) -> Unit): Pendenz<Long> =
            pendenz { cycle ->
                runBlocking { call(queue.get(), cycle.id) }
                CyclePlan(CycleTaskDefinition.of(invoices))
            }.also { queue.set(it) }

        @Test
        fun `pause - from the source of the cycle that is being started - throws IllegalStateException`() =
            runBlocking<Unit> {
                // Arrange
                val thrown = AtomicReference<Throwable?>()
                val pendenz =
                    pendenzCalling {
                        queue,
                        id,
                        ->
                        thrown.set(catchThrowable { runBlocking { queue.cycles.pause(id) } })
                    }
                pendenz.cycles.plan(sendInvoiceType)

                pendenz.runMaintenance()

                assertThat(
                    thrown.get(),
                ).isInstanceOf(IllegalStateException::class.java).hasMessageContaining("cycles.pause")
            }

        @Test
        fun `pause - from the source, not caught there - the cycle stays PLANNED without the mark`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenzCalling { queue, id -> queue.cycles.pause(id) }
                val id = pendenz.cycles.plan(sendInvoiceType)

                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.cycle(id)
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.paused).isFalse()
                assertThat(pendenz.cycles.readProgress(id)).isEmpty()
            }

        @Test
        fun `resume - from the source of the cycle that is being started - false, and the cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val resumed = AtomicReference<Boolean>()
                val pendenz = pendenzCalling { queue, id -> resumed.set(queue.cycles.resume(id)) }
                val id = pendenz.cycles.plan(sendInvoiceType)

                pendenz.runMaintenance()

                assertThat(resumed.get()).isFalse()
                assertThat(pendenz.cycle(id).status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pause - from a source, another planned cycle - true, that cycle has the mark`() =
            runBlocking<Unit> {
                // Arrange
                val other = AtomicReference<Long>()
                val paused = AtomicReference<Boolean>()
                val pendenz = pendenzCalling { queue, _ -> paused.set(queue.cycles.pause(other.get())) }
                other.set(pendenz.cycles.plan(sendReminderType) { startsAt = clock.now.plus(oneHour) })
                val id = pendenz.cycles.plan(sendInvoiceType)

                pendenz.runMaintenance()

                // Assert
                assertThat(paused.get()).isTrue()
                assertThat(pendenz.cycle(other.get()).paused).isTrue()
                assertThat(pendenz.cycle(id).status).isEqualTo(CycleStatus.ACTIVE)
            }
    }

    @Nested
    inner class PauseDuringTheStart {
        /**
         * Plans a cycle, lets a pass ask its source, which answers with [answer], and sends a `cycles.pause`
         * from another thread while the source has not answered yet. Returns what the pause returned and the
         * queue, after both have ended.
         */
        private fun pausedDuringTheStart(answer: () -> CyclePlan<Invoice>): Triple<Boolean, Pendenz<Long>, Long> {
            val sourceAsked = CountDownLatch(1)
            val mayAnswer = CountDownLatch(1)
            val paused = AtomicReference<Boolean>()
            val pendenz =
                pendenz {
                    sourceAsked.countDown()
                    mayAnswer.await(10, TimeUnit.SECONDS)
                    answer()
                }
            val id = runBlocking { pendenz.cycles.plan(sendInvoiceType) }
            val pass = thread { runBlocking { pendenz.runMaintenance() } }
            sourceAsked.await(10, TimeUnit.SECONDS)
            val pause = thread { paused.set(runBlocking { pendenz.cycles.pause(id) }) }
            // The pause waits for the lock the store holds over the start
            await atMost Duration.ofSeconds(10) untilAsserted {
                assertThat(pause.state).isEqualTo(Thread.State.BLOCKED)
            }
            mayAnswer.countDown()
            pass.join()
            pause.join()
            return Triple(paused.get(), pendenz, id)
        }

        @Test
        fun `pause - sent while the cycle's start runs, the start succeeds - true, PAUSED with its tasks ON_HOLD`() {
            val (paused, pendenz, id) = pausedDuringTheStart { CyclePlan(CycleTaskDefinition.of(invoices)) }

            // Assert
            assertThat(paused).isTrue()
            runBlocking {
                assertThat(pendenz.cycle(id).status).isEqualTo(CycleStatus.PAUSED)
                assertThat(pendenz.cycles.readProgress(id)).containsEntry(TaskStatus.ON_HOLD, 3)
            }
            assertThat(events).contains("PAUSE_CYCLE #$id ACTIVE -> PAUSED by null, 3 tasks")
        }

        @Test
        fun `pause - sent while the cycle's start runs, the start fails - true, PLANNED with the mark`() {
            val (paused, pendenz, id) = pausedDuringTheStart { error("no connection to the ledger") }

            // Assert
            assertThat(paused).isTrue()
            runBlocking {
                assertThat(pendenz.cycle(id).status).isEqualTo(CycleStatus.PLANNED)
                assertThat(pendenz.cycle(id).paused).isTrue()
            }
            assertThat(events).contains("PAUSE_CYCLE #$id PLANNED -> PLANNED by null, 0 tasks")
        }
    }
}
