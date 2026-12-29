package io.github.pendenzlib.cycle

import java.util.Collections

/**
 * Lifecycle state of a cycle, a run of tasks over a dataset (ADR 0016).
 * Stored verbatim in the cycle table's status column.
 */
public enum class CycleStatus {
    /**
     * It has no tasks yet. The pass for cycles starts it when its start time has come and the cycle it was
     * planned after has ended (ADR 0057). A pause leaves it PLANNED and marks it (ADR 0064); it is never finished.
     */
    PLANNED,

    /** Its tasks are claimed and run. */
    ACTIVE,

    /** Its waiting tasks are set aside until the cycle is resumed; running ones finish. */
    PAUSED,

    /** Its tasks were cancelled; nothing of it runs again. */
    CANCELLED,

    /**
     * Every task of it is finished. Derived by the pass for cycles, not declared. Restarting one of its tasks
     * makes it ACTIVE again (ADR 0053).
     */
    FINISHED,
    ;

    public val isFinal: Boolean
        get() = this == CANCELLED || this == FINISHED
}

/**
 * The allowed transitions between [CycleStatus] values, the single source of
 * truth: pausing, resuming, cancelling, the start of a planned cycle and
 * the finishing pass take their source states from it, in the API and in
 * the generated SQL (ADR 0031, ADR 0057).
 */
public object CycleStatusTransitionUtils {
    private val allowedTargets: Map<CycleStatus, Set<CycleStatus>> =
        mapOf(
            // Started by the pass for cycles, or called off (ADR 0057).
            CycleStatus.PLANNED to setOf(CycleStatus.ACTIVE, CycleStatus.CANCELLED),
            CycleStatus.ACTIVE to setOf(CycleStatus.PAUSED, CycleStatus.CANCELLED, CycleStatus.FINISHED),
            CycleStatus.PAUSED to setOf(CycleStatus.ACTIVE, CycleStatus.CANCELLED),
            CycleStatus.CANCELLED to emptySet(),
            // Reopened by the restart of one of its tasks (ADR 0053).
            CycleStatus.FINISHED to setOf(CycleStatus.ACTIVE),
        ).mapValues { (_, targets) -> Collections.unmodifiableSet(targets) }

    /** The statuses a cycle can be moved to from [fromStatus]; empty for one it cannot leave. */
    @JvmStatic
    public fun getTargetsFrom(fromStatus: CycleStatus): Set<CycleStatus> = allowedTargets.getValue(fromStatus)

    /** All states a cycle may move to [toStatus] from. */
    @JvmStatic
    public fun getSourcesOf(toStatus: CycleStatus): Set<CycleStatus> =
        Collections.unmodifiableSet(CycleStatus.entries.filterTo(LinkedHashSet()) { isAllowed(it, toStatus) })

    /** Whether a cycle can be moved from [fromStatus] to [toStatus]. */
    @JvmStatic
    public fun isAllowed(
        fromStatus: CycleStatus,
        toStatus: CycleStatus,
    ): Boolean = toStatus in getTargetsFrom(fromStatus)
}

/**
 * How the cycle a planned cycle waits for has to have ended before the
 * planned one starts (ADR 0057). Stored verbatim in the cycle table's
 * `awaited_predecessor_end` column; a row without a value reads as [FINISHED].
 *
 * For both values the predecessor has ended only when none of its tasks
 * is CANCELLED with a handler that has not returned: a task cancelled
 * while it ran keeps its lock until then, and the planned cycle waits
 * for that lock (ADR 0061). Only the cycle named as predecessor counts:
 * behind a planned cycle that was called off, which has no tasks, a
 * cycle with [ANY] is due whatever still runs in the cycles before it.
 */
public enum class AwaitedPredecessorEnd {
    /**
     * The predecessor is FINISHED, with or without failed tasks. Behind a cancelled one the cycle waits; a
     * cycle a rule of `cycleAfter` planned is called off there by the next pass for cycles (ADR 0067).
     */
    FINISHED,

    /** The predecessor is FINISHED or CANCELLED: the two runs only must not overlap. */
    ANY,
}
