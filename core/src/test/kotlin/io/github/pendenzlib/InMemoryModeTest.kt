package io.github.pendenzlib

import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** The synchronous mode of principle 9: no database, no worker, no waiting. */
class InMemoryModeTest {
    @Serializable
    data class Greeting(
        val name: String,
    )

    private val clock = MutableClock()

    @Nested
    inner class RunPending {
        @Test
        fun `runPending - two pending tasks - runs both in enqueue order and returns 2`() =
            runBlocking<Unit> {
                // Arrange
                val greeted = CopyOnWriteArrayList<String>()
                val greetType = TaskType.withJsonPayload<Greeting>("greet")
                val pendenz = pendenz { register(greetType) { _, payload -> greeted += payload.name } }
                pendenz.enqueue(greetType, Greeting("Ada"))
                pendenz.enqueue(greetType, Greeting("Bob"))

                val ran = pendenz.runPending()

                // Assert
                assertThat(ran).isEqualTo(2)
                assertThat(greeted).containsExactly("Ada", "Bob")
            }

        @Test
        fun `runPending - nothing due - returns 0`() =
            runBlocking<Unit> {
                val pendenz = pendenz { register(TaskType.withJsonPayload<Greeting>("greet")) { _, _ -> } }

                val ran = pendenz.runPending()

                assertThat(ran).isZero()
            }

        @Test
        fun `runPending - handler throws - records SCHEDULED with the error instead of throwing`() =
            runBlocking<Unit> {
                // Arrange
                val greetType = TaskType.withJsonPayload<Greeting>("greet")
                val pendenz = pendenz { register(greetType) { _, _ -> error("mail server down") } }
                val id = pendenz.enqueue(greetType, Greeting("Cleo"))

                pendenz.runPending()

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.lastError).contains("mail server down")
                assertThat(record.attempts).isEqualTo(1)
            }

        @Test
        fun `runPending - handler throws with attempts left - SCHEDULED at the policy's run time, one retry event`() =
            runBlocking<Unit> {
                // Arrange
                val retries = CopyOnWriteArrayList<Instant>()
                val fiveMinutes =
                    ExponentialBackoffRetryPolicy(maxAttempts = 3, initialDelay = Duration.ofMinutes(5), jitter = 0.0)
                val greetType = TaskType.withJsonPayload<Greeting>("greet", retryPolicy = fiveMinutes)
                val pendenz =
                    pendenz {
                        register(greetType) { _, _ -> error("mail server down") }
                        listener(
                            object : TaskListener<Long> {
                                override fun onRetryScheduled(
                                    task: TaskContext<Long>,
                                    error: Throwable,
                                    nextAttemptTime: Instant,
                                ) {
                                    retries += nextAttemptTime
                                }
                            },
                        )
                    }
                val id = pendenz.enqueue(greetType, Greeting("Cleo"))

                pendenz.runPending()

                // Assert
                val inFiveMinutes = clock.now.plus(Duration.ofMinutes(5))
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.runAt).isEqualTo(inFiveMinutes)
                assertThat(record.attempts).isEqualTo(1)
                assertThat(retries).containsExactly(inFiveMinutes)
            }
    }

    @Nested
    inner class Backlog {
        @Test
        fun `readBacklog - task waiting for its next attempt - counted under SCHEDULED`() =
            runBlocking<Unit> {
                // Arrange
                val greetType = TaskType.withJsonPayload<Greeting>("greet")
                val pendenz = pendenz { register(greetType) { _, _ -> error("mail server down") } }
                pendenz.enqueue(greetType, Greeting("Cleo"))
                pendenz.runPending()

                val backlog = pendenz.readBacklog().single()

                assertThat(backlog.getCount(TaskStatus.SCHEDULED)).isEqualTo(1)
            }
    }

    @Nested
    inner class Time {
        @Test
        fun `runPending - scheduled task before its run time - runs nothing, the task stays SCHEDULED`() =
            runBlocking<Unit> {
                // Arrange
                val greetType = TaskType.withJsonPayload<Greeting>("greet")
                val pendenz = pendenz { register(greetType) { _, _ -> } }
                val id = pendenz.enqueue(greetType, Greeting("Dan")) { runAt = clock.now.plus(Duration.ofHours(1)) }

                val ran = pendenz.runPending()

                // Assert
                assertThat(ran).isZero()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `runPending - clock passed the run time of a scheduled task - runs it to SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val greetType = TaskType.withJsonPayload<Greeting>("greet")
                val pendenz = pendenz { register(greetType) { _, _ -> } }
                val id = pendenz.enqueue(greetType, Greeting("Dan")) { runAt = clock.now.plus(Duration.ofHours(1)) }
                clock.advance(Duration.ofHours(1))

                val ran = pendenz.runPending()

                // Assert
                assertThat(ran).isEqualTo(1)
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `runPending - retry due after the backoff - runs the task again once the clock moved`() =
            runBlocking<Unit> {
                // Arrange
                val calls = CopyOnWriteArrayList<Int>()
                val fiveMinutes =
                    ExponentialBackoffRetryPolicy(maxAttempts = 3, initialDelay = Duration.ofMinutes(5), jitter = 0.0)
                val flakyType = TaskType.withJsonPayload<Greeting>("flaky", retryPolicy = fiveMinutes)
                val pendenz =
                    pendenz {
                        register(flakyType) { ctx, _ ->
                            calls += ctx.attempt
                            if (ctx.attempt == 1) error("not yet")
                        }
                    }
                val id = pendenz.enqueue(flakyType, Greeting("Eve"))
                pendenz.runPending() // the first attempt fails, the retry is due in five minutes

                // Act
                clock.advance(Duration.ofMinutes(5))
                pendenz.runPending()

                // Assert
                assertThat(calls).containsExactly(1, 2)
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }
    }

    @Nested
    inner class Context {
        @Test
        fun `handler context - scheduled task claimed an hour late - carries the due time and the claim time`() =
            runBlocking<Unit> {
                // Arrange
                val seen = CopyOnWriteArrayList<Pair<Instant, Instant>>()
                val greetType = TaskType.withJsonPayload<Greeting>("greet")
                val pendenz = pendenz { register(greetType) { ctx, _ -> seen += ctx.dueAt to ctx.claimedAt } }
                val dueAt = clock.now.plus(Duration.ofHours(1))
                pendenz.enqueue(greetType, Greeting("Ada")) { runAt = dueAt }
                clock.advance(Duration.ofHours(2))

                pendenz.runPending()

                assertThat(seen).containsExactly(dueAt to clock.now)
            }
    }

    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit): Pendenz<Long> =
        Pendenz.create {
            inMemory()
            clock(clock)
            configure()
        }
}
