package io.github.pendenzlib

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration

class WorkerOptionsTest {
    @ParameterizedTest
    @ValueSource(strings = ["pollInterval", "heartbeatInterval", "executionTimeout"])
    fun `worker options - interval of zero - throws IllegalArgumentException naming it`(option: String) {
        val zero = Duration.ZERO

        val attempt =
            ThrowingCallable {
                when (option) {
                    "pollInterval" -> WorkerOptions(pollInterval = zero)
                    "heartbeatInterval" -> WorkerOptions(heartbeatInterval = zero)
                    else -> WorkerOptions(executionTimeout = zero)
                }
            }

        assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining(option)
    }

    @Test
    fun `worker options - lock timeout below twice the heartbeat - throws IllegalArgumentException`() {
        val attempt =
            ThrowingCallable {
                WorkerOptions(
                    heartbeatInterval = Duration.ofSeconds(5),
                    lockTimeout = Duration.ofSeconds(9),
                )
            }

        assertThatThrownBy(attempt)
            .isInstanceOf(
                IllegalArgumentException::class.java,
            ).hasMessageContaining("twice")
    }

    @Nested
    inner class PromotionBatchSize {
        @Test
        fun `promotionBatchSize - zero - throws IllegalArgumentException naming it`() {
            val attempt = ThrowingCallable { WorkerOptions(promotionBatchSize = 0) }

            assertThatThrownBy(attempt)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("promotionBatchSize")
        }

        @Test
        fun `promotionBatchSize - not set - 10000`() {
            val defaults = WorkerOptions()

            assertThat(defaults.promotionBatchSize).isEqualTo(10_000)
        }

        @Test
        fun `builder - promotionBatchSize set to 1, the smallest it takes - the options carry 1`() {
            val options = WorkerOptions.builder().promotionBatchSize(1).build()

            assertThat(options.promotionBatchSize).isEqualTo(1)
        }

        @Test
        fun `toBuilder - options with a batch size of 250 - the built options keep it`() {
            val given = WorkerOptions(promotionBatchSize = 250)

            val rebuilt = given.toBuilder().parallelism(2).build()

            assertThat(rebuilt.promotionBatchSize).isEqualTo(250)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["maintenanceInterval", "cycleInterval"])
    fun `worker options - interval of half a millisecond - throws IllegalArgumentException naming it`(option: String) {
        val halfAMillisecond = Duration.ofNanos(500_000)

        val attempt =
            ThrowingCallable {
                when (option) {
                    "maintenanceInterval" -> WorkerOptions(maintenanceInterval = halfAMillisecond)
                    else -> WorkerOptions(cycleInterval = halfAMillisecond)
                }
            }

        assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining(option)
    }

    @ParameterizedTest
    @ValueSource(strings = ["maintenanceInterval", "cycleInterval"])
    fun `worker options - interval of one millisecond - the options carry it`(option: String) {
        val oneMillisecond = Duration.ofMillis(1)

        val options =
            when (option) {
                "maintenanceInterval" -> WorkerOptions(maintenanceInterval = oneMillisecond)
                else -> WorkerOptions(cycleInterval = oneMillisecond)
            }

        assertThat(if (option == "cycleInterval") options.cycleInterval else options.maintenanceInterval)
            .isEqualTo(oneMillisecond)
    }

    @Nested
    inner class CycleInterval {
        @Test
        fun `cycleInterval - a millisecond below zero - throws IllegalArgumentException naming it`() {
            val building = ThrowingCallable { WorkerOptions(cycleInterval = Duration.ofMillis(-1)) }

            assertThatThrownBy(building)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("cycleInterval")
        }

        @Test
        fun `cycleInterval - zero, which turns the pass off - the options carry zero`() {
            val options = WorkerOptions(cycleInterval = Duration.ZERO)

            assertThat(options.cycleInterval).isEqualTo(Duration.ZERO)
        }

        @Test
        fun `cycleInterval - not set - null, the pass follows the maintenance interval`() {
            val options = WorkerOptions()

            assertThat(options.cycleInterval).isNull()
        }

        @Test
        fun `toBuilder - options with a cycle interval of 5 s - the built options keep it`() {
            val options = WorkerOptions.builder().cycleInterval(Duration.ofSeconds(5)).build()

            val copied = options.toBuilder().parallelism(2).build()

            assertThat(copied.cycleInterval).isEqualTo(Duration.ofSeconds(5))
        }
    }

    @Nested
    inner class RefusedWriteRetry {
        @Test
        fun `refusedWriteRetryPeriod - above half the lock timeout - throws IllegalArgumentException naming it`() {
            val attempt =
                ThrowingCallable {
                    WorkerOptions(
                        lockTimeout = Duration.ofSeconds(60),
                        refusedWriteRetryPeriod = Duration.ofSeconds(31),
                    )
                }

            assertThatThrownBy(attempt)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("refusedWriteRetryPeriod")
        }

        @Test
        fun `runPending - type's refusedWriteRetryPeriod above half the lock timeout - throws, naming the type`() {
            // Arrange
            val type = TaskType.withJsonPayload<String>("greet", refusedWriteRetryPeriod = Duration.ofSeconds(31))
            val pendenz =
                Pendenz.create {
                    inMemory()
                    register(type) { _, _ -> }
                }

            val attempt =
                ThrowingCallable {
                    runBlocking { pendenz.runPending(WorkerOptions(lockTimeout = Duration.ofSeconds(60))) }
                }

            assertThatThrownBy(attempt)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("refusedWriteRetryPeriod of task type 'greet'")
        }

        @Test
        fun `refusedWriteRetryPeriod - not set, lock timeout of 60 s and 400 ms - 300 ms and half the lock timeout`() {
            val defaults = WorkerOptions()
            val short = WorkerOptions(heartbeatInterval = Duration.ofMillis(100), lockTimeout = Duration.ofMillis(400))

            // Assert
            assertThat(defaults.refusedWriteRetryPeriod).isEqualTo(Duration.ofMillis(300))
            assertThat(short.refusedWriteRetryPeriod).isEqualTo(Duration.ofMillis(200))
        }

        @Test
        fun `toBuilder - lock timeout shortened, refusedWriteRetryPeriod never set - the default follows it`() {
            val builder = WorkerOptions().toBuilder().heartbeatInterval(Duration.ofMillis(100))

            val options = builder.lockTimeout(Duration.ofMillis(400)).build()

            assertThat(options.refusedWriteRetryPeriod).isEqualTo(Duration.ofMillis(200))
        }

        @Test
        fun `toBuilder - refusedWriteRetryPeriod given as 300 ms, lock timeout shortened to 400 ms - build throws`() {
            val given =
                WorkerOptions(
                    heartbeatInterval = Duration.ofMillis(100),
                    refusedWriteRetryPeriod = Duration.ofMillis(300),
                )

            val builder = given.toBuilder().lockTimeout(Duration.ofMillis(400))

            assertThatThrownBy { builder.build() }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("refusedWriteRetryPeriod")
        }

        @Test
        fun `startWorker - type's refusedWriteRetryPeriod above half the lock timeout - throws, naming the type`() {
            // Arrange
            val patientType =
                TaskType.withJsonPayload<Report>(
                    "monthly-report",
                    refusedWriteRetryPeriod = Duration.ofMinutes(5),
                )
            val pendenz =
                Pendenz.create {
                    inMemory()
                    register(patientType) { _, _ -> }
                }
            val scope = CoroutineScope(Dispatchers.Default)

            val attempt =
                ThrowingCallable { pendenz.startWorker(scope, WorkerOptions(lockTimeout = Duration.ofMinutes(1))) }

            assertThatThrownBy(attempt)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("monthly-report")
        }
    }

    @Nested
    inner class ClockTolerance {
        @Test
        fun `clockTolerance - a millisecond below zero - throws IllegalArgumentException naming it`() {
            val building = ThrowingCallable { WorkerOptions(clockTolerance = Duration.ofMillis(-1)) }

            assertThatThrownBy(building)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("clockTolerance")
        }

        @Test
        fun `clockTolerance - zero - the options carry zero`() {
            val options = WorkerOptions(clockTolerance = Duration.ZERO)

            assertThat(options.clockTolerance).isEqualTo(Duration.ZERO)
        }

        @Test
        fun `clockTolerance - not set - null, the tolerance follows the lock timeout`() {
            val options = WorkerOptions()

            assertThat(options.clockTolerance).isNull()
        }

        @Test
        fun `toBuilder - options with a clock tolerance of 2 s - the built options keep it`() {
            val options = WorkerOptions.builder().clockTolerance(Duration.ofSeconds(2)).build()

            val rebuilt = options.toBuilder().parallelism(2).build()

            assertThat(rebuilt.clockTolerance).isEqualTo(Duration.ofSeconds(2))
        }
    }

    @Nested
    inner class TransactionTimeout {
        @ParameterizedTest
        @CsvSource("PT60S,PT20S", "PT2.5S,PT1S", "PT0.5S,PT0.25S")
        fun `transactionTimeout - not set - a third of the lock timeout, at least 1 s, at most half of it`(
            lockTimeout: String,
            expected: String,
        ) {
            val options =
                WorkerOptions(heartbeatInterval = Duration.ofMillis(100), lockTimeout = Duration.parse(lockTimeout))

            assertThat(options.transactionTimeout).isNull()
            assertThat(options.transactionTimeLimit?.duration).isEqualTo(Duration.parse(expected))
        }

        @Test
        fun `transactionTimeout - zero - no limit`() {
            val options = WorkerOptions(transactionTimeout = Duration.ZERO)

            assertThat(options.transactionTimeLimit).isNull()
        }

        @ParameterizedTest
        @ValueSource(strings = ["PT0.001S", "PT30S"])
        fun `transactionTimeout - a millisecond and half the lock timeout - the options carry it`(given: String) {
            val options = WorkerOptions(transactionTimeout = Duration.parse(given))

            assertThat(options.transactionTimeLimit?.duration).isEqualTo(Duration.parse(given))
        }

        @ParameterizedTest
        @ValueSource(strings = ["PT-1S", "PT0.0009S", "PT30.001S"])
        fun `transactionTimeout - below a millisecond or above half the lock timeout - throws naming it`(
            given: String,
        ) {
            assertThatThrownBy { WorkerOptions.builder().transactionTimeout(Duration.parse(given)).build() }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("transactionTimeout")
        }

        @Test
        fun `toBuilder - options with a transaction timeout of 2 s - the built options keep it`() {
            val options = WorkerOptions.builder().transactionTimeout(Duration.ofSeconds(2)).build()

            val rebuilt = options.toBuilder().parallelism(2).build()

            assertThat(rebuilt.transactionTimeout).isEqualTo(Duration.ofSeconds(2))
        }
    }

    @Serializable
    data class Report(
        val month: String,
    )

    @Nested
    inner class FailureLogInterval {
        @ParameterizedTest
        @ValueSource(strings = ["PT-0.001S", "PT24H0.001S"])
        fun `failureLogInterval - below zero or above a day - throws IllegalArgumentException naming it`(
            given: String,
        ) {
            assertThatThrownBy { WorkerOptions(failureLogInterval = Duration.parse(given)) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("failureLogInterval")
        }

        @ParameterizedTest
        @ValueSource(strings = ["PT0S", "PT24H"])
        fun `failureLogInterval - zero and a day - the options carry it`(given: String) {
            val options = WorkerOptions(failureLogInterval = Duration.parse(given))

            assertThat(options.failureLogInterval).isEqualTo(Duration.parse(given))
        }

        @Test
        fun `failureLogInterval - not set - one minute`() {
            assertThat(WorkerOptions().failureLogInterval).isEqualTo(Duration.ofMinutes(1))
        }

        @Test
        fun `toBuilder - options with a failure log interval of 5 s - the built options keep it`() {
            val options = WorkerOptions(failureLogInterval = Duration.ofSeconds(5))

            val built = options.toBuilder().pollInterval(Duration.ofMillis(100)).build()

            assertThat(built.failureLogInterval).isEqualTo(Duration.ofSeconds(5))
        }
    }
}
