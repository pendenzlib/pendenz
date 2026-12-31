package io.github.pendenzlib.micrometer

import io.github.pendenzlib.ExponentialBackoffRetryPolicy
import io.github.pendenzlib.HandOverException
import io.github.pendenzlib.HoldOnEnqueueRule
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.ResourceUnavailableException
import io.github.pendenzlib.Retention
import io.github.pendenzlib.RetryLaterException
import io.github.pendenzlib.TaskResultConfig
import io.github.pendenzlib.TaskResultVerdict
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.StoreClaimRequest
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskRunOutcome
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import io.micrometer.core.instrument.Tag
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.TimeGauge
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The meters of ADR 0022 and ADR 0034, fed by the in-memory mode on a clock the test moves. */
class PendenzMetricsTest {
    @Serializable
    data class Greeting(
        val name: String,
    )

    @Serializable
    data class Score(
        val value: Int,
    )

    private val clock = MutableClock()
    private val registry = SimpleMeterRegistry()
    private val metrics = PendenzMetrics<Long>(registry, Tags.of("queue", "greetings"), clock)
    private val greetType = TaskType.withJsonPayload<Greeting>("greet")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun stopScope() = scope.cancel()

    @Nested
    inner class Execution {
        @Test
        fun `execution timer - handler succeeds after 2 seconds - records a succeeded run of 2 seconds`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(greetType) { _, _ -> clock.advance(Duration.ofSeconds(2)) } }

                // Act
                pendenz.enqueue(greetType, Greeting("Ada"))
                pendenz.runPending()

