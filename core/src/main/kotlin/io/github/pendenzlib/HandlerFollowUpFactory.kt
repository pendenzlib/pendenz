package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.cycle.CycleOptions
import io.github.pendenzlib.cycle.CycleStartRequest
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.schedule.ScheduleCreatorUtils
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.NewTask
import java.time.Clock

/**
 * Builds the follow-ups a handler enqueues on its context (ADR 0019).
 *
 * @param taskRegistry refuses a follow-up of a type the queue does not know.
 * @param clock gives the creation time of the follow-ups, and their run time where the handler names none.
 * @param cycles where a handler's cycles are stored; null when cycles are not enabled, and `startCycle` then throws.
 */
internal class HandlerFollowUpFactory<ID : Any>(
    private val taskRegistry: TaskRegistry<ID>,
    private val clock: Clock,
    private val cycles: CycleStore<ID>? = null,
) {
    /**
     * The cycle a handler starts on its context (ADR 0047), checked here so
     * that a mistake fails the attempt with its own message and not the
     * write of the outcome.
     */
    fun <P : Any> createCycleStart(
        parent: TaskContext<ID>,
        type: TaskType<P>,
        tasks: CycleTaskDefinition<P>,
        options: CycleOptions<ID>,
    ): CycleStartRequest<ID, P> {
        val cycles = checkNotNull(cycles) { "cycles are not enabled; call enableCycles() on the builder" }
        taskRegistry.requireRegistered(type)
        requireNotSet("a cycle started by a handler", "createdBy", options.createdBy, INHERITED)
        requireNotSet("a cycle started by a handler", "correlationId", options.correlationId, INHERITED)
        val start =
            CycleStartRequest(
                type,
                tasks,
                options.description,
                parent.createdBy,
                options.priority,
                options.id,
                options.resource,
                parent.correlationId,
                parent.id,
            )
        when (tasks) {
            is CycleTaskDefinition.Query -> {
                if (!cycles.isQueryInsertSupported) {
                    throw UnsupportedOperationException(
                        "this store cannot run a query; use CycleTaskDefinition.of(payloads)",
                    )
                }
                type.holdOnEnqueueRule.evaluateChecked(parent.createdBy, null)
            }

            // A payload the mapping refuses and a reason of the hold rule that cannot be used fail here,
            // not when the outcome is written; the rule is asked again when the tasks are inserted
            is CycleTaskDefinition.Payloads -> {
                tasks.payloads.forEach {
                    type.encode(it)
                    type.holdOnEnqueueRule.evaluateChecked(parent.createdBy, it)
                }
            }
        }
        return start
    }

    fun <P : Any> createFollowUp(
        parent: TaskContext<ID>,
        type: TaskType<P>,
        payload: P,
        options: EnqueueOptions<ID>,
    ): NewTask<ID> {
        taskRegistry.requireRegistered(type)
        requireNotSet("a follow-up", "id", options.id, "its id is generated")
        requireNotSet("a follow-up", "createdBy", options.createdBy, INHERITED)
        requireNotSet("a follow-up", "correlationId", options.correlationId, INHERITED)
        ScheduleCreatorUtils.requireUnreservedPrefix("idempotencyKey", options.idempotencyKey)
        val lane = options.lane
        require(!CycleLaneCodec.isCycleLane(lane) || lane == parent.lane) {
            "lane '$lane' belongs to another cycle; a follow-up may only keep its parent's cycle lane"
        }
        val spec =
            NewTaskDefinition(
                runAt = options.runAt,
                idempotencyKey = options.idempotencyKey,
                createdBy = parent.createdBy,
                lane = lane,
                priority = options.priority,
                resource = options.resource,
                parentId = parent.id,
                correlationId = parent.correlationId,
            )
        return type.createNewTask(payload, spec, clock.instant())
    }

    /** A handler cannot set what its follow-ups and cycles inherit, nor the id of a follow-up (ADR 0063). */
    private fun requireNotSet(
        subject: String,
        attribute: String,
        value: Any?,
        reason: String,
    ) {
        require(value == null) { "$subject cannot set $attribute: $reason; remove it from the call" }
    }

    private companion object {
        const val INHERITED = "it is inherited from the running task (ADR 0019)"
    }
}
