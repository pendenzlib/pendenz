package io.github.pendenzlib.cycle

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration

/** The optional attributes of a cycle and of a plan as an object and as a block (ADR 0063), in memory. */
class CycleOptionsTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val sendReminderType = TaskType.withJsonPayload<Invoice>("send-reminder")
    private val october = CycleTaskDefinition.of(listOf(Invoice(41), Invoice(42)))
    private val nextWeek = clock.now.plus(Duration.ofDays(7))

    @Nested
    inner class Start {
        @Test
        fun `start - every attribute in an options object - the cycle and its tasks have each of them`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val options =
                    CycleOptions(
                        description = "October invoices",
                        createdBy = "billing-run",
                        priority = 2,
                        id = 900L,
                        resource = CycleResource.fixed("mail-server"),
                        correlationId = "run-october",
                    )

                val id = pendenz.cycles.start(sendInvoiceType, october, options)

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.id).isEqualTo(900L)
                assertThat(cycle.description).isEqualTo("October invoices")
                assertThat(cycle.createdBy).isEqualTo("billing-run")
                assertThat(store.getTasks()).hasSize(2).allSatisfy { task ->
                    assertThat(task.priority).isEqualTo(2)
                    assertThat(task.resource).isEqualTo("mail-server")
                    assertThat(task.correlationId).isEqualTo("run-october")
                }
            }

        @Test
        fun `start - every attribute set in the block - the cycle and its tasks have each of them`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val id =
                    pendenz.cycles.start(sendInvoiceType, october) {
                        description = "October invoices"
                        createdBy = "billing-run"
                        priority = 2
                        id = 900L
                        resource = CycleResource.fixed("mail-server")
                        correlationId = "run-october"
                    }

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.id).isEqualTo(900L)
                assertThat(cycle.description).isEqualTo("October invoices")
                assertThat(cycle.createdBy).isEqualTo("billing-run")
                assertThat(store.getTasks()).hasSize(2).allSatisfy { task ->
                    assertThat(task.priority).isEqualTo(2)
                    assertThat(task.resource).isEqualTo("mail-server")
                    assertThat(task.correlationId).isEqualTo("run-october")
                }
            }
    }

    @Nested
    inner class Resource {
        @ParameterizedTest
        @ValueSource(strings = ["", "  "])
        fun `fixed resource - blank name - IllegalArgumentException`(name: String) {
            val thrown = catchThrowable { CycleResource.fixed(name) }

            assertThat(thrown)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessage("resource name must not be blank")
        }
    }

    @Nested
    inner class Plan {
        @Test
        fun `plan - every attribute in an options object - the cycle record has each of them`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val invoices = pendenz.cycles.start(sendInvoiceType, october)
                val options =
                    PlanOptions(
                        startsAt = nextWeek,
                        predecessorId = invoices,
                        awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY,
                        description = "October reminders",
                        createdBy = "billing-run",
                        id = 901L,
                    )

                val id = pendenz.cycles.plan(sendReminderType, options)

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.id).isEqualTo(901L)
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.startsAt).isEqualTo(nextWeek)
                assertThat(cycle.predecessorId).isEqualTo(invoices)
                assertThat(cycle.awaitedPredecessorEnd).isEqualTo(AwaitedPredecessorEnd.ANY)
                assertThat(cycle.description).isEqualTo("October reminders")
                assertThat(cycle.createdBy).isEqualTo("billing-run")
            }

        @Test
        fun `plan - every attribute set in the block - the cycle record has each of them`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val invoices = pendenz.cycles.start(sendInvoiceType, october)

                val id =
                    pendenz.cycles.plan(sendReminderType) {
                        startsAt = nextWeek
                        predecessorId = invoices
                        awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY
                        description = "October reminders"
                        createdBy = "billing-run"
                        id = 901L
                    }

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.id).isEqualTo(901L)
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.startsAt).isEqualTo(nextWeek)
                assertThat(cycle.predecessorId).isEqualTo(invoices)
                assertThat(cycle.awaitedPredecessorEnd).isEqualTo(AwaitedPredecessorEnd.ANY)
                assertThat(cycle.description).isEqualTo("October reminders")
                assertThat(cycle.createdBy).isEqualTo("billing-run")
            }
    }

    private fun pendenz(): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(sendInvoiceType) { _, _ -> }
            register(sendReminderType) { _, _ -> }
            cycleSource(sendReminderType) { CycleTaskDefinition.of(listOf(Invoice(41))) }
        }
}
