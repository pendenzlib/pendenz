package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * The reason for the status of a task beside the error of its last attempt (ADR 0056), through the in-memory
 * mode: the reason given for the status never overwrites what an attempt left, and the other way round.
 */
class StatusReasonTest {
    @Serializable
    data class Invoice(
        val number: String,
    )

    @Serializable
    data class Total(
        val cents: Int,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val postType = TaskType.withJsonPayload<Invoice>("post-invoice", retryPolicy = retryAfterAMinute)
    private val sumType = TaskType.withJsonPayload<Invoice>("sum-invoice", retryPolicy = retryAfterAMinute)
    private val sumOnceType = TaskType.withJsonPayload<Invoice>("sum-invoice-once", retryPolicy = NoRetryPolicy)
    private val positive =
        TaskResultConfig.forJson<Invoice, Total> { _, total ->
            if (total.cents > 0) TaskResultVerdict.accept() else TaskResultVerdict.reject(NOT_POSITIVE)
        }

    /** What the handler of [postType] does on the attempts after the first, which always fails. */
    private var afterTheFailure: () -> Unit = {}

    @Nested
    inner class HoldByAnOperator {
        @Test
        fun `hold - task waiting for its next attempt - the reason beside the error of the attempt`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = failedOnce(pendenz)

                pendenz.hold(id, "address unclear")

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(task.statusReason).isEqualTo("address unclear")
                assertThat(task.lastError).contains(LEDGER_DOWN)
            }

        @Test
        fun `resume - held task with an error - the reason is cleared, the error stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = failedOnce(pendenz)
                pendenz.hold(id, "address unclear")

                pendenz.resume(id, actor = "bob")

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.statusReason).isNull()
                assertThat(task.lastError).contains(LEDGER_DOWN)
            }

        @Test
        fun `resume - deferred task that was held - SCHEDULED without a reason`() =
            runBlocking<Unit> {
                // Arrange
                afterTheFailure = { throw RetryLaterException(clock.now.plus(Duration.ofHours(1)), EXPORT_NOT_READY) }
                val pendenz = pendenz()
                val id = failedThenRunAgain(pendenz)
                pendenz.hold(id, "address unclear")

                pendenz.resume(id, actor = "bob")

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.statusReason).isNull()
            }

        @Test
        fun `complete - held task - SUCCEEDED without a reason`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = failedOnce(pendenz)
                pendenz.hold(id, "address unclear")

                pendenz.complete(id)

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(task.statusReason).isNull()
                assertThat(task.lastError).contains(LEDGER_DOWN)
            }
    }

    @Nested
    inner class Cycles {
        @Test
        fun `pause - task waiting for its next attempt - held with the reason of the pause, the error stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cycle =
                    pendenz.cycles.start(postType, CycleTaskDefinition.of(listOf(Invoice("R-1")))) {
                        createdBy =
                            "ada"
                    }
                pendenz.runPending()

                pendenz.cycles.pause(cycle)

                // Assert
                val task = store.getTasks().single()
                assertThat(task.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(task.statusReason).isEqualTo(CycleStore.PAUSED_REASON)
                assertThat(task.lastError).contains(LEDGER_DOWN)
            }

        @Test
        fun `resume - paused task with an error - SCHEDULED without a reason, the error stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cycle =
                    pendenz.cycles.start(postType, CycleTaskDefinition.of(listOf(Invoice("R-1")))) {
                        createdBy =
                            "ada"
                    }
                pendenz.runPending()
                pendenz.cycles.pause(cycle)

                pendenz.cycles.resume(cycle)

                // Assert
                val task = store.getTasks().single()
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.statusReason).isNull()
                assertThat(task.lastError).contains(LEDGER_DOWN)
            }
    }

    @Nested
    inner class HandlerDecisions {
        @Test
        fun `hand over - after a failed attempt - the reason and the error are both in the row`() =
            runBlocking<Unit> {
                // Arrange
                afterTheFailure = { throw HandOverException("total does not match the lines") }
                val pendenz = pendenz()

                val id = failedThenRunAgain(pendenz)

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(task.statusReason).isEqualTo("total does not match the lines")
                assertThat(task.lastError).contains(LEDGER_DOWN)
            }

        @Test
        fun `retry later - after a failed attempt - the handler's reason without a prefix, the error stays`() =
            runBlocking<Unit> {
                // Arrange
                afterTheFailure = { throw RetryLaterException(clock.now.plus(Duration.ofHours(1)), EXPORT_NOT_READY) }
                val pendenz = pendenz()

                val id = failedThenRunAgain(pendenz)

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.statusReason).isEqualTo(EXPORT_NOT_READY)
                assertThat(task.lastError).contains(LEDGER_DOWN)
                assertThat(task.attempts).isEqualTo(1)
            }

