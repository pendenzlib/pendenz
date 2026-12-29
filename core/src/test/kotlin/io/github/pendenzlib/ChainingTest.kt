package io.github.pendenzlib

import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** Follow-up tasks in the outcome's transaction (ADR 0019), through the in-memory mode. */
class ChainingTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    @Serializable
    data class Reminder(
        val invoice: Int,
    )

    /** What the block of a follow-up may not set (ADR 0063). */
    enum class NotForAFollowUp(
        val attribute: String,
        val set: EnqueueOptions.Builder<Long>.() -> Unit,
    ) {
        ID("id", { id = 7L }),
        CREATED_BY("createdBy", { createdBy = "someone-else" }),
        CORRELATION_ID("correlationId", { correlationId = "another-chain" }),
    }

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val reminded = CopyOnWriteArrayList<Reminder>()
    private val events = CopyOnWriteArrayList<String>()
    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice", retryPolicy = NoRetryPolicy)
    private val remindType = TaskType.withJsonPayload<Reminder>("remind")

    @Nested
    inner class FollowUps {
        @Test
        fun `context enqueue - parent succeeds - the follow-up exists with the parent's id and inherited fields`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { ctx, invoice ->
                        ctx.enqueue(
                            remindType,
                            Reminder(invoice.number),
                        ) { runAt = clock.now.plus(Duration.ofDays(14)) }
                    }
                val parent =
                    pendenz.enqueue(sendInvoiceType, Invoice(42)) {
                        createdBy = "billing"
                        lane = "october"
                        priority = 3
                        correlationId = "inv-42"
                    }

                pendenz.runPending()

                // Assert
                val child = store.getTasks().single { it.type == "remind" }
                assertThat(child.parentId).isEqualTo(parent)
                assertThat(child.correlationId).isEqualTo("inv-42")
                assertThat(child.createdBy).isEqualTo("billing")
                assertThat(child.lane).isEqualTo("october")
                assertThat(child.priority).isEqualTo(3)
                assertThat(child.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(events).contains("enqueued remind #${child.id}")
            }

        @Test
        fun `context enqueue - own lane, priority and resource - the follow-up carries them instead of the parent's`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { ctx, invoice ->
                        ctx.enqueue(remindType, Reminder(invoice.number)) {
                            lane = "reminders"
                            priority = 7
                            resource = "mail-server"
                        }
                    }
                pendenz.enqueue(sendInvoiceType, Invoice(43)) {
                    lane = "october"
                    priority = 3
                }

                pendenz.runPending()

                // Assert
                val child = store.getTasks().single { it.type == "remind" }
                assertThat(child.lane).isEqualTo("reminders")
                assertThat(child.priority).isEqualTo(7)
                assertThat(child.resource).isEqualTo("mail-server")
            }

        @Test
        fun `context enqueue - the same idempotency key twice - one follow-up`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { ctx, invoice ->
                        repeat(
                            2,
                        ) {
                            ctx.enqueue(remindType, Reminder(invoice.number)) {
                                idempotencyKey = "remind-${invoice.number}"
                            }
                        }
                    }
                pendenz.enqueue(sendInvoiceType, Invoice(44))

                pendenz.runPending()

                assertThat(store.getTasks().filter { it.type == "remind" }).hasSize(1)
            }

        @Test
        fun `result handler - result rejected by the validator - the follow-ups it enqueued are dropped`() =
            runBlocking<Unit> {
                // Arrange
                val draftType = TaskType.withJsonPayload<Invoice>("draft", retryPolicy = NoRetryPolicy)
                val refused =
                    TaskResultConfig.forJson<Invoice, Reminder> {
                        _,
                        _,
                        ->
                        TaskResultVerdict.reject("not this one")
                    }
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(draftType, refused) { ctx, invoice ->
                            ctx.enqueue(remindType, Reminder(invoice.number))
                            Reminder(invoice.number)
                        }
                        register(remindType) { _, _ -> }
                    }
                val id = pendenz.enqueue(draftType, Invoice(45))

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.FAILED)
                assertThat(store.getTasks().filter { it.type == "remind" }).isEmpty()
            }

        @Test
        fun `context enqueue - handler throws afterwards - only the parent exists, FAILED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { ctx, invoice ->
                        ctx.enqueue(remindType, Reminder(invoice.number))
                        error("printer jam")
                    }
                val parent = pendenz.enqueue(sendInvoiceType, Invoice(42))

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(parent)!!.status).isEqualTo(TaskStatus.FAILED)
                assertThat(store.getTasks().map { it.type }).containsExactly("send-invoice")
            }

        @Test
        fun `runPending - handler enqueues a follow-up - the follow-up runs in the same call and sees its parent`() =
            runBlocking<Unit> {
                // Arrange
                val parents = CopyOnWriteArrayList<Long?>()
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(sendInvoiceType) { ctx, invoice -> ctx.enqueue(remindType, Reminder(invoice.number)) }
                        register(remindType) { ctx, r ->
                            reminded += r
                            parents += ctx.parentId
                        }
                    }
                val parent = pendenz.enqueue(sendInvoiceType, Invoice(7))

                val ran = pendenz.runPending()

                // Assert: runPending keeps going while something is due, so the follow-up ran in the same call
                assertThat(ran).isEqualTo(2)
                assertThat(reminded).containsExactly(Reminder(7))
                assertThat(parents).containsExactly(parent)
            }

        @Test
        fun `context enqueue - type that holds - the follow-up is ON_HOLD with the reason`() =
            runBlocking<Unit> {
                // Arrange
                val vettedType =
                    TaskType.withJsonPayload<Reminder>(
                        "vetted-remind",
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                    )
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(sendInvoiceType) { ctx, invoice -> ctx.enqueue(vettedType, Reminder(invoice.number)) }
                        register(vettedType) { _, _ -> }
                        listener(
                            object : TaskListener<Long> {
                                override fun onHeld(
                                    id: Long,
                                    taskType: String,
                                    reason: String,
                                ) {
                                    events += "held $taskType #$id: $reason"
                                }
                            },
                        )
                    }
                pendenz.enqueue(sendInvoiceType, Invoice(7)) { createdBy = "billing" }

                pendenz.runPending()

                // Assert
                val followUp = store.getTasks().single { it.type == "vetted-remind" }
                assertThat(followUp.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(followUp.statusReason).isEqualTo("second pair of eyes")
                assertThat(events).containsExactly("held vetted-remind #${followUp.id}: second pair of eyes")
            }

        @Test
        fun `context enqueue - unregistered type - the handler fails and nothing is enqueued`() =
            runBlocking<Unit> {
                // Arrange
                val strangerType = TaskType.withJsonPayload<Reminder>("stranger")
                val pendenz = pendenz { ctx, invoice -> ctx.enqueue(strangerType, Reminder(invoice.number)) }
                val parent = pendenz.enqueue(sendInvoiceType, Invoice(1))

                pendenz.runPending()

                // Assert
                val record = pendenz.find(parent)!!
                assertThat(record.status).isEqualTo(TaskStatus.FAILED)
                assertThat(record.lastError).contains("stranger")
                assertThat(store.getTasks().map { it.type }).containsExactly(sendInvoiceType.name)
            }

        @Test
        fun `context enqueue - lane of a cycle the parent is not in - the handler fails and nothing is enqueued`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz {
                        ctx,
                        invoice,
                        ->
                        ctx.enqueue(remindType, Reminder(invoice.number)) { lane = "cycle:99" }
                    }
                val parent = pendenz.enqueue(sendInvoiceType, Invoice(3))

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(parent)!!.status).isEqualTo(TaskStatus.FAILED)
                assertThat(store.getTasks().map { it.type }).containsExactly(sendInvoiceType.name)
            }

        @Test
        fun `context enqueue - another instance of a registered name - the handler fails and nothing is enqueued`() =
            runBlocking<Unit> {
                // Arrange
                val lookalikeType = TaskType.withJsonPayload<Reminder>("remind")
                val pendenz = pendenz { ctx, invoice -> ctx.enqueue(lookalikeType, Reminder(invoice.number)) }
                val parent = pendenz.enqueue(sendInvoiceType, Invoice(2))

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(parent)!!.status).isEqualTo(TaskStatus.FAILED)
                assertThat(store.getTasks().map { it.type }).containsExactly(sendInvoiceType.name)
            }

        @Test
        fun `context enqueue - no block - the follow-up has the lane and the priority of its parent`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { ctx, invoice -> ctx.enqueue(remindType, Reminder(invoice.number)) }
                pendenz.enqueue(sendInvoiceType, Invoice(42)) {
                    lane = "october"
                    priority = 3
                }

                pendenz.runPending()

                // Assert
                val child = store.getTasks().single { it.type == "remind" }
                assertThat(child.lane).isEqualTo("october")
                assertThat(child.priority).isEqualTo(3)
            }

        @Test
        fun `context enqueue - block sets the lane to null - the follow-up has no lane and keeps the priority`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz {
                        ctx,
                        invoice,
                        ->
                        ctx.enqueue(remindType, Reminder(invoice.number)) { lane = null }
                    }
                pendenz.enqueue(sendInvoiceType, Invoice(42)) {
                    lane = "october"
                    priority = 3
                }

                pendenz.runPending()

                // Assert
                val child = store.getTasks().single { it.type == "remind" }
                assertThat(child.lane).isNull()
                assertThat(child.priority).isEqualTo(3)
            }

        @ParameterizedTest
        @EnumSource(NotForAFollowUp::class)
        fun `context enqueue - block sets what a handler cannot set - the handler fails naming it, nothing enqueued`(
            case: NotForAFollowUp,
        ) = runBlocking<Unit> {
            // Arrange
            val pendenz = pendenz { ctx, invoice -> ctx.enqueue(remindType, Reminder(invoice.number), case.set) }
            val parent = pendenz.enqueue(sendInvoiceType, Invoice(5))

            pendenz.runPending()

            // Assert
            val record = pendenz.find(parent)!!
            assertThat(record.status).isEqualTo(TaskStatus.FAILED)
            assertThat(record.lastError).contains("a follow-up cannot set ${case.attribute}")
            assertThat(store.getTasks().map { it.type }).containsExactly(sendInvoiceType.name)
        }
    }

    private fun pendenz(handler: TaskHandler<Long, Invoice>): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            listener(
                object : TaskListener<Long> {
                    override fun onEnqueued(
                        id: Long,
                        taskType: String,
                    ) {
                        events += "enqueued $taskType #$id"
                    }
                },
            )
            register(sendInvoiceType, handler)
            register(remindType) { _, r -> reminded += r }
        }
}
