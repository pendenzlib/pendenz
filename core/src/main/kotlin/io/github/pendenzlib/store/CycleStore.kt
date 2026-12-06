package io.github.pendenzlib.store

import io.github.pendenzlib.CycleRecord
import io.github.pendenzlib.CycleStatus
import io.github.pendenzlib.PayloadColumn
import io.github.pendenzlib.TaskStatus
import java.time.Instant

/**
 * Everything Pendenz does for cycles (ADR 0016): the cycle table, and bulk
 * operations on the tasks of one lane. Implemented by the stores beside
 * [TaskStore]; the JDBC store needs a cycle table mapping to be enabled.
 */
@Suppress("TooManyFunctions") // one function per thing the queue does to a cycle; splitting would hide that
public interface CycleStore<ID : Any> {
    /**
     * Whether [insertTasksFromQuery] works. A handler that starts a cycle
     * from a query is refused at its call when this is false (ADR 0047).
     */
    public val runsQueries: Boolean
        get() = true

    /** Inserts a cycle row and returns its id. */
    public fun insertCycle(
        tx: StoreTransaction,
        cycle: NewCycle<ID>,
    ): ID

    /**
     * Inserts one task per row of [query] into [lane], with the fixed
     * columns given here and the payload [columns] of the task type taken
     * from the query in their declared order. [resourceSql] is a SQL
     * expression over the query's columns, aliased `q`, for the resource
     * of each task; null uses the fixed resource. The parent of [fixed],
     * the task whose handler started the cycle, is written to every task
     * (ADR 0047). Returns how many tasks were created.
     *
     * @throws UnsupportedOperationException when the store cannot run SQL, as the in-memory store.
     */
    public fun insertTasksFromQuery(
        tx: StoreTransaction,
        query: String,
        columns: List<PayloadColumn>,
        lane: String,
        fixed: NewTask<ID>,
        resourceSql: String?,
    ): Int

    public fun findCycle(
        tx: StoreTransaction,
        id: ID,
    ): CycleRecord<ID>?

    /**
     * Locks the row of the cycle whose tasks share [lane] until the
     * transaction ends, and returns it as it is then; null when [lane] is
     * not the lane of a cycle that exists. A restart takes this lock before
     * it moves a task, as the cancel of a cycle locks the cycle before its
     * tasks, so the two cannot pass each other (ADR 0053).
     */
    public fun lockCycle(
        tx: StoreTransaction,
        lane: String,
    ): CycleRecord<ID>?

    /**
     * Moves a cycle to [to] if it is still in one of [from]; returns the
     * status the row left, read from the row it changed, or null when no
     * row changed (ADR 0032).
     */
    public fun updateCycleStatus(
        tx: StoreTransaction,
        id: ID,
        from: Collection<CycleStatus>,
        to: CycleStatus,
        now: Instant,
    ): CycleStatus?

    /**
     * Holds the waiting tasks of [lane]: ON_HOLD with [reason] at [now]; returns how many. A task that is held
     * already keeps its reason (ADR 0054).
     */
    public fun holdLane(
        tx: StoreTransaction,
        lane: String,
        reason: String,
        now: Instant,
    ): Int

    /** Gives back the tasks of [lane] that are held with exactly [reason]; returns how many. */
    public fun releaseLane(
        tx: StoreTransaction,
        lane: String,
        reason: String,
        now: Instant,
    ): Int

    /** Cancels every task of [lane] that is not finished; returns how many. */
    public fun cancelLane(
        tx: StoreTransaction,
        lane: String,
        now: Instant,
    ): Int

    /** How many tasks of [lane] are in each status. */
    public fun countLane(
        tx: StoreTransaction,
        lane: String,
    ): Map<TaskStatus, Int>

    /**
     * Marks cycles FINISHED whose tasks are all finished, from the states
     * [io.github.pendenzlib.CycleStatusTransitions] allows it; returns how
     * many. The store locks the rows of the cycles that look finished
     * and then reads their tasks again, and leaves a cycle whose row
     * another transaction holds to the next call: a restart that holds
     * the row is about to reopen the cycle (ADR 0053).
     */
    public fun finishCycles(
        tx: StoreTransaction,
        now: Instant,
    ): Int

    /**
     * Deletes up to [limit] finished or cancelled cycles of [type] that finished before
     * [finishedBefore] and have no task left in their lane. Returns how
     * many rows went. Retention of the cycle row follows the type's rule
     * (ADR 0016).
     */
    public fun deleteFinishedCycles(
        tx: StoreTransaction,
        type: String,
        finishedBefore: Instant,
        limit: Int,
    ): Int

    public companion object {
        /** The reason written into the tasks a paused cycle holds; resuming the cycle releases exactly those. */
        public const val PAUSED_REASON: String = "cycle paused"
    }
}

/** A cycle about to be inserted. */
public class NewCycle<ID : Any>(
    public val id: ID?,
    public val type: String,
    public val description: String?,
    public val createdAt: Instant,
    public val createdBy: String?,
)
