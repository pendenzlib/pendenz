package io.github.pendenzlib

import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** The execution timeout of a task type as data (ADR 0060), on the in-memory store. */
class ExecutionTimeoutTest {
    @Serializable
    data class Orders(
        val partner: String,
    )

    private val tenSeconds = Duration.ofSeconds(10)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @AfterEach
    fun stopWorkers() = runBlocking<Unit> { workers.forEach { it.cancelAndJoin() } }

    private fun importOrders(inCode: Duration? = null): TaskType<Orders> =
        TaskType.withJsonPayload<Orders>("import-orders", retryPolicy = NoRetryPolicy, executionTimeout = inCode)

    private fun queue(
        type: TaskType<Orders>,
        handler: TaskHandler<Long, Orders>,
    ): Pendenz<Long> =
        Pendenz.create {
            inMemory()
            register(type, handler)
        }

    private fun startWorker(pendenz: Pendenz<Long>) {
        val options = WorkerOptions(pollInterval = 20.ms, heartbeatInterval = 50.ms, lockTimeout = tenSeconds)
        workers += pendenz.startWorker(scope, options)
    }

    private fun awaitStatus(
        pendenz: Pendenz<Long>,
        id: Long,
        status: TaskStatus,
    ): TaskRecord<Long> {
        await atMost tenSeconds untilAsserted {
            assertThat(runBlocking { pendenz.find(id) }!!.status).isEqualTo(status)
        }
        return runBlocking { pendenz.find(id) }!!
    }

