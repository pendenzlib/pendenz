package io.github.pendenzlib

import io.github.pendenzlib.claim.ClaimContext
import io.github.pendenzlib.claim.ClaimRequest
import io.github.pendenzlib.claim.ClaimStrategy
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.listener.CallerContextProvider
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** The pause of the queue and of a task type (ADR 0087), on the in-memory store. */
class PauseTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val ran = CopyOnWriteArrayList<String>()
    private val sourceCallCount = AtomicInteger()
    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val sendReminderType = TaskType.withJsonPayload<Invoice>("send-reminder")

    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit = {}): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(sendInvoiceType) { _, invoice -> ran += "invoice ${invoice.number}" }
            register(sendReminderType) { _, invoice -> ran += "reminder ${invoice.number}" }
            cycleSource(sendInvoiceType) {
                sourceCallCount.incrementAndGet()
                CycleTaskDefinition.of(listOf(Invoice(1), Invoice(2)))
            }
            configure()
        }

    @Nested
    inner class Claim {
        @Test
        fun `runPending - one of two types paused - runs the task of the other, the paused one stays PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val invoice = pendenz.enqueue(sendInvoiceType, Invoice(1))
                pendenz.enqueue(sendReminderType, Invoice(1))
                pendenz.pauses.pauseType(sendInvoiceType, "wrong prices")

                // Act
                val count = pendenz.runPending()

                // Assert
                assertThat(count).isEqualTo(1)
                assertThat(ran).containsExactly("reminder 1")
                val waiting = pendenz.find(invoice)!!
                assertThat(waiting.status).isEqualTo(TaskStatus.PENDING)
                assertThat(waiting.attempts).isZero()
            }

        @Test
        fun `runPending - queue paused, then resumed - runs nothing before the resume and both tasks after it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.enqueue(sendInvoiceType, Invoice(1))
                pendenz.enqueue(sendReminderType, Invoice(1))
                pendenz.pauses.pauseQueue("migration")
                val countWhilePaused = pendenz.runPending()
                pendenz.pauses.resumeQueue()

                // Act
                val count = pendenz.runPending()

                // Assert
                assertThat(countWhilePaused).isZero()
                assertThat(count).isEqualTo(2)
            }

        @Test
        fun `runPending - queue resumed, one type with a pause of its own - that type goes on waiting`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.enqueue(sendInvoiceType, Invoice(1))
                pendenz.enqueue(sendReminderType, Invoice(1))
                pendenz.pauses.pauseType(sendInvoiceType, "wrong prices")
                pendenz.pauses.pauseQueue("migration")
                pendenz.pauses.resumeQueue()

                pendenz.runPending()

                assertThat(ran).containsExactly("reminder 1")
            }

        @Test
        fun `runPending - follow-up of a paused type - the predecessor runs, the follow-up waits`() =
            runBlocking<Unit> {
                // Arrange
                val importType = TaskType.withJsonPayload<Invoice>("import")
                val pendenz =
                    pendenz { register(importType) { ctx, invoice -> ctx.enqueue(sendInvoiceType, invoice) } }
                pendenz.enqueue(importType, Invoice(7))
                pendenz.pauses.pauseType(sendInvoiceType, "wrong prices")

                // Act
                val count = pendenz.runPending()

                // Assert
                assertThat(count).isEqualTo(1)
                assertThat(pendenz.readBacklog().single().getCount(TaskStatus.PENDING)).isEqualTo(1)
            }

        @Test
        fun `runPending - strategy that asks for a group of a paused type - gets no task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.enqueue(sendInvoiceType, Invoice(1))
                pendenz.pauses.pauseType(sendInvoiceType, "wrong prices")
                val remembering =
                    object : ClaimStrategy {
                        override fun <ID : Any> claim(
                            claimContext: ClaimContext<ID>,
                            request: ClaimRequest,
                        ): List<ClaimedTask<ID>> =
                            claimContext.claimFromGroup(ClaimGroup(0, sendInvoiceType.name, null), request.limit)
                    }

                // Act
                val count = pendenz.runPending(WorkerOptions(claimStrategy = remembering))

                assertThat(count).isZero()
            }
    }

    /** Claims in arrival order and keeps the types of every request. */
    private class RecordingClaimStrategy : ClaimStrategy {
        val requestedTypes = CopyOnWriteArrayList<Set<String>>()

        override fun <ID : Any> claim(
            claimContext: ClaimContext<ID>,
            request: ClaimRequest,
        ): List<ClaimedTask<ID>> {
            requestedTypes += request.taskTypes
            return claimContext.claimOldest(request.limit)
        }
    }

    @Nested
    inner class RequestToTheStrategy {
        @Test
        fun `runPending - one of two types paused - the strategy is asked for the other type only`() =
            runBlocking<Unit> {
                // Arrange
                val strategy = RecordingClaimStrategy()
                val pendenz = pendenz()
                pendenz.pauses.pauseType(sendInvoiceType, "wrong prices")

                pendenz.runPending(WorkerOptions(claimStrategy = strategy))

                assertThat(strategy.requestedTypes).containsExactly(setOf(sendReminderType.name))
            }

        @Test
        fun `runPending - queue paused - the strategy is not called`() =
            runBlocking<Unit> {
                // Arrange
                val strategy = RecordingClaimStrategy()
                val pendenz = pendenz()
                pendenz.pauses.pauseQueue("migration")

                pendenz.runPending(WorkerOptions(claimStrategy = strategy))

                assertThat(strategy.requestedTypes).isEmpty()
            }
    }

    @Nested
    inner class CyclesAndSchedules {
        @Test
        fun `pass - due cycle of a paused type - stays PLANNED, its source is not asked`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType)
                pendenz.pauses.pauseType(sendInvoiceType, "wrong prices")

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(sourceCallCount).hasValue(0)
            }

        @Test
        fun `pass - cycle that waited for a paused queue, after the resume - ACTIVE with its tasks`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.plan(sendInvoiceType)
                pendenz.pauses.pauseQueue("migration")
                pendenz.runMaintenance()
                val statusWhilePaused = pendenz.cycles.find(id)!!.status
                pendenz.pauses.resumeQueue()

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(statusWhilePaused).isEqualTo(CycleStatus.PLANNED)
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(store.getTasks()).hasSize(2)
            }

        @Test
        fun `pass - pause written while the first of two due cycles starts - the second stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val importType = TaskType.withJsonPayload<Invoice>("import")
                lateinit var pendenz: Pendenz<Long>
                pendenz =
                    pendenz {
                        register(importType) { _, _ -> }
                        cycleSource(importType) {
                            runBlocking { pendenz.pauses.pauseType(importType, "wrong prices") }
                            CycleTaskDefinition.of(listOf(Invoice(1)))
                        }
                    }
                val ids = List(2) { pendenz.cycles.plan(importType) }

                // Act
                pendenz.runMaintenance()

                // Assert
                assertThat(ids.map { pendenz.cycles.find(it)!!.status })
                    .containsExactlyInAnyOrder(CycleStatus.ACTIVE, CycleStatus.PLANNED)
            }

        @Test
        fun `schedule - three fire times pass while the queue is paused - one occurrence waits`() =
            runBlocking<Unit> {
                // Arrange
                val hourly = Schedule.every(Duration.ofHours(1))
                val pendenz = pendenz { schedule("hourly-reminder", sendReminderType, Invoice(1), hourly) }
                pendenz.runMaintenance()
                pendenz.pauses.pauseQueue("migration")

                // Act
                repeat(3) {
                    clock.advance(Duration.ofHours(1))
                    pendenz.runPending()
                    pendenz.runMaintenance()
                }

                // Assert
                assertThat(store.getTasks().map { it.status }).containsExactly(TaskStatus.PENDING)
                assertThat(ran).isEmpty()
            }
    }

    @Nested
    inner class Operations {
        @Test
        fun `pauseQueue - reason and actor - the pause has both and the time of the queue's clock`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val paused = pendenz.pauses.pauseQueue("migration 42", "ada")

                // Assert
                assertThat(paused).isTrue()
                val pause = pendenz.pauses.readPauses().single()
                assertThat(pause.isWholeQueue).isTrue()
                assertThat(pause.reason).isEqualTo("migration 42")
                assertThat(pause.pausedBy).isEqualTo("ada")
                assertThat(pause.pausedAt).isEqualTo(clock.now)
            }

        @Test
        fun `pauseType - no actor, a caller context provider - pausedBy is the actor it names`() =
            runBlocking<Unit> {
                // Arrange
                val provider =
                    object : CallerContextProvider {
                        override fun resolveActor(): String = "grace"
                    }
                val pendenz = pendenz { callerContextProvider(provider) }

                pendenz.pauses.pauseType(sendInvoiceType, "wrong prices")

                assertThat(pendenz.pauses.readPauses().map { it.pausedBy }).containsExactly("grace")
            }

        @Test
        fun `pauseQueue - queue that is paused - returns false`() =
            runBlocking<Unit> {
                val pendenz = pendenz()
                pendenz.pauses.pauseQueue("migration")

                val paused = pendenz.pauses.pauseQueue("wrong prices")

                assertThat(paused).isFalse()
            }

        @Test
        fun `resumeType - only the queue is paused - returns false and the queue stays paused`() =
            runBlocking<Unit> {
                val pendenz = pendenz()
                pendenz.pauses.pauseQueue("migration")

                val resumed = pendenz.pauses.resumeType(sendInvoiceType.name)

                assertThat(resumed).isFalse()
                assertThat(pendenz.pauses.readPauses()).hasSize(1)
            }

        @Test
        fun `resumeType - the mark of the whole queue - IllegalArgumentException, the queue stays paused`() =
            runBlocking<Unit> {
                val pendenz = pendenz()
                pendenz.pauses.pauseQueue("migration")

                val refusal = catchThrowable { runBlocking { pendenz.pauses.resumeType("*") } }

                assertThat(
                    refusal,
                ).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("resumeQueue")
                assertThat(pendenz.pauses.readPauses()).hasSize(1)
            }

        @Test
        fun `pauseType - type that is not registered - IllegalArgumentException, nothing is paused`() =
            runBlocking<Unit> {
                val pendenz = pendenz()
                val unknownType = TaskType.withJsonPayload<Invoice>("archive")

                val refusal = catchThrowable { runBlocking { pendenz.pauses.pauseType(unknownType, "migration") } }

                assertThat(refusal).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("archive")
                assertThat(pendenz.pauses.readPauses()).isEmpty()
            }

        @Test
        fun `pauseQueue - blank reason - IllegalArgumentException, nothing is paused`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val refusal = catchThrowable { runBlocking { pendenz.pauses.pauseQueue(" ") } }

                assertThat(refusal).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("reason")
                assertThat(pendenz.pauses.readPauses()).isEmpty()
            }

        @Test
        fun `pauseType - registered type named like the mark of the queue - IllegalArgumentException`() =
            runBlocking<Unit> {
                val anyType = TaskType.withJsonPayload<Invoice>("*")
                val pendenz = pendenz { register(anyType) { _, _ -> } }

                val refusal = catchThrowable { runBlocking { pendenz.pauses.pauseType(anyType, "migration") } }

                assertThat(refusal).isInstanceOf(IllegalArgumentException::class.java)
                assertThat(pendenz.pauses.readPauses()).isEmpty()
            }
    }

    @Nested
    inner class OnADatabaseStore {
        private val noConnections =
            object : ConnectionProvider {
                override suspend fun <T> runInTransaction(block: (Connection) -> T): T =
                    error("no connection is expected")
            }

        @Test
        fun `build - pauses enabled, a type named like the mark of the queue - IllegalArgumentException`() {
            val refusal =
                catchThrowable {
                    Pendenz.create(TaskTable()) {
                        connectionProvider(noConnections)
                        enablePauses()
                        register(TaskType.withJsonPayload<Invoice>("*")) { _, _ -> }
                    }
                }

            assertThat(refusal).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("'*'")
        }
    }
}
