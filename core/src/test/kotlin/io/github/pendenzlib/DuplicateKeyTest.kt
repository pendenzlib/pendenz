package io.github.pendenzlib

import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.claim
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** What a repeat enqueue with a taken idempotency key does (ADR 0009, ADR 0044), through the in-memory mode. */
class DuplicateKeyTest {
    @Serializable
    data class Reindex(
        val product: String,
        val fields: List<String>,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val events = CopyOnWriteArrayList<String>()

    private val reindexType =
        TaskType.withJsonPayload<Reindex>(
            "reindex-product",
            resource = TaskResourceAssignment.fixed("search-index"),
            preview = { "reindex ${it.product}: ${it.fields}" },
            duplicateKeyAction = DuplicateKeyAction.REPLACE,
        )

    @Nested
    inner class Keep {
        @Test
        fun `enqueue - key taken, type keeps - the first payload and run time stay`() =
            runBlocking<Unit> {
                // Arrange
                val keptType = TaskType.withJsonPayload<Reindex>("reindex-product")
                val pendenz = pendenz { register(keptType) { _, _ -> } }
                val id = pendenz.enqueue(keptType, Reindex("P-42", listOf("price"))) { idempotencyKey = "P-42" }

                pendenz.enqueue(keptType, Reindex("P-42", listOf("title"))) {
                    runAt = later()
                    idempotencyKey = "P-42"
                }

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.payload["payload"].toString()).contains("price").doesNotContain("title")
                assertThat(task.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `enqueue - key taken by a task in its backoff, type keeps - payload, run time and attempts stay`() =
            runBlocking<Unit> {
                // Arrange
                val keptType = TaskType.withJsonPayload<Reindex>("reindex-product", retryPolicy = oneRetryAfterAMinute)
                val pendenz = pendenz { register(keptType) { _, _ -> error("index unreachable") } }
                val id = pendenz.enqueue(keptType, Reindex("P-42", listOf("price"))) { idempotencyKey = "P-42" }
                pendenz.runPending()
                val retryAt = pendenz.find(id)!!.runAt

                pendenz.enqueue(keptType, Reindex("P-42", listOf("title"))) {
                    runAt = later()
                    idempotencyKey = "P-42"
                }

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.payload["payload"].toString()).contains("price").doesNotContain("title")
                assertThat(task.runAt).isEqualTo(retryAt)
                assertThat(task.attempts).isEqualTo(1)
            }
    }

    @Nested
    inner class Replace {
        @Test
        fun `enqueue - key taken by a waiting task - returns its id and replaces payload, run time and preview`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(reindexType) { _, _ -> } }
                val id = pendenz.enqueue(reindexType, Reindex("P-42", listOf("price"))) { idempotencyKey = "P-42" }

                val repeat =
                    pendenz.enqueue(reindexType, Reindex("P-42", listOf("price", "title"))) {
                        runAt = later()
                        idempotencyKey = "P-42"
                    }

                // Assert
                val task = pendenz.find(id)!!
                assertThat(repeat).isEqualTo(id)
                assertThat(task.payload["payload"].toString()).contains("title")
                assertThat(task.runAt).isEqualTo(later())
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.preview).isEqualTo("reindex P-42: [price, title]")
                assertThat(task.resource).isEqualTo("search-index")
            }

        @Test
        fun `enqueue - repeated before the run time - the run time moves to the last call's`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(reindexType) { _, _ -> } }
                val id =
                    pendenz.enqueue(reindexType, Reindex("P-42", listOf("price"))) {
                        runAt = later()
                        idempotencyKey = "P-42"
                    }
                clock.advance(Duration.ofSeconds(20))

                pendenz.enqueue(reindexType, Reindex("P-42", listOf("price"))) {
                    runAt = later()
                    idempotencyKey = "P-42"
                }

                // Assert
                assertThat(pendenz.readTasks()).hasSize(1)
                assertThat(pendenz.find(id)!!.runAt).isEqualTo(later())
            }

        @Test
        fun `enqueue - key taken by a task in its backoff - payload and run time replaced, attempts and error kept`() =
            runBlocking<Unit> {
                // Arrange
                val retried = reindexType.toBuilder().retryPolicy(oneRetryAfterAMinute).build()
                val pendenz = pendenz { register(retried) { _, _ -> error("index unreachable") } }
                val id = pendenz.enqueue(retried, Reindex("P-42", listOf("price"))) { idempotencyKey = "P-42" }
                pendenz.runPending()

                pendenz.enqueue(retried, Reindex("P-42", listOf("title"))) {
                    runAt = later()
                    idempotencyKey = "P-42"
                }

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.payload["payload"].toString()).contains("title").doesNotContain("price")
                assertThat(task.runAt).isEqualTo(later())
                assertThat(task.attempts).isEqualTo(1)
                assertThat(task.lastError).contains("index unreachable")
            }

        @Test
        fun `enqueue - task replaced in its backoff fails again - FAILED, counted from the earlier attempt`() =
            runBlocking<Unit> {
                // Arrange
                val retried = reindexType.toBuilder().retryPolicy(oneRetryAfterAMinute).build()
                val pendenz = pendenz { register(retried) { _, _ -> error("index unreachable") } }
                val id = pendenz.enqueue(retried, Reindex("P-42", listOf("price"))) { idempotencyKey = "P-42" }
                pendenz.runPending()
                pendenz.enqueue(retried, Reindex("P-42", listOf("title"))) {
                    runAt = later()
                    idempotencyKey = "P-42"
                }
                clock.advance(Duration.ofSeconds(30))

                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.FAILED)
                assertThat(task.attempts).isEqualTo(2)
            }

        @Test
        fun `enqueue - key taken by a running task - the running task stays as it was`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(reindexType) { _, _ -> } }
                val id = pendenz.enqueue(reindexType, Reindex("P-42", listOf("price"))) { idempotencyKey = "P-42" }
                store.runInTransaction { store.claim(it, "worker-1", setOf("reindex-product"), 1, clock.now) }

                pendenz.enqueue(reindexType, Reindex("P-42", listOf("title"))) { idempotencyKey = "P-42" }

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.RUNNING)
                assertThat(task.payload["payload"].toString()).contains("price").doesNotContain("title")
            }

        @Test
        fun `enqueue - replacing - fires no second onEnqueued`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(reindexType) { _, _ -> } }
                pendenz.enqueue(reindexType, Reindex("P-42", listOf("price"))) { idempotencyKey = "P-42" }

                pendenz.enqueue(reindexType, Reindex("P-42", listOf("title"))) { idempotencyKey = "P-42" }

                assertThat(events).containsExactly("enqueued reindex-product")
            }

        @Test
        fun `enqueue - resumed task replaced - ON_HOLD again with the reason, with the event`() =
            runBlocking<Unit> {
                // Arrange
                val heldType =
                    TaskType.withJsonPayload<Reindex>(
                        "reindex-product",
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                        duplicateKeyAction = DuplicateKeyAction.REPLACE,
                    )
                val pendenz = pendenz { register(heldType) { _, _ -> } }
                val id = pendenz.enqueue(heldType, Reindex("P-42", listOf("price"))) { idempotencyKey = "P-42" }
                pendenz.resume(id, "ops@example.com")
                events.clear()

                pendenz.enqueue(heldType, Reindex("P-42", listOf("title"))) { idempotencyKey = "P-42" }

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(task.statusReason).isEqualTo("second pair of eyes")
                assertThat(task.resumedBy).isNull()
                assertThat(events).containsExactly("held reindex-product: second pair of eyes")
            }

        @Test
        fun `enqueue - restarted task with an error replaced by a held one - the reason beside the error`() =
            runBlocking<Unit> {
                // Arrange: the task failed, was restarted and waits with the error of its failure
                val guardedType =
                    TaskType.withJsonPayload<Reindex>(
                        "reindex-product",
                        holdOnEnqueueRule =
                            HoldOnEnqueueRule.of { _, payload ->
                                "price change".takeIf {
                                    "price" in
                                        payload!!.fields
                                }
                            },
                        duplicateKeyAction = DuplicateKeyAction.REPLACE,
                        retryPolicy = NoRetryPolicy,
                    )
                val pendenz = pendenz { register(guardedType) { _, _ -> error("index unreachable") } }
                val id = pendenz.enqueue(guardedType, Reindex("P-42", listOf("title"))) { idempotencyKey = "P-42" }
                pendenz.runPending()
                pendenz.restart(id)

                pendenz.enqueue(guardedType, Reindex("P-42", listOf("price"))) { idempotencyKey = "P-42" }

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(task.statusReason).isEqualTo("price change")
                assertThat(task.lastError).contains("index unreachable")
            }

        @Test
        fun `enqueue - resumed task replaced by one the rule does not hold - waits without a reason`() =
            runBlocking<Unit> {
                // Arrange
                val guardedType =
                    TaskType.withJsonPayload<Reindex>(
                        "reindex-product",
                        holdOnEnqueueRule =
                            HoldOnEnqueueRule.of { _, payload ->
                                "price change".takeIf {
                                    "price" in
                                        payload!!.fields
                                }
                            },
                        duplicateKeyAction = DuplicateKeyAction.REPLACE,
                    )
                val pendenz = pendenz { register(guardedType) { _, _ -> } }
                val id =
                    pendenz.enqueue(guardedType, Reindex("P-42", listOf("price"))) {
                        runAt = later()
                        idempotencyKey = "P-42"
                    }
                pendenz.resume(id, "ops@example.com")

                pendenz.enqueue(guardedType, Reindex("P-42", listOf("title"))) {
                    runAt = later()
                    idempotencyKey = "P-42"
                }

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.statusReason).isNull()
            }

        @Test
        fun `enqueue - key taken by a held task - the held task stays as it was`() =
            runBlocking<Unit> {
                // Arrange
                val heldType =
                    TaskType.withJsonPayload<Reindex>(
                        "reindex-product",
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                        duplicateKeyAction = DuplicateKeyAction.REPLACE,
                    )
                val pendenz = pendenz { register(heldType) { _, _ -> } }
                val id = pendenz.enqueue(heldType, Reindex("P-42", listOf("price"))) { idempotencyKey = "P-42" }
                events.clear()

                pendenz.enqueue(heldType, Reindex("P-42", listOf("title"))) { idempotencyKey = "P-42" }

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(task.payload["payload"].toString()).contains("price").doesNotContain("title")
                assertThat(events).isEmpty()
            }

        @Test
        fun `follow-up - key taken by a waiting task - the handler's follow-up replaces it`() =
            runBlocking<Unit> {
                // Arrange
                val importType = TaskType.withJsonPayload<Reindex>("import-product")
                val pendenz =
                    pendenz {
                        register(reindexType) { _, _ -> }
                        register(importType) { context, payload ->
                            context.enqueue(reindexType, payload) {
                                runAt = later()
                                idempotencyKey = payload.product
                            }
                        }
                    }
                val waiting =
                    pendenz.enqueue(reindexType, Reindex("P-42", listOf("price"))) {
                        runAt = later()
                        idempotencyKey = "P-42"
                    }
                pendenz.enqueue(importType, Reindex("P-42", listOf("stock")))

                pendenz.runPending()

                assertThat(pendenz.find(waiting)!!.payload["payload"].toString()).contains("stock")
            }

        @Test
        fun `follow-up - replaces a resumed task of a type that holds - ON_HOLD again, with the event`() =
            runBlocking<Unit> {
                // Arrange
                val heldType =
                    TaskType.withJsonPayload<Reindex>(
                        "reindex-product",
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                        duplicateKeyAction = DuplicateKeyAction.REPLACE,
                    )
                val importType = TaskType.withJsonPayload<Reindex>("import-product")
                val pendenz =
                    pendenz {
                        register(heldType) { _, _ -> }
                        register(importType) { context, payload ->
                            context.enqueue(heldType, payload) { idempotencyKey = payload.product }
                        }
                    }
                val waiting =
                    pendenz.enqueue(heldType, Reindex("P-42", listOf("price"))) {
                        runAt = later()
                        idempotencyKey = "P-42"
                    }
                pendenz.resume(waiting, "ops@example.com")
                pendenz.enqueue(importType, Reindex("P-42", listOf("stock")))
                events.clear()

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(waiting)!!.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(events).containsExactly("held reindex-product: second pair of eyes")
            }
    }

    private val oneRetryAfterAMinute =
        ExponentialBackoffRetryPolicy(maxAttempts = 2, initialDelay = Duration.ofMinutes(1), jitter = 0.0)

    private fun later() = clock.now.plusSeconds(30)

    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            listener(
                object : TaskListener<Long> {
                    override fun onEnqueued(
                        id: Long,
                        taskType: String,
                    ) {
                        events += "enqueued $taskType"
                    }

                    override fun onHeld(
                        id: Long,
                        taskType: String,
                        reason: String,
                    ) {
                        events += "held $taskType: $reason"
                    }
                },
            )
            configure()
        }
}
