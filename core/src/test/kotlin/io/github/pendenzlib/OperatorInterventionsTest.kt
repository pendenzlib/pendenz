package io.github.pendenzlib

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
import java.util.concurrent.atomic.AtomicBoolean

/** What an operator does to a single task through the API, in the in-memory mode. */
class OperatorInterventionsTest {
    @Serializable
    data class Greeting(
        val name: String,
    )

    private val greetType = TaskType.withJsonPayload<Greeting>("greet", retryPolicy = NoRetryPolicy)

    @Test
    fun `operator action - id of no task - returns false for each action`() =
        runBlocking<Unit> {
            // Arrange
            val pendenz = pendenz()
            val unknown = 999_999L

            // Act
            val changed =
                listOf(
                    pendenz.resume(unknown, actor = "ops"),
                    pendenz.restart(unknown),
                    pendenz.complete(unknown),
                    pendenz.hold(unknown, "address unknown"),
                    pendenz.cancel(unknown),
                )

            // Assert
            assertThat(changed).containsOnly(false)
        }

    @Nested
    inner class Restart {
        @Test
        fun `restart - PENDING task - returns false, it is not finished`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(greetType, Greeting("Ada"))

                val restarted = pendenz.restart(id)

                assertThat(restarted).isFalse()
            }

        @Test
        fun `restart - cancelled task planned three weeks ahead - PENDING, due now and run`() =
            runBlocking<Unit> {
                // Arrange
                val clock = MutableClock()
                val pendenz = pendenz(clock)
                val id = pendenz.enqueue(greetType, Greeting("Ada")) { runAt = clock.now.plus(Duration.ofDays(21)) }
                pendenz.cancel(id, reason = "wrong address")

                pendenz.restart(id)

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.PENDING)
                assertThat(task.runAt).isEqualTo(clock.now)
                assertThat(pendenz.runPending()).isEqualTo(1)
            }
    }

    @Nested
    inner class RestartOfFinishedTasks {
        @Test
        fun `restart - SUCCEEDED task - PENDING, and its handler runs a second time`() =
            runBlocking<Unit> {
                // Arrange
                val greeted = CopyOnWriteArrayList<String>()
                val pendenz = pendenz { _, greeting -> greeted += greeting.name }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                pendenz.runPending()

                val restarted = pendenz.restart(id)

                // Assert
                assertThat(restarted).isTrue()
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.PENDING)
                assertThat(task.finishedAt).isNull()
                assertThat(pendenz.runPending()).isEqualTo(1)
                assertThat(greeted).containsExactly("Ada", "Ada")
            }

        @Test
        fun `restart - FAILED task whose cause is repaired - PENDING with its attempts kept, then SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val printerJammed = AtomicBoolean(true)
                val pendenz = pendenz { _, _ -> check(!printerJammed.get()) { "printer jam" } }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                pendenz.runPending()
                printerJammed.set(false)

                val restarted = pendenz.restart(id)

                // Assert
                assertThat(restarted).isTrue()
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.PENDING)
                assertThat(task.attempts).isEqualTo(1)
                pendenz.runPending()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `restart - CANCELLED task that never ran - PENDING, and it runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                pendenz.cancel(id, actor = "ops@example.com")

                val restarted = pendenz.restart(id)

                // Assert
                assertThat(restarted).isTrue()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
                pendenz.runPending()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `restart - task cancelled while its worker holds the lock - false until the lock is cleared`() =
            runBlocking<Unit> {
                // Arrange: worker w1 claimed the task and vanished; an operator cancelled it meanwhile
                val clock = MutableClock()
                val store = InMemoryTaskStore(IdType.BIGINT)
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(greetType) { _, _ -> }
                    }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, clock.now) }
                pendenz.cancel(id)

                // Act
                val whileLocked = pendenz.restart(id)
                clock.advance(WorkerOptions.DEFAULT_LOCK_TIMEOUT.plusSeconds(1))
                pendenz.runMaintenance()
                val afterwards = pendenz.restart(id)

                // Assert
                assertThat(whileLocked).isFalse()
                assertThat(afterwards).isTrue()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `restart - held task that was cancelled - PENDING and run without a resume`() =
            runBlocking<Unit> {
                // Arrange
                val vettedType =
                    TaskType.withJsonPayload<Greeting>(
                        "vetted",
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                    )
                val greeted = CopyOnWriteArrayList<String>()
                val pendenz =
                    Pendenz.create {
                        inMemory()
                        register(vettedType) { _, greeting -> greeted += greeting.name }
                    }
                val id = pendenz.enqueue(vettedType, Greeting("Ada")) { createdBy = "ada" }
                pendenz.cancel(id, actor = "bob", reason = "not this month")

                val restarted = pendenz.restart(id, actor = "ops@example.com")

                // Assert
                assertThat(restarted).isTrue()
                pendenz.runPending()
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(task.resumedBy).isNull()
                assertThat(greeted).containsExactly("Ada")
            }

        @Test
        fun `restart - succeeded task whose handler enqueues follow-ups - the keyed one once, the other twice`() =
            runBlocking<Unit> {
                // Arrange
                val remindType = TaskType.withJsonPayload<Greeting>("remind")
                val pendenz =
                    Pendenz.create {
                        inMemory()
                        register(remindType) { _, _ -> }
                        register(greetType) { context, greeting ->
                            context.enqueue(remindType, greeting) { idempotencyKey = "remind-${greeting.name}" }
                            context.enqueue(remindType, greeting)
                        }
                    }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                pendenz.runPending()

                // Act
                pendenz.restart(id)
                pendenz.runPending()

                // Assert
                val reminders = pendenz.readTasks(TaskQuery(types = setOf("remind")))
                assertThat(reminders.count { it.idempotencyKey == "remind-Ada" }).isEqualTo(1)
                assertThat(reminders.count { it.idempotencyKey == null }).isEqualTo(2)
            }
    }

    @Nested
    inner class Complete {
        @Test
        fun `complete - FAILED task - SUCCEEDED without running`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> error("printer jam") }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                pendenz.runPending()

                val completed = pendenz.complete(id)

                // Assert
                assertThat(completed).isTrue()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }
    }

    @Nested
    inner class HoldByAnOperator {
        @Test
        fun `hold - PENDING task with a reason - ON_HOLD with the reason`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(greetType, Greeting("Ada"))

                val held = pendenz.hold(id, reason = "ticket #123")

                // Assert
                assertThat(held).isTrue()
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo("ticket #123")
            }
    }

    @Nested
    inner class FinishedTasks {
        @Test
        fun `hold - FAILED task - returns false and the task stays FAILED with its error`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> error("printer jam") }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                pendenz.runPending()
                val failed = pendenz.find(id)!!

                val held = pendenz.hold(id, reason = "ticket #123")

                // Assert
                assertThat(held).isFalse()
                assertThat(pendenz.find(id)).usingRecursiveComparison().isEqualTo(failed)
            }

        @Test
        fun `cancel - FAILED task - returns false and the task stays FAILED with its error`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> error("printer jam") }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                pendenz.runPending()
                val failed = pendenz.find(id)!!

                val cancelled = pendenz.cancel(id, actor = "ops@example.com")

                // Assert
                assertThat(cancelled).isFalse()
                assertThat(pendenz.find(id)).usingRecursiveComparison().isEqualTo(failed)
            }
    }

    @Nested
    inner class Cancel {
        @Test
        fun `runMaintenance - task cancelled while running, its worker died - the expired lock is cleared`() =
            runBlocking<Unit> {
                // Arrange: worker w1 claimed the task and vanished; an operator cancelled it meanwhile
                val clock = MutableClock()
                val store = InMemoryTaskStore(IdType.BIGINT)
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(greetType) { _, _ -> }
                    }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, clock.now) }
                pendenz.cancel(id)
                clock.advance(WorkerOptions.DEFAULT_LOCK_TIMEOUT.plusSeconds(1))

                // Act
                pendenz.runMaintenance()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(task.lockedBy).isNull()
                assertThat(task.lockedUntil).isNull()
            }
    }

    private fun pendenz(handler: TaskHandler<Long, Greeting> = TaskHandler { _, _ -> }): Pendenz<Long> =
        Pendenz.create {
            inMemory()
            register(greetType, handler)
        }

    private fun pendenz(clock: MutableClock): Pendenz<Long> =
        Pendenz.create {
            inMemory()
            clock(clock)
            register(greetType) { _, _ -> }
        }
}
