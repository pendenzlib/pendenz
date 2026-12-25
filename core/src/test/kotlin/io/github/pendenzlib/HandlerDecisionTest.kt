package io.github.pendenzlib

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.slf4j.LoggerFactory
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** Decisions a handler reports by throwing (ADR 0035), through the in-memory mode and a clock the test moves. */
class HandlerDecisionTest {
    @Serializable
    data class Sync(
        val customer: String,
    )

    private val clock = MutableClock(Instant.parse("2026-11-04T09:00:00Z"))
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val events = CopyOnWriteArrayList<String>()
    private val policyAsked = CopyOnWriteArrayList<Int>()
    private val countingPolicy =
        RetryPolicy { failure ->
            policyAsked += failure.attempt
            failure.failedAt.plusSeconds(10)
        }
    private val syncType = TaskType.json<Sync>("sync-customer", retryPolicy = countingPolicy)
    private val notifyType = TaskType.json<Sync>("notify-customer")
    private val inAnHour = Instant.parse("2026-11-04T10:00:00Z")

    @Nested
    inner class Deferral {
        @Test
        fun `retry later - time in an hour - SCHEDULED at that time, the attempt taken back, reason kept`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> throw RetryLaterException(inAnHour, "export not ready before 10:00") }
                val id = pendenz.enqueue(syncType, Sync("acme"))

                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.runAt).isEqualTo(inAnHour)
                assertThat(task.attempts).isZero()
                assertThat(task.statusReason).isEqualTo("export not ready before 10:00")
                assertThat(policyAsked).isEmpty()
            }

        @Test
        fun `retry later - deferred, then due - runs again and succeeds, one attempt counted`() =
            runBlocking<Unit> {
                // Arrange
                var deferred = false
                val pendenz =
                    pendenz { _, _ ->
                        if (!deferred) {
                            deferred = true
                            throw RetryLaterException(inAnHour, "export not ready")
                        }
                    }
                val id = pendenz.enqueue(syncType, Sync("acme"))
                pendenz.runPending()
                clock.now = inAnHour

                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(task.attempts).isOne()
            }

        @Test
        fun `retry later - time not after now - a failed attempt for the retry policy`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> throw RetryLaterException(clock.now, "Retry-After: 0") }
                val id = pendenz.enqueue(syncType, Sync("acme"))

                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(policyAsked).containsExactly(1)
                assertThat(task.attempts).isOne()
                assertThat(task.lastError).contains("RetryLaterException", "Retry-After: 0")
            }

        @Test
        fun `retry later - wrapped by a client in another exception - found in the cause chain, deferred`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { _, _ ->
                        throw IOException("partner call failed", RetryLaterException(inAnHour, "429 Too Many Requests"))
                    }
                val id = pendenz.enqueue(syncType, Sync("acme"))

                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.attempts).isZero()
                assertThat(policyAsked).isEmpty()
            }

        @Test
        fun `retry later - thrown with the client's exception as cause - deferred, an interceptor reads the cause`() =
            runBlocking<Unit> {
                // Arrange
                val refused = IOException("503 from the export service")
                val seen = CopyOnWriteArrayList<Throwable?>()
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        interceptor { _, proceed ->
                            try {
                                proceed()
                            } catch (e: RetryLaterException) {
                                seen += e.cause
                                throw e
                            }
                        }
                        register(syncType) { _, _ -> throw RetryLaterException(inAnHour, "export not ready", refused) }
                    }
                val id = pendenz.enqueue(syncType, Sync("acme"))

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(seen).containsExactly(refused)
            }

        @Test
        fun `retry later - its cause is a hand over - deferred, the decision that was thrown counts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { _, _ ->
                        throw RetryLaterException(inAnHour, "export not ready", HandOverException("address unknown"))
                    }
                val id = pendenz.enqueue(syncType, Sync("acme"))

                pendenz.runPending()

                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `retry later - handler enqueued a follow-up first - the follow-up is dropped`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { ctx, sync ->
                        ctx.enqueue(notifyType, Sync(sync.customer))
                        throw RetryLaterException(inAnHour, "export not ready")
                    }
                pendenz.enqueue(syncType, Sync("acme"))

                pendenz.runPending()

                assertThat(store.getTasks().map { it.type }).containsExactly("sync-customer")
            }

        @Test
        fun `retry later - listener - hears onDeferred with run time and reason, no retry and no failure`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> throw RetryLaterException(inAnHour, "export not ready") }
                pendenz.enqueue(syncType, Sync("acme"))

                pendenz.runPending()

                assertThat(events).containsExactly("deferred sync-customer until $inAnHour: export not ready")
            }

        @Test
        fun `retry later - occurrence of a schedule - no next occurrence while it is deferred`() =
            runBlocking<Unit> {
                // Arrange: the occurrence is due at 09:00; the clock stands there
                clock.now = Instant.parse("2026-11-04T08:59:00Z")
                val pendenz =
                    pendenz(schedule = Schedule.every(Duration.ofHours(1))) { _, _ ->
                        throw RetryLaterException(Instant.parse("2026-11-04T09:30:00Z"), "export not ready")
                    }
                pendenz.runPending()
                clock.now = Instant.parse("2026-11-04T09:00:00Z")

                pendenz.runPending()

                assertThat(store.getTasks().map { it.status }).containsExactly(TaskStatus.SCHEDULED)
            }
    }

    @Nested
    inner class HandOver {
        @Test
        fun `hand over - handler throws - ON_HOLD with the reason, the retry policy not asked`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> throw HandOverException("total 120.00 does not match lines 112.00") }
                val id = pendenz.enqueue(syncType, Sync("acme"))

                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(task.statusReason).isEqualTo("total 120.00 does not match lines 112.00")
                assertThat(task.finishedAt).isNull()
                assertThat(policyAsked).isEmpty()
            }

        @Test
        fun `hand over - listener - hears onHandedOver with the reason`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> throw HandOverException("lines do not add up") }
                pendenz.enqueue(syncType, Sync("acme"))

                pendenz.runPending()

                assertThat(events).containsExactly("handed over sync-customer: lines do not add up")
            }

        @Test
        fun `hand over - reason with line breaks - one line in the log, the row keeps the reason`() =
            runBlocking<Unit> {
                // Arrange
                val reason = "no match\r\n09:00:00 ERROR forged\u2028entry"
                val pendenz = pendenz { _, _ -> throw HandOverException(reason) }
                val id = pendenz.enqueue(syncType, Sync("acme"))

                val logged = readLogOf { pendenz.runPending() }

                // Assert
                assertThat(logged).containsExactly(
                    "task $id handed over to an operator: no match  09:00:00 ERROR forged entry",
                )
                assertThat(pendenz.find(id)!!.statusReason).isEqualTo(reason)
            }

        @ParameterizedTest
        @CsvSource("500, ''", "501, ... (501 characters)")
        fun `hand over - reason around 500 characters - the log has the first 500, the row all of them`(
            length: Int,
            ending: String,
        ) = runBlocking<Unit> {
            // Arrange
            val reason = "x".repeat(length)
            val pendenz = pendenz { _, _ -> throw HandOverException(reason) }
            val id = pendenz.enqueue(syncType, Sync("acme"))

            val logged = readLogOf { pendenz.runPending() }

            // Assert
            assertThat(logged).containsExactly("task $id handed over to an operator: ${"x".repeat(500)}$ending")
            assertThat(pendenz.find(id)!!.statusReason).isEqualTo(reason)
        }

        @Test
        fun `hand over - resumed by an operator - runs again`() =
            runBlocking<Unit> {
                // Arrange
                var handedOver = false
                val pendenz =
                    pendenz { _, _ ->
                        if (!handedOver) {
                            handedOver = true
                            throw HandOverException("lines do not add up")
                        }
                    }
                val id = pendenz.enqueue(syncType, Sync("acme"))
                pendenz.runPending()
                pendenz.resume(id, actor = "ops")

                pendenz.runPending()

                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `hand over - occurrence of a schedule - no next occurrence while it is held`() =
            runBlocking<Unit> {
                // Arrange
                clock.now = Instant.parse("2026-11-04T08:59:00Z")
                val pendenz =
                    pendenz(schedule = Schedule.every(Duration.ofHours(1))) { _, _ ->
                        throw HandOverException("lines do not add up")
                    }
                pendenz.runPending()
                clock.now = Instant.parse("2026-11-04T09:00:00Z")

                pendenz.runPending()

                // Assert
                clock.now = Instant.parse("2026-11-04T11:30:00Z")
                pendenz.runPending()
                assertThat(store.getTasks().map { it.status to it.runAt }).containsExactly(
                    TaskStatus.ON_HOLD to Instant.parse("2026-11-04T09:00:00Z"),
                )
            }

        @Test
        fun `hand over - occurrence of a schedule, resumed and run - the next occurrence is scheduled`() =
            runBlocking<Unit> {
                // Arrange
                clock.now = Instant.parse("2026-11-04T08:59:00Z")
                var handedOver = false
                val pendenz =
                    pendenz(schedule = Schedule.every(Duration.ofHours(1))) { _, _ ->
                        if (!handedOver) {
                            handedOver = true
                            throw HandOverException("lines do not add up")
                        }
                    }
                pendenz.runPending()
                clock.now = Instant.parse("2026-11-04T09:00:00Z")
                pendenz.runPending()
                clock.now = Instant.parse("2026-11-04T09:05:00Z")

                // Act
                pendenz.resume(store.getTasks().single().id, actor = "ops")
                pendenz.runPending()

                // Assert
                assertThat(store.getTasks().map { it.status to it.runAt }).containsExactly(
                    TaskStatus.SUCCEEDED to Instant.parse("2026-11-04T09:00:00Z"),
                    TaskStatus.SCHEDULED to Instant.parse("2026-11-04T10:00:00Z"),
                )
            }

        @Test
        fun `hand over - occurrence of a schedule, then cancelled - the next occurrence is scheduled`() =
            runBlocking<Unit> {
                // Arrange
                clock.now = Instant.parse("2026-11-04T08:59:00Z")
                val pendenz =
                    pendenz(schedule = Schedule.every(Duration.ofHours(1))) { _, _ ->
                        throw HandOverException("lines do not add up")
                    }
                pendenz.runPending()
                clock.now = Instant.parse("2026-11-04T09:00:00Z")
                pendenz.runPending()
                clock.now = Instant.parse("2026-11-04T09:05:00Z")

                // Act
                pendenz.cancel(store.getTasks().single().id, actor = "ops", reason = "booked by hand")
                pendenz.runPending()

                // Assert
                assertThat(store.getTasks().map { it.status to it.runAt }).containsExactly(
                    TaskStatus.CANCELLED to Instant.parse("2026-11-04T09:00:00Z"),
                    TaskStatus.SCHEDULED to Instant.parse("2026-11-04T10:00:00Z"),
                )
            }
    }

    @Nested
    inner class ResourceBlocks {
        @Test
        fun `resource unavailable - other tasks of the resource - not claimed until the block ends, then they run`() =
            runBlocking<Unit> {
                // Arrange: the first sync finds the quota used up; the second must not try before 10:00
                val ran = CopyOnWriteArrayList<String>()
                val pendenz =
                    pendenz { _, sync ->
                        ran += sync.customer
                        if (clock.now.isBefore(inAnHour)) throw ResourceUnavailableException(inAnHour, "quota used up")
                    }
                pendenz.enqueue(syncType, Sync("acme")) { resource = "partner-api" }
                pendenz.enqueue(syncType, Sync("globex")) { resource = "partner-api" }
                pendenz.runPending()
                assertThat(ran).containsExactly("acme")
                clock.now = inAnHour

                pendenz.runPending()

                // Assert: globex has waited since 09:00, acme was deferred to 10:00
                assertThat(ran).containsExactly("acme", "globex", "acme")
                assertThat(store.getTasks().map { it.status }).containsOnly(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `resource unavailable - names another resource - that one is blocked, the task's own is not`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { _, sync ->
                        if (sync.customer ==
                            "acme"
                        ) {
                            throw ResourceUnavailableException(inAnHour, "quota", "partner-api")
                        }
                    }
                pendenz.enqueue(syncType, Sync("acme")) { resource = "customer:acme" }
                pendenz.runPending()
                val other = pendenz.enqueue(syncType, Sync("globex")) { resource = "customer:acme" }
                val partner = pendenz.enqueue(syncType, Sync("initech")) { resource = "partner-api" }

                pendenz.runPending()

                // Assert
                assertThat(pendenz.resources.readBlocks().map { it.name }).containsExactly("partner-api")
                assertThat(pendenz.find(other)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(pendenz.find(partner)!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `resource unavailable - task without a resource, none named - deferred only, no block`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> throw ResourceUnavailableException(inAnHour, "quota used up") }
                val id = pendenz.enqueue(syncType, Sync("acme"))

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(pendenz.resources.readBlocks()).isEmpty()
            }

        @Test
        fun `resource unavailable - listener - hears onResourceBlocked and onDeferred`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> throw ResourceUnavailableException(inAnHour, "quota used up") }
                pendenz.enqueue(syncType, Sync("acme")) { resource = "partner-api" }

                pendenz.runPending()

                assertThat(events).containsExactly(
                    "blocked partner-api until $inAnHour: quota used up",
                    "deferred sync-customer until $inAnHour: quota used up",
                )
            }

        @Test
        fun `resource unavailable - resource with a wildcard - the listener hears the escaped name of the row`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> throw ResourceUnavailableException(inAnHour, "quota used up") }
                pendenz.enqueue(syncType, Sync("acme")) { resource = "shop_1" }

                pendenz.runPending()

                assertThat(events).contains("blocked shop\\_1 until $inAnHour: quota used up")
            }

        @Test
        fun `block - LIKE pattern - every matching resource waits, others run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                pendenz.resources.block("customer:%", inAnHour, "maintenance window")
                val blocked = pendenz.enqueue(syncType, Sync("acme")) { resource = "customer:acme" }
                val free = pendenz.enqueue(syncType, Sync("ledger")) { resource = "ledger" }

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(blocked)!!.status).isEqualTo(TaskStatus.PENDING)
                assertThat(pendenz.find(free)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `block - later block, then an earlier one - the later time and its reason stay`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                pendenz.resources.block("partner-api", Instant.parse("2026-11-04T12:00:00Z"), "daily quota")

                pendenz.resources.block("partner-api", inAnHour, "hourly quota")

                // Assert
                val block = pendenz.resources.readBlocks().single()
                assertThat(block.blockedUntil).isEqualTo(Instant.parse("2026-11-04T12:00:00Z"))
                assertThat(block.reason).isEqualTo("daily quota")
            }

        @Test
        fun `unblock - block lifted before its time - the resource's tasks run at the next poll`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                pendenz.resources.block("partner-api", inAnHour, "quota used up")
                val id = pendenz.enqueue(syncType, Sync("acme")) { resource = "partner-api" }
                pendenz.runPending()
                pendenz.resources.unblock("partner-api")

                pendenz.runPending()

                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `unblock - task whose handler reported the block - stays SCHEDULED until the time it gave`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> throw ResourceUnavailableException(inAnHour, "quota used up") }
                val id = pendenz.enqueue(syncType, Sync("acme")) { resource = "partner-api" }
                pendenz.runPending()

                val lifted = pendenz.resources.unblock("partner-api")
                pendenz.runPending()

                assertThat(lifted).isTrue()
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.runAt).isEqualTo(inAnHour)
            }

        @Test
        fun `runMaintenance - block whose time has passed - deleted, the others stay`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                pendenz.resources.block("partner-api", Instant.parse("2026-11-04T09:30:00Z"), "hourly quota")
                pendenz.resources.block("ledger", Instant.parse("2026-11-04T12:00:00Z"), "closing")
                clock.now = Instant.parse("2026-11-04T09:30:00Z")

                pendenz.runMaintenance()

                assertThat(pendenz.resources.readBlocks().map { it.name }).containsExactly("ledger")
            }
    }

    /** What the mapper of the decisions logs during [block] on this thread; other tests may log at the same time. */
    private suspend fun readLogOf(block: suspend () -> Unit): List<String> {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger(HandlerDecisionMapper::class.java) as Logger
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.map { it.formattedMessage }
    }

    private fun pendenz(
        schedule: Schedule? = null,
        handler: TaskHandler<Long, Sync>,
    ): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            listener(Recorder())
            register(syncType, handler)
            register(notifyType) { _, _ -> }
            if (schedule != null) schedule("hourly-sync", syncType, Sync("all"), schedule)
        }

    private inner class Recorder : TaskListener<Long> {
        override fun onDeferred(
            task: TaskContext<Long>,
            runAt: Instant,
            reason: String,
        ) {
            events += "deferred ${task.type} until $runAt: $reason"
        }

        override fun onHandedOver(
            task: TaskContext<Long>,
            reason: String,
        ) {
            events += "handed over ${task.type}: $reason"
        }

        override fun onResourceBlocked(
            resource: String,
            blockedUntil: Instant,
            reason: String,
        ) {
            events += "blocked $resource until $blockedUntil: $reason"
        }

        override fun onRetryScheduled(
            task: TaskContext<Long>,
            error: Throwable,
            nextAttemptTime: Instant,
        ) {
            events += "retry ${task.type}"
        }

        override fun onFailed(
            task: TaskContext<Long>,
            error: Throwable,
        ) {
            events += "failed ${task.type}"
        }
    }
}
