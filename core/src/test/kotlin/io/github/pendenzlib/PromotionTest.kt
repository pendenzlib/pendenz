package io.github.pendenzlib

import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * The promotion of due tasks at the start of a poll (ADR 0050), on the
 * in-memory store. A second queue on the same store plays an application
 * whose workers handle other task types.
 */
class PromotionTest {
    @Serializable
    data class Invoice(
        val number: String,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val closeInvoice = TaskType.json<Invoice>("close-invoice", retryPolicy = NoRetry)
    private val archiveInvoice = TaskType.json<Invoice>("archive-invoice", retryPolicy = NoRetry)

    @Nested
    inner class Batches {
        @Test
        fun `runPending - five tasks became due and a batch size of 2 - runs all five`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                repeat(5) { pendenz.enqueue(closeInvoice, Invoice("2026-010$it"), runAt = clock.now.plusSeconds(60)) }
                clock.advance(Duration.ofMinutes(2))

                val ran = pendenz.runPending(WorkerOptions(promotionBatchSize = 2))

                assertThat(ran).isEqualTo(5)
            }

        @Test
        fun `runPending - a full batch of another type's tasks is due longer - goes on and runs its own task`() =
            runBlocking<Unit> {
                // Arrange: the two tasks of the first batch are not the worker's, so its first poll claims nothing
                val archiving = archiving()
                val soon = clock.now.plusSeconds(10)
                repeat(3) { archiving.enqueue(archiveInvoice, Invoice("2025-000$it"), runAt = soon) }
                val pendenz = closing()
                val own = pendenz.enqueue(closeInvoice, Invoice("2026-0117"), runAt = clock.now.plusSeconds(60))
                clock.advance(Duration.ofMinutes(2))

                val ran = pendenz.runPending(WorkerOptions(promotionBatchSize = 2))

                // Assert
                assertThat(ran).isOne()
                assertThat(pendenz.find(own)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `runPending - a task not due yet beside a due one - leaves it SCHEDULED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                pendenz.enqueue(closeInvoice, Invoice("2026-0118"), runAt = clock.now.plusSeconds(60))
                val later = pendenz.enqueue(closeInvoice, Invoice("2026-0119"), runAt = clock.now.plusSeconds(600))
                clock.advance(Duration.ofMinutes(2))

                val ran = pendenz.runPending()

                // Assert
                assertThat(ran).isOne()
                assertThat(pendenz.find(later)!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }
    }

    private fun closing(): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(closeInvoice) { _, _ -> }
        }

    private fun archiving(): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(archiveInvoice) { _, _ -> }
        }
}
