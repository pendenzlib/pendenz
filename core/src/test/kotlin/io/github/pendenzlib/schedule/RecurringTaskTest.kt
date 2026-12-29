package io.github.pendenzlib.schedule

import io.github.pendenzlib.ExponentialBackoffRetryPolicy
import io.github.pendenzlib.HoldOnEnqueueRule
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskHandler
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** Recurring tasks (ADR 0033), through the in-memory mode and a clock the test moves. */
class RecurringTaskTest {
    @Serializable
    data class Digest(
        val audience: String,
    )

    @Serializable
    data class Mail(
        val to: String,
    )

    private val clock = MutableClock(Instant.parse("2026-10-19T09:20:00Z"))
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val sentAt = CopyOnWriteArrayList<Instant>()
    private val events = CopyOnWriteArrayList<String>()
    private val digestType = TaskType.withJsonPayload<Digest>("send-digest", retryPolicy = NoRetryPolicy)
    private val mailType = TaskType.withJsonPayload<Mail>("send-mail")
    private val heldDigestType =
        TaskType.withJsonPayload<Digest>(
            "send-digest",
            holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
        )
    private val hourly = Schedule.every(Duration.ofHours(1))

    @Nested
    inner class FirstOccurrence {
        @Test
        fun `runPending - schedule without occurrence - the next fire time is SCHEDULED, created by the schedule`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                pendenz.runPending()

                // Assert
                val occurrence = store.getTasks().single()
                assertThat(occurrence.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(occurrence.runAt).isEqualTo(Instant.parse("2026-10-19T10:00:00Z"))
                assertThat(occurrence.createdBy).isEqualTo("schedule:hourly-digest")
                assertThat(occurrence.idempotencyKey).isEqualTo("schedule:hourly-digest@2026-10-19T10:00:00Z")
                assertThat(occurrence.payload).containsEntry("payload", """{"audience":"team"}""")
                assertThat(events).containsExactly("enqueued send-digest #${occurrence.id}")
            }

        @Test
        fun `runPending - called again before the fire time - still one occurrence`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.runPending()
                clock.advance(Duration.ofMinutes(10))

                pendenz.runPending()

                assertThat(store.getTasks()).hasSize(1)
            }

        @Test
        fun `runMaintenance - schedule without occurrence - inserts the next fire time`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                pendenz.runMaintenance()