    @Nested
    inner class WhichTimeoutApplies {
        @Test
        fun `runPending - 50 ms in the table, ten seconds on the type - the run fails with the timeout`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders(inCode = tenSeconds)
                val pendenz = queue(type) { _, _ -> delay(5_000) }
                pendenz.setExecutionTimeout(type, 50.ms)
                val id = pendenz.enqueue(type, Orders("Nordwind"))

                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.FAILED)
                assertThat(task.lastError).contains("Timed out")
            }

        @Test
        fun `runPending - ten seconds in the table, 50 ms on the type - the run of 200 ms ends SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders(inCode = 50.ms)
                val pendenz = queue(type) { _, _ -> delay(200) }
                pendenz.setExecutionTimeout(type, tenSeconds)
                val id = pendenz.enqueue(type, Orders("Nordwind"))

                pendenz.runPending()

                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `runPending - ten seconds in the table, 50 ms on the worker - the run of 200 ms ends SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders()
                val pendenz = queue(type) { _, _ -> delay(200) }
                pendenz.setExecutionTimeout(type, tenSeconds)
                val id = pendenz.enqueue(type, Orders("Nordwind"))

                pendenz.runPending(WorkerOptions(executionTimeout = 50.ms))

                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `runPending - no row, 50 ms on the type - the run fails with the type's timeout`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders(inCode = 50.ms)
                val pendenz = queue(type) { _, _ -> delay(5_000) }
                val id = pendenz.enqueue(type, Orders("Nordwind"))

                pendenz.runPending()

                assertThat(pendenz.find(id)!!.lastError).contains("Timed out")
            }

        @Test
        fun `runPending - no row and no timeout on the type - the run fails with the worker's timeout`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders()
                val pendenz = queue(type) { _, _ -> delay(5_000) }
                val id = pendenz.enqueue(type, Orders("Nordwind"))

                pendenz.runPending(WorkerOptions(executionTimeout = 50.ms))

                assertThat(pendenz.find(id)!!.lastError).contains("Timed out")
            }

        @Test
        fun `runPending - row removed again - the run fails with the type's timeout`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders(inCode = 50.ms)
                val pendenz = queue(type) { _, _ -> delay(5_000) }
                pendenz.setExecutionTimeout(type, tenSeconds)
                pendenz.removeExecutionTimeout(type.name)
                val id = pendenz.enqueue(type, Orders("Nordwind"))

                pendenz.runPending()

                assertThat(pendenz.find(id)!!.lastError).contains("Timed out")
            }

        @Test
        fun `runPending - another queue on the store has 50 ms for its type - this queue's run ends SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val store = InMemoryTaskStore(IdType.BIGINT)
                val type = importOrders()
                val exportOrdersType = TaskType.withJsonPayload<Orders>("export-orders")
                val pendenz =
                    Pendenz.create {
                        store(store)
                        register(type) { _, _ -> delay(200) }
                    }
                val other =
                    Pendenz.create {
                        store(store)
                        register(exportOrdersType) { _, _ -> }
                    }
                other.setExecutionTimeout(exportOrdersType, 50.ms)
                val id = pendenz.enqueue(type, Orders("Nordwind"))

                pendenz.runPending()

                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `handler - 45 minutes in the table, 30 on the type - deadline is the run's start plus 45 minutes`() =
            runBlocking<Unit> {
                // Arrange
                val start = Instant.parse("2026-12-12T09:00:00Z")
                val deadlines = CopyOnWriteArrayList<Instant?>()
                val type = importOrders(inCode = Duration.ofMinutes(30))
                val pendenz =
                    Pendenz.create {
                        inMemory()
                        clock(MutableClock(start))
                        register(type) { ctx, _ -> deadlines += ctx.deadline }
                    }
                pendenz.setExecutionTimeout(type, Duration.ofMinutes(45))
                pendenz.enqueue(type, Orders("Nordwind"))

                pendenz.runPending()

                assertThat(deadlines).containsExactly(start.plus(Duration.ofMinutes(45)))
            }
    }

    @Nested
    inner class RunningWorker {
        @Test
        fun `setExecutionTimeout - 50 ms while a task of the type runs - that run of 300 ms ends SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val started = CompletableDeferred<Unit>()
                val type = importOrders()
                val pendenz =
                    queue(type) { _, _ ->
                        started.complete(Unit)
                        delay(300)
                    }
                pendenz.setExecutionTimeout(type, tenSeconds)
                val id = pendenz.enqueue(type, Orders("Nordwind"))
                startWorker(pendenz)
                started.await()

                // Act
                pendenz.setExecutionTimeout(type, 50.ms)

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `enqueue - timeout shortened to 50 ms after the worker ran a task - the next task fails with it`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders()
                val pendenz = queue(type) { _, _ -> delay(300) }
                pendenz.setExecutionTimeout(type, tenSeconds)
                startWorker(pendenz)
                awaitStatus(pendenz, pendenz.enqueue(type, Orders("Nordwind")), TaskStatus.SUCCEEDED)
                pendenz.setExecutionTimeout(type, 50.ms)

                // Act
                val id = pendenz.enqueue(type, Orders("Südwind"))

                // Assert
                assertThat(awaitStatus(pendenz, id, TaskStatus.FAILED).lastError).contains("Timed out")
            }
    }

    @Nested
    inner class SetExecutionTimeout {
        @Test
        fun `setExecutionTimeout - type that is not registered - IllegalArgumentException naming the type`() {
            // Arrange
            val pendenz = queue(importOrders()) { _, _ -> }
            val exportOrdersType = TaskType.withJsonPayload<Orders>("export-orders")

            // Act
            val outcome = runCatching { runBlocking { pendenz.setExecutionTimeout(exportOrdersType, tenSeconds) } }

            // Assert
            assertThat(outcome.exceptionOrNull())
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("export-orders")
        }

        @ParameterizedTest
        @ValueSource(strings = ["PT0S", "PT0.0005S", "PT-1S"])
        fun `setExecutionTimeout - below one millisecond - IllegalArgumentException and no row`(timeout: String) {
            // Arrange
            val type = importOrders()
            val pendenz = queue(type) { _, _ -> }

            // Act
            val outcome = runCatching { runBlocking { pendenz.setExecutionTimeout(type, Duration.parse(timeout)) } }

            // Assert
            assertThat(outcome.exceptionOrNull())
                .describedAs(timeout)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("at least 1 ms")
            assertThat(runBlocking { pendenz.readExecutionTimeouts() }).describedAs(timeout).isEmpty()
        }

        @Test
        fun `setExecutionTimeout - one second above a hundred thousand years - IllegalArgumentException`() {
            // Arrange
            val type = importOrders()
            val pendenz = queue(type) { _, _ -> }
            val tooLong = Duration.ofDays(36_500_000).plusSeconds(1)

            // Act
            val outcome = runCatching { runBlocking { pendenz.setExecutionTimeout(type, tooLong) } }

            // Assert
            assertThat(outcome.exceptionOrNull())
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("at most")
        }

        @Test
        fun `setExecutionTimeout - one millisecond - the run fails with the timeout`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders(inCode = tenSeconds)
                val pendenz = queue(type) { _, _ -> delay(5_000) }
                val id = pendenz.enqueue(type, Orders("Nordwind"))
                pendenz.setExecutionTimeout(type, 1.ms)

                pendenz.runPending()

                assertThat(pendenz.find(id)!!.lastError).contains("Timed out")
            }

        @Test
        fun `setExecutionTimeout - type that has a row - executionTimeouts lists the new value alone`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders()
                val pendenz = queue(type) { _, _ -> }
                pendenz.setExecutionTimeout(type, Duration.ofMinutes(30))

                pendenz.setExecutionTimeout(type, Duration.ofMinutes(45))

                // Assert
                val rows = pendenz.readExecutionTimeouts().map { "${it.taskType} ${it.timeout} ${it.isUsable}" }
                assertThat(rows).containsExactly("import-orders PT45M true")
            }
    }

    @Nested
    inner class RemoveExecutionTimeout {
        @Test
        fun `removeExecutionTimeout - type with a row - returns true and the row is gone`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders()
                val pendenz = queue(type) { _, _ -> }
                pendenz.setExecutionTimeout(type, Duration.ofMinutes(30))

                val removed = pendenz.removeExecutionTimeout("import-orders")

                // Assert
                assertThat(removed).isTrue()
                assertThat(pendenz.readExecutionTimeouts()).isEmpty()
            }

        @Test
        fun `removeExecutionTimeout - type without a row - returns false`() =
            runBlocking<Unit> {
                val pendenz = queue(importOrders()) { _, _ -> }

                val removed = pendenz.removeExecutionTimeout("import-orders")

                assertThat(removed).isFalse()
            }
    }
}

private val Int.ms: Duration get() = Duration.ofMillis(toLong())
