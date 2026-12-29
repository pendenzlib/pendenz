package io.github.pendenzlib.store

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleQuery
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.FinishedCycle
import io.github.pendenzlib.payload.PayloadColumn
import java.time.Instant

/**
 * Everything Pendenz does for cycles (ADR 0016): the cycle table, and bulk
 * operations on the tasks of one lane. Implemented by the stores beside
 * [TaskStore]; the JDBC store needs a cycle table mapping to be enabled.
 *
 * Every operation runs in the transaction it is given and ends none: whoever opened it commits it or rolls it back.
 */
@Suppress("TooManyFunctions") // one function per thing the queue does to a cycle; splitting would hide that
public interface CycleStore<ID : Any> {
    /**
     * Whether [insertTasksFromQuery] works. A handler that starts a cycle
     * from a query is refused at its call when this is false (ADR 0047).
     */
    public val isQueryInsertSupported: Boolean
        get() = true

    /**
     * Inserts a cycle row with the status and the times of [cycle], ACTIVE for a start and PLANNED for a
     * plan (ADR 0057), and returns its id.
     */
    public fun insertCycle(
        transaction: StoreTransaction,
        cycle: NewCycle<ID>,
    ): ID

    /**
     * Inserts one task per row of [querySql] into [lane], with the payload [columns] of the task type taken from the
     * query in their declared order. The other values of a new task come from [taskTemplate], whose id, payload, lane,
     * idempotency key and preview are not used; the tasks have no preview. [resourceSql] is a SQL expression over the
     * query's columns, aliased `q`, for the resource of each task; null uses the resource of [taskTemplate]. The parent
     * of [taskTemplate], the task whose handler started the cycle, is written to every task (ADR 0047). Returns how
     * many tasks were created.
     *
     * @throws UnsupportedOperationException when the store cannot run SQL, as the in-memory store.
     */
    public fun insertTasksFromQuery(
        transaction: StoreTransaction,
        querySql: String,
        columns: List<PayloadColumn>,
        lane: String,
        taskTemplate: NewTask<ID>,
        resourceSql: String?,
    ): Int

    /** @param id the cycle to read; the result is null when there is none with this id. */
    public fun findCycle(
        transaction: StoreTransaction,
        id: ID,
    ): CycleRecord<ID>?

    /**
     * The cycles matching [query], newest first by creation time and then by id, both descending, at most
     * [CycleQuery.limit] (ADR 0075). Locks nothing.
     */
    public fun searchCycles(
        transaction: StoreTransaction,
        query: CycleQuery,
    ): List<CycleRecord<ID>>

    /**
     * Reads the cycle [id] and keeps its row from being deleted until the transaction ends; null when there
     * is no such cycle, after waiting for a transaction that deletes it. The lock is a shared one: it does
     * not wait for a change of the row's status and does not keep one waiting. A plan takes it on the cycle
     * it names as predecessor, so that retention, which skips a row that is locked, cannot remove that cycle
     * before the plan is committed (ADR 0057). A store without transactions cannot keep the row; it
     * refuses in [insertCycle] and [replanCycle] a predecessor that is gone by then.
     */
    public fun lockPredecessor(
        transaction: StoreTransaction,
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
        transaction: StoreTransaction,
        lane: String,
    ): CycleRecord<ID>?

    /**
     * Moves a cycle to [toStatus] if it is still in one of [fromStatuses]; returns the
     * status the row left, read from the row it changed, or null when no
     * row changed (ADR 0032).
     *
     * @param id the cycle to move.
     * @param now the finish time when [toStatus] is a final status.
     */
    public fun updateCycleStatus(
        transaction: StoreTransaction,
        id: ID,
        fromStatuses: Collection<CycleStatus>,
        toStatus: CycleStatus,
        now: Instant,
    ): CycleStatus?

    /**
     * The PLANNED cycles of [taskTypes] that are due at [now], in the order of their ids (ADR 0057): the cycle
     * is not paused (ADR 0064), the start time is null or not after [now], and the cycle named as
     * predecessor is null or has ended as the row asks, FINISHED, or FINISHED or CANCELLED for
     * [AwaitedPredecessorEnd.ANY]. A predecessor one of whose tasks is
     * CANCELLED and still has a lock has not ended: a handler of it has not returned (ADR 0061). Locks nothing.
     */
    public fun readDueCycles(
        transaction: StoreTransaction,
        taskTypes: Collection<String>,
        now: Instant,
    ): List<DueCycle<ID>>

    /**
     * Locks the row of the cycle [id] until the transaction ends and returns it, when it is still PLANNED
     * and due at [now], read again under the lock; null otherwise, and null without waiting when another
     * transaction holds the row. The predecessor and its tasks are read, not locked (ADR 0057, ADR 0061).
     */
    public fun lockDueCycle(
        transaction: StoreTransaction,
        id: ID,
        now: Instant,
    ): CycleRecord<ID>?