        @Test
        fun `retry later - on the first run - SCHEDULED with the reason, no attempt and no error`() =
            runBlocking<Unit> {
                // Arrange
                val exportType = TaskType.withJsonPayload<Invoice>("export-invoice")
                val inAnHour = clock.now.plus(Duration.ofHours(1))
                val pendenz =
                    pendenz { register(exportType) { _, _ -> throw RetryLaterException(inAnHour, EXPORT_NOT_READY) } }
                val id = pendenz.enqueue(exportType, Invoice("R-1"))

                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.statusReason).isEqualTo(EXPORT_NOT_READY)
                assertThat(task.attempts).isZero()
                assertThat(task.lastError).isNull()
            }

        @Test
        fun `runPending - deferred task that is due and throws - the error of that attempt and no reason`() =
            runBlocking<Unit> {
                // Arrange
                var runs = 0
                afterTheFailure = {
                    if (runs++ == 0) throw RetryLaterException(clock.now.plus(Duration.ofHours(1)), EXPORT_NOT_READY)
                    error("export is empty")
                }
                val pendenz = pendenz()
                val id = failedThenRunAgain(pendenz)

                // Act
                clock.advance(Duration.ofHours(1))
                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.statusReason).isNull()
                assertThat(task.lastError).contains("export is empty")
            }

        @Test
        fun `runPending - deferred task that is due and succeeds - neither a reason nor an error`() =
            runBlocking<Unit> {
                // Arrange
                var runs = 0
                afterTheFailure = {
                    if (runs++ == 0) throw RetryLaterException(clock.now.plus(Duration.ofHours(1)), EXPORT_NOT_READY)
                }
                val pendenz = pendenz()
                val id = failedThenRunAgain(pendenz)

                // Act
                clock.advance(Duration.ofHours(1))
                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(task.statusReason).isNull()
                assertThat(task.lastError).isNull()
            }
    }

    @Nested
    inner class Results {
        @Test
        fun `result handler - refused on the first run - FAILED with the validator's reason and no error`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(sumType, positive) { _, _ -> Total(0) } }
                val id = pendenz.enqueue(sumType, Invoice("R-1"))

                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.FAILED)
                assertThat(task.result).isEqualTo("""{"cents":0}""")
                assertThat(task.statusReason).isEqualTo(NOT_POSITIVE)
                assertThat(task.lastError).isNull()
            }

        @Test
        fun `result handler - refused after a failed attempt - FAILED with the validator's reason, no error`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz {
                        register(sumType, positive) { ctx, _ -> if (ctx.attempt == 1) error(LEDGER_DOWN) else Total(0) }
                    }
                val id = pendenz.enqueue(sumType, Invoice("R-1"))
                pendenz.runPending()

                // Act
                clock.advance(Duration.ofMinutes(1))
                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.FAILED)
                assertThat(task.statusReason).isEqualTo(NOT_POSITIVE)
                assertThat(task.lastError).isNull()
            }

        @Test
        fun `complete - task with a refused result - SUCCEEDED without a reason`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(sumType, positive) { _, _ -> Total(0) } }
                val id = pendenz.enqueue(sumType, Invoice("R-1"))
                pendenz.runPending()

                pendenz.complete(id)

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(task.statusReason).isNull()
            }

        @Test
        fun `restart - task with a refused result - PENDING without a reason`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(sumType, positive) { _, _ -> Total(0) } }
                val id = pendenz.enqueue(sumType, Invoice("R-1"))
                pendenz.runPending()

                pendenz.restart(id)

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.PENDING)
                assertThat(task.statusReason).isNull()
            }

        @Test
        fun `restart - refused result, the next run throws - FAILED with the error and no reason`() =
            runBlocking<Unit> {
                // Arrange
                var runs = 0
                val pendenz =
                    pendenz {
                        register(sumOnceType, positive) { _, _ -> if (runs++ == 0) Total(0) else error(LEDGER_DOWN) }
                    }
                val id = pendenz.enqueue(sumOnceType, Invoice("R-1"))
                pendenz.runPending()

                // Act
                pendenz.restart(id)
                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.FAILED)
                assertThat(task.lastError).contains(LEDGER_DOWN)
                assertThat(task.statusReason).isNull()
            }
    }

    @Nested
    inner class Cancel {
        @Test
        fun `cancel - task with an error, with a reason - the reason beside the unchanged error`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = failedOnce(pendenz)
                val error = pendenz.find(id)!!.lastError

                pendenz.cancel(id, reason = "customer withdrew")

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(task.statusReason).isEqualTo("customer withdrew")
                assertThat(task.lastError).isEqualTo(error).contains(LEDGER_DOWN)
            }

        @Test
        fun `cancel - task with an error, without a reason - no reason, the error stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = failedOnce(pendenz)

                pendenz.cancel(id)

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(task.statusReason).isNull()
                assertThat(task.lastError).contains(LEDGER_DOWN)
            }

        @Test
        fun `cancel - deferred task without a reason - CANCELLED, the reason of the deferral stays`() =
            runBlocking<Unit> {
                // Arrange
                afterTheFailure = { throw RetryLaterException(clock.now.plus(Duration.ofHours(1)), EXPORT_NOT_READY) }
                val pendenz = pendenz()
                val id = failedThenRunAgain(pendenz)

                pendenz.cancel(id)

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(task.statusReason).isEqualTo(EXPORT_NOT_READY)
            }

        @Test
        fun `restart - task cancelled with a reason - PENDING without a reason`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = failedOnce(pendenz)
                pendenz.cancel(id, reason = "customer withdrew")

                pendenz.restart(id)

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.PENDING)
                assertThat(task.statusReason).isNull()
            }
    }

    /** Enqueues a task of [postType] and runs its first attempt, which fails: SCHEDULED with the error. */
    private suspend fun failedOnce(pendenz: Pendenz<Long>): Long {
        val id = pendenz.enqueue(postType, Invoice("R-1"))
        pendenz.runPending()
        return id
    }

    /** As [failedOnce], then the second run once its backoff has passed: [afterTheFailure] decides it. */
    private suspend fun failedThenRunAgain(pendenz: Pendenz<Long>): Long {
        val id = failedOnce(pendenz)
        clock.advance(Duration.ofMinutes(1))
        pendenz.runPending()
        return id
    }

    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit = {}): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(postType) { ctx, _ -> if (ctx.attempt == 1) error(LEDGER_DOWN) else afterTheFailure() }
            configure()
        }

    private companion object {
        const val LEDGER_DOWN = "ledger unreachable"
        const val EXPORT_NOT_READY = "export not ready"
        const val NOT_POSITIVE = "total is not positive"
        val retryAfterAMinute =
            ExponentialBackoffRetryPolicy(maxAttempts = 5, initialDelay = Duration.ofMinutes(1), jitter = 0.0)
    }
}
