package io.github.pendenzlib.cycle

import io.github.pendenzlib.HoldOnEnqueueRule
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.RetryPolicy
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskHandler
import io.github.pendenzlib.TaskRecord
import io.github.pendenzlib.TaskResultConfig
import io.github.pendenzlib.TaskResultVerdict
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** A cycle started from a handler, in the outcome's transaction (ADR 0047), through the in-memory mode. */
class HandlerCycleTest {
    @Serializable
    data class InvoiceRun(
        val month: String,
    )

    @Serializable
    data class Invoice(
        val number: Int,
    )

    /** What the block of a cycle started by a handler may not set (ADR 0063). */
    enum class NotForAHandlersCycle(
        val attribute: String,
        val set: CycleOptions.Builder<Long>.() -> Unit,
    ) {
        CREATED_BY("createdBy", { createdBy = "someone-else" }),
        CORRELATION_ID("correlationId", { correlationId = "another-chain" }),
    }

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val events = CopyOnWriteArrayList<String>()
    private val contexts = CopyOnWriteArrayList<TaskContext<Long>>()
    private val startRunType = TaskType.withJsonPayload<InvoiceRun>("start-invoice-run", retryPolicy = NoRetryPolicy)
    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val heldWithoutReasonType =
        TaskType.withJsonPayload<Invoice>(
            "vet-invoice",
            holdOnEnqueueRule =
                HoldOnEnqueueRule.of {
                    _,
                    _,
                    ->
                    " "
                },
        )
    private val october = CycleTaskDefinition.of(listOf(Invoice(41), Invoice(42), Invoice(43)))

    @Nested
    inner class Start {
        @Test
        fun `context startCycle - handler succeeds - the cycle exists with one task per payload in its lane`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { ctx, run ->
                        ctx.startCycle(sendInvoiceType, october) {
                            description = run.month
                            id = 900L
                        }
                    }
                pendenz.enqueue(startRunType, InvoiceRun("October"))

                pendenz.runPending()

                // Assert
                val cycle = pendenz.cycles.find(900L)!!
                assertThat(cycle.taskType).isEqualTo("send-invoice")
                assertThat(cycle.description).isEqualTo("October")
                assertThat(invoiceTasks().map { it.lane }).containsOnly("cycle:900")
                assertThat(invoiceTasks().map { it.payload["number"] }).hasSize(3)
            }

        @Test
        fun `context startCycle - handler succeeds - the listener hears one cycle start and no enqueue per task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { ctx, _ -> ctx.startCycle(sendInvoiceType, october) { id = 901L } }
                pendenz.enqueue(startRunType, InvoiceRun("October"))
                events.clear()

                pendenz.runPending()

                assertThat(
                    events.filterNot { it.startsWith("succeeded") },
                ).containsExactly("cycle 901 started, 3 tasks")
            }

        @Test
        fun `context startCycle - twice in one handler - two cycles with lanes of their own`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { ctx, _ ->
                        ctx.startCycle(sendInvoiceType, CycleTaskDefinition.of(listOf(Invoice(41)))) { id = 902L }
                        ctx.startCycle(sendInvoiceType, CycleTaskDefinition.of(listOf(Invoice(42)))) { id = 903L }
                    }
                pendenz.enqueue(startRunType, InvoiceRun("October"))

                pendenz.runPending()

                assertThat(invoiceTasks().map { it.lane }).containsExactlyInAnyOrder("cycle:902", "cycle:903")
            }

        @Test
        fun `context startCycle - the starting task is itself in a cycle - the new cycle has a lane of its own`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { ctx, _ -> ctx.startCycle(sendInvoiceType, october) { id = 904L } }
                val outer = pendenz.cycles.start(startRunType, CycleTaskDefinition.of(listOf(InvoiceRun("October"))))

                pendenz.runPending()

                // Assert
                assertThat(invoiceTasks().map { it.lane }).containsOnly("cycle:904")
                assertThat(
                    pendenz.cycles.readProgress(outer),
                ).containsExactlyEntriesOf(mapOf(TaskStatus.SUCCEEDED to 1))
            }
    }

    @Nested
    inner class Inheritance {
        @Test
        fun `context startCycle - task with creator, correlation and priority - cycle and tasks inherit them`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { ctx, _ -> ctx.startCycle(sendInvoiceType, october) { id = 910L } }
                pendenz.enqueue(startRunType, InvoiceRun("October")) {
                    createdBy = "billing"
                    priority = 3
                    correlationId = "run-october"
                }

                pendenz.runPending()

                // Assert
                assertThat(pendenz.cycles.find(910L)!!.createdBy).isEqualTo("billing")
                assertThat(invoiceTasks()).allSatisfy { task ->
                    assertThat(task.createdBy).isEqualTo("billing")
                    assertThat(task.correlationId).isEqualTo("run-october")
                    assertThat(task.priority).isEqualTo(3)
                }
            }

        @Test
        fun `context startCycle - handler succeeds - the cycle's tasks name the starting task as their parent`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { ctx, _ -> ctx.startCycle(sendInvoiceType, october) }
                val starting = pendenz.enqueue(startRunType, InvoiceRun("October"))

