package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleEvent
import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.listener.OperatorMove
import io.github.pendenzlib.listener.QueueOperation
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** A task that is held and the ways out of it (ADR 0054), through the in-memory mode. */
class HoldTest {
    @Serializable
    data class Refund(
        val customer: String,
        val amount: Int,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val refunded = CopyOnWriteArrayList<Refund>()
    private val events = CopyOnWriteArrayList<String>()
    private val moves = CopyOnWriteArrayList<OperatorMove<Long>>()
    private val cycleMoves = CopyOnWriteArrayList<CycleEvent<Long>>()
    private val refundType =
        TaskType.withJsonPayload<Refund>(
            "refund",
            holdOnEnqueueRule = HoldOnEnqueueRule.always(SECOND_PAIR_OF_EYES),
        )
    private val bigRefundType =
        TaskType.withJsonPayload<Refund>(
            "big-refund",
            holdOnEnqueueRule =
                HoldOnEnqueueRule.of { _, payload ->
                    LARGE_AMOUNT.takeIf {
                        payload == null ||
                            payload.amount > 1000
                    }
                },
        )
    private val payoutType = TaskType.withJsonPayload<Refund>("payout")

    @Nested
    inner class Enqueue {
        @Test
        fun `enqueue - type always holds - the task is ON_HOLD with the reason and is not run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()

                // Act
                val id = pendenz.enqueue(refundType, Refund("acme", 50)) { createdBy = "ada" }
                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(task.statusReason).isEqualTo(SECOND_PAIR_OF_EYES)
                assertThat(task.finishedAt).isNull()
                assertThat(refunded).isEmpty()
                assertThat(events).containsExactly("held refund #$id: $SECOND_PAIR_OF_EYES")
            }

        @Test
        fun `enqueue - rule over the payload - only the large refund is held`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                // Act
                val small = pendenz.enqueue(bigRefundType, Refund("acme", 10))
                val large = pendenz.enqueue(bigRefundType, Refund("acme", 5000))

                // Assert
                assertThat(pendenz.find(small)!!.status).isEqualTo(TaskStatus.PENDING)
                assertThat(pendenz.find(small)!!.statusReason).isNull()
                assertThat(pendenz.find(large)!!.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(pendenz.find(large)!!.statusReason).isEqualTo(LARGE_AMOUNT)
            }

        @Test
        fun `enqueue - rule returns a blank reason - IllegalStateException, nothing stored`() =
            runBlocking<Unit> {
                // Arrange
                val blankType =
                    TaskType.withJsonPayload<Refund>(
                        "blank-reason",
                        holdOnEnqueueRule =
                            HoldOnEnqueueRule.of {
                                _,
                                _,
                                ->
                                "  "
                            },
                    )
                val pendenz = pendenz { register(blankType) { _, _ -> } }

                val attempt = ThrowingCallable { runBlocking { pendenz.enqueue(blankType, Refund("acme", 50)) } }

                // Assert
                assertThatThrownBy(attempt).isInstanceOf(IllegalStateException::class.java)
                assertThat(store.getTasks()).isEmpty()
            }

        @Test
        fun `enqueue - rule returns the reason of a paused cycle - IllegalStateException, nothing stored`() =
            runBlocking<Unit> {
                // Arrange
                val pausedType =
                    TaskType.withJsonPayload<Refund>(
                        "paused-reason",
                        holdOnEnqueueRule =
                            HoldOnEnqueueRule.of {
                                _,
                                _,
                                ->
                                CycleStore.PAUSED_REASON
                            },
                    )
                val pendenz = pendenz { register(pausedType) { _, _ -> } }

                val attempt = ThrowingCallable { runBlocking { pendenz.enqueue(pausedType, Refund("acme", 50)) } }

                // Assert
                assertThatThrownBy(attempt)
                    .isInstanceOf(IllegalStateException::class.java)
                    .hasMessageContaining(CycleStore.PAUSED_REASON)
                assertThat(store.getTasks()).isEmpty()
            }

        @Test
        fun `always - blank reason - refused when the rule is built`() {
            val attempt = ThrowingCallable { HoldOnEnqueueRule.always(" ") }

            assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java)
        }

        @Test
        fun `enqueue - another instance of the registered name without the rule - refused, nothing stored`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val lookalikeType = TaskType.withJsonPayload<Refund>("refund")

                val attempt = ThrowingCallable { runBlocking { pendenz.enqueue(lookalikeType, Refund("acme", 9000)) } }

                // Assert
                assertThatThrownBy(
                    attempt,
                ).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("refund")
                assertThat(store.getTasks()).isEmpty()
            }

        @Test
        fun `start - another instance of the registered name - refused, no cycle and no task stored`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val lookalikeType = TaskType.withJsonPayload<Refund>("refund")

                val attempt =
                    ThrowingCallable {
                        runBlocking {
                            pendenz.cycles.start(
                                lookalikeType,
                                CycleTaskDefinition.of(listOf(Refund("acme", 9000))),
                            )
                        }
                    }

                // Assert
                assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java)
                assertThat(store.getTasks()).isEmpty()
            }
    }

    @Nested
    inner class Resume {
        @Test
        fun `resume - held task - PENDING, reason cleared, actor and time recorded`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(refundType, Refund("acme", 50)) { createdBy = "ada" }

                val resumed = pendenz.resume(id, actor = "bob")

                // Assert
                assertThat(resumed).isTrue()
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.statusReason).isNull()
                assertThat(record.resumedBy).isEqualTo("bob")
                assertThat(record.resumedAt).isEqualTo(clock.now)
            }

        @Test
        fun `resume - held task - the task runs with the next poll`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(refundType, Refund("acme", 50)) { createdBy = "ada" }

                // Act
                pendenz.resume(id, actor = "bob")
                pendenz.runPending()

                // Assert
                assertThat(refunded).containsExactly(Refund("acme", 50))
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `resume - held task - reported as an operator move with the actor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(refundType, Refund("acme", 50)) { createdBy = "ada" }

                pendenz.resume(id, actor = "bob")

                // Assert
                val move = moves.single()
                assertThat(move.operation).isEqualTo(QueueOperation.RESUME)
                assertThat(move.fromStatus).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(move.toStatus).isEqualTo(TaskStatus.PENDING)
                assertThat(move.actor).isEqualTo("bob")
            }

        @Test
        fun `resume - by the creator - the task is PENDING and names the creator`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(refundType, Refund("acme", 50)) { createdBy = "ada" }

                val resumed = pendenz.resume(id, actor = "ada")

                // Assert
                assertThat(resumed).isTrue()
                assertThat(pendenz.find(id)!!.resumedBy).isEqualTo("ada")
            }

