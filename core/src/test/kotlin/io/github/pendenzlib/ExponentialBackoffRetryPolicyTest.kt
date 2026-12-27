package io.github.pendenzlib

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

class ExponentialBackoffRetryPolicyTest {
    private val t0 = Instant.parse("2026-10-18T12:00:00Z")
    private val cause = RuntimeException("boom")

    private fun failed(
        attempt: Int,
        cause: Throwable = this.cause,
    ) = FailedAttempt(TaskContext(1L, "greet", attempt, null, null, 0, null, null, null, t0, t0, t0), t0, cause)

    @Nested
    inner class Delays {
        @Test
        fun `delay - no jitter - grows by the multiplier per failed attempt`() {
            val policy =
                ExponentialBackoffRetryPolicy(maxAttempts = 10, initialDelay = Duration.ofSeconds(1), jitter = 0.0)

            // Assert
            assertThat(policy.calculateNextAttemptTime(failed(1))).isEqualTo(t0.plusSeconds(1))
            assertThat(policy.calculateNextAttemptTime(failed(2))).isEqualTo(t0.plusSeconds(2))
            assertThat(policy.calculateNextAttemptTime(failed(3))).isEqualTo(t0.plusSeconds(4))
        }

        @Test
        fun `delay - would exceed maxDelay - is capped at maxDelay`() {
            // Arrange
            val policy =
                ExponentialBackoffRetryPolicy(
                    maxAttempts = 10,
                    initialDelay = Duration.ofSeconds(1),
                    maxDelay = Duration.ofSeconds(5),
                    jitter = 0.0,
                )

            val next = policy.calculateNextAttemptTime(failed(9))

            assertThat(next).isEqualTo(t0.plusSeconds(5))
        }

        @Test
        fun `delay - jitter of one half at both ends of the random source - half and almost one and a half`() {
            // Arrange: a random source that always yields its lowest value, and one that always yields its highest
            val lowest =
                jittered(
                    object : Random() {
                        override fun nextBits(bitCount: Int) = 0
                    },
                )
            val highest =
                jittered(
                    object : Random() {
                        override fun nextBits(bitCount: Int) = (1 shl bitCount) - 1
                    },
                )

            val earliest = lowest.calculateNextAttemptTime(failed(1))!!
            val latest = highest.calculateNextAttemptTime(failed(1))!!

            // Assert
            assertThat(earliest).isEqualTo(t0.plusSeconds(5))
            assertThat(latest).isBetween(t0.plusMillis(14_990), t0.plusSeconds(15))
        }

        private fun jittered(random: Random) =
            ExponentialBackoffRetryPolicy(
                maxAttempts = 10,
                initialDelay = Duration.ofSeconds(10),
                jitter = 0.5,
                random = random,
            )
    }

    @Nested
    inner class GivingUp {
        @Test
        fun `next attempt - last allowed attempt failed - returns null`() {
            val policy = ExponentialBackoffRetryPolicy(maxAttempts = 3, jitter = 0.0)

            // Assert
            assertThat(policy.calculateNextAttemptTime(failed(2))).isNotNull()
            assertThat(policy.calculateNextAttemptTime(failed(3))).isNull()
        }

        @Test
        fun `next attempt - first attempt's outcome was refused by the database - returns null`() {
            val policy = ExponentialBackoffRetryPolicy(maxAttempts = 5, jitter = 0.0)
            val refused = OutcomeNotRecordedException("outcome SUCCEEDED could not be recorded", true, cause)

            val next = policy.calculateNextAttemptTime(failed(1, refused))

            assertThat(next).isNull()
        }

        @Test
        fun `next attempt - first attempt's outcome not recorded for another reason - returns the usual delay`() {
            val policy =
                ExponentialBackoffRetryPolicy(maxAttempts = 5, initialDelay = Duration.ofSeconds(1), jitter = 0.0)
            val poolExhausted = OutcomeNotRecordedException("outcome SUCCEEDED could not be recorded", false, cause)

            val next = policy.calculateNextAttemptTime(failed(1, poolExhausted))

            assertThat(next).isEqualTo(t0.plusSeconds(1))
        }
    }

    @Nested
    inner class Configuration {
        @Test
        fun `constructor - every value at its lower bound - one attempt without a delay is accepted`() {
            val policy =
                ExponentialBackoffRetryPolicy(
                    maxAttempts = 1,
                    initialDelay = Duration.ZERO,
                    multiplier = 1.0,
                    maxDelay = Duration.ZERO,
                    jitter = 0.0,
                )

            assertThat(policy.calculateNextAttemptTime(failed(1))).isNull()
        }

        @Test
        fun `constructor - jitter at its upper bound of one - is accepted`() {
            val policy = ExponentialBackoffRetryPolicy(jitter = 1.0)

            assertThat(policy.jitter).isEqualTo(1.0)
        }

        @ParameterizedTest
        @ValueSource(strings = ["maxAttempts", "initialDelay", "multiplier", "jitter", "maxDelay"])
        fun `constructor - one value out of range - throws IllegalArgumentException naming it`(value: String) {
            val attempt =
                ThrowingCallable {
                    when (value) {
                        "maxAttempts" -> {
                            ExponentialBackoffRetryPolicy(maxAttempts = 0)
                        }

                        "initialDelay" -> {
                            ExponentialBackoffRetryPolicy(initialDelay = Duration.ofSeconds(-1))
                        }

                        "multiplier" -> {
                            ExponentialBackoffRetryPolicy(multiplier = 0.5)
                        }

                        "jitter" -> {
                            ExponentialBackoffRetryPolicy(jitter = 1.5)
                        }

                        else -> {
                            ExponentialBackoffRetryPolicy(
                                initialDelay = Duration.ofMinutes(2),
                                maxDelay = Duration.ofMinutes(1),
                            )
                        }
                    }
                }

            assertThatThrownBy(attempt)
                .isInstanceOf(
                    IllegalArgumentException::class.java,
                ).hasMessageContaining(value)
        }
    }
}
