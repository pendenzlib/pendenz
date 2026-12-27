package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleTaskDefinition
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/** The builder of [TaskQuery], through the tasks an in-memory queue returns for the query it built. */
class TaskQueryTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val sendReminderType = TaskType.withJsonPayload<Invoice>("send-reminder")

    private fun pendenz(): Pendenz<Long> =
        Pendenz.create {
            inMemory()
            register(sendInvoiceType) { _, _ -> }
            register(sendReminderType) { _, _ -> }
        }

    @Nested
    inner class Builder {
        @Test
        fun `builder - no filter given - returns every task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val invoice = pendenz.enqueue(sendInvoiceType, Invoice(1))
                val reminder = pendenz.enqueue(sendReminderType, Invoice(1))

                // Act
                val found = pendenz.readTasks(TaskQuery.builder().build())

                // Assert
                assertThat(found.map { it.id }).containsExactlyInAnyOrder(invoice, reminder)
            }

        @Test
        fun `builder - type, status, creator and correlation given - returns the one task matching all four`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val clerk = "billing-clerk"
                val wanted =
                    pendenz.enqueue(sendInvoiceType, Invoice(1)) {
                        createdBy = clerk
                        correlationId = "october"
                    }
                pendenz.enqueue(sendReminderType, Invoice(1)) {
                    createdBy = clerk
                    correlationId = "october"
                }
                pendenz.enqueue(sendInvoiceType, Invoice(2)) {
                    createdBy = "agent"
                    correlationId = "october"
                }
                pendenz.enqueue(sendInvoiceType, Invoice(3)) {
                    createdBy = clerk
                    correlationId = "november"
                }
                val held =
                    pendenz.enqueue(sendInvoiceType, Invoice(4)) {
                        createdBy = clerk
                        correlationId = "october"
                    }
                pendenz.hold(held, "address unclear")
                val query =
                    TaskQuery
                        .builder()
                        .types("send-invoice")
                        .statuses(TaskStatus.PENDING)
                        .createdBy("billing-clerk")
                        .correlationId("october")
                        .build()

                // Act
                val found = pendenz.readTasks(query)

                // Assert
                assertThat(found.map { it.id }).containsExactly(wanted)
            }

        @Test
        fun `builder - types and statuses as collections - returns the tasks of those types and statuses`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val invoice = pendenz.enqueue(sendInvoiceType, Invoice(1))
                val reminder = pendenz.enqueue(sendReminderType, Invoice(1))
                val held = pendenz.enqueue(sendReminderType, Invoice(2))
                pendenz.hold(held, "address unclear")
                val query =
                    TaskQuery
                        .builder()
                        .types(listOf("send-invoice", "send-reminder"))
                        .statuses(setOf(TaskStatus.PENDING))
                        .build()

                // Act
                val found = pendenz.readTasks(query)

                // Assert
                assertThat(found.map { it.id }).containsExactlyInAnyOrder(invoice, reminder)
            }

        @Test
        fun `builder - cycle given - returns only the tasks of that cycle`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val october =
                    pendenz.cycles.start(
                        sendInvoiceType,
                        CycleTaskDefinition.of(listOf(Invoice(1), Invoice(2))),
                    )
                pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(listOf(Invoice(3))))
                pendenz.enqueue(sendInvoiceType, Invoice(4))

                // Act
                val found = pendenz.readTasks(TaskQuery.builder().cycle(october).build())

                // Assert
                assertThat(found).hasSize(2).allSatisfy({ assertThat(it.lane).isEqualTo("cycle:$october") })
            }

        @Test
        fun `builder - lane given after a cycle - the lane replaces the cycle`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val october = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(listOf(Invoice(1))))
                val tenant = pendenz.enqueue(sendInvoiceType, Invoice(2)) { lane = "tenant-7" }
                val query =
                    TaskQuery
                        .builder()
                        .cycle(october)
                        .lane("tenant-7")
                        .build()

                // Act
                val found = pendenz.readTasks(query)

                // Assert
                assertThat(found.map { it.id }).containsExactly(tenant)
            }

        @Test
        fun `builder - parent given - returns only the follow-ups of that task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    Pendenz.create {
                        inMemory()
                        register(sendInvoiceType) { context, invoice -> context.enqueue(sendReminderType, invoice) }
                        register(sendReminderType) { _, _ -> }
                    }
                val parent = pendenz.enqueue(sendInvoiceType, Invoice(1))
                pendenz.enqueue(sendReminderType, Invoice(2))
                pendenz.runPending()

                // Act
                val found = pendenz.readTasks(TaskQuery.builder().parentId(parent).build())

                // Assert
                assertThat(found).singleElement().satisfies({ assertThat(it.parentId).isEqualTo(parent) })
            }

        @Test
        fun `builder - limit and older than the first page - returns the next older task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val oldest = pendenz.enqueue(sendInvoiceType, Invoice(1))
                val middle = pendenz.enqueue(sendInvoiceType, Invoice(2))
                pendenz.enqueue(sendInvoiceType, Invoice(3))
                val newest = pendenz.readTasks(TaskQuery.builder().limit(1).build()).single()
                val query =
                    TaskQuery
                        .builder()
                        .limit(1)
                        .cursor(TaskCursor(newest.createdAt, newest.id))
                        .build()

                // Act
                val found = pendenz.readTasks(query)

                // Assert
                assertThat(found.map { it.id }).containsExactly(middle).doesNotContain(oldest)
            }

        @Test
        fun `builder - limit above the maximum - build throws IllegalArgumentException`() {
            val builder = TaskQuery.builder().limit(TaskQuery.MAX_LIMIT + 1)

            assertThatThrownBy { builder.build() }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("limit")
        }

        @Test
        fun `toBuilder - limit changed - keeps the filters the query had`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val first = pendenz.enqueue(sendInvoiceType, Invoice(1)) { createdBy = "billing-clerk" }
                val second = pendenz.enqueue(sendInvoiceType, Invoice(2)) { createdBy = "billing-clerk" }
                pendenz.enqueue(sendInvoiceType, Invoice(3)) { createdBy = "ticket-agent" }
                val byClerk = TaskQuery(createdBy = "billing-clerk", limit = 1)

                // Act
                val found = pendenz.readTasks(byClerk.toBuilder().limit(10).build())

                // Assert
                assertThat(found.map { it.id }).containsExactlyInAnyOrder(first, second)
            }
    }
}
