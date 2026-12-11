package io.github.pendenzlib

/**
 * Where the tasks of a planned cycle come from (ADR 0057): registered per
 * task type with `Pendenz.Builder.cycleSource`, and asked when the pass
 * for cycles starts a planned cycle of that type, inside the transaction
 * of the start.
 *
 * The function gets the row of the planned cycle and may choose by it, by
 * its description or its creator for example. When it throws, the start
 * is rolled back, the cycle stays `PLANNED` and the next pass asks again.
 *
 * The start holds the row of the cycle while the function runs. A function
 * that calls `replanCycle` or `cancelCycle` for the cycle it is asked about
 * and waits for the answer does not return on a database: the call waits
 * for the row, and the start waits for the function.
 *
 * On the in-memory store the start holds the lock of the store while the
 * function runs. A function that waits there for another thread that uses
 * the same queue does not return: that thread waits for the lock.
 */
public fun interface CycleSource<ID : Any, P : Any> {
    public fun plan(cycle: CycleRecord<ID>): CyclePlan<P>
}

/**
 * What a [CycleSource] answers: the tasks of the cycle, with the priority
 * and the resource `Pendenz.startCycle` takes as arguments.
 *
 * @property tasks a query or a list of payloads.
 * @property priority the priority of every task; 0 by default.
 * @property resource the resource of every task; the type's choice by default.
 */
public class CyclePlan<P : Any>
    @JvmOverloads
    constructor(
        public val tasks: CycleTasks<P>,
        public val priority: Int = 0,
        public val resource: CycleResource = CycleResource.Default,
    ) {
        init {
            CycleTasks.requireOneResource(tasks, resource)
        }

        public companion object {
            /** A plan with [tasks], priority 0 and the resource the task type chooses. */
            @JvmStatic
            public fun <P : Any> of(tasks: CycleTasks<P>): CyclePlan<P> = CyclePlan(tasks)
        }
    }

/** A task type with the source of its planned cycles, as the builder registered them together. */
internal class RegisteredCycleSource<ID : Any, P : Any>(
    val type: TaskType<P>,
    private val source: CycleSource<ID, P>,
) {
    /** Asks the source for the tasks of [cycle]: a start with the row's id, description and creator. */
    fun startOf(cycle: CycleRecord<ID>): CycleStart<ID, P> {
        val plan = source.plan(cycle)
        return CycleStart(
            type = type,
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
