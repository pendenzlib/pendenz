package io.github.pendenzlib

import io.github.pendenzlib.listener.CallerContextProvider
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** Many tasks in one call (ADR 0046), through the in-memory mode. */
class EnqueueAllTest {
    @Serializable
    data class Order(
        val number: String,
    )

    @Serializable
    data class Refund(
        val order: String,
        val amount: Int,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val events = CopyOnWriteArrayList<String>()
    private val importOrderType = TaskType.withJsonPayload<Order>("import-order")
    private val refundType =
        TaskType.withJsonPayload<Refund>(
            "refund",
            holdOnEnqueueRule =
                HoldOnEnqueueRule.of {
                    _,
                    refundType,
                    ->
                    "more than 1000".takeIf { refundType!!.amount > 1000 }
                },
        )
    private val unregisteredType = TaskType.withJsonPayload<Order>("archive-order")

    @Nested
    inner class EnqueueAll {
        @Test
        fun `enqueueAll - two types with their own options - stores each request's values, ids in list order`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val later = clock.now.plus(Duration.ofHours(1))
                val requests =
                    listOf<EnqueueRequest<Long, *>>(
                        EnqueueRequest(
                            importOrderType,
                            Order("A-1001"),
                            EnqueueOptions(idempotencyKey = "A-1001"),
                        ),
                        EnqueueRequest(
                            refundType,
                            Refund("A-1001", 40),
                            EnqueueOptions(runAt = later, lane = "tenant-7", priority = 3),
                        ),
                        EnqueueRequest(
                            importOrderType,
                            Order("A-1002"),
                            EnqueueOptions(resource = "erp", correlationId = "import-12"),
                        ),
                    )

                val ids = pendenz.enqueueAll(requests, createdBy = "import-job")

                // Assert
                val tasks = ids.map { pendenz.find(it)!! }
                assertThat(tasks.map { it.type }).containsExactly("import-order", "refund", "import-order")
                assertThat(tasks.map { it.createdBy }).containsOnly("import-job")
                assertThat(tasks[0].idempotencyKey).isEqualTo("A-1001")
                assertThat(tasks[1].status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(tasks[1].runAt).isEqualTo(later)
                assertThat(tasks[1].lane).isEqualTo("tenant-7")
                assertThat(tasks[1].priority).isEqualTo(3)
                assertThat(tasks[2].resource).isEqualTo("erp")
                assertThat(tasks[2].correlationId).isEqualTo("import-12")
            }

        @Test
        fun `enqueueAll - key taken by an earlier enqueue - returns the existing id and keeps its payload`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val existing = pendenz.enqueue(importOrderType, Order("A-1001")) { idempotencyKey = "A-1001" }

                val ids =
                    pendenz.enqueueAll(
                        listOf(
                            EnqueueRequest(
                                importOrderType,
                                Order("A-1001 corrected"),
                                EnqueueOptions(idempotencyKey = "A-1001"),
                            ),
                            EnqueueRequest(
                                importOrderType,
                                Order("A-1002"),
                                EnqueueOptions(idempotencyKey = "A-1002"),
                            ),
                        ),
                    )

                // Assert
                assertThat(ids[0]).isEqualTo(existing)
                assertThat(ids[1]).isNotEqualTo(existing)
                assertThat(pendenz.find(existing)!!.payload["payload"].toString()).doesNotContain("corrected")
            }

        @Test
        fun `enqueueAll - creator and correlation omitted - both taken from the caller defaults`() =
            runBlocking<Unit> {
                // Arrange
                val defaults =
                    object : CallerContextProvider {
                        override fun resolveActor() = "ada@example.com"

                        override fun resolveCorrelationId() = "trace-4bf92f35"
                    }
                val pendenz = pendenz(defaults = defaults)

                val ids = pendenz.enqueueAll(listOf(EnqueueRequest(importOrderType, Order("A-1001"))))

                // Assert
                val task = pendenz.find(ids.single())!!
                assertThat(task.createdBy).isEqualTo("ada@example.com")
                assertThat(task.correlationId).isEqualTo("trace-4bf92f35")
            }

        @Test
        fun `enqueueAll - empty list - returns an empty list and stores nothing`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val ids = pendenz.enqueueAll(emptyList())

                // Assert
                assertThat(ids).isEmpty()
                assertThat(store.getTasks()).isEmpty()
            }
    }

    @Nested
    inner class OptionsOfARequest {
        @Test
        fun `enqueueAll - id and creator in the options of a request - the task has both`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val request =
                    EnqueueRequest(importOrderType, Order("A-1001"), EnqueueOptions(id = 4711L, createdBy = "shop"))

                val ids = pendenz.enqueueAll(listOf(request))

                // Assert
                assertThat(ids).containsExactly(4711L)
                assertThat(pendenz.find(4711L)!!.createdBy).isEqualTo("shop")
            }

        @Test
        fun `enqueueAll - creator for the call, one request with its own - each task has the creator that applies`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val requests =
                    listOf<EnqueueRequest<Long, *>>(
                        EnqueueRequest(importOrderType, Order("A-1001")),
                        EnqueueRequest(importOrderType, Order("A-1002"), EnqueueOptions(createdBy = "shop")),
                    )

                val ids = pendenz.enqueueAll(requests, createdBy = "import-job")

                assertThat(ids.map { pendenz.find(it)!!.createdBy }).containsExactly("import-job", "shop")
            }

        @Test
        fun `enqueueAll - no creator in request or call - the task has the actor of the caller defaults`() =
            runBlocking<Unit> {
                // Arrange
                val clerk =
                    object : CallerContextProvider {
                        override fun resolveActor() = "signed-in-clerk"
                    }
                val pendenz = pendenz(clerk)
                val requests =
                    listOf<EnqueueRequest<Long, *>>(
                        EnqueueRequest(importOrderType, Order("A-1001")),
                        EnqueueRequest(importOrderType, Order("A-1002"), EnqueueOptions(createdBy = "shop")),
                    )

                val ids = pendenz.enqueueAll(requests)

                assertThat(ids.map { pendenz.find(it)!!.createdBy }).containsExactly("signed-in-clerk", "shop")
            }
    }

    @Nested
    inner class Checks {
        @Test
        fun `enqueueAll - last request of an unregistered type - throws IllegalArgumentException, stores nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val requests =
                    listOf<EnqueueRequest<Long, *>>(
                        EnqueueRequest(importOrderType, Order("A-1001")),
                        EnqueueRequest(unregisteredType, Order("A-1001")),
                    )

                val attempt = ThrowingCallable { runBlocking { pendenz.enqueueAll(requests) } }

                // Assert
                assertThatThrownBy(attempt)
                    .isInstanceOf(IllegalArgumentException::class.java)
                    .hasMessageContaining("archive-order")
                assertThat(store.getTasks()).isEmpty()
            }

        @ParameterizedTest
        @ValueSource(strings = ["schedule:nightly", "recurrence:invoice-run", "successor:invoice-run"])
        fun `enqueueAll - creator the queue reserves, for the call or a request - throws, stores nothing`(
            creator: String,
        ) {
            // Arrange
            val pendenz = pendenz()
            val plain = EnqueueRequest<Long, Order>(importOrderType, Order("A-1001"))
            val named =
                EnqueueRequest<Long, Order>(importOrderType, Order("A-1002"), EnqueueOptions(createdBy = creator))

            // Act
            val refusals =
                listOf(
                    runCatching { runBlocking { pendenz.enqueueAll(listOf(plain), createdBy = creator) } },
                    runCatching { runBlocking { pendenz.enqueueAll(listOf(plain, named)) } },
                ).map { it.exceptionOrNull() }

            // Assert
            assertThat(refusals).allSatisfy {
                assertThat(it).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining(creator)
            }
            assertThat(store.getTasks()).isEmpty()
        }

        @Test
        fun `enqueueAll - idempotency key with the schedule prefix - throws IllegalArgumentException`() {
            // Arrange
            val pendenz = pendenz()
            val options = EnqueueOptions<Long>(idempotencyKey = "schedule:nightly:1")
            val requests = listOf(EnqueueRequest(importOrderType, Order("A-1001"), options))

            val attempt = ThrowingCallable { runBlocking { pendenz.enqueueAll(requests) } }

            assertThatThrownBy(attempt)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("idempotencyKey")
        }

        @Test
        fun `enqueueAll - request in a cycle's lane - throws IllegalArgumentException, stores nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val requests =
                    listOf<EnqueueRequest<Long, *>>(
                        EnqueueRequest(importOrderType, Order("A-1001")),
                        EnqueueRequest(
                            importOrderType,
                            Order("A-1002"),
                            EnqueueOptions(lane = "cycle:7"),
                        ),
                    )

                val attempt = ThrowingCallable { runBlocking { pendenz.enqueueAll(requests) } }

                // Assert
                assertThatThrownBy(
                    attempt,
                ).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("cycle")
                assertThat(store.getTasks()).isEmpty()
            }
    }

    @Nested
    inner class Listener {
        @Test
        fun `enqueueAll - one key taken, one refund over the limit - hears of the new row and its hold only`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val existing = pendenz.enqueue(importOrderType, Order("A-1001")) { idempotencyKey = "A-1001" }
                events.clear()

                val ids =
                    pendenz.enqueueAll(
                        listOf(
                            EnqueueRequest(
                                importOrderType,
                                Order("A-1001"),
                                EnqueueOptions(idempotencyKey = "A-1001"),
                            ),
                            EnqueueRequest(refundType, Refund("A-1001", 4000)),
                        ),
                    )

                // Assert
                assertThat(ids[0]).isEqualTo(existing)
                assertThat(events).containsExactly("enqueued ${ids[1]} refund", "held ${ids[1]} refund: more than 1000")
            }

        @Test
        fun `enqueueAll - key of a stored refund, the new one over the limit - keeps the stored one, hears nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.enqueue(refundType, Refund("A-1001", 40)) { idempotencyKey = "A-1001" }
                events.clear()

                pendenz.enqueueAll(listOf(refund(refundType, amount = 4000)))

                assertThat(events).isEmpty()
            }

        @Test
        fun `enqueueAll - waiting refund replaced by one over the limit - hears of the hold alone`() =
            runBlocking<Unit> {
                // Arrange
                val replacingType = refundType.toBuilder().duplicateKeyAction(DuplicateKeyAction.REPLACE).build()
                val pendenz = pendenz(refunds = replacingType)
                val id = pendenz.enqueue(replacingType, Refund("A-1001", 40)) { idempotencyKey = "A-1001" }
                events.clear()

                pendenz.enqueueAll(listOf(refund(replacingType, amount = 4000)))

                assertThat(events).containsExactly("held $id refund: more than 1000")
            }

        private fun refund(
            type: TaskType<Refund>,
            amount: Int,
        ) = EnqueueRequest<Long, Refund>(type, Refund("A-1001", amount), EnqueueOptions(idempotencyKey = "A-1001"))
    }

    private fun pendenz(
        defaults: CallerContextProvider = CallerContextProvider.NONE,
        refunds: TaskType<Refund> = refundType,
    ): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            callerContextProvider(defaults)
            listener(
                object : TaskListener<Long> {
                    override fun onEnqueued(
                        id: Long,
                        taskType: String,
                    ) {
                        events += "enqueued $id $taskType"
                    }

                    override fun onHeld(
                        id: Long,
                        taskType: String,
                        reason: String,
                    ) {
                        events += "held $id $taskType: $reason"
                    }
                },
            )
            register(importOrderType) { _, _ -> }
            register(refunds) { _, _ -> }
        }
}
