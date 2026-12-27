package io.github.pendenzlib.payload

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Payload schema versions and upgrades (ADR 0010), through the in-memory mode. */
class PayloadVersioningTest {
    @Serializable
    data class SendInvoice(
        val invoiceId: Long,
        val currency: String,
    )

    /** The payload as version 1 wrote it, before currencies existed. */
    @Serializable
    data class SendInvoiceV1(
        val invoiceId: Long,
    )

    private fun json(document: String): Map<String, Any?> = mapOf("payload" to document)

    private val addCurrency =
        PayloadMigrator.forJson { old -> JsonObject(old + ("currency" to JsonPrimitive("EUR"))) }

    @Nested
    inner class Decode {
        @Test
        fun `decode - stored version older with an upgrade registered - upgrades before decoding`() {
            val type =
                TaskType.withJsonPayload<SendInvoice>(
                    "send-invoice",
                    version = 2,
                    payloadMigrators = mapOf(1 to addCurrency),
                )

            val payload = type.decode(json("""{"invoiceId":42}"""), storedVersion = 1)

            assertThat(payload).isEqualTo(SendInvoice(42, "EUR"))
        }

        @Test
        fun `decode - stored version equals the type's - decodes as is`() {
            val type =
                TaskType.withJsonPayload<SendInvoice>(
                    "send-invoice",
                    version = 2,
                    payloadMigrators = mapOf(1 to addCurrency),
                )

            val payload = type.decode(json("""{"invoiceId":42,"currency":"CHF"}"""), storedVersion = 2)

            assertThat(payload.currency).isEqualTo("CHF")
        }

        @Test
        fun `decode - stored version older with a gap in the upgrades - throws UnsupportedPayloadVersionException`() {
            val type =
                TaskType.withJsonPayload<SendInvoice>(
                    "send-invoice",
                    version = 3,
                    payloadMigrators = mapOf(2 to addCurrency),
                )

            assertThatThrownBy { type.decode(json("""{"invoiceId":42}"""), storedVersion = 1) }
                .isInstanceOf(UnsupportedPayloadVersionException::class.java)
                .hasMessageContaining("version 3")
                .hasMessageContaining("version 1")
        }

        @Test
        fun `decode - upgrade step throws - throws UnsupportedPayloadVersionException with that cause`() {
            // Arrange
            val broken = PayloadMigrator { error("currency table missing") }
            val type =
                TaskType.withJsonPayload<SendInvoice>(
                    "send-invoice",
                    version = 2,
                    payloadMigrators =
                        mapOf(1 to broken),
                )

            val thrown = catchThrowable { type.decode(json("""{"invoiceId":42}"""), storedVersion = 1) }

            // Assert
            assertThat(thrown).isInstanceOf(UnsupportedPayloadVersionException::class.java)
            assertThat(thrown.cause).hasMessage("currency table missing")
        }

        @Test
        fun `decode - stored version newer than the type - throws UnsupportedPayloadVersionException`() {
            val type = TaskType.withJsonPayload<SendInvoice>("send-invoice", version = 1)

            assertThatThrownBy { type.decode(json("""{"invoiceId":42,"currency":"EUR"}"""), storedVersion = 2) }
                .isInstanceOf(UnsupportedPayloadVersionException::class.java)
        }
    }

    @Nested
    inner class Configuration {
        @Test
        fun `constructor - upgrade from a version at or above the type's - throws IllegalArgumentException`() {
            assertThatThrownBy {
                TaskType.withJsonPayload<SendInvoice>(
                    "x",
                    version = 2,
                    payloadMigrators = mapOf(2 to addCurrency),
                )
            }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Nested
    inner class Execution {
        @Test
        fun `runPending - task of version 1 claimed by a version 2 handler - runs with the upgraded payload`() =
            runBlocking<Unit> {
                // Arrange
                val shared = InMemoryTaskStore(IdType.BIGINT)
                val v1Type = TaskType.withJsonPayload<SendInvoiceV1>("send-invoice", version = 1)
                val producer =
                    Pendenz.create {
                        store(shared)
                        register(v1Type) { _, _ -> }
                    }
                val consumed = CopyOnWriteArrayList<SendInvoice>()
                val v2Type =
                    TaskType.withJsonPayload<SendInvoice>(
                        "send-invoice",
                        version = 2,
                        payloadMigrators =
                            mapOf(1 to addCurrency),
                    )
                val consumer =
                    Pendenz.create {
                        store(shared)
                        register(v2Type) { _, p -> consumed += p }
                    }
                val id = producer.enqueue(v1Type, SendInvoiceV1(42))

                consumer.runPending()

                // Assert
                assertThat(consumed).containsExactly(SendInvoice(42, "EUR"))
                assertThat(consumer.find(id)!!.payloadVersion).isEqualTo(1)
            }

        @Test
        fun `runPending - task newer than the handler - FAILED at once without consulting the retry policy`() =
            runBlocking<Unit> {
                // Arrange
                val shared = InMemoryTaskStore(IdType.BIGINT)
                val v2Type = TaskType.withJsonPayload<SendInvoice>("send-invoice", version = 2)
                val producer =
                    Pendenz.create {
                        store(shared)
                        register(v2Type) { _, _ -> }
                    }
                val v1Type = TaskType.withJsonPayload<SendInvoice>("send-invoice", version = 1)
                val consumer =
                    Pendenz.create {
                        store(shared)
                        register(v1Type) { _, _ -> }
                    }
                val id = producer.enqueue(v2Type, SendInvoice(42, "EUR"))

                consumer.runPending()

                // Assert
                val record = consumer.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.FAILED)
                assertThat(record.attempts).isEqualTo(1)
                assertThat(record.lastError).contains("version 2")
            }
    }
}