                assertThat(store.getTasks().single().runAt).isEqualTo(Instant.parse("2026-10-19T10:00:00Z"))
            }

        @Test
        fun `runPending - schedule has ended - inserts nothing`() =
            runBlocking<Unit> {
                val pendenz = pendenz(schedule = { null })

                pendenz.runPending()

                assertThat(store.getTasks()).isEmpty()
            }
    }

    @Nested
    inner class Series {
        @Test
        fun `runPending - fire time reached - the occurrence runs once and leaves the next one`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T10:00:00Z")

                val ran = pendenz.runPending()

                // Assert
                assertThat(ran).isEqualTo(1)
                assertThat(sentAt).containsExactly(Instant.parse("2026-10-19T10:00:00Z"))
                assertThat(store.getTasks().map { it.status to it.runAt }).containsExactly(
                    TaskStatus.SUCCEEDED to Instant.parse("2026-10-19T10:00:00Z"),
                    TaskStatus.SCHEDULED to Instant.parse("2026-10-19T11:00:00Z"),
                )
            }

        @Test
        fun `runPending - occurrence has run - the listener hears of the next one`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T10:00:00Z")
                events.clear()

                pendenz.runPending()

                assertThat(events).containsExactly("enqueued send-digest #${store.getTasks().last().id}")
            }

        @Test
        fun `occurrence - handler fails with no retry left - FAILED, and the next one is scheduled anyway`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> error("mail server down") }
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T10:00:00Z")

                pendenz.runPending()

                assertThat(store.getTasks().map { it.status to it.runAt }).containsExactly(
                    TaskStatus.FAILED to Instant.parse("2026-10-19T10:00:00Z"),
                    TaskStatus.SCHEDULED to Instant.parse("2026-10-19T11:00:00Z"),
                )
            }

        @Test
        fun `occurrence - handler fails with retries left - SCHEDULED, and no next occurrence yet`() =
            runBlocking<Unit> {
                // Arrange
                val retriedType =
                    TaskType.withJsonPayload<Digest>(
                        "send-digest",
                        retryPolicy = ExponentialBackoffRetryPolicy(jitter = 0.0),
                    )
                val pendenz = pendenz(type = retriedType) { _, _ -> error("mail server down") }
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T10:00:00Z")

                pendenz.runPending()

                assertThat(store.getTasks().map { it.status }).containsExactly(TaskStatus.SCHEDULED)
            }

        @Test
        fun `occurrence - handler enqueues a follow-up of another type - the next occurrence is scheduled too`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { ctx, d -> ctx.enqueue(mailType, Mail(d.audience)) }
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T10:00:00Z")

                pendenz.runPending()

                // Assert: the follow-up carries the schedule as creator, but only occurrences hold the series
                val next = store.getTasks().single { it.type == "send-digest" && it.status == TaskStatus.SCHEDULED }
                assertThat(next.runAt).isEqualTo(Instant.parse("2026-10-19T11:00:00Z"))
                val followUp = store.getTasks().single { it.type == "send-mail" }
                assertThat(followUp.createdBy).isEqualTo("schedule:hourly-digest")
            }

        @Test
        fun `runPending - several fire times missed - the overdue occurrence runs once, then the next after now`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T13:30:00Z")

                pendenz.runPending()

                // Assert
                assertThat(sentAt).containsExactly(Instant.parse("2026-10-19T10:00:00Z"))
                assertThat(store.getTasks().map { it.status to it.runAt }).containsExactly(
                    TaskStatus.SUCCEEDED to Instant.parse("2026-10-19T10:00:00Z"),
                    TaskStatus.SCHEDULED to Instant.parse("2026-10-19T14:00:00Z"),
                )
            }

        @Test
        fun `occurrence - type that holds - the listener hears that it was enqueued, then why it is held`() =
            runBlocking<Unit> {
                val pendenz = pendenz(type = heldDigestType)

                pendenz.runPending()

                // Assert
                val id = store.getTasks().single().id
                assertThat(events).containsExactly(
                    "enqueued send-digest #$id",
                    "held send-digest #$id: second pair of eyes",
                )
            }

        @Test
        fun `occurrence - type that holds - the held occurrence keeps the series waiting past its fire times`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz(type = heldDigestType)
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T12:30:00Z")

                pendenz.runPending()

                // Assert
                val occurrence = store.getTasks().single()
                assertThat(occurrence.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(occurrence.runAt).isEqualTo(Instant.parse("2026-10-19T10:00:00Z"))
                assertThat(sentAt).isEmpty()
            }

        @Test
        fun `occurrence - held by the rule, resumed and run - the next one is inserted, held as well`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz(type = heldDigestType)
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T10:05:00Z")

                // Act
                pendenz.resume(store.getTasks().single().id, actor = "ops")
                pendenz.runPending()

                // Assert
                assertThat(store.getTasks().map { it.status to it.runAt }).containsExactly(
                    TaskStatus.SUCCEEDED to Instant.parse("2026-10-19T10:00:00Z"),
                    TaskStatus.ON_HOLD to Instant.parse("2026-10-19T11:00:00Z"),
                )
            }

        @Test
        fun `occurrence - held by the rule, then cancelled - the next one is inserted, held as well`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz(type = heldDigestType)
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T10:05:00Z")

                // Act
                pendenz.cancel(store.getTasks().single().id, actor = "ops", reason = "no digest today")
                pendenz.runPending()

                // Assert
                assertThat(sentAt).isEmpty()
                assertThat(store.getTasks().map { it.status to it.runAt }).containsExactly(
                    TaskStatus.CANCELLED to Instant.parse("2026-10-19T10:00:00Z"),
                    TaskStatus.ON_HOLD to Instant.parse("2026-10-19T11:00:00Z"),
                )
            }
    }

    @Nested
    inner class OperatorInterventions {
        @Test
        fun `check - occurrence cancelled before its fire time - inserts nothing while that fire time is ahead`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.runPending()
                pendenz.cancel(store.getTasks().single().id, actor = "ops")
                clock.now = Instant.parse("2026-10-19T09:40:00Z")

                pendenz.runPending()

                assertThat(store.getTasks().map { it.status }).containsExactly(TaskStatus.CANCELLED)
            }

        @Test
        fun `check - occurrence cancelled and its fire time passed - the next one, the cancelled one never ran`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.runPending()
                pendenz.cancel(store.getTasks().single().id, actor = "ops")
                clock.now = Instant.parse("2026-10-19T10:05:00Z")

                pendenz.runPending()

                // Assert
                assertThat(sentAt).isEmpty()
                assertThat(store.getTasks().map { it.status to it.runAt }).containsExactly(
                    TaskStatus.CANCELLED to Instant.parse("2026-10-19T10:00:00Z"),
                    TaskStatus.SCHEDULED to Instant.parse("2026-10-19T11:00:00Z"),
                )
            }

        @Test
        fun `check - occurrence held by an operator - no next one while it is held`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.runPending()
                pendenz.hold(store.getTasks().single().id, "report template broken", actor = "ops")
                clock.now = Instant.parse("2026-10-19T10:05:00Z")

                pendenz.runMaintenance()

                assertThat(store.getTasks().map { it.status to it.runAt }).containsExactly(
                    TaskStatus.ON_HOLD to Instant.parse("2026-10-19T10:00:00Z"),
                )
            }

        @Test
        fun `check - occurrence held by an operator, resumed and run - the next one is scheduled`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.runPending()
                val id = store.getTasks().single().id
                pendenz.hold(id, "report template broken", actor = "ops")
                clock.now = Instant.parse("2026-10-19T10:05:00Z")

                // Act
                pendenz.resume(id, actor = "ops")
                pendenz.runPending()

                // Assert
                assertThat(store.getTasks().map { it.status to it.runAt }).containsExactly(
                    TaskStatus.SUCCEEDED to Instant.parse("2026-10-19T10:00:00Z"),
                    TaskStatus.SCHEDULED to Instant.parse("2026-10-19T11:00:00Z"),
                )
            }

        @Test
        fun `check - occurrence held by an operator, then cancelled - the next one is scheduled`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.runPending()
                val id = store.getTasks().single().id
                pendenz.hold(id, "report template broken", actor = "ops")
                clock.now = Instant.parse("2026-10-19T10:05:00Z")

                // Act
                pendenz.cancel(id, actor = "ops")
                pendenz.runPending()

                // Assert
                assertThat(store.getTasks().map { it.status to it.runAt }).containsExactly(
                    TaskStatus.CANCELLED to Instant.parse("2026-10-19T10:00:00Z"),
                    TaskStatus.SCHEDULED to Instant.parse("2026-10-19T11:00:00Z"),
                )
            }
    }

    @Nested
    inner class States {
        @Test
        fun `readSchedules - before the first check - no occurrence, next and lastSuccess null`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val state = pendenz.readSchedules().single()

                assertThat(state.name).isEqualTo("hourly-digest")
                assertThat(state.taskType).isEqualTo("send-digest")
                assertThat(state.latestOccurrence).isNull()
                assertThat(state.nextRunTime).isNull()
                assertThat(state.lastSucceededOccurrence).isNull()
            }

        @Test
        fun `readSchedules - after the first check - next is the run time of the open occurrence`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.runPending()

                val state = pendenz.readSchedules().single()

                assertThat(state.nextRunTime).isEqualTo(Instant.parse("2026-10-19T10:00:00Z"))
                assertThat(state.latestOccurrence?.status).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `readSchedules - occurrence succeeded - lastSuccess is it, next the following fire time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T10:00:00Z")
                pendenz.runPending()

                val state = pendenz.readSchedules().single()

                assertThat(state.lastSucceededOccurrence?.runAt).isEqualTo(Instant.parse("2026-10-19T10:00:00Z"))
                assertThat(state.lastSucceededOccurrence?.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(state.nextRunTime).isEqualTo(Instant.parse("2026-10-19T11:00:00Z"))
            }

        @Test
        fun `readSchedules - success, then a failed occurrence - lastSuccess stays on the success`() =
            runBlocking<Unit> {
                // Arrange
                var failing = false
                val pendenz = pendenz { _, _ -> check(!failing) { "mail server down" } }
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T10:00:00Z")
                pendenz.runPending()
                failing = true
                clock.now = Instant.parse("2026-10-19T11:00:00Z")
                pendenz.runPending()

                val state = pendenz.readSchedules().single()

                assertThat(state.lastSucceededOccurrence?.runAt).isEqualTo(Instant.parse("2026-10-19T10:00:00Z"))
                assertThat(state.nextRunTime).isEqualTo(Instant.parse("2026-10-19T12:00:00Z"))
            }

        @Test
        fun `readSchedules - open occurrence cancelled by an operator - next is null until the check repairs it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.runPending()
                pendenz.cancel(store.getTasks().single().id, actor = "ops")

                val state = pendenz.readSchedules().single()

                assertThat(state.latestOccurrence?.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(state.nextRunTime).isNull()
            }

        @Test
        fun `readSchedules - retention removed the successful occurrence - lastSuccess null`() =
            runBlocking<Unit> {
                // Arrange
                val deletedType =
                    TaskType.withJsonPayload<Digest>(
                        "send-digest",
                        retention = Retention.Delete(Duration.ZERO),
                    )
                val pendenz = pendenz(type = deletedType)
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T10:00:00Z")
                pendenz.runPending()
                clock.advance(Duration.ofMinutes(1))
                pendenz.runMaintenance()

                val state = pendenz.readSchedules().single()

                assertThat(state.lastSucceededOccurrence).isNull()
                assertThat(state.nextRunTime).isEqualTo(Instant.parse("2026-10-19T11:00:00Z"))
            }

        @Test
        fun `readSchedules - queue without schedules - empty list`() =
            runBlocking<Unit> {
                val pendenz =
                    Pendenz.create {
                        store(store)
                        register(digestType) { _, _ -> }
                    }

                val states = pendenz.readSchedules()

                assertThat(states).isEmpty()
            }
    }

    @Nested
    inner class Registration {
        @Test
        fun `schedule - type not registered - IllegalArgumentException at build`() {
            assertThatThrownBy {
                Pendenz.create {
                    store(store)
                    schedule("hourly-digest", digestType, Digest("team"), hourly)
                }
            }.isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("not registered")
                .hasMessageContaining("register the instance the schedule names")
        }

        @Test
        fun `schedule - same name twice - IllegalArgumentException`() {
            assertThatThrownBy {
                Pendenz.create {
                    store(store)
                    register(digestType) { _, _ -> }
                    schedule("hourly-digest", digestType, Digest("team"), hourly)
                    schedule("hourly-digest", digestType, Digest("board"), hourly)
                }
            }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("twice")
        }

        @Test
        fun `schedule - name with a space - IllegalArgumentException`() {
            assertThatThrownBy {
                Pendenz.create {
                    store(store)
                    register(digestType) { _, _ -> }
                    schedule("hourly digest", digestType, Digest("team"), hourly)
                }
            }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("'hourly digest'")
        }

        @Test
        fun `schedule - two schedules of one type - each keeps its own series`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(digestType) { _, _ -> }
                        schedule("team-digest", digestType, Digest("team"), hourly)
                        schedule("board-digest", digestType, Digest("board"), Schedule.every(Duration.ofHours(2)))
                    }

                pendenz.runPending()

                assertThat(store.getTasks().map { it.createdBy to it.runAt }).containsExactlyInAnyOrder(
                    "schedule:team-digest" to Instant.parse("2026-10-19T10:00:00Z"),
                    "schedule:board-digest" to Instant.parse("2026-10-19T10:00:00Z"),
                )
            }

        @Test
        fun `enqueue - createdBy with the schedule prefix - IllegalArgumentException`() {
            val pendenz = pendenz()

            assertThatThrownBy {
                runBlocking { pendenz.enqueue(digestType, Digest("team")) { createdBy = "schedule:hourly-digest" } }
            }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("reserve")
        }

        @Test
        fun `enqueue - idempotency key with the schedule prefix - IllegalArgumentException`() {
            val pendenz = pendenz()

            assertThatThrownBy {
                runBlocking {
                    pendenz.enqueue(digestType, Digest("team")) {
                        idempotencyKey = "schedule:hourly-digest@noon"
                    }
                }
            }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("reserve")
        }
    }

    private fun pendenz(
        type: TaskType<Digest> = digestType,
        schedule: Schedule = hourly,
        handler: TaskHandler<Long, Digest> = TaskHandler { ctx, _ -> sentAt += ctx.dueAt },
    ): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            listener(
                object : TaskListener<Long> {
                    override fun onEnqueued(
                        id: Long,
                        taskType: String,
                    ) {
                        events += "enqueued $taskType #$id"
                    }

                    override fun onHeld(
                        id: Long,
                        taskType: String,
                        reason: String,
                    ) {
                        events += "held $taskType #$id: $reason"
                    }
                },
            )
            register(type, handler)
            register(mailType) { _, _ -> }
            schedule("hourly-digest", type, Digest("team"), schedule)
        }
}
