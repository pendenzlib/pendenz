package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleLane
import io.github.pendenzlib.cycle.CycleResource
import io.github.pendenzlib.cycle.CycleStart
import io.github.pendenzlib.cycle.CycleTasks
import io.github.pendenzlib.schedule.ScheduleMark
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.NewTask
import java.time.Clock
import java.time.Instant

/** Builds the follow-ups a handler enqueues on its context (ADR 0019). */
internal class Chain<ID : Any>(
    private val registry: TaskRegistry<ID>,
    private val clock: Clock,
    private val cycles: CycleStore<ID>? = null,
) {
    /**
     * The cycle a handler starts on its context (ADR 0047), checked here so
     * that a mistake fails the attempt with its own message and not the
     * write of the outcome.
     */
    @Suppress("LongParameterList") // the context plus what the handler may set, by design
    fun <P : Any> cycleStart(
        parent: TaskContext<ID>,
        type: TaskType<P>,
        tasks: CycleTasks<P>,
        description: String?,
        priority: Int?,
        id: ID?,
        resource: CycleResource,
    ): CycleStart<ID, P> {
        val cycles = checkNotNull(cycles) { "cycles are not enabled; call enableCycles() on the builder" }
        registry.requireRegistered(type)
        val start =
            CycleStart(
                type,
                tasks,
                description,
                parent.createdBy,
                priority ?: parent.priority,
                id,
                resource,
                parent.correlationId,
                parent.id,
            )
        when (tasks) {
            is CycleTasks.Query -> {
                if (!cycles.runsQueries) {
                    throw UnsupportedOperationException("this store cannot run a query; use CycleTasks.of(payloads)")
                }
                type.hold.checkedReason(parent.createdBy, null)
            }

            // A payload the mapping refuses and a reason of the hold rule that cannot be used fail here,
            // not when the outcome is written; the rule is asked again when the tasks are inserted
            is CycleTasks.Payloads -> {
                tasks.payloads.forEach {
                    type.encode(it)
                    type.hold.checkedReason(parent.createdBy, it)
                }
            }
        }
        return start
    }

    @Suppress("LongParameterList") // the context plus what the handler may set, by design
    fun <P : Any> followUp(
        parent: TaskContext<ID>,
        type: TaskType<P>,
        payload: P,
        runAt: Instant?,
        idempotencyKey: String?,
        lane: String?,
        priority: Int?,
        resource: String?,
    ): NewTask<ID> {
        registry.requireRegistered(type)
        ScheduleMark.requireNotReserved("idempotencyKey", idempotencyKey)
        require(!CycleLane.isCycleLane(lane) || lane == parent.lane) {
            "lane '$lane' belongs to another cycle; a follow-up may only keep its parent's cycle lane"
        }
        val spec =
            NewTaskSpec(
                runAt = runAt,
                idempotencyKey = idempotencyKey,
                createdBy = parent.createdBy,
                lane = lane,
                priority = priority ?: parent.priority,
                resource = resource,
                parentId = parent.id,
                correlationId = parent.correlationId,
            )
        return type.newTask(payload, spec, clock.instant())
    }
}