                // Assert
                val timer = execution("succeeded", "none")
                assertThat(timer.count()).isEqualTo(1)
                assertThat(timer.totalTime(TimeUnit.SECONDS)).isEqualTo(2.0)
            }

        @Test
        fun `execution timer - handler throws with attempts left - records a retry with the exception and duration`() =
            runBlocking<Unit> {
                // Arrange
                val backoff =
                    ExponentialBackoffRetryPolicy(maxAttempts = 2, initialDelay = Duration.ofMinutes(1), jitter = 0.0)
                val flakyType = TaskType.withJsonPayload<Greeting>("greet", retryPolicy = backoff)
                val pendenz =
                    pendenz {
                        register(flakyType) { _, _ ->
                            clock.advance(Duration.ofSeconds(3))
                            error("mail server down")
                        }
                    }

                // Act
                pendenz.enqueue(flakyType, Greeting("Bob"))
                pendenz.runPending()

                // Assert
                val timer = execution("retry", "IllegalStateException")
                assertThat(timer.count()).isEqualTo(1)
                assertThat(timer.totalTime(TimeUnit.SECONDS)).isEqualTo(3.0)
            }

        @Test
        fun `execution timer - attempts exhausted - records a failed run with the exception`() =
            runBlocking<Unit> {
                // Arrange
                val onceType = TaskType.withJsonPayload<Greeting>("greet", retryPolicy = NoRetryPolicy)
                val pendenz =
                    pendenz { register(onceType) { _, _ -> throw IllegalArgumentException("no such mailbox") } }

                // Act
                pendenz.enqueue(onceType, Greeting("Cleo"))
                pendenz.runPending()

                assertThat(execution("failed", "IllegalArgumentException").count()).isEqualTo(1)
            }

        @Test
        fun `execution timer - validator refuses the result - records a rejected run without an exception`() =
            runBlocking<Unit> {
                // Arrange
                val inRange =
                    TaskResultConfig.forJson<Greeting, Score> { _, score ->
                        if (score.value in
                            0..100
                        ) {
                            TaskResultVerdict.accept()
                        } else {
                            TaskResultVerdict.reject("out of range")
                        }
                    }
                val pendenz = pendenz { register(greetType, inRange) { _, _ -> Score(400) } }

                // Act
                pendenz.enqueue(greetType, Greeting("Dan"))
                pendenz.runPending()

                assertThat(execution("rejected", "none").count()).isEqualTo(1)
            }

        @Test
        fun `execution timer - lock of a dead worker expired - records a retry with LockExpiredException`() =
            runBlocking<Unit> {
                // Arrange
                val store = InMemoryTaskStore(IdType.BIGINT)
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        listener(metrics)
                        register(greetType) { _, _ -> }
                    }
                pendenz.enqueue(greetType, Greeting("Fay"))
                store.runInTransaction {
                    store.claim(
                        it,
                        setOf("greet"),
                        1,
                        StoreClaimRequest("dead-worker", clock.now, clock.now),
                    )
                }
                clock.advance(Duration.ofSeconds(1))

                pendenz.runPending()

                assertThat(execution("retry", "LockExpiredException").count()).isEqualTo(1)
            }

        @Test
        fun `unrecorded counter - expired lock the store does not take - counts one for the task's type`() =
            runBlocking<Unit> {
                // Arrange
                val inner = InMemoryTaskStore(IdType.BIGINT)
                val refusing =
                    object : TaskStore<Long> by inner {
                        override fun finish(
                            transaction: StoreTransaction,
                            id: Long,
                            expectedVersion: Long,
                            outcome: TaskRunOutcome,
                            now: Instant,
                        ): Boolean = throw SQLException("this row is closed", "P0001")
                    }
                val pendenz =
                    Pendenz.create {
                        store(refusing)
                        clock(clock)
                        listener(metrics)
                        register(greetType) { _, _ -> }
                    }
                pendenz.enqueue(greetType, Greeting("Gus"))
                inner.runInTransaction {
                    inner.claim(it, setOf("greet"), 1, StoreClaimRequest("dead-worker", clock.now, clock.now))
                }
                clock.advance(Duration.ofSeconds(1))

                // Act
                pendenz.runPending()

                // Assert
                assertThat(count(PendenzMetrics.UNRECORDED, PendenzMetrics.TYPE, "greet")).isEqualTo(1.0)
            }
    }

    @Nested
    inner class HandlerDecisions {
        @Test
        fun `execution timer - handler retries later after 4 seconds - records a deferred run of 4 seconds`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz {
                        register(greetType) { _, _ ->
                            clock.advance(Duration.ofSeconds(4))
                            throw RetryLaterException(clock.now.plus(Duration.ofHours(1)), "mailbox full")
                        }
                    }

                // Act
                pendenz.enqueue(greetType, Greeting("Ada"))
                pendenz.runPending()

                // Assert
                val timer = execution("deferred", "none")
                assertThat(timer.count()).isEqualTo(1)
                assertThat(timer.totalTime(TimeUnit.SECONDS)).isEqualTo(4.0)
            }

        @Test
        fun `execution timer - handler hands the task over - records a handed_over run without an exception`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(greetType) { _, _ -> throw HandOverException("address unclear") } }

                // Act
                pendenz.enqueue(greetType, Greeting("Bob"))
                pendenz.runPending()

                assertThat(execution("handed_over", "none").count()).isEqualTo(1)
            }

        @Test
        fun `block counter - handler reports its resource unavailable - counts one block and one deferred run`() =
            runBlocking<Unit> {
                // Arrange
                val until = clock.now.plus(Duration.ofHours(1))
                val pendenz =
                    pendenz {
                        register(greetType) { _, _ -> throw ResourceUnavailableException(until, "quota used up") }
                    }

                // Act
                pendenz.enqueue(greetType, Greeting("Cleo")) { resource = "mail-server" }
                pendenz.runPending()

                // Assert
                assertThat(registry.find(PendenzMetrics.RESOURCE_BLOCKS).counter()?.count()).isEqualTo(1.0)
                assertThat(execution("deferred", "none").count()).isEqualTo(1)
            }

        @Test
        fun `block counter - operator blocks a resource through the API - counts it with the common tags only`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz {}

                // Act
                pendenz.resources.block("mail-server", clock.now.plus(Duration.ofHours(1)), "maintenance window")

                // Assert
                val blocks = registry.find(PendenzMetrics.RESOURCE_BLOCKS).counter()!!
                assertThat(blocks.count()).isEqualTo(1.0)
                assertThat(blocks.id.tags).containsExactly(Tag.of("queue", "greetings"))
            }
    }

    @Nested
    inner class Interruptions {
        @Test
        fun `execution timer - task cancelled while its handler runs - records a dropped run`() =
            runBlocking<Unit> {
                // Arrange
                lateinit var pendenz: Pendenz<Long>
                pendenz = pendenz { register(greetType) { ctx, _ -> pendenz.cancel(ctx.id) } }
                pendenz.enqueue(greetType, Greeting("Ada"))

                pendenz.runPending()

                assertThat(execution("dropped", "none").count()).isEqualTo(1)
            }

        @Test
        fun `execution timer - worker stopped while a handler runs - records a released run`() =
            runBlocking<Unit> {
                // Arrange
                val started = CompletableDeferred<Unit>()
                val pendenz =
                    pendenz {
                        register(greetType) { _, _ ->
                            started.complete(Unit)
                            awaitCancellation()
                        }
                    }
                pendenz.enqueue(greetType, Greeting("Bob"))
                val options = WorkerOptions(pollInterval = Duration.ofMillis(10), shutdownTimeout = Duration.ZERO)
                val worker = pendenz.startWorker(this, options)
                started.await()

                // Act
                worker.cancelAndJoin()

                assertThat(execution("released", "none").count()).isEqualTo(1)
            }
    }

    @Nested
    inner class Wait {
        @Test
        fun `wait timer - scheduled task claimed 90 seconds after its run time - records 90 seconds`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(greetType) { _, _ -> } }
                pendenz.enqueue(greetType, Greeting("Eve")) { runAt = clock.now.plus(Duration.ofMinutes(1)) }
                clock.advance(Duration.ofSeconds(150))

                pendenz.runPending()

                // Assert
                val timer = registry.find(PendenzMetrics.WAIT).tags(PendenzMetrics.TYPE, "greet").timer()!!
                assertThat(timer.count()).isEqualTo(1)
                assertThat(timer.totalTime(TimeUnit.SECONDS)).isEqualTo(90.0)
            }
    }

    @Nested
    inner class Counters {
        @Test
        fun `enqueued counter - two tasks and one idempotent repeat - counts the 2 stored tasks`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(greetType) { _, _ -> } }

                // Act
                pendenz.enqueue(greetType, Greeting("Ada")) { idempotencyKey = "ada" }
                pendenz.enqueue(greetType, Greeting("Ada")) { idempotencyKey = "ada" }
                pendenz.enqueue(greetType, Greeting("Bob"))

                assertThat(
                    registry
                        .find(PendenzMetrics.ENQUEUED)
                        .tags(PendenzMetrics.TYPE, "greet")
                        .counter()!!
                        .count(),
                ).isEqualTo(2.0)
            }

        @Test
        fun `cycle start - three tasks held by the rule - counts 3 enqueued, 3 held and one start`() =
            runBlocking<Unit> {
                // Arrange
                val refundType =
                    TaskType.withJsonPayload<Greeting>(
                        "refund",
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                    )
                val pendenz = pendenz { register(refundType) { _, _ -> } }
                val payloads = CycleTaskDefinition.of(listOf(Greeting("Ada"), Greeting("Bob"), Greeting("Cleo")))

                pendenz.cycles.start(refundType, payloads) { createdBy = "ada" }

                // Assert
                assertThat(count(PendenzMetrics.ENQUEUED, PendenzMetrics.TYPE, "refund")).isEqualTo(3.0)
                assertThat(count(PendenzMetrics.HELD, PendenzMetrics.TYPE, "refund")).isEqualTo(3.0)
                assertThat(count(PendenzMetrics.CYCLES, PendenzMetrics.OPERATION, "start")).isEqualTo(1.0)
            }

        @Test
        fun `resumeHeldTasks - three held tasks of a cycle resumed at once - counts one resume_held operation`() =
            runBlocking<Unit> {
                // Arrange
                val refundType =
                    TaskType.withJsonPayload<Greeting>(
                        "refund",
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                    )
                val pendenz = pendenz { register(refundType) { _, _ -> } }
                val payloads = CycleTaskDefinition.of(listOf(Greeting("Ada"), Greeting("Bob"), Greeting("Cleo")))
                val cycle = pendenz.cycles.start(refundType, payloads) { createdBy = "ada" }

                pendenz.cycles.resumeHeldTasks(cycle, "second pair of eyes", actor = "bob")

                assertThat(count(PendenzMetrics.CYCLES, PendenzMetrics.OPERATION, "resume_held")).isEqualTo(1.0)
            }

        @Test
        fun `plan and replan - one plan, changed once - counts one plan and one replan operation`() =
            runBlocking<Unit> {
                // Arrange
                val greetType = TaskType.withJsonPayload<Greeting>("greet")
                val pendenz =
                    pendenz {
                        register(greetType) { _, _ -> }
                        cycleSource(greetType) { CycleTaskDefinition.of(listOf(Greeting("Ada"), Greeting("Bob"))) }
                    }
                val cycle = pendenz.cycles.plan(greetType)

                pendenz.cycles.replan(cycle, startsAt = clock.instant().plusSeconds(3600))

                // Assert
                assertThat(count(PendenzMetrics.CYCLES, PendenzMetrics.OPERATION, "plan")).isEqualTo(1.0)
                assertThat(count(PendenzMetrics.CYCLES, PendenzMetrics.OPERATION, "replan")).isEqualTo(1.0)
            }

        @Test
        fun `pause and resume - planned cycle paused and resumed - counts one pause and one resume operation`() =
            runBlocking<Unit> {
                // Arrange
                val greetType = TaskType.withJsonPayload<Greeting>("greet")
                val pendenz =
                    pendenz {
                        register(greetType) { _, _ -> }
                        cycleSource(greetType) { CycleTaskDefinition.of(listOf(Greeting("Ada"), Greeting("Bob"))) }
                    }
                val cycle = pendenz.cycles.plan(greetType) { startsAt = clock.instant().plusSeconds(3600) }

                // Act
                pendenz.cycles.pause(cycle)
                pendenz.cycles.resume(cycle)

                // Assert
                assertThat(count(PendenzMetrics.CYCLES, PendenzMetrics.OPERATION, "pause")).isEqualTo(1.0)
                assertThat(count(PendenzMetrics.CYCLES, PendenzMetrics.OPERATION, "resume")).isEqualTo(1.0)
            }

        @Test
        fun `pass for cycles - planned cycle with a source of two tasks - counts one start and 2 enqueued`() =
            runBlocking<Unit> {
                // Arrange
                val greetType = TaskType.withJsonPayload<Greeting>("greet")
                val pendenz =
                    pendenz {
                        register(greetType) { _, _ -> }
                        cycleSource(greetType) { CycleTaskDefinition.of(listOf(Greeting("Ada"), Greeting("Bob"))) }
                    }
                pendenz.cycles.plan(greetType)

                pendenz.runMaintenance()

                // Assert
                assertThat(count(PendenzMetrics.CYCLES, PendenzMetrics.OPERATION, "start")).isEqualTo(1.0)
                assertThat(count(PendenzMetrics.ENQUEUED, PendenzMetrics.TYPE, "greet")).isEqualTo(2.0)
            }

        @Test
        fun `cycles finished - one cycle without and one with a failed task - counts each under its failures tag`() =
            runBlocking<Unit> {
                // Arrange
                val invoiceType = TaskType.withJsonPayload<Greeting>("send-invoice", retryPolicy = NoRetryPolicy)
                val pendenz =
                    pendenz {
                        register(invoiceType) { _, customer -> check(customer.name != "Cleo") { "no address on file" } }
                    }
                pendenz.cycles.start(invoiceType, CycleTaskDefinition.of(listOf(Greeting("Ada"), Greeting("Bob"))))
                pendenz.cycles.start(invoiceType, CycleTaskDefinition.of(listOf(Greeting("Ada"), Greeting("Cleo"))))
                pendenz.runPending()

                pendenz.runMaintenance()

                // Assert
                val byFailures =
                    registry.find(PendenzMetrics.CYCLES_FINISHED).counters().associate {
                        (it.id.getTag(PendenzMetrics.TYPE) to it.id.getTag(PendenzMetrics.FAILURES)) to it.count()
                    }
                assertThat(byFailures).containsExactlyInAnyOrderEntriesOf(
                    mapOf(("send-invoice" to "none") to 1.0, ("send-invoice" to "some") to 1.0),
                )
            }

        @Test
        fun `cycles finished - cycle cancelled - counts a cancel operation and no end`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(greetType) { _, _ -> } }
                val cycle = pendenz.cycles.start(greetType, CycleTaskDefinition.of(listOf(Greeting("Ada"))))
                pendenz.cycles.cancel(cycle)

                pendenz.runMaintenance()

                // Assert
                assertThat(registry.find(PendenzMetrics.CYCLES_FINISHED).counters()).isEmpty()
                assertThat(count(PendenzMetrics.CYCLES, PendenzMetrics.OPERATION, "cancel")).isEqualTo(1.0)
            }

        @Test
        fun `operator counter - one task cancelled, one complete without effect - counts the cancel only`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(greetType) { _, _ -> } }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))

                // Act
                pendenz.cancel(id, actor = "ops")
                pendenz.complete(id, actor = "ops")

                // Assert
                val operations = registry.find(PendenzMetrics.TASK_OPERATIONS)
                assertThat(operations.tags(PendenzMetrics.OPERATION, "cancel").counter()?.count()).isEqualTo(1.0)
                val completes = registry.find(PendenzMetrics.TASK_OPERATIONS).tags(PendenzMetrics.OPERATION, "complete")
                assertThat(completes.counter()).isNull()
            }

        @Test
        fun `held counter - two tasks held at the enqueue, one enqueued freely - counts two for the type`() =
            runBlocking<Unit> {
                // Arrange
                val refundType =
                    TaskType.withJsonPayload<Greeting>(
                        "refund",
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                    )
                val pendenz =
                    pendenz {
                        register(refundType) { _, _ -> }
                        register(greetType) { _, _ -> }
                    }

                // Act
                pendenz.enqueue(refundType, Greeting("Ada")) { createdBy = "ada" }
                pendenz.enqueue(refundType, Greeting("Bob")) { createdBy = "ada" }
                pendenz.enqueue(greetType, Greeting("Cleo"))

                // Assert
                assertThat(count(PendenzMetrics.HELD, PendenzMetrics.TYPE, "refund")).isEqualTo(2.0)
                assertThat(registry.find(PendenzMetrics.HELD).tags(PendenzMetrics.TYPE, "greet").counter()).isNull()
            }

        @Test
        fun `operator counter - pending task held - is pendenz tasks operations with the tag operation`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(greetType) { _, _ -> } }
                val id = pendenz.enqueue(greetType, Greeting("Ada"))

                // Act
                pendenz.hold(id, "address unclear", actor = "ops")

                // Assert: written as a dashboard writes it, not by the constants
                val counter = registry.find("pendenz.tasks.operations").tags("operation", "hold").counter()
                assertThat(counter?.count()).isEqualTo(1.0)
                assertThat(registry.find("pendenz.tasks.operator").meters()).isEmpty()
            }

        @Test
        fun `operator counter - held task resumed, another cancelled, a third held - counts each operation once`() =
            runBlocking<Unit> {
                // Arrange
                val refundType =
                    TaskType.withJsonPayload<Greeting>(
                        "refund",
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                    )
                val pendenz =
                    pendenz {
                        register(refundType) { _, _ -> }
                        register(greetType) { _, _ -> }
                    }
                val first = pendenz.enqueue(refundType, Greeting("Ada")) { createdBy = "ada" }
                val second = pendenz.enqueue(refundType, Greeting("Bob")) { createdBy = "ada" }
                val third = pendenz.enqueue(greetType, Greeting("Cleo"))

                // Act
                pendenz.resume(first, actor = "bob")
                pendenz.cancel(second, actor = "bob", reason = "duplicate")
                pendenz.hold(third, "address unclear", actor = "bob")

                // Assert
                listOf("resume", "cancel", "hold").forEach { operation ->
                    assertThat(count(PendenzMetrics.TASK_OPERATIONS, PendenzMetrics.OPERATION, operation))
                        .describedAs(operation)
                        .isEqualTo(1.0)
                }
            }

        @Test
        fun `retention counter - a sweep removes two finished tasks - counts two for the type`() =
            runBlocking<Unit> {
                // Arrange
                val fleetingType =
                    TaskType.withJsonPayload<Greeting>(
                        "greet",
                        retention = Retention.delete(Duration.ofDays(1)),
                    )
                val pendenz = pendenz { register(fleetingType) { _, _ -> } }
                repeat(2) { pendenz.enqueue(fleetingType, Greeting("n$it")) }
                pendenz.runPending()
                clock.advance(Duration.ofDays(2))

                pendenz.runMaintenance()

                // Assert
                val removed = registry.find(PendenzMetrics.RETENTION).tags(PendenzMetrics.TYPE, "greet").counter()!!
                assertThat(removed.count()).isEqualTo(2.0)
            }

        @Test
        fun `common tags - queue tag given - every meter carries it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(greetType) { _, _ -> } }

                // Act
                pendenz.enqueue(greetType, Greeting("Ada"))
                pendenz.runPending()

                // Assert
                assertThat(registry.meters).isNotEmpty()
                registry.meters.forEach { meter ->
                    assertThat(meter.id.getTag("queue")).describedAs(meter.id.name).isEqualTo("greetings")
                }
            }
    }

    @Nested
    inner class Backlog {
        @Test
        fun `watchBacklog - interval of zero - throws IllegalArgumentException instead of reading in a loop`() {
            val pendenz = pendenz { register(greetType) { _, _ -> } }

            val attempt = ThrowingCallable { metrics.watchBacklog(pendenz, scope, Duration.ZERO) }

            assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java)
        }

        @Test
        fun `backlog gauge - two pending and one held - reports the count per type and status`() =
            runBlocking<Unit> {
                // Arrange
                val refundType =
                    TaskType.withJsonPayload<Greeting>(
                        "refund",
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                    )
                val pendenz =
                    pendenz {
                        register(greetType) { _, _ -> }
                        register(refundType) { _, _ -> }
                    }
                pendenz.enqueue(greetType, Greeting("Ada"))
                pendenz.enqueue(greetType, Greeting("Bob"))
                pendenz.enqueue(refundType, Greeting("Cleo"))

                metrics.refreshBacklog(pendenz)

                // Assert
                assertThat(backlog("greet", TaskStatus.PENDING)).isEqualTo(2.0)
                assertThat(backlog("greet", TaskStatus.RUNNING)).isZero()
                assertThat(backlog("refund", TaskStatus.ON_HOLD)).isEqualTo(1.0)
            }

        @Test
        fun `backlog gauge - a failed task beside a pending one - no series for FAILED, it is finished`() =
            runBlocking<Unit> {
                // Arrange
                val fragileType = TaskType.withJsonPayload<Greeting>("fragile", retryPolicy = NoRetryPolicy)
                val pendenz = pendenz { register(fragileType) { _, greeting -> check(greeting.name != "Mallory") } }
                pendenz.enqueue(fragileType, Greeting("Mallory"))
                pendenz.runPending()
                pendenz.enqueue(fragileType, Greeting("Ada"))

                metrics.refreshBacklog(pendenz)

                // Assert
                assertThat(backlog("fragile", TaskStatus.PENDING)).isEqualTo(1.0)
                assertThat(backlog("fragile", TaskStatus.FAILED)).isNull()
            }

        @Test
        fun `backlog gauge - type drained since the last refresh - reports 0 instead of the last value`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(greetType) { _, _ -> } }
                pendenz.enqueue(greetType, Greeting("Ada"))
                metrics.refreshBacklog(pendenz)
                pendenz.runPending()

                metrics.refreshBacklog(pendenz)

                assertThat(backlog("greet", TaskStatus.PENDING)).isZero()
            }

        @Test
        fun `oldest gauge - task due 5 minutes ago - reports 5 minutes and keeps growing with the clock`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(greetType) { _, _ -> } }
                pendenz.enqueue(greetType, Greeting("Ada"))
                clock.advance(Duration.ofMinutes(5))

                metrics.refreshBacklog(pendenz)

                // Assert
                val oldest =
                    registry
                        .find(
                            PendenzMetrics.BACKLOG_OLDEST,
                        ).tags(PendenzMetrics.TYPE, "greet")
                        .timeGauge()!!
                assertThat(oldest.value(TimeUnit.MINUTES)).isEqualTo(5.0)
                clock.advance(Duration.ofMinutes(1))
                assertThat(oldest.value(TimeUnit.MINUTES)).isEqualTo(6.0)
            }

        @Test
        fun `watchBacklog - the backlog query fails once - the watch goes on and the next refresh sets the gauge`() =
            runBlocking<Unit> {
                // Arrange: the first read fails, as with a pool that is briefly exhausted
                val failOnce = AtomicBoolean(true)
                val inner = InMemoryTaskStore(IdType.BIGINT)
                val flaky =
                    object : TaskStore<Long> by inner {
                        override fun readBacklog(
                            transaction: StoreTransaction,
                            now: Instant,
                        ): List<io.github.pendenzlib.Backlog> {
                            check(!failOnce.getAndSet(false)) { "pool exhausted" }
                            return inner.readBacklog(transaction, now)
                        }
                    }
                val pendenz =
                    Pendenz.create {
                        store(flaky)
                        clock(clock)
                        register(greetType) { _, _ -> }
                    }
                pendenz.enqueue(greetType, Greeting("Ada"))

                metrics.watchBacklog(pendenz, scope, Duration.ofMillis(20))

                await atMost Duration.ofSeconds(5) untilAsserted {
                    assertThat(backlog("greet", TaskStatus.PENDING)).isEqualTo(1.0)
                }
                assertThat(failOnce.get()).isFalse()
            }

        @Test
        fun `watchBacklog - the backlog query times out once in the store - the next refresh sets the gauge`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenzWhoseFirstBacklogReadTimesOut()
                pendenz.enqueue(greetType, Greeting("Ada"))

                metrics.watchBacklog(pendenz, scope, Duration.ofMillis(20))

                await atMost Duration.ofSeconds(5) untilAsserted {
                    assertThat(backlog("greet", TaskStatus.PENDING)).isEqualTo(1.0)
                }
            }

        @Test
        fun `watchBacklog - on an executor, the query times out once in the store - the next refresh sets the gauge`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenzWhoseFirstBacklogReadTimesOut()
                pendenz.enqueue(greetType, Greeting("Bob"))
                val executor = Executors.newSingleThreadScheduledExecutor()

                try {
                    metrics.watchBacklog(pendenz, executor, Duration.ofMillis(20))

                    await atMost Duration.ofSeconds(5) untilAsserted {
                        assertThat(backlog("greet", TaskStatus.PENDING)).isEqualTo(1.0)
                    }
                } finally {
                    executor.shutdownNow()
                }
            }

        /** The first read throws a CancellationException of its own, as a `withTimeout` in a provider does. */
        private fun pendenzWhoseFirstBacklogReadTimesOut(): Pendenz<Long> {
            val isFirstRead = AtomicBoolean(true)
            val inner = InMemoryTaskStore(IdType.BIGINT)
            val timingOut =
                object : TaskStore<Long> by inner {
                    override fun readBacklog(
                        transaction: StoreTransaction,
                        now: Instant,
                    ): List<io.github.pendenzlib.Backlog> {
                        if (isFirstRead.getAndSet(false)) throw CancellationException("no connection within a second")
                        return inner.readBacklog(transaction, now)
                    }
                }
            return Pendenz.create {
                store(timingOut)
                clock(clock)
                register(greetType) { _, _ -> }
            }
        }

        @Test
        fun `watchBacklog - task enqueued after the watch started - the gauge reaches 1`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(greetType) { _, _ -> } }
                metrics.watchBacklog(pendenz, scope, Duration.ofMillis(20))

                pendenz.enqueue(greetType, Greeting("Ada"))

                await atMost Duration.ofSeconds(5) untilAsserted {
                    assertThat(backlog("greet", TaskStatus.PENDING)).isEqualTo(1.0)
                }
            }
    }

    @Nested
    inner class Schedules {
        private val hourly = Schedule.every(Duration.ofHours(1))

        @Test
        fun `next gauge - occurrence due in 40 minutes - reports 40 minutes, then less as the clock moves`() =
            runBlocking<Unit> {
                // Arrange: the clock stands at 09:20, the occurrence is due at 10:00
                clock.now = Instant.parse("2026-10-19T09:20:00Z")
                val pendenz = scheduled()
                pendenz.runPending()

                metrics.refreshBacklog(pendenz)

                // Assert
                val next = scheduleGauge(PendenzMetrics.SCHEDULE_NEXT_RUN)
                assertThat(next.value(TimeUnit.MINUTES)).isEqualTo(40.0)
                clock.advance(Duration.ofMinutes(10))
                assertThat(next.value(TimeUnit.MINUTES)).isEqualTo(30.0)
            }

        @Test
        fun `next gauge - occurrence overdue by 15 minutes since the refresh - reports minus 15 minutes`() =
            runBlocking<Unit> {
                // Arrange
                clock.now = Instant.parse("2026-10-19T09:20:00Z")
                val pendenz = scheduled()
                pendenz.runPending()
                metrics.refreshBacklog(pendenz)

                clock.now = Instant.parse("2026-10-19T10:15:00Z")

                assertThat(scheduleGauge(PendenzMetrics.SCHEDULE_NEXT_RUN).value(TimeUnit.MINUTES)).isEqualTo(-15.0)
            }

        @Test
        fun `next gauge - schedule refreshed - is named pendenz schedules next run and nothing else`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = scheduled()
                pendenz.runPending()

                metrics.refreshBacklog(pendenz)

                assertThat(registry.meters.map { it.id.name }.filter { it.startsWith("pendenz.schedules") })
                    .containsExactlyInAnyOrder("pendenz.schedules.next.run", "pendenz.schedules.last.success")
            }

        @Test
        fun `next gauge - open occurrence cancelled, series broken - reports NaN`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = scheduled()
                pendenz.runPending()
                pendenz.cancel(pendenz.readTasks().single().id, actor = "ops")

                metrics.refreshBacklog(pendenz)

                assertThat(scheduleGauge(PendenzMetrics.SCHEDULE_NEXT_RUN).value(TimeUnit.SECONDS)).isNaN()
            }

        @Test
        fun `last success gauge - occurrence succeeded 2 hours ago - reports 2 hours`() =
            runBlocking<Unit> {
                // Arrange
                clock.now = Instant.parse("2026-10-19T09:20:00Z")
                val pendenz = scheduled()
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T10:00:00Z")
                pendenz.runPending()
                metrics.refreshBacklog(pendenz)

                clock.now = Instant.parse("2026-10-19T12:00:00Z")

                assertThat(scheduleGauge(PendenzMetrics.SCHEDULE_LAST_SUCCESS).value(TimeUnit.HOURS)).isEqualTo(2.0)
            }

        @Test
        fun `last success gauge - no occurrence has succeeded - reports NaN`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = scheduled()
                pendenz.runPending()

                metrics.refreshBacklog(pendenz)

                assertThat(scheduleGauge(PendenzMetrics.SCHEDULE_LAST_SUCCESS).value(TimeUnit.SECONDS)).isNaN()
            }

        @Test
        fun `schedule gauges - queue without schedules - none registered`() =
            runBlocking<Unit> {
                val pendenz = pendenz { register(greetType) { _, _ -> } }

                metrics.refreshBacklog(pendenz)

                assertThat(registry.find(PendenzMetrics.SCHEDULE_NEXT_RUN).meters()).isEmpty()
            }

        private fun scheduled(): Pendenz<Long> =
            pendenz {
                register(greetType) { _, _ -> }
                schedule("hourly-greeting", greetType, Greeting("Ada"), hourly)
            }

        private fun scheduleGauge(name: String): TimeGauge =
            registry
                .find(name)
                .tags(PendenzMetrics.SCHEDULE, "hourly-greeting", PendenzMetrics.TYPE, "greet")
                .timeGauge()!!
    }

    private fun execution(
        outcome: String,
        exception: String,
    ) = registry
        .find(PendenzMetrics.EXECUTION)
        .tags(PendenzMetrics.TYPE, "greet", PendenzMetrics.OUTCOME, outcome, PendenzMetrics.EXCEPTION, exception)
        .timer()!!

    private fun count(
        name: String,
        tagKey: String,
        tagValue: String,
    ): Double? =
        registry
            .find(name)
            .tags(tagKey, tagValue)
            .counter()
            ?.count()

    private fun backlog(
        type: String,
        status: TaskStatus,
    ): Double? =
        registry
            .find(PendenzMetrics.BACKLOG)
            .tags(PendenzMetrics.TYPE, type, PendenzMetrics.STATUS, status.name)
            .gauge()
            ?.value()

    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit): Pendenz<Long> =
        Pendenz.create {
            inMemory()
            clock(clock)
            listener(metrics)
            configure()
        }
}