    /**
     * Writes the mark of the cycle [id] that keeps a planned cycle from starting (ADR 0064): [paused] for a
     * cycle that is PLANNED and has the other value. Returns whether a row changed; false for a cycle that
     * is not PLANNED, has the value already or does not exist. The version of the row is incremented.
     *
     * A store on a database waits here for a transaction that holds the row, the start of the cycle for one,
     * and decides on the row as it is after it. `Cycles.pause` relies on that: when this returns false it
     * pauses the started cycle.
     */
    public fun updatePausedMark(
        transaction: StoreTransaction,
        id: ID,
        paused: Boolean,
    ): Boolean

    /**
     * Runs [start], the whole start of the planned cycle [id], as one step: [lockDueCycle], the call of the
     * cycle's source, the inserts of its tasks and [startPlannedCycle]. Either all of it has happened when
     * this returns, or, when [start] throws, nothing, and no other start of the cycle runs in between.
     *
     * A store on a database needs nothing for that: the transaction of the caller is the step and the
     * lock of the row keeps others out, which is what the default does. A store without transactions,
     * as the in-memory store, holds its lock over [start] and removes the tasks of a start that failed
     * (ADR 0057).
     */
    public fun <T> runExclusiveCycleStart(
        transaction: StoreTransaction,
        id: ID,
        start: () -> T,
    ): T = start()

    /**
     * Makes the PLANNED cycle [id] ACTIVE with [now] as the time it started; returns whether a row changed.
     * The caller holds the row through [lockDueCycle] and has inserted the tasks (ADR 0057).
     */
    public fun startPlannedCycle(
        transaction: StoreTransaction,
        id: ID,
        now: Instant,
    ): Boolean

    /**
     * Writes the three conditions of the cycle [id] in one statement if it is still PLANNED, waiting for a
     * transaction that holds the row; returns whether a row changed. A condition given as null is removed
     * (ADR 0057).
     *
     * @param startsAt the time before which the cycle does not start; null for no such condition.
     * @param predecessorId the cycle it waits for; null for no such condition.
     * @param awaitedPredecessorEnd how that cycle has to have ended; null without a predecessor.
     */
    public fun replanCycle(
        transaction: StoreTransaction,
        id: ID,
        startsAt: Instant?,
        predecessorId: ID?,
        awaitedPredecessorEnd: AwaitedPredecessorEnd?,
    ): Boolean

    /**
     * Holds the waiting tasks of [lane]: ON_HOLD with [reason] at [now]; returns how many. A task that is held
     * already keeps its reason (ADR 0054).
     */
    public fun holdLane(
        transaction: StoreTransaction,
        lane: String,
        reason: String,
        now: Instant,
    ): Int

    /**
     * Gives back the tasks of [lane] that are held with exactly [reason]; returns how many.
     *
     * @param now decides between PENDING and SCHEDULED: a task whose run time is after it is SCHEDULED.
     */
    public fun resumeLaneAfterPause(
        transaction: StoreTransaction,
        lane: String,
        reason: String,
        now: Instant,
    ): Int

    /**
     * Cancels every task of [lane] that is not finished; returns how many.
     *
     * @param now written as the finish time of the cancelled tasks.
     */
    public fun cancelLane(
        transaction: StoreTransaction,
        lane: String,
        now: Instant,
    ): Int

    /** How many tasks of [lane] are in each status. */
    public fun countTasksByStatus(
        transaction: StoreTransaction,
        lane: String,
    ): Map<TaskStatus, Int>

    /**
     * Marks cycles FINISHED whose tasks are all finished, from the states
     * [io.github.pendenzlib.cycle.CycleStatusTransitionUtils] allows it; returns
     * the cycles this call finished, each with [now] as its finish time
     * and the number of its tasks that are FAILED, read in this
     * transaction after the cycles are marked (ADR 0068). The store locks
     * the rows of the cycles that look finished and then reads their
     * tasks again, and leaves a cycle whose row another transaction holds
     * to the next call: a restart that holds the row is about to reopen
     * the cycle (ADR 0053).
     */
    public fun finishCycles(
        transaction: StoreTransaction,
        now: Instant,
    ): List<FinishedCycle<ID>>

    /**
     * Deletes up to [limit] finished or cancelled cycles of [taskType] that finished before
     * [finishedBefore], have no task left in their lane and are not the
     * predecessor of a PLANNED cycle (ADR 0057). Returns how many rows
     * went. Retention of the cycle row follows the type's rule (ADR 0016).
     */
    public fun deleteFinishedCycles(
        transaction: StoreTransaction,
        taskType: String,
        finishedBefore: Instant,
        limit: Int,
    ): Int

    /**
     * The cycle of [taskType] with the creator [createdBy] that a recurrence counts from, or null when there is
     * none (ADR 0059): one that is PLANNED, ACTIVE or PAUSED before those that have ended, and among each
     * the one created last. The creation time comes from the clock of the queue that inserted the row, so
     * an ended cycle alone does not say that none is open. Locks nothing. The default refuses: a store
     * written before recurring cycles has none.
     */
    public fun findNewestCycle(
        transaction: StoreTransaction,
        taskType: String,
        createdBy: String,
    ): CycleRecord<ID>? =
        throw UnsupportedOperationException("${this::class.simpleName} does not support recurring cycles")

