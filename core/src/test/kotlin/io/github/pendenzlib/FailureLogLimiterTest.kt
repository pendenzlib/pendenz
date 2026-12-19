package io.github.pendenzlib

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

class FailureLogLimiterTest {
    private val nanos = AtomicLong(42)
    private val minute = Duration.ofMinutes(1)
    private val failures = FailureLogLimiter(minute) { nanos.get() }

    private fun pass(time: Duration) {
        nanos.addAndGet(time.toNanos())
    }

    @Nested
    inner class Failed {
        @Test
        fun `recordFailure - first failure of a step - logged, nothing left out`() {
            val leftOut = failures.recordFailure("poll")

            assertThat(leftOut).isEqualTo(0)
        }

        @Test
        fun `recordFailure - one millisecond before the interval has passed - counted, not logged`() {
            // Arrange
            failures.recordFailure("poll")
            pass(minute.minusMillis(1))

            val leftOut = failures.recordFailure("poll")

            assertThat(leftOut).isNull()
        }

        @Test
        fun `recordFailure - when the interval has passed, three counted before - logged with 3 left out`() {
            // Arrange
            failures.recordFailure("poll")
            repeat(3) { failures.recordFailure("poll") }
            pass(minute)

            val leftOut = failures.recordFailure("poll")

            assertThat(leftOut).isEqualTo(3)
        }

        @Test
        fun `recordFailure - a second interval after an entry that reported 3 - the count started again`() {
            // Arrange
            failures.recordFailure("poll")
            repeat(3) { failures.recordFailure("poll") }
            pass(minute)
            failures.recordFailure("poll")
            failures.recordFailure("poll")
            pass(minute)

            val leftOut = failures.recordFailure("poll")

            assertThat(leftOut).isEqualTo(1)
        }

        @Test
        fun `recordFailure - another step failed a moment ago - logged, each step has its own state`() {
            // Arrange
            failures.recordFailure("poll")
            failures.recordFailure("poll")

            val leftOut = failures.recordFailure("wait")

            assertThat(leftOut).isEqualTo(0)
            assertThat(failures.recordSuccess("wait")).isNull()
            assertThat(failures.recordSuccess("poll")).isEqualTo(1)
        }

        @Test
        fun `recordFailure - interval of zero, three failures at the same moment - each is logged`() {
            val always = FailureLogLimiter(Duration.ZERO) { nanos.get() }

            val leftOut = List(3) { always.recordFailure("poll") }

            assertThat(leftOut).containsExactly(0L, 0L, 0L)
        }
    }

    @Nested
    inner class Ran {
        @Test
        fun `recordSuccess - two failures left out since the entry - reports 2, and a second run reports nothing`() {
            // Arrange
            failures.recordFailure("poll")
            repeat(2) { failures.recordFailure("poll") }

            val first = failures.recordSuccess("poll")
            val second = failures.recordSuccess("poll")

            assertThat(first).isEqualTo(2)
            assertThat(second).isNull()
        }

        @Test
        fun `recordSuccess - after an entry that left nothing out - nothing to report`() {
            failures.recordFailure("poll")

            val leftOut = failures.recordSuccess("poll")

            assertThat(leftOut).isNull()
        }

        @Test
        fun `recordSuccess - step that never failed - nothing to report`() {
            val leftOut = failures.recordSuccess("poll")

            assertThat(leftOut).isNull()
        }

        @Test
        fun `recordSuccess - failure, run, failure within the interval - counted, the next run reports 1`() {
            // Arrange
            failures.recordFailure("poll")
            failures.recordSuccess("poll")

            val logged = failures.recordFailure("poll")
            val reported = failures.recordSuccess("poll")

            assertThat(logged).isNull()
            assertThat(reported).isEqualTo(1)
        }

        @Test
        fun `recordSuccess - interval of zero, after a failure - nothing to report`() {
            // Arrange
            val always = FailureLogLimiter(Duration.ZERO) { nanos.get() }
            always.recordFailure("poll")

            val leftOut = always.recordSuccess("poll")

            assertThat(leftOut).isNull()
        }
    }

    @Nested
    inner class Text {
        @Test
        fun `formatLeftOut - none - adds nothing to the entry`() {
            assertThat(FailureLogLimiter.formatLeftOut(0)).isEmpty()
        }

        @Test
        fun `formatLeftOut - 119 - names the number`() {
            assertThat(FailureLogLimiter.formatLeftOut(119))
                .isEqualTo("; 119 more failure(s) since the entry before were not logged")
        }
    }
}
