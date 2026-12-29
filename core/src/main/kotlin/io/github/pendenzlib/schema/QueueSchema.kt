package io.github.pendenzlib.schema

/**
 * The tables a queue on the database store uses: the task table and the
 * optional tables turned on with `enableCycles()`, `enableResourceLimits()`,
 * `enableResourceBlocks()`, `enableResourceRates()`,
 * `enableRecurringCycles()`, `enableExecutionTimeouts()` and `enablePauses()`, `null` when
 * not turned on. Read through `Pendenz.schema`, for example by a startup check
 * that the tables exist (ADR 0037, ADR 0040).
 *
 * @property tasks the task table; every queue has one.
 * @property cycles the cycles, with ids of the type the tasks have.
 * @property resourceLimits how many tasks of a resource may run at once.
 * @property resourceBlocks the resources whose tasks are not claimed before a time.
 * @property resourceRates how many tasks of a resource may start within a window.
 * @property resourceStarts the starts that are counted against the rates; turned on with them.
 * @property cycleRecurrences the rules by which cycles recur.
 * @property executionTimeouts the execution timeouts that replace those from code.
 * @property pauses the task types that are paused, or the whole queue.
 */
public class QueueSchema<ID : Any>
    @JvmOverloads
    @Suppress("LongParameterList") // one parameter per table of a queue, by design
    constructor(
        public val tasks: TaskTable<ID>,
        public val cycles: CycleTable<ID>?,
        public val resourceLimits: ResourceLimitTable?,
        public val resourceBlocks: ResourceBlockTable?,
        public val resourceRates: ResourceRateTable? = null,
        public val resourceStarts: ResourceStartTable? = null,
        public val cycleRecurrences: CycleRecurrenceTable? = null,
        public val executionTimeouts: ExecutionTimeoutTable? = null,
        public val pauses: PauseTable? = null,
    ) {
        override fun toString(): String =
            "QueueSchema(tasks=$tasks, cycles=$cycles, resourceLimits=$resourceLimits, " +
                "resourceBlocks=$resourceBlocks, " +
                "resourceRates=$resourceRates, resourceStarts=$resourceStarts, cycleRecurrences=$cycleRecurrences, " +
                "executionTimeouts=$executionTimeouts, pauses=$pauses)"
    }