    /**
     * When the cycle of [taskType] with the creator [createdBy] that ended last did so: the latest finish time
     * among those that are FINISHED or CANCELLED, null when none has ended (ADR 0059). A cycle that a
     * restart made ACTIVE again and that ended once more can be an older one than [findNewestCycle] returns.
     * Locks nothing. The default refuses: a store written before recurring cycles has none.
     */
    public fun findLatestCycleEnd(
        transaction: StoreTransaction,
        taskType: String,
        createdBy: String,
    ): Instant? = throw UnsupportedOperationException("${this::class.simpleName} does not support recurring cycles")

    /**
     * Cancels the successors of rules that wait behind a cancelled cycle and returns them (ADR 0067): every
     * PLANNED cycle that is not paused, whose creator starts with [creatorPrefix], whose `awaited_predecessor_end`
     * is not [AwaitedPredecessorEnd.ANY], and whose predecessor is CANCELLED. An `awaited_predecessor_end` that is
     * null or no [AwaitedPredecessorEnd] counts as FINISHED, as [readDueCycles] reads it. Each becomes CANCELLED
     * with [now] as the time it finished, and its version is incremented.
     *
     * A store on a database skips a row another transaction holds and waits for none; the next call reads
     * the row again. The method has no default: a store that compiled unchanged would leave the successors
     * waiting without a sign.
     */
    public fun callOffSuccessors(
        transaction: StoreTransaction,
        creatorPrefix: String,
        now: Instant,
    ): List<CalledOffCycle<ID>>

    public companion object {
        /** The reason written into the tasks a paused cycle holds; resuming the cycle releases exactly those. */
        public const val PAUSED_REASON: String = "cycle paused"
    }
}

/**
 * A cycle about to be inserted: ACTIVE with the time it started for a start, PLANNED with its conditions
 * and no start time for a plan (ADR 0057). [paused] is the mark of a planned cycle that the pass does not
 * start (ADR 0064); false for a start.
 *
 * @property id the id the caller chose; null lets the store generate one.
 * @property taskType the name of the type of the cycle's tasks.
 * @property description a text for people; null for none.
 * @property createdAt the clock of the queue at the insert.
 * @property createdBy who or what starts or plans the cycle; null when nobody is named.
 * @property status ACTIVE or PLANNED.
 * @property startsAt the time before which a planned cycle does not start; null for no such condition.
 * @property predecessorId the cycle a planned cycle waits for; null for no such condition.
 * @property awaitedPredecessorEnd how that cycle has to have ended; null without a predecessor.
 * @property startedAt when the cycle got its tasks; null for a plan.
 * @property paused whether a planned cycle is kept from starting until it is resumed; false for a start.
 */
@Suppress("LongParameterList") // one parameter per column that an insert writes, by design
public class NewCycle<ID : Any>(
    public val id: ID?,
    public val taskType: String,
    public val description: String?,
    public val createdAt: Instant,
    public val createdBy: String?,
    public val status: CycleStatus,
    public val startsAt: Instant?,
    public val predecessorId: ID?,
    public val awaitedPredecessorEnd: AwaitedPredecessorEnd?,
    public val startedAt: Instant?,
    public val paused: Boolean,
) {
    public companion object {
        /**
         * A cycle that starts with its row: ACTIVE, without a plan, started at [startedAt].
         *
         * @param id the id the caller chose; null lets the store generate one.
         * @param taskType the name of the type of the cycle's tasks.
         * @param description a text for people; null for none.
         * @param createdBy who or what starts the cycle; null when nobody is named.
         */
        @JvmStatic
        public fun <ID : Any> started(
            id: ID?,
            taskType: String,
            description: String?,
            startedAt: Instant,
            createdBy: String?,
        ): NewCycle<ID> =
            NewCycle(
                id,
                taskType,
                description,
                startedAt,
                createdBy,
                CycleStatus.ACTIVE,
                null,
                null,
                null,
                startedAt,
                false,
            )
    }
}

/**
 * A planned cycle that is due, as [CycleStore.readDueCycles] lists it: its id and its task type.
 *
 * @property id the cycle to lock with [CycleStore.lockDueCycle] and to start.
 * @property taskType the name of its task type, which has the source of its tasks.
 */
public class DueCycle<ID : Any>(
    public val id: ID,
    public val taskType: String,
) {
    override fun toString(): String = "DueCycle(id=$id, taskType=$taskType)"
}

/**
 * A planned cycle that [CycleStore.callOffSuccessors] has cancelled: its id, its task type and its creator.
 *
 * @property id the cycle that is CANCELLED now.
 * @property taskType the name of its task type.
 * @property createdBy the creator of the plan, which names the rule it came from.
 */
public class CalledOffCycle<ID : Any>(
    public val id: ID,
    public val taskType: String,
    public val createdBy: String,
) {
    override fun toString(): String = "CalledOffCycle(id=$id, taskType=$taskType, createdBy=$createdBy)"
}
