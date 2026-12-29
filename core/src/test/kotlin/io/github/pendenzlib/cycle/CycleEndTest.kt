package io.github.pendenzlib.cycle

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The end of a cycle (ADR 0068) through the in-memory mode: the listener hears `onCycleFinished` for every
 * cycle the pass marks FINISHED, with the number of its failed tasks.
 */
class CycleEndTest {
    @Serializable
    data class Invoice(
        val customer: String,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val events = CopyOnWriteArrayList<String>()
    private val ends = CopyOnWriteArrayList<FinishedCycle<Long>>()
    private val printerJams = AtomicBoolean(true)
    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice", retryPolicy = NoRetryPolicy)
    private val sendReminderType = TaskType.withJsonPayload<Invoice>("send-reminder", retryPolicy = NoRetryPolicy)
    private val threeInvoices = listOf(Invoice("Ada"), Invoice("Bob"), Invoice("jammed"))

    private val recording =
        object : TaskListener<Long> {
            override fun onCycleStarted(event: CycleEvent<Long>) {
                events += "started #${event.id}"
            }

            override fun onCycleMoved(event: CycleEvent<Long>) {
                events += "${event.operation} #${event.id}"
            }

            override fun onCycleFinished(cycle: FinishedCycle<Long>) {
                events += "finished #${cycle.id}"
                ends += cycle
            }
        }

    /**
     * A queue whose invoice for the customer `jammed` fails while the printer jams, with a source of two
     * reminders and [configure] on top.
     */
    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit = {}): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(
                sendInvoiceType,
            ) { _, invoice -> check(invoice.customer != "jammed" || !printerJams.get()) { "printer jam" } }
            register(sendReminderType) { _, _ -> }
            cycleSource(sendReminderType) { CycleTaskDefinition.of(listOf(Invoice("Ada"), Invoice("Bob"))) }
            listener(recording)
            configure()
        }

    private suspend fun Pendenz<Long>.runAndPass() {
        runPending()
        runMaintenance()
    }

    private fun failedTask(): Long = store.getTasks().single { it.status == TaskStatus.FAILED }.id

    @Nested
    inner class Finish {
        @Test
        fun `pass - cycle whose tasks all succeeded - one onCycleFinished with type, time and no failed task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id =
                    pendenz.cycles.start(
                        sendInvoiceType,
                        CycleTaskDefinition.of(listOf(Invoice("Ada"), Invoice("Bob"))),
                    )
                pendenz.runPending()
                clock.advance(Duration.ofMinutes(5))

                pendenz.runMaintenance()

                // Assert
                val end = ends.single()
                assertThat(end.id).isEqualTo(id)
                assertThat(end.taskType).isEqualTo("send-invoice")
                assertThat(end.finishedAt).isEqualTo(clock.now)
                assertThat(end.failedTaskCount).isZero()
                assertThat(pendenz.cycles.find(id)!!.finishedAt).isEqualTo(end.finishedAt)
            }

        @Test
        fun `pass - cycle with one failed task of three - reports one failed task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(threeInvoices))
                pendenz.runPending()

                pendenz.runMaintenance()

                assertThat(ends.map { it.failedTaskCount }).containsExactly(1)
            }

        @Test
        fun `pass - an operator completed the failed task before the pass - reports no failed task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(threeInvoices))
                pendenz.runPending()
                pendenz.complete(failedTask())

                pendenz.runMaintenance()

                assertThat(ends.map { it.failedTaskCount }).containsExactly(0)
            }

        @Test
        fun `pass - cycle without tasks - one onCycleFinished with no failed task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(emptyList()))

                pendenz.runMaintenance()

                assertThat(ends.map { it.id to it.failedTaskCount }).containsExactly(id to 0)
            }

        @Test
        fun `pass - two cycles finish and the listener throws for the first - it still hears the second`() =
            runBlocking<Unit> {
                // Arrange
                val heard = CopyOnWriteArrayList<Long>()
                val throwing =
                    object : TaskListener<Long> {
                        override fun onCycleFinished(cycle: FinishedCycle<Long>) {
                            heard += cycle.id
                            check(heard.size > 1) { "the report of the first end cannot be written" }
                        }
                    }
                val pendenz = pendenz { listener(throwing) }
                val first = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(emptyList()))
                val second = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(emptyList()))

                pendenz.runMaintenance()

                assertThat(heard).containsExactlyInAnyOrder(first, second)
            }

        @Test
        fun `pass - second pass without a change - no further event`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(emptyList()))
                pendenz.runMaintenance()

                pendenz.runMaintenance()

                assertThat(ends).hasSize(1)
            }

        @Test
        fun `runPending - every task of a cycle ran, no pass - no onCycleFinished`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(listOf(Invoice("Ada"))))

                pendenz.runPending()

                // Assert
                assertThat(ends).isEmpty()
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.ACTIVE)
            }
    }

    @Nested
    inner class Stop {
        @Test
        fun `pass - its caller is cancelled before the finish begins - finishes nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(emptyList()))

                // Act
                launch {
                    cancel()
                    pendenz.runMaintenance(WorkerOptions(maintenanceInterval = Duration.ZERO))
                }.join()

                // Assert
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(ends).isEmpty()
            }
    }

    @Nested
    inner class OtherEnds {
        @Test
        fun `pass - cancelled cycle - no onCycleFinished`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(threeInvoices))
                pendenz.cycles.cancel(id)

                pendenz.runMaintenance()

                // Assert
                assertThat(ends).isEmpty()
                assertThat(events).containsExactly("started #$id", "CANCEL_CYCLE #$id")
            }

        @Test
        fun `pass - successor of a rule called off behind a cancelled cycle - one CANCEL_CYCLE, no onCycleFinished`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { cycleAfter(sendInvoiceType, sendReminderType) }
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(threeInvoices))
                pendenz.cycles.cancel(id)
                events.clear()

                pendenz.runMaintenance()

                // Assert
                assertThat(ends).isEmpty()
                assertThat(events).containsExactly("CANCEL_CYCLE #${id + 1}")
            }

        @Test
        fun `pass - paused cycle whose tasks are all finished - no onCycleFinished, the cycle stays PAUSED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(emptyList()))
                pendenz.cycles.pause(id)

                pendenz.runMaintenance()

                // Assert
                assertThat(ends).isEmpty()
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.PAUSED)
            }

        @Test
        fun `pass - cycle that a pass left paused is resumed - one onCycleFinished`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(emptyList()))
                pendenz.cycles.pause(id)
                pendenz.runMaintenance()
                pendenz.cycles.resume(id)

                pendenz.runMaintenance()

                assertThat(ends.map { it.id }).containsExactly(id)
            }
    }

    @Nested
    inner class Reopened {
        @Test
        fun `pass - failed task of a finished cycle restarted and run - a second event, no failed task, later time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(threeInvoices))
                pendenz.runAndPass()
                val first = clock.now
                printerJams.set(false)
                pendenz.restart(failedTask())
                clock.advance(Duration.ofHours(1))
                pendenz.runPending()

                pendenz.runMaintenance()

                // Assert
                assertThat(ends.map { it.id }).containsExactly(id, id)
                assertThat(ends.map { it.failedTaskCount }).containsExactly(1, 0)
                assertThat(ends.map { it.finishedAt }).containsExactly(first, first.plus(Duration.ofHours(1)))
            }

        @Test
        fun `pass - cycle with a rule reopened and finished again - two events, one successor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { cycleAfter(sendInvoiceType, sendReminderType) }
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(threeInvoices))
                pendenz.cycles.pause(id + 1)
                pendenz.runAndPass()
                printerJams.set(false)
                pendenz.restart(failedTask())
                pendenz.runPending()

                pendenz.runMaintenance()

                // Assert
                assertThat(ends.map { it.id }).containsExactly(id, id)
                val others = (1L..10L).filter { it != id }.mapNotNull { pendenz.cycles.find(it) }
                assertThat(others.map { it.taskType }).containsExactly("send-reminder")
            }
    }

    @Nested
    inner class Order {
        @Test
        fun `pass - cycle planned behind another - the listener hears the end of the first before the start`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val first = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(listOf(Invoice("Ada"))))
                val second = pendenz.cycles.plan(sendReminderType) { predecessorId = first }
                pendenz.runPending()
                events.clear()

                pendenz.runMaintenance()

                assertThat(events).containsExactly("finished #$first", "started #$second")
            }

        @Test
        fun `pass - successor of a rule - the listener hears the end of the predecessor before its start`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { cycleAfter(sendInvoiceType, sendReminderType) }
                val first = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(listOf(Invoice("Ada"))))
                pendenz.runPending()
                events.clear()

                pendenz.runMaintenance()

                assertThat(events).containsExactly("finished #$first", "started #${first + 1}")
            }
    }
}