                pendenz.runPending()

                assertThat(invoiceTasks().map { it.parentId }).containsOnly(starting)
            }

        @Test
        fun `context startCycle - priority and resource given - the tasks carry them instead of the task's`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { ctx, _ ->
                        ctx.startCycle(sendInvoiceType, october) {
                            priority = 7
                            resource = CycleResource.fixed("mail-server")
                        }
                    }
                pendenz.enqueue(startRunType, InvoiceRun("October")) { priority = 3 }

                pendenz.runPending()

                // Assert
                assertThat(invoiceTasks().map { it.priority }).containsOnly(7)
                assertThat(invoiceTasks().map { it.resource }).containsOnly("mail-server")
            }

        @Test
        fun `context startCycle - occurrence of a schedule - the cycle names the schedule as its creator`() =
            runBlocking<Unit> {
                // Arrange
                clock.now = Instant.parse("2026-10-19T09:20:00Z")
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(startRunType) { ctx, _ -> ctx.startCycle(sendInvoiceType, october) { id = 911L } }
                        register(sendInvoiceType) { _, _ -> }
                        schedule(
                            "weekly-invoices",
                            startRunType,
                            InvoiceRun("weekly"),
                            Schedule.every(Duration.ofHours(1)),
                        )
                    }
                pendenz.runPending()
                clock.now = Instant.parse("2026-10-19T10:00:00Z")

                pendenz.runPending()

                // Assert
                assertThat(pendenz.cycles.find(911L)!!.createdBy).isEqualTo("schedule:weekly-invoices")
                assertThat(invoiceTasks().map { it.createdBy }).containsOnly("schedule:weekly-invoices")
            }

        @Test
        fun `context startCycle - type whose hold rule asks for the creator - the tasks are ON_HOLD`() =
            runBlocking<Unit> {
                // Arrange
                val payOutType =
                    TaskType.withJsonPayload<Invoice>(
                        "pay-out",
                        holdOnEnqueueRule =
                            HoldOnEnqueueRule.of { creator, _ ->
                                "second pair of eyes".takeIf {
                                    creator ==
                                        "billing"
                                }
                            },
                    )
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(startRunType) { ctx, _ -> ctx.startCycle(payOutType, october) }
                        register(payOutType) { _, _ -> }
                    }
                pendenz.enqueue(startRunType, InvoiceRun("October")) { createdBy = "billing" }

                pendenz.runPending()

                assertThat(store.getTasks().filter { it.type == "pay-out" }.map { it.status })
                    .hasSize(3)
                    .containsOnly(TaskStatus.ON_HOLD)
            }
    }

    @Nested
    inner class NotSucceeded {
        @Test
        fun `context startCycle - handler throws afterwards - neither the cycle nor its tasks exist`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { ctx, _ ->
                        ctx.startCycle(sendInvoiceType, october) { id = 920L }
                        error("ledger closed")
                    }
                val starting = pendenz.enqueue(startRunType, InvoiceRun("October"))

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(starting)!!.status).isEqualTo(TaskStatus.FAILED)
                assertThat(pendenz.cycles.find(920L)).isNull()
                assertThat(invoiceTasks()).isEmpty()
            }

        @Test
        fun `context startCycle - first attempt throws, the retry succeeds - one cycle`() =
            runBlocking<Unit> {
                // Arrange
                val retriedType =
                    TaskType.withJsonPayload<InvoiceRun>(
                        "start-with-retry",
                        retryPolicy = RetryPolicy { it.failedAt },
                    )
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(retriedType) { ctx, _ ->
                            ctx.startCycle(sendInvoiceType, october)
                            check(ctx.attempt > 1) { "ledger busy" }
                        }
                        register(sendInvoiceType) { _, _ -> }
                    }
                pendenz.enqueue(retriedType, InvoiceRun("October"))

                pendenz.runPending()

                assertThat(invoiceTasks().map { it.lane }.distinct()).hasSize(1)
                assertThat(invoiceTasks()).hasSize(3)
            }

        @Test
        fun `context startCycle - result refused by the validator - starts nothing`() =
            runBlocking<Unit> {
                // Arrange
                val refused =
                    TaskResultConfig.forJson<InvoiceRun, Invoice> {
                        _,
                        _,
                        ->
                        TaskResultVerdict.reject("wrong month")
                    }
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(startRunType, refused) { ctx, _ ->
                            ctx.startCycle(sendInvoiceType, october)
                            Invoice(0)
                        }
                        register(sendInvoiceType) { _, _ -> }
                    }
                val starting = pendenz.enqueue(startRunType, InvoiceRun("October"))

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(starting)!!.status).isEqualTo(TaskStatus.FAILED)
                assertThat(invoiceTasks()).isEmpty()
            }
    }

    @Nested
    inner class Refusals {
        @Test
        fun `context startCycle - query on the in-memory store - the attempt fails with the refusal, nothing starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz {
                        ctx,
                        _,
                        ->
                        ctx.startCycle(sendInvoiceType, CycleTaskDefinition.query("SELECT number FROM invoice"))
                    }
                val starting = pendenz.enqueue(startRunType, InvoiceRun("October"))

                pendenz.runPending()

                // Assert
                val failed = pendenz.find(starting)!!
                assertThat(failed.status).isEqualTo(TaskStatus.FAILED)
                assertThat(failed.lastError).contains("cannot run a query")
            }

        @Test
        fun `context startCycle - hold rule of the type returns a blank reason - the attempt fails naming the rule`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { ctx, _ -> ctx.startCycle(heldWithoutReasonType, october) }
                val starting = pendenz.enqueue(startRunType, InvoiceRun("October"))

                pendenz.runPending()

                // Assert
                val failed = pendenz.find(starting)!!
                assertThat(failed.status).isEqualTo(TaskStatus.FAILED)
                assertThat(failed.lastError)
                    .contains("the hold rule returned a reason that cannot be used")
                    .doesNotContain("could not be recorded")
            }

        @Test
        fun `context startCycle - type that is not registered - the attempt fails naming the type`() =
            runBlocking<Unit> {
                // Arrange
                val unknownType = TaskType.withJsonPayload<Invoice>("archive-invoice")
                val pendenz = pendenz { ctx, _ -> ctx.startCycle(unknownType, october) }
                val starting = pendenz.enqueue(startRunType, InvoiceRun("October"))

                pendenz.runPending()

                assertThat(
                    pendenz.find(starting)!!.lastError,
                ).contains("task type 'archive-invoice' is not registered; register it")
            }

        @Test
        fun `context startCycle - query with a resource per row and a resource for the cycle - the attempt fails`() =
            runBlocking<Unit> {
                // Arrange
                val perRow =
                    CycleTaskDefinition.query<Invoice>(
                        "SELECT number FROM invoice",
                        resource = "'customer:' || q.number",
                    )
                val pendenz =
                    pendenz {
                        ctx,
                        _,
                        ->
                        ctx.startCycle(sendInvoiceType, perRow) { resource = CycleResource.fixed("mail-server") }
                    }
                val starting = pendenz.enqueue(startRunType, InvoiceRun("October"))

                pendenz.runPending()

                assertThat(pendenz.find(starting)!!.lastError).contains("a resource for the whole cycle cannot apply")
            }

        @Test
        fun `context startCycle - on the context a listener got at the claim - throws IllegalStateException`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                pendenz.enqueue(startRunType, InvoiceRun("October"))
                pendenz.runPending()
                val atTheClaim = contexts.single()

                assertThatThrownBy { atTheClaim.startCycle(sendInvoiceType, october) }
                    .isInstanceOf(IllegalStateException::class.java)
                    .hasMessageContaining("running handler")
                    .hasMessageContaining("call cycles.start on the queue")
            }

        @ParameterizedTest
        @EnumSource(NotForAHandlersCycle::class)
        fun `context startCycle - block sets what a handler cannot set - the attempt fails naming it, no cycle`(
            case: NotForAHandlersCycle,
        ) = runBlocking<Unit> {
            // Arrange
            val pendenz = pendenz { ctx, _ -> ctx.startCycle(sendInvoiceType, october, case.set) }
            val starting = pendenz.enqueue(startRunType, InvoiceRun("October"))

            pendenz.runPending()

            // Assert
            val record = pendenz.find(starting)!!
            assertThat(record.status).isEqualTo(TaskStatus.FAILED)
            assertThat(record.lastError).contains("a cycle started by a handler cannot set ${case.attribute}")
            assertThat(invoiceTasks()).isEmpty()
        }
    }

    private fun invoiceTasks(): List<TaskRecord<Long>> = store.getTasks().filter { it.type == "send-invoice" }

    private fun pendenz(handler: TaskHandler<Long, InvoiceRun>): Pendenz<Long> =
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

                    override fun onCycleStarted(event: CycleEvent<Long>) {
                        events += "cycle ${event.id} started, ${event.taskCount} tasks"
                    }

                    override fun onSucceeded(
                        task: TaskContext<Long>,
                        runDuration: Duration,
                    ) {
                        events += "succeeded ${task.type}"
                    }

                    override fun onClaimed(task: TaskContext<Long>) {
                        if (task.type == startRunType.name) contexts += task
                    }
                },
            )
            register(startRunType, handler)
            register(sendInvoiceType) { _, _ -> }
            register(heldWithoutReasonType) { _, _ -> }
        }
}
