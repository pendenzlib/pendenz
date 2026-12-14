package io.github.pendenzlib

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

class RepeatedFailuresTest {
    private val nanos = AtomicLong(42)
    private val minute = Duration.ofMinutes(1)
    private val failures = RepeatedFailures(minute) { nanos.get() }

    private fun pass(time: Duration) {
        nanos.addAndGet(time.toNanos())
    }

    @Nested
    inner class Failed {
        @Test
        fun `failed - first failure of a step - logged, nothing left out`() {
            val leftOut = failures.failed("poll")

            assertThat(leftOut).isEqualTo(0)
        }

        @Test
        fun `failed - one millisecond before the interval has passed - counted, not logged`() {
            // Arrange
            failures.failed("poll")
            pass(minute.minusMillis(1))

            val leftOut = failures.failed("poll")

            assertThat(leftOut).isNull()
        }

        @Test
        fun `failed - when the interval has passed, three counted before - logged with 3 left out`() {
            // Arrange
            failures.failed("poll")
            repeat(3) { failures.failed("poll") }
            pass(minute)

            val leftOut = failures.failed("poll")

            assertThat(leftOut).isEqualTo(3)
        }

        @Test
        fun `failed - a second interval after an entry that reported 3 - the count started again`() {
            // Arrange
            failures.failed("poll")
            repeat(3) { failures.failed("poll") }
            pass(minute)
            failures.failed("poll")
            failures.failed("poll")
            pass(minute)

            val leftOut = failures.failed("poll")

            assertThat(leftOut).isEqualTo(1)
        }

        @Test
        fun `failed - another step failed a moment ago - logged, each step has its own state`() {
            // Arrange
            failures.failed("poll")
            failures.failed("poll")

            val leftOut = failures.failed("wait")

            assertThat(leftOut).isEqualTo(0)
            assertThat(failures.ran("wait")).isNull()
            assertThat(failures.ran("poll")).isEqualTo(1)
        }

        @Test
        fun `failed - interval of zero, three failures at the same moment - each is logged`() {
            val always = RepeatedFailures(Duration.ZERO) { nanos.get() }

            val leftOut = List(3) { always.failed("poll") }

            assertThat(leftOut).containsExactly(0L, 0L, 0L)
        }
    }

    @Nested
    inner class Ran {
        @Test
        fun `ran - two failures left out since the entry - reports 2, and a second run reports nothing`() {
            // Arrange
            failures.failed("poll")
            repeat(2) { failures.failed("poll") }

            val first = failures.ran("poll")
            val second = failures.ran("poll")

            assertThat(first).isEqualTo(2)
            assertThat(second).isNull()
        }

        @Test
        fun `ran - after an entry that left nothing out - nothing to report`() {
            failures.failed("poll")

            val leftOut = failures.ran("poll")

            assertThat(leftOut).isNull()
        }

        @Test
        fun `ran - step that never failed - nothing to report`() {
            val leftOut = failures.ran("poll")

            assertThat(leftOut).isNull()
        }

        @Test
        fun `ran - failure, run, failure within the interval - the failure is counted and the next run reports 1`() {
            // Arrange
            failures.failed("poll")
            failures.ran("poll")

            val logged = failures.failed("poll")
            val reported = failures.ran("poll")

            assertThat(logged).isNull()
            assertThat(reported).isEqualTo(1)
        }

        @Test
        fun `ran - interval of zero, after a failure - nothing to report`() {
            // Arrange
            val always = RepeatedFailures(Duration.ZERO) { nanos.get() }
            always.failed("poll")

            val leftOut = always.ran("poll")

            assertThat(leftOut).isNull()
        }
    }

    @Nested
    inner class Text {
        @Test
        fun `leftOut - none - adds nothing to the entry`() {
            assertThat(RepeatedFailures.leftOut(0)).isEmpty()
        }

        @Test
        fun `leftOut - 119 - names the number`() {
            assertThat(RepeatedFailures.leftOut(119))
                .isEqualTo("; 119 more failure(s) since the entry before were not logged")
        }
    }
}
