package io.github.pendenzlib.schema

/**
 * The tables a queue on the database store uses: the task table and the
 * optional tables turned on with `enableCycles()`, `enableResourceLimits()`,
 * `enableResourceBlocks()`, `enableResourceRates()`,
 * `enableRecurringCycles()`, `enableExecutionTimeouts()` and `enablePauses()`, `null` when
 * not turned on. Read through `Pendenz.schema`, for example by a startup check
 * that the tables exist (ADR 0037, ADR 0040).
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