        @Test
        fun `resume - run time still ahead - SCHEDULED with that run time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val runAt = clock.now.plus(Duration.ofHours(1))
                val id = pendenz.enqueue(refundType, Refund("acme", 50), EnqueueOptions(runAt = runAt))

                pendenz.resume(id, actor = "bob")

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.runAt).isEqualTo(runAt)
                assertThat(moves.single().toStatus).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `resume - task not held - returns false and records nobody`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(bigRefundType, Refund("acme", 10))

                val resumed = pendenz.resume(id, actor = "bob")

                // Assert
                assertThat(resumed).isFalse()
                assertThat(pendenz.find(id)!!.resumedBy).isNull()
                assertThat(moves).isEmpty()
            }
    }

    @Nested
    inner class HoldByAnOperator {
        @Test
        fun `hold - pending task - ON_HOLD with the reason, not run, no finish time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(payoutType, Refund("acme", 50))

                // Act
                val held = pendenz.hold(id, reason = "address unclear", actor = "bob")
                pendenz.runPending()

                // Assert
                assertThat(held).isTrue()
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo("address unclear")
                assertThat(record.finishedAt).isNull()
                assertThat(refunded).isEmpty()
            }

        @Test
        fun `hold - pending task - reported as an operator move with actor and reason`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(payoutType, Refund("acme", 50))

                pendenz.hold(id, reason = "address unclear", actor = "bob")

                // Assert
                val move = moves.single()
                assertThat(move.operation).isEqualTo(QueueOperation.HOLD)
                assertThat(move.fromStatus).isEqualTo(TaskStatus.PENDING)
                assertThat(move.toStatus).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(move.actor).isEqualTo("bob")
                assertThat(move.reason).isEqualTo("address unclear")
                assertThat(events).isEmpty()
            }

        @Test
        fun `hold - scheduled task - ON_HOLD, and a resume returns it to SCHEDULED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(payoutType, Refund("acme", 50)) { runAt = clock.now.plus(Duration.ofHours(1)) }
                pendenz.hold(id, reason = "address unclear")

                pendenz.resume(id, actor = "bob")

                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `hold - task held already - returns false and the first reason stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(payoutType, Refund("acme", 50))
                pendenz.hold(id, reason = "address unclear")

                val again = pendenz.hold(id, reason = "amount unclear")

                // Assert
                assertThat(again).isFalse()
                assertThat(pendenz.find(id)!!.statusReason).isEqualTo("address unclear")
            }

        @Test
        fun `hold - finished task - returns false and the task stays SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(payoutType, Refund("acme", 50))
                pendenz.runPending()

                val held = pendenz.hold(id, reason = "address unclear")

                // Assert
                assertThat(held).isFalse()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `hold - blank reason - refused, the task stays PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(payoutType, Refund("acme", 50))

                val attempt = ThrowingCallable { runBlocking { pendenz.hold(id, reason = " ") } }

                // Assert
                assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java)
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
            }
    }

    @Nested
    inner class Complete {
        @Test
        fun `complete - held task - SUCCEEDED with a finish time, not run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(refundType, Refund("acme", 50))

                val completed = pendenz.complete(id, actor = "bob")

                // Assert
                assertThat(completed).isTrue()
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(record.finishedAt).isEqualTo(clock.now)
                assertThat(refunded).isEmpty()
            }
    }

    @Nested
    inner class Cancel {
        @Test
        fun `cancel - held task with a reason - CANCELLED with that reason and a finish time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(refundType, Refund("acme", 50)) { createdBy = "ada" }

                val cancelled = pendenz.cancel(id, actor = "bob", reason = "duplicate claim")

                // Assert
                assertThat(cancelled).isTrue()
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.statusReason).isEqualTo("duplicate claim")
                assertThat(record.finishedAt).isEqualTo(clock.now)
                assertThat(moves.single().reason).isEqualTo("duplicate claim")
            }

        @Test
        fun `cancel - held task without a reason - CANCELLED, the reason of the hold stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(refundType, Refund("acme", 50))

                pendenz.cancel(id, actor = "bob")

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.statusReason).isEqualTo(SECOND_PAIR_OF_EYES)
            }

        @Test
        fun `cancel - held task with a blank reason - IllegalArgumentException, the reason of the hold stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(refundType, Refund("acme", 50))

                val attempt = ThrowingCallable { runBlocking { pendenz.cancel(id, actor = "bob", reason = " ") } }

                // Assert
                assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java)
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo(SECOND_PAIR_OF_EYES)
            }

        @Test
        fun `cancel - pending task with a reason - CANCELLED with that reason`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(payoutType, Refund("acme", 50))

                pendenz.cancel(id, reason = "customer withdrew")

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.statusReason).isEqualTo("customer withdrew")
            }
    }

    @Nested
    inner class Restart {
        @Test
        fun `restart - held task - returns false, the task stays ON_HOLD`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(refundType, Refund("acme", 50)) { createdBy = "ada" }

                val restarted = pendenz.restart(id, actor = "ada")

                // Assert
                assertThat(restarted).isFalse()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.ON_HOLD)
            }

        @Test
        fun `restart - held task that was cancelled - runs without a resume`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(refundType, Refund("acme", 50))
                pendenz.cancel(id, reason = "duplicate claim")

                // Act
                val restarted = pendenz.restart(id, actor = "bob")
                pendenz.runPending()

                // Assert
                assertThat(restarted).isTrue()
                assertThat(refunded).containsExactly(Refund("acme", 50))
                assertThat(pendenz.find(id)!!.resumedBy).isNull()
            }
    }

    @Nested
    inner class HandOver {
        @Test
        fun `handler - throws HandOverException - ON_HOLD with its reason, no finish time`() =
            runBlocking<Unit> {
                // Arrange
                val manualType = TaskType.withJsonPayload<Refund>("manual-refund")
                val pendenz = pendenz { register(manualType) { _, _ -> throw HandOverException("IBAN looks wrong") } }
                val id = pendenz.enqueue(manualType, Refund("acme", 50))

                pendenz.runPending()

                // Assert
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo("IBAN looks wrong")
                assertThat(record.finishedAt).isNull()
            }

        @Test
        fun `resume - task its handler handed over - runs again`() =
            runBlocking<Unit> {
                // Arrange
                val manualType = TaskType.withJsonPayload<Refund>("manual-refund")
                val runs = CopyOnWriteArrayList<Refund>()
                val pendenz =
                    pendenz {
                        register(manualType) { _, r ->
                            runs += r
                            if (runs.size == 1) throw HandOverException("IBAN looks wrong")
                        }
                    }
                val id = pendenz.enqueue(manualType, Refund("acme", 50))
                pendenz.runPending()

                // Act
                pendenz.resume(id, actor = "bob")
                pendenz.runPending()

                // Assert
                assertThat(runs).hasSize(2)
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }
    }

    @Nested
    inner class Cycles {
        @Test
        fun `start - type that holds - every task is ON_HOLD and the event counts them`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val cycle =
                    pendenz.cycles.start(refundType, CycleTaskDefinition.of(List(3) { Refund("c$it", 10) })) {
                        createdBy =
                            "ada"
                    }

                // Assert
                assertThat(pendenz.cycles.readProgress(cycle)).containsExactlyEntriesOf(mapOf(TaskStatus.ON_HOLD to 3))
                assertThat(store.getTasks().map { it.statusReason }).containsOnly(SECOND_PAIR_OF_EYES)
            }

        @Test
        fun `resumeHeldTasks - the reason of the rule - resumes every task held with it, and they run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cycle =
                    pendenz.cycles.start(refundType, CycleTaskDefinition.of(List(3) { Refund("c$it", 10) })) {
                        createdBy =
                            "ada"
                    }

                val resumed = pendenz.cycles.resumeHeldTasks(cycle, SECOND_PAIR_OF_EYES, actor = "bob")

                // Assert
                assertThat(resumed).isEqualTo(3)
                assertThat(store.getTasks().map { it.resumedBy }).containsOnly("bob")
                assertThat(pendenz.runPending()).isEqualTo(3)
            }

        @Test
        fun `resumeHeldTasks - the reason of the rule - reported as a cycle move with the number of tasks`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cycle =
                    pendenz.cycles.start(refundType, CycleTaskDefinition.of(List(2) { Refund("c$it", 10) })) {
                        createdBy =
                            "ada"
                    }

                pendenz.cycles.resumeHeldTasks(cycle, SECOND_PAIR_OF_EYES, actor = "bob")

                // Assert
                val move = cycleMoves.single()
                assertThat(move.operation).isEqualTo(QueueOperation.RESUME_HELD)
                assertThat(move.taskCount).isEqualTo(2)
                assertThat(move.actor).isEqualTo("bob")
            }

        @Test
        fun `resumeHeldTasks - another reason - returns 0, the tasks stay held`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cycle =
                    pendenz.cycles.start(refundType, CycleTaskDefinition.of(List(2) { Refund("c$it", 10) })) {
                        createdBy =
                            "ada"
                    }

                val resumed = pendenz.cycles.resumeHeldTasks(cycle, "address unclear", actor = "bob")

                // Assert
                assertThat(resumed).isZero()
                assertThat(pendenz.cycles.readProgress(cycle)).containsExactlyEntriesOf(mapOf(TaskStatus.ON_HOLD to 2))
            }

        @Test
        fun `resumeHeldTasks - tasks of two reasons in the lane - only those with the given reason are resumed`() =
            runBlocking<Unit> {
                // Arrange: one task is held by the rule, the other by an operator
                val pendenz = pendenz()
                val payloads = listOf(Refund("small", 10), Refund("large", 5000))
                val cycle = pendenz.cycles.start(bigRefundType, CycleTaskDefinition.of(payloads)) { createdBy = "ada" }
                val small = store.getTasks().single { it.status == TaskStatus.PENDING }.id
                pendenz.hold(small, reason = "address unclear")

                val resumed = pendenz.cycles.resumeHeldTasks(cycle, LARGE_AMOUNT, actor = "bob")

                // Assert
                assertThat(resumed).isEqualTo(1)
                assertThat(pendenz.find(small)!!.status).isEqualTo(TaskStatus.ON_HOLD)
            }

        @Test
        fun `resumeHeldTasks - PAUSED cycle - returns 0, the tasks stay held`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cycle =
                    pendenz.cycles.start(refundType, CycleTaskDefinition.of(List(2) { Refund("c$it", 10) })) {
                        createdBy =
                            "ada"
                    }
                pendenz.cycles.pause(cycle)

                val resumed = pendenz.cycles.resumeHeldTasks(cycle, SECOND_PAIR_OF_EYES, actor = "bob")

                // Assert
                assertThat(resumed).isZero()
                assertThat(pendenz.cycles.readProgress(cycle)).containsExactlyEntriesOf(mapOf(TaskStatus.ON_HOLD to 2))
            }

        @Test
        fun `resume - type that holds, paused and resumed - the tasks are still held by the rule`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cycle =
                    pendenz.cycles.start(refundType, CycleTaskDefinition.of(List(2) { Refund("c$it", 10) })) {
                        createdBy =
                            "ada"
                    }
                pendenz.cycles.pause(cycle)

                pendenz.cycles.resume(cycle)

                // Assert
                assertThat(pendenz.cycles.readProgress(cycle)).containsExactlyEntriesOf(mapOf(TaskStatus.ON_HOLD to 2))
                assertThat(store.getTasks().map { it.statusReason }).containsOnly(SECOND_PAIR_OF_EYES)
            }

        @Test
        fun `resume - one task held by the rule, one by the pause - only the paused one is given back`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val payloads = listOf(Refund("small", 10), Refund("large", 5000))
                val cycle = pendenz.cycles.start(bigRefundType, CycleTaskDefinition.of(payloads)) { createdBy = "ada" }
                pendenz.cycles.pause(cycle)

                pendenz.cycles.resume(cycle)

                // Assert
                assertThat(pendenz.cycles.readProgress(cycle)).containsExactlyInAnyOrderEntriesOf(
                    mapOf(TaskStatus.PENDING to 1, TaskStatus.ON_HOLD to 1),
                )
            }

        @Test
        fun `resume - one task of a paused cycle - that task runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val cycle =
                    pendenz.cycles.start(payoutType, CycleTaskDefinition.of(List(2) { Refund("c$it", 10) })) {
                        createdBy =
                            "ada"
                    }
                pendenz.cycles.pause(cycle)
                val one = store.getTasks().first().id

                // Act
                pendenz.resume(one, actor = "bob")
                val ran = pendenz.runPending()

                // Assert
                assertThat(ran).isEqualTo(1)
                assertThat(pendenz.cycles.readProgress(cycle)).containsExactlyInAnyOrderEntriesOf(
                    mapOf(TaskStatus.SUCCEEDED to 1, TaskStatus.ON_HOLD to 1),
                )
            }

        @Test
        fun `enqueue - into another creator's cycle lane - refused, so nobody adds a task to a cycle of another`() =
            runBlocking<Unit> {
                // Arrange: ada started the cycle; bob would resume it and wants his own refund to ride along
                val pendenz = pendenz()
                val cycle =
                    pendenz.cycles.start(refundType, CycleTaskDefinition.of(listOf(Refund("c", 10)))) {
                        createdBy =
                            "ada"
                    }

                val attempt =
                    ThrowingCallable {
                        runBlocking {
                            pendenz.enqueue(refundType, Refund("bob", 50_000)) {
                                createdBy = "bob"
                                lane = CycleLaneCodec.encode(cycle)
                            }
                        }
                    }

                // Assert
                assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java)
                assertThat(store.getTasks().map { it.createdBy }).containsExactly("ada")
            }
    }

    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit = {}): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            listener(
                object : TaskListener<Long> {
                    override fun onHeld(
                        id: Long,
                        taskType: String,
                        reason: String,
                    ) {
                        events += "held $taskType #$id: $reason"
                    }

                    override fun onOperatorMove(move: OperatorMove<Long>) {
                        moves += move
                    }

                    override fun onCycleMoved(event: CycleEvent<Long>) {
                        cycleMoves += event
                    }
                },
            )
            register(refundType) { _, r -> refunded += r }
            register(bigRefundType) { _, r -> refunded += r }
            register(payoutType) { _, r -> refunded += r }
            configure()
        }

    private companion object {
        const val SECOND_PAIR_OF_EYES = "second pair of eyes"
        const val LARGE_AMOUNT = "more than 1000"
    }
}
