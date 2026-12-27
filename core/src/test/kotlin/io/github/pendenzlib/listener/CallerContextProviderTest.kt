package io.github.pendenzlib.listener

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskHandler
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.cycle.CycleEvent
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Identity and correlation from the caller's environment (ADR 0036), through the in-memory mode. */
class CallerContextProviderTest {
    @Serializable
    data class Order(
        val number: String,
    )

    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val placeType = TaskType.withJsonPayload<Order>("place-order", retryPolicy = NoRetryPolicy)
    private val confirmType = TaskType.withJsonPayload<Order>("confirm-order", retryPolicy = NoRetryPolicy)
    private val moves = CopyOnWriteArrayList<String>()

    /** What a request filter would have put on the thread: the signed-in user and the trace id. */
    private val request =
        object : CallerContextProvider {
            override fun resolveActor() = "ada@example.com"

            override fun resolveCorrelationId() = "trace-4bf92f35"
        }

    @Nested
    inner class Enqueue {
        @Test
        fun `enqueue - creator and correlation omitted - both taken from the defaults`() =
            runBlocking<Unit> {
                val pendenz = pendenz(request)

                val id = pendenz.enqueue(placeType, Order("A-1001"))

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.createdBy).isEqualTo("ada@example.com")
                assertThat(task.correlationId).isEqualTo("trace-4bf92f35")
            }

        @Test
        fun `enqueue - creator and correlation given - the given values are kept`() =
            runBlocking<Unit> {
                val pendenz = pendenz(request)

                val id =
                    pendenz.enqueue(placeType, Order("A-1001")) {
                        createdBy = "import-job"
                        correlationId = "batch-7"
                    }

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.createdBy).isEqualTo("import-job")
                assertThat(task.correlationId).isEqualTo("batch-7")
            }

        @Test
        fun `enqueue - defaults return null - creator and correlation stay null`() =
            runBlocking<Unit> {
                val pendenz = pendenz(object : CallerContextProvider {})

                val id = pendenz.enqueue(placeType, Order("A-1001"))

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.createdBy).isNull()
                assertThat(task.correlationId).isNull()
            }

        @Test
        fun `enqueue - the defaults throw - the exception reaches the caller, no row is stored`() =
            runBlocking<Unit> {
                // Arrange
                val noUser =
                    object : CallerContextProvider {
                        override fun resolveActor(): String = error("no user signed in")
                    }
                val pendenz = pendenz(noUser)

                val attempt = ThrowingCallable { runBlocking { pendenz.enqueue(placeType, Order("A-1001")) } }

                // Assert
                assertThatThrownBy(
                    attempt,
                ).isInstanceOf(IllegalStateException::class.java).hasMessage("no user signed in")
                assertThat(pendenz.readTasks()).isEmpty()
            }

        @Test
        fun `enqueue - follow-up from a handler - keeps its parent's creator and correlation, not the defaults`() =
            runBlocking<Unit> {
                // Arrange
                val later =
                    object : CallerContextProvider {
                        override fun resolveActor() = "worker-thread-user"

                        override fun resolveCorrelationId() = "worker-thread-trace"
                    }
                val pendenz =
                    pendenz(later) { context, order -> context.enqueue(confirmType, order) }
                pendenz.enqueue(placeType, Order("A-1001")) {
                    createdBy = "ada@example.com"
                    correlationId = "trace-4bf92f35"
                }

                pendenz.runPending()

                // Assert
                val followUp = pendenz.readTasks(TaskQuery(types = setOf("confirm-order"))).single()
                assertThat(followUp.createdBy).isEqualTo("ada@example.com")
                assertThat(followUp.correlationId).isEqualTo("trace-4bf92f35")
            }
    }

    @Nested
    inner class StartCycle {
        @Test
        fun `start - creator and correlation omitted - the cycle and its tasks carry the defaults`() =
            runBlocking<Unit> {
                val pendenz = pendenz(request)

                val cycle =
                    pendenz.cycles.start(
                        placeType,
                        CycleTaskDefinition.of(listOf(Order("A-1001"), Order("A-1002"))),
                    )

                // Assert
                assertThat(pendenz.cycles.find(cycle)!!.createdBy).isEqualTo("ada@example.com")
                assertThat(pendenz.readTasks()).allSatisfy {
                    assertThat(it.createdBy).isEqualTo("ada@example.com")
                    assertThat(it.correlationId).isEqualTo("trace-4bf92f35")
                }
            }
    }

    @Nested
    inner class OperatorMoves {
        @Test
        fun `cancel - actor omitted - the move names the default actor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz(request)
                val id = pendenz.enqueue(placeType, Order("A-1001")) { createdBy = "shop" }

                pendenz.cancel(id)

                assertThat(moves).containsExactly("CANCEL by ada@example.com")
            }

        @Test
        fun `cancel - actor given - the move names the given actor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz(request)
                val id = pendenz.enqueue(placeType, Order("A-1001")) { createdBy = "shop" }

                pendenz.cancel(id, actor = "ops-oncall")

                assertThat(moves).containsExactly("CANCEL by ops-oncall")
            }

        @Test
        fun `cancel - one text by position - the text is the reason, the move names the default actor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz(request)
                val id = pendenz.enqueue(placeType, Order("A-1001")) { createdBy = "shop" }

                pendenz.cancel(id, "customer withdrew")

                // Assert
                assertThat(pendenz.find(id)!!.statusReason).isEqualTo("customer withdrew")
                assertThat(moves).containsExactly("CANCEL by ada@example.com")
            }

        @Test
        fun `cancel - two texts by position - the first is the reason, the second the actor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz(request)
                val id = pendenz.enqueue(placeType, Order("A-1001")) { createdBy = "shop" }

                pendenz.cancel(id, "customer withdrew", "ops-oncall")

                // Assert
                assertThat(pendenz.find(id)!!.statusReason).isEqualTo("customer withdrew")
                assertThat(moves).containsExactly("CANCEL by ops-oncall")
            }

        @Test
        fun `pause - actor omitted - the cycle move names the default actor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz(request)
                val cycle = pendenz.cycles.start(placeType, CycleTaskDefinition.of(listOf(Order("A-1001"))))

                pendenz.cycles.pause(cycle)

                assertThat(moves).containsExactly("PAUSE_CYCLE by ada@example.com")
            }
    }

    @Test
    fun `callerContextProvider - set twice on the builder - throws IllegalArgumentException`() {
        val builder = Pendenz.builder(TaskTable()).inMemory().callerContextProvider(request)

        val attempt = ThrowingCallable { builder.callerContextProvider(request) }

        assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("twice")
    }

    private fun pendenz(
        defaults: CallerContextProvider,
        handler: TaskHandler<Long, Order> = TaskHandler { _, _ -> },
    ): Pendenz<Long> =
        Pendenz.create {
            store(store)
            callerContextProvider(defaults)
            listener(MoveRecorder())
            register(placeType, handler)
            register(confirmType) { _, _ -> }
        }

    private inner class MoveRecorder : TaskListener<Long> {
        override fun onOperatorMove(move: OperatorMove<Long>) {
            moves += "${move.operation} by ${move.actor}"
        }

        override fun onCycleMoved(event: CycleEvent<Long>) {
            moves += "${event.operation} by ${event.actor}"
        }
    }
}
