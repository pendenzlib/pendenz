package io.github.pendenzlib.cycle

import io.github.pendenzlib.ExponentialBackoffRetryPolicy
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Cycles (ADR 0016) through the in-memory mode: start from payloads, pause, resume, cancel, finish. */
class CycleTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val sent = CopyOnWriteArrayList<Int>()
    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val perCustomerType =
        TaskType.withJsonPayload<Invoice>(
            "send-invoice",
            resource = TaskResourceAssignment.fromPayload({ "customer:${it.number}" }),
        )
    private val invoices = (1..5).map { Invoice(it) }

    @Nested
    inner class Start {
        @Test
        fun `start - five payloads - one task each in the cycle's lane with its priority and creator`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val id =
                    pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices)) {
                        description = "October"
                        createdBy = "billing-run"
                        priority = 2
                    }

                // Assert
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.description).isEqualTo("October")
                assertThat(cycle.createdBy).isEqualTo("billing-run")
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.PENDING to 5))
                assertThat(store.getTasks()).hasSize(5).allSatisfy { task ->
                    assertThat(task.lane).isEqualTo("cycle:$id")
                    assertThat(task.priority).isEqualTo(2)
                    assertThat(task.createdBy).isEqualTo("billing-run")
                }
            }

        @Test
        fun `start - query with a resource per row and a fixed one for the cycle - refused, no cycle stored`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val thrown =
                    catchThrowable {
                        runBlocking {
                            pendenz.cycles.start(
                                sendInvoiceType,
                                CycleTaskDefinition.query("SELECT 1", resource = "'customer:' || q.customer"),
                            ) {
                                resource = CycleResource.fixed("mail-server")
                            }
                        }
                    }

                // Assert
                assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java)
                assertThat(pendenz.cycles.find(1L)).isNull()
            }

        @Test
        fun `start - query without a resource, type that derives it from the payload - refused, no cycle stored`() =
            runBlocking<Unit> {
                val pendenz = pendenz(perCustomerType)

                val attempt =
                    ThrowingCallable {
                        runBlocking { pendenz.cycles.start(perCustomerType, CycleTaskDefinition.query("SELECT 1")) }
                    }

                // Assert
                assertThatThrownBy(attempt)
                    .isInstanceOf(IllegalArgumentException::class.java)
                    .hasMessageContainingAll("'send-invoice'", "resource expression", "CycleResource.none()")
                assertThat(pendenz.cycles.find(1L)).isNull()
            }

        @Test
        fun `start - query with a resource per row and none for the cycle - throws IllegalArgumentException`() =
            runBlocking<Unit> {
                val pendenz = pendenz(perCustomerType)
                val perRow = CycleTaskDefinition.query<Invoice>("SELECT 1", resource = "'customer:' || q.number")

                val attempt =
                    ThrowingCallable {
                        runBlocking {
                            pendenz.cycles.start(perCustomerType, perRow) { resource = CycleResource.none() }
                        }
                    }

                assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java)
            }

        @Test
        fun `start - payloads, no resource given, type that derives it - each task has the one of its payload`() =
            runBlocking<Unit> {
                val pendenz = pendenz(perCustomerType)

                pendenz.cycles.start(perCustomerType, CycleTaskDefinition.of(listOf(Invoice(1), Invoice(2))))

                assertThat(store.getTasks().map { it.resource }).containsExactly("customer:1", "customer:2")
            }

        @Test
        fun `start - payloads and none for the cycle, type that derives a resource - tasks without a resource`() =
            runBlocking<Unit> {
                val pendenz = pendenz(perCustomerType)

                pendenz.cycles.start(perCustomerType, CycleTaskDefinition.of(invoices)) {
                    resource = CycleResource.none()
                }

                assertThat(store.getTasks().map { it.resource }).hasSize(5).containsOnlyNulls()
            }

        @Test
        fun `start - payloads and none for the cycle, type with a fixed resource - tasks without a resource`() =
            runBlocking<Unit> {
                val fixedType =
                    TaskType.withJsonPayload<Invoice>(
                        "send-invoice",
                        resource = TaskResourceAssignment.fixed("mail-server"),
                    )
                val pendenz = pendenz(fixedType)

                pendenz.cycles.start(fixedType, CycleTaskDefinition.of(invoices)) { resource = CycleResource.none() }

                assertThat(store.getTasks().map { it.resource }).hasSize(5).containsOnlyNulls()
            }

        @Test
        fun `start - query source without a database - throws UnsupportedOperationException`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val attempt =
                    ThrowingCallable {
                        runBlocking { pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.query("SELECT 1")) }
                    }

                assertThatThrownBy(attempt).isInstanceOf(UnsupportedOperationException::class.java)
            }

        @Test
        fun `start - store without a cycle half - throws IllegalStateException`() {
            // Arrange: a builder with a store that has no cycle table, built without a database
            val noCycles =
                object : io.github.pendenzlib.store.TaskStore<Long> by store {
                    override val cycles: CycleStore<Long>? = null
                }
            val pendenz =
                Pendenz.create {
                    store(noCycles)
                    register(sendInvoiceType) { _, _ -> }
                }

            val attempt =
                ThrowingCallable {
                    runBlocking {
                        pendenz.cycles.start(
                            sendInvoiceType,
                            CycleTaskDefinition.of(invoices),
                        )
                    }
                }

            assertThatThrownBy(attempt).isInstanceOf(IllegalStateException::class.java).hasMessageContaining("cycles")
        }
    }

    @Nested
    inner class Run {
        @Test
        fun `runMaintenance - every task of the cycle SUCCEEDED - marks the cycle FINISHED with a finish time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                pendenz.runPending()

                pendenz.runMaintenance()

                // Assert
                assertThat(sent).containsExactlyInAnyOrder(1, 2, 3, 4, 5)
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.SUCCEEDED to 5))
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.status).isEqualTo(CycleStatus.FINISHED)
                assertThat(cycle.finishedAt).isEqualTo(clock.now)
            }

        @Test
        fun `runMaintenance - FINISHED cycle older than the type's retention - the cycle row is deleted too`() =
            runBlocking<Unit> {
                // Arrange
                val fleetingType =
                    TaskType.withJsonPayload<Invoice>(
                        "send-invoice",
                        retention = Retention.delete(java.time.Duration.ofDays(7)),
                    )
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(fleetingType) { _, _ -> }
                    }
                val id = pendenz.cycles.start(fleetingType, CycleTaskDefinition.of(invoices))
                pendenz.runPending()
                pendenz.runMaintenance() // finishes the cycle; its tasks and its row are now eight days from expiring
                clock.advance(java.time.Duration.ofDays(8))

                pendenz.runMaintenance()

                // Assert
                assertThat(store.getTasks()).isEmpty()
                assertThat(pendenz.cycles.find(id)).isNull()
            }

        @Test
        fun `runMaintenance - type kept forever - the FINISHED cycle row stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                pendenz.runPending()
                pendenz.runMaintenance()
                clock.advance(java.time.Duration.ofDays(400))

                pendenz.runMaintenance()

                assertThat(pendenz.cycles.find(id)).isNotNull()
            }

        @Test
        fun `runMaintenance - a follow-up of another type still pending - the cycle stays ACTIVE and counts it`() =
            runBlocking<Unit> {
                // Arrange
                val remindType = TaskType.withJsonPayload<Invoice>("remind")
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(sendInvoiceType) { ctx, invoice ->
                            ctx.enqueue(remindType, invoice) { runAt = clock.now.plus(java.time.Duration.ofDays(14)) }
                        }
                        register(remindType) { _, _ -> }
                    }
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                pendenz.runPending()

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.cycles.readProgress(id))
                    .containsExactlyInAnyOrderEntriesOf(mapOf(TaskStatus.SUCCEEDED to 5, TaskStatus.SCHEDULED to 5))
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `runMaintenance - a task of the cycle FAILED, the others succeeded - the cycle is FINISHED`() =
            runBlocking<Unit> {
                // Arrange
                val fragileType = TaskType.withJsonPayload<Invoice>("send-invoice", retryPolicy = NoRetryPolicy)
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(fragileType) { _, invoice -> check(invoice.number != 3) { "printer jam" } }
                    }
                val id = pendenz.cycles.start(fragileType, CycleTaskDefinition.of(invoices))
                pendenz.runPending()

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.cycles.readProgress(id)).containsEntry(TaskStatus.FAILED, 1)
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.FINISHED)
            }
    }

    @Nested
    inner class RestartInACycle {
        /** A cycle of five invoices whose third fails, swept: FINISHED with one FAILED task. */
        private suspend fun finishedWithOneFailure(printerJammed: AtomicBoolean): Pair<Pendenz<Long>, Long> {
            val fragileType = TaskType.withJsonPayload<Invoice>("send-invoice", retryPolicy = NoRetryPolicy)
            val pendenz =
                Pendenz.create {
                    store(store)
                    clock(clock)
                    register(fragileType) { _, invoice ->
                        check(invoice.number != 3 || !printerJammed.get()) { "printer jam" }
                    }
                }
            val id = pendenz.cycles.start(fragileType, CycleTaskDefinition.of(invoices))
            pendenz.runPending()
            pendenz.runMaintenance()
            return pendenz to id
        }

        private fun failedTask(): Long = store.getTasks().single { it.status == TaskStatus.FAILED }.id

        @Test
        fun `restart - failed task of a FINISHED cycle - the cycle is ACTIVE again without a finish time`() =
            runBlocking<Unit> {
                // Arrange
                val (pendenz, id) = finishedWithOneFailure(AtomicBoolean(true))
                val finished = pendenz.cycles.find(id)!!

                val restarted = pendenz.restart(failedTask())

                // Assert
                assertThat(restarted).isTrue()
                val cycle = pendenz.cycles.find(id)!!
                assertThat(finished.status).isEqualTo(CycleStatus.FINISHED)
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.finishedAt).isNull()
                assertThat(cycle.version).isEqualTo(finished.version + 1)
            }

        @Test
        fun `runMaintenance - reopened cycle whose restarted task has run - FINISHED again`() =
            runBlocking<Unit> {
                // Arrange
                val printerJammed = AtomicBoolean(true)
                val (pendenz, id) = finishedWithOneFailure(printerJammed)
                printerJammed.set(false)
                pendenz.restart(failedTask())
                pendenz.runPending()

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.SUCCEEDED to 5))
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.FINISHED)
            }

        @Test
        fun `runMaintenance - reopened cycle whose restarted task has not run yet - stays ACTIVE`() =
            runBlocking<Unit> {
                // Arrange
                val (pendenz, id) = finishedWithOneFailure(AtomicBoolean(true))
                pendenz.restart(failedTask())

                pendenz.runMaintenance()

                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `restart - failed task of a CANCELLED cycle - returns false, task and cycle unchanged`() =
            runBlocking<Unit> {
                // Arrange: the third invoice failed, the cycle was cancelled before the sweep finished it
                val fragileType = TaskType.withJsonPayload<Invoice>("send-invoice", retryPolicy = NoRetryPolicy)
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(fragileType) { _, invoice -> check(invoice.number != 3) { "printer jam" } }
                    }
                val id = pendenz.cycles.start(fragileType, CycleTaskDefinition.of(invoices))
                pendenz.runPending()
                pendenz.cycles.cancel(id)
                val cancelled = pendenz.cycles.find(id)!!
                val failed = pendenz.find(failedTask())!!

                val restarted = pendenz.restart(failed.id)

                // Assert
                assertThat(restarted).isFalse()
                assertThat(pendenz.find(failed.id)).usingRecursiveComparison().isEqualTo(failed)
                assertThat(pendenz.cycles.find(id)).usingRecursiveComparison().isEqualTo(cancelled)
            }

        @Test
        fun `restart - failed task of a PAUSED cycle - runs, the cycle stays PAUSED`() =
            runBlocking<Unit> {
                // Arrange
                val printerJammed = AtomicBoolean(true)
                val fragileType = TaskType.withJsonPayload<Invoice>("send-invoice", retryPolicy = NoRetryPolicy)
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(fragileType) { _, invoice ->
                            check(invoice.number != 3 || !printerJammed.get()) { "printer jam" }
                        }
                    }
                val id = pendenz.cycles.start(fragileType, CycleTaskDefinition.of(invoices))
                pendenz.runPending()
                pendenz.cycles.pause(id)
                printerJammed.set(false)

                // Act
                val restarted = pendenz.restart(failedTask())
                pendenz.runPending()

                // Assert
                assertThat(restarted).isTrue()
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.SUCCEEDED to 5))
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.PAUSED)
            }

        @Test
        fun `resume - FINISHED cycle - returns false and the cycle stays FINISHED`() =
            runBlocking<Unit> {
                // Arrange
                val (pendenz, id) = finishedWithOneFailure(AtomicBoolean(true))

                val resumed = pendenz.cycles.resume(id)

                // Assert
                assertThat(resumed).isFalse()
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.FINISHED)
            }
    }

    @Nested
    inner class PauseAndResume {
        @Test
        fun `pause - ACTIVE cycle - waiting tasks are ON_HOLD with the reason and do not run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))

                val paused = pendenz.cycles.pause(id)

                // Assert
                assertThat(paused).isTrue()
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.PAUSED)
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.ON_HOLD to 5))
                assertThat(store.getTasks().map { it.statusReason }).containsOnly(CycleStore.PAUSED_REASON)
                assertThat(pendenz.runPending()).isZero()
            }

        @Test
        fun `resume - PAUSED cycle - its tasks wait again and run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                pendenz.cycles.pause(id)

                val resumed = pendenz.cycles.resume(id)

                // Assert
                assertThat(resumed).isTrue()
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.runPending()).isEqualTo(5)
            }

        @Test
        fun `pause - a task waits for its retry - it is ON_HOLD too and does not run`() =
            runBlocking<Unit> {
                // Arrange: the first invoice fails once and waits five minutes for its retry
                val flakyType =
                    TaskType.withJsonPayload<Invoice>(
                        "flaky",
                        retryPolicy = ExponentialBackoffRetryPolicy(initialDelay = Duration.ofMinutes(5), jitter = 0.0),
                    )
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(flakyType) { ctx, _ -> check(ctx.attempt > 1) { "mail server down" } }
                    }
                val id = pendenz.cycles.start(flakyType, CycleTaskDefinition.of(listOf(Invoice(1))))
                pendenz.runPending()
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.SCHEDULED to 1))

                // Act
                pendenz.cycles.pause(id)

                // Assert
                clock.advance(Duration.ofMinutes(10))
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.ON_HOLD to 1))
                assertThat(pendenz.runPending()).isZero()
            }

        @Test
        fun `resume - a task paused during its backoff - SCHEDULED for its retry time and run only then`() =
            runBlocking<Unit> {
                // Arrange: the invoice fails once and waits five minutes for its retry, then the cycle is paused
                val flakyType =
                    TaskType.withJsonPayload<Invoice>(
                        "flaky",
                        retryPolicy = ExponentialBackoffRetryPolicy(initialDelay = Duration.ofMinutes(5), jitter = 0.0),
                    )
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(flakyType) { ctx, _ -> check(ctx.attempt > 1) { "mail server down" } }
                    }
                val id = pendenz.cycles.start(flakyType, CycleTaskDefinition.of(listOf(Invoice(1))))
                pendenz.runPending()
                val retryAt = store.getTasks().single().runAt
                pendenz.cycles.pause(id)

                // Act
                pendenz.cycles.resume(id)

                // Assert
                assertThat(store.getTasks().single().status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(store.getTasks().single().runAt).isEqualTo(retryAt)
                assertThat(pendenz.runPending()).isZero()
                clock.advance(Duration.ofMinutes(5))
                assertThat(pendenz.runPending()).isEqualTo(1)
            }

        @Test
        fun `resume - ACTIVE cycle - returns false`() =
            runBlocking<Unit> {
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))

                val resumed = pendenz.cycles.resume(id)

                assertThat(resumed).isFalse()
            }

        @Test
        fun `pause - cycle not ACTIVE - returns false and changes nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                pendenz.cycles.pause(id)

                val pausedAgain = pendenz.cycles.pause(id)

                // Assert
                assertThat(pausedAgain).isFalse()
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.PAUSED)
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.ON_HOLD to 5))
            }
    }

    @Nested
    inner class Cancel {
        @Test
        fun `cancel - ACTIVE cycle with waiting tasks - cycle and tasks are CANCELLED with a finish time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))

                val cancelled = pendenz.cycles.cancel(id)

                // Assert
                assertThat(cancelled).isTrue()
                val cycle = pendenz.cycles.find(id)!!
                assertThat(cycle.status).isEqualTo(CycleStatus.CANCELLED)
                assertThat(cycle.finishedAt).isEqualTo(clock.now)
                assertThat(pendenz.cycles.readProgress(id)).containsExactlyEntriesOf(mapOf(TaskStatus.CANCELLED to 5))
                assertThat(store.getTasks().map { it.finishedAt }).containsOnly(clock.now)
            }

        @Test
        fun `cancel - PAUSED cycle - is cancelled too`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                pendenz.cycles.pause(id)

                val cancelled = pendenz.cycles.cancel(id)

                assertThat(cancelled).isTrue()
                assertThat(pendenz.cycles.find(id)!!.status).isEqualTo(CycleStatus.CANCELLED)
            }

        @Test
        fun `cancel - FINISHED cycle - returns false`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices))
                pendenz.runPending()
                pendenz.runMaintenance()

                val cancelled = pendenz.cycles.cancel(id)

                assertThat(cancelled).isFalse()
            }
    }

    @Nested
    inner class CycleOfATask {
        private val sendReminderType = TaskType.withJsonPayload<Invoice>("send-reminder")

        @Test
        fun `handler - task of a cycle - its context names the id of the cycle`() =
            runBlocking<Unit> {
                // Arrange
                val seen = CopyOnWriteArrayList<Long?>()
                val pendenz = pendenz { register(sendInvoiceType) { context, _ -> seen += context.cycleId } }
                val cycle =
                    pendenz.cycles.start(
                        sendInvoiceType,
                        CycleTaskDefinition.of(listOf(Invoice(1), Invoice(2))),
                    )

                pendenz.runPending()

                assertThat(seen).containsExactly(cycle, cycle)
            }

        @Test
        fun `handler - task enqueued outside a cycle, in a lane of the application - its context names no cycle`() =
            runBlocking<Unit> {
                // Arrange
                val seen = CopyOnWriteArrayList<Long?>()
                val pendenz = pendenz { register(sendInvoiceType) { context, _ -> seen += context.cycleId } }
                pendenz.enqueue(sendInvoiceType, Invoice(1))
                pendenz.enqueue(sendInvoiceType, Invoice(2)) { lane = "42" }

                pendenz.runPending()

                assertThat(seen).containsExactly(null, null)
            }

        @Test
        fun `handler - follow-up that a task of a cycle enqueued - its context names the cycle of its parent`() =
            runBlocking<Unit> {
                // Arrange
                val seen = CopyOnWriteArrayList<Long?>()
                val pendenz =
                    pendenz {
                        register(sendInvoiceType) { context, invoice -> context.enqueue(sendReminderType, invoice) }
                        register(sendReminderType) { context, _ -> seen += context.cycleId }
                    }
                val cycle = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(listOf(Invoice(1))))

                pendenz.runPending()

                assertThat(seen).containsExactly(cycle)
            }

        @Test
        fun `handler - task of a cycle on a queue with UUID ids - its context names the UUID of the cycle`() =
            runBlocking<Unit> {
                // Arrange
                val seen = CopyOnWriteArrayList<UUID?>()
                val pendenz =
                    Pendenz.create(TaskTable(IdType.UUID)) {
                        store(InMemoryTaskStore(IdType.UUID))
                        register(sendInvoiceType) { context, _ -> seen += context.cycleId }
                    }
                val cycle = pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(listOf(Invoice(1))))

                pendenz.runPending()

                assertThat(seen).containsExactly(cycle)
            }

        private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit): Pendenz<Long> =
            Pendenz.create {
                store(store)
                clock(clock)
                configure()
            }
    }

    private fun pendenz(type: TaskType<Invoice> = sendInvoiceType): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(type) { _, invoice -> sent += invoice.number }
        }
}
