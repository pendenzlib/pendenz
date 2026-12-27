package io.github.pendenzlib

import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration

/** The optional attributes of an enqueue as an object and as a block (ADR 0063), through the in-memory mode. */
class EnqueueOptionsTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val tomorrow = clock.now.plus(Duration.ofDays(1))

    @Nested
    inner class Enqueue {
        @Test
        fun `enqueue - every attribute in an options object - the record has each of them`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val options =
                    EnqueueOptions(
                        runAt = tomorrow,
                        id = 4711L,
                        idempotencyKey = "invoice-42",
                        createdBy = "billing",
                        lane = "tenant-7",
                        priority = 3,
                        resource = "mail-server",
                        correlationId = "run-october",
                    )

                val id = pendenz.enqueue(sendInvoiceType, Invoice(42), options)

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.id).isEqualTo(4711L)
                assertThat(task.runAt).isEqualTo(tomorrow)
                assertThat(task.idempotencyKey).isEqualTo("invoice-42")
                assertThat(task.createdBy).isEqualTo("billing")
                assertThat(task.lane).isEqualTo("tenant-7")
                assertThat(task.priority).isEqualTo(3)
                assertThat(task.resource).isEqualTo("mail-server")
                assertThat(task.correlationId).isEqualTo("run-october")
            }

        @Test
        fun `enqueue - every attribute set in the block - the record has each of them`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val id =
                    pendenz.enqueue(sendInvoiceType, Invoice(42)) {
                        runAt = tomorrow
                        id = 4711L
                        idempotencyKey = "invoice-42"
                        createdBy = "billing"
                        lane = "tenant-7"
                        priority = 3
                        resource = "mail-server"
                        correlationId = "run-october"
                    }

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.id).isEqualTo(4711L)
                assertThat(task.runAt).isEqualTo(tomorrow)
                assertThat(task.idempotencyKey).isEqualTo("invoice-42")
                assertThat(task.createdBy).isEqualTo("billing")
                assertThat(task.lane).isEqualTo("tenant-7")
                assertThat(task.priority).isEqualTo(3)
                assertThat(task.resource).isEqualTo("mail-server")
                assertThat(task.correlationId).isEqualTo("run-october")
            }

        @Test
        fun `enqueue - type and payload only - the record is due now, without lane, key, creator or resource`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val id = pendenz.enqueue(sendInvoiceType, Invoice(42))

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.PENDING)
                assertThat(task.runAt).isEqualTo(clock.now)
                assertThat(task.priority).isZero()
                assertThat(listOf(task.idempotencyKey, task.createdBy, task.lane, task.resource, task.correlationId))
                    .containsOnlyNulls()
            }
    }

    @Nested
    inner class Builder {
        @Test
        fun `toBuilder - one attribute changed - the copy keeps the others and the original stays as it was`() {
            val nightly = EnqueueOptions<Long>(lane = "nightly", priority = -1)

            val urgent = nightly.toBuilder().apply { priority = 9 }.build()

            // Assert
            assertThat(urgent.lane).isEqualTo("nightly")
            assertThat(urgent.priority).isEqualTo(9)
            assertThat(nightly.priority).isEqualTo(-1)
        }
    }

    private fun pendenz(): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(sendInvoiceType) { _, _ -> }
        }
}
