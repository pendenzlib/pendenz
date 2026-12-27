package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.schedule.Schedule
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Duration

/** Which instance of a task type the parts of a builder accept: the registered one alone (ADR 0018). */
class PendenzBuilderTest {
    @Serializable
    data class Invoice(
        val number: String,
    )

    private val invoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val reminderType = TaskType.withJsonPayload<Invoice>("send-reminder")
    private val otherInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val tasks = CycleTaskDefinition.of(listOf(Invoice("R-2026-10")))

    enum class NamedPart { SCHEDULE, CYCLE_SOURCE, RECURRENCE, PREDECESSOR, SUCCESSOR }

    @ParameterizedTest
    @EnumSource(NamedPart::class)
    fun `build - part names another instance under a registered name - throws IllegalArgumentException`(
        part: NamedPart,
    ) {
        val building =
            catchThrowable {
                Pendenz.create {
                    inMemory()
                    register(invoiceType) { _, _ -> }
                    register(reminderType) { _, _ -> }
                    cycleSource(reminderType) { tasks }
                    if (part != NamedPart.CYCLE_SOURCE) cycleSource(invoiceType) { tasks }
                    when (part) {
                        NamedPart.SCHEDULE -> schedule("nightly", otherInvoiceType, Invoice("all"), daily)
                        NamedPart.CYCLE_SOURCE -> cycleSource(otherInvoiceType) { tasks }
                        NamedPart.RECURRENCE -> cycleRecurrence(otherInvoiceType, CycleRecurrence.afterEnd(oneDay))
                        NamedPart.PREDECESSOR -> cycleAfter(otherInvoiceType, reminderType)
                        NamedPart.SUCCESSOR -> cycleAfter(reminderType, otherInvoiceType)
                    }
                }
            }

        assertThat(building).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("send-invoice")
    }

    @Test
    fun `isRegistered - registered type, another instance of its name, another type - true for the first alone`() {
        // Arrange
        val pendenz =
            Pendenz.create {
                inMemory()
                register(invoiceType) { _, _ -> }
            }

        val registered = listOf(invoiceType, otherInvoiceType, reminderType).map { pendenz.isRegistered(it) }

        assertThat(registered).containsExactly(true, false, false)
    }

    private companion object {
        val oneDay: Duration = Duration.ofDays(1)
        val daily = Schedule.every(oneDay)
    }
}
