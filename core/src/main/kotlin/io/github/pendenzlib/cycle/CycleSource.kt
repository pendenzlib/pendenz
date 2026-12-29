package io.github.pendenzlib.cycle

import io.github.pendenzlib.TaskType

/**
 * Where the tasks of a planned cycle come from (ADR 0057): registered per
 * task type with `Pendenz.Builder.cycleSource`, and asked when the pass
 * for cycles starts a planned cycle of that type, inside the transaction
 * of the start.
 *
 * The function gets the row of the planned cycle and may choose by it, by
 * its description or its creator for example. When it throws, the start
 * is rolled back, the cycle stays `PLANNED` and the next pass asks again.
 * The same happens when it answers with a query without a resource
 * expression for a type that derives its resource from the payload; a
 * [CyclePlan] with [CycleResource.none] starts such a cycle without one
 * (ADR 0074).
 *
 * The start holds the row of the cycle while the function runs. A call
 * that needs that row would wait for the start, which waits for the
 * function. `cycles.replan` and `cycles.cancel` for the cycle the function is
 * asked about, and `cycles.plan` or `cycles.replan` of another cycle behind it,
 * therefore throw `IllegalStateException` when the function makes them on
 * its thread, and the start fails. A cycle behind this one is planned
 * by a rule of `Pendenz.Builder.cycleAfter`, in the transaction of the
 * start (ADR 0067), or by the application before the start or after it.
 * A function that hands such a call to another thread and waits
 * for it is not recognised and does not return on a database. A pass the
 * function runs itself, with `runMaintenance`, leaves this cycle alone.
 *
 * On the in-memory store the start holds the lock of the store while the
 * function runs. A function that waits there for another thread that uses
 * the same queue does not return: that thread waits for the lock.
 */
public fun interface CycleSource<ID : Any, P : Any> {
    /** @param cycle the planned cycle that starts, as its row stands. */
    public fun createPlan(cycle: CycleRecord<ID>): CyclePlan<P>
}

/**
 * What a [CycleSource] answers: the tasks of the cycle, with the priority
 * and the resource `Cycles.start` takes as arguments.
 *
 * @property tasks a query or a list of payloads.
 * @property priority the priority of every task; 0 by default.
 * @property resource the resource of every task; the type's choice by default.
 */
public class CyclePlan<P : Any>
    @JvmOverloads
    constructor(
        public val tasks: CycleTaskDefinition<P>,
        public val priority: Int = 0,
        public val resource: CycleResource = CycleResource.Default,
    ) {
        init {
            CycleTaskDefinition.requireAtMostOneResource(tasks, resource)
        }

        public companion object {
            /** A plan with [tasks], priority 0 and the resource the task type chooses. */
            @JvmStatic
            public fun <P : Any> of(tasks: CycleTaskDefinition<P>): CyclePlan<P> = CyclePlan(tasks)
        }
    }

/**
 * A task type with the source of its planned cycles, as the builder registered them together.
 *
 * @property taskType the type of the cycles the source is for.
 * @param cycleSource asked for the tasks when a planned cycle of the type starts.
 */
internal class RegisteredCycleSource<ID : Any, P : Any>(
    val taskType: TaskType<P>,
    private val cycleSource: CycleSource<ID, P>,
) {
    /** Asks the source for the tasks of [cycle]: a start with the row's id, description and creator. */
    fun createStartRequest(cycle: CycleRecord<ID>): CycleStartRequest<ID, P> {
        val plan = cycleSource.createPlan(cycle)
        return CycleStartRequest(
            taskType = taskType,
            tasks = plan.tasks,
            description = cycle.description,
            createdBy = cycle.createdBy,
            priority = plan.priority,
            id = cycle.id,
            resource = plan.resource,
            correlationId = null,
        )
    }
}
