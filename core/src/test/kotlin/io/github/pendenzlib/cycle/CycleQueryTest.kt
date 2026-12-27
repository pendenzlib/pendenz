package io.github.pendenzlib.cycle

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskType
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** The limits and the builder of [CycleQuery], through the cycles an in-memory queue returns (ADR 0075). */
class CycleQueryTest {
    private val sendInvoiceType = TaskType.withJsonPayload<String>("send-invoice")
    private val sendReminderType = TaskType.withJsonPayload<String>("send-reminder")
    private val customers = CycleTaskDefinition.of(listOf("Ada"))

    private fun pendenz(): Pendenz<Long> =
        Pendenz.create {
            inMemory()
            register(sendInvoiceType) { _, _ -> }
            register(sendReminderType) { _, _ -> }
        }

    @Nested
    inner class Limit {
        @ParameterizedTest
        @ValueSource(ints = [-1, 0, 1001])
        fun `limit - outside 1 to 1000 - throws IllegalArgumentException, also from the builder`(limit: Int) {
            assertThatThrownBy { CycleQuery(limit = limit) }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { CycleQuery.builder().limit(limit).build() }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("between 1 and 1000")
        }

        @ParameterizedTest
        @ValueSource(ints = [1, 1000])
        fun `limit - at a bound of 1 to 1000 - returns the cycle of the queue`(limit: Int) =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cycle = pendenz.cycles.start(sendInvoiceType, customers)

                // Act
                val found = pendenz.cycles.read(CycleQuery(limit = limit))

                // Assert
                assertThat(found.map { it.id }).containsExactly(cycle)
            }

        @Test
        fun `read - 51 cycles, no query given - returns the newest 50`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cycles = List(51) { pendenz.cycles.start(sendInvoiceType, customers) }

                // Act
                val found = pendenz.cycles.read()

                // Assert
                assertThat(found.map { it.id }).isEqualTo(cycles.drop(1).reversed())
            }
    }

    @Nested
    inner class Builder {
        @Test
        fun `toBuilder - type changed on a query with creator, status and cursor - keeps the other three`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val wanted = pendenz.cycles.start(sendReminderType, customers) { createdBy = "ops" }
                pendenz.cycles.start(sendReminderType, customers) { createdBy = "clerk" }
                val paused = pendenz.cycles.start(sendReminderType, customers) { createdBy = "ops" }
                pendenz.cycles.pause(paused)
                pendenz.cycles.start(sendInvoiceType, customers) { createdBy = "ops" }
                val last = pendenz.cycles.start(sendInvoiceType, customers) { createdBy = "ops" }
                pendenz.cycles.start(sendReminderType, customers) { createdBy = "ops" }
                val invoices =
                    CycleQuery(setOf("send-invoice"), setOf(CycleStatus.ACTIVE), "ops")
                        .continueAfter(pendenz.cycles.find(last)!!)

                // Act
                val found = pendenz.cycles.read(invoices.toBuilder().types(listOf("send-reminder")).build())

                // Assert
                assertThat(found.map { it.id }).containsExactly(wanted)
            }
    }
}
