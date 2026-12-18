package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.store.CycleStore

/**
 * The statements behind [CycleStore], with `?` placeholders in the order
 * listed per statement. Task ids and cycle ids bind as the id type's Java
 * object; a lane binds as text.
 *
 * @property insertCycle binds type, status, description, createdAt, createdBy, startsAt, startsAfter as the id
 *   type's Java object or null, startsAfterEnd, startedAt, then whether the cycle is paused as a boolean;
 *   returns the id column.
 * @property insertCycleWithId binds id, then the same as [insertCycle].
 * @property insertTasksFromQuery takes the application's query, the payload columns of the task type and an
 *   optional SQL expression for the resource and returns a statement that binds type, status, runAt, createdAt,
 *   createdBy, payloadVersion, lane, priority, then the resource unless the expression was given, then
 *   correlationId, the parent's id or null and the reason of the hold or null (ADR 0054), and inserts one
 *   task per row of the query, whose columns are those payload columns in the given order.
 * @property findCycle binds id; returns all mapped cycle columns.
 * @property lockCycle binds id; locks the cycle row until the transaction ends, waiting for a lock another
 *   transaction holds, and returns all mapped cycle columns (ADR 0053).
 * @property lockPredecessor binds the id; returns all mapped cycle columns and keeps the row from being
 *   deleted until the transaction ends, without keeping a change of its other columns waiting (ADR 0057).
 * @property updateCycleStatus binds the new status, finishedAt or null, id, the expected statuses as an array;
 *   returns the status the row left under [MOVED_FROM], read from the row it locked (ADR 0032).
 * @property dueCycles binds the task types as a string array, then now; returns the id and the type column of
 *   the PLANNED cycles of those types that are due, ordered by id. A cycle whose mark is true is not due
 *   (ADR 0064). The statuses it compares with are
 *   literals in the statement, so that an index on the planned cycles can serve it (ADR 0057). A cycle
 *   is not due while a task of its predecessor is CANCELLED and still has a lock (ADR 0061).
 * @property lockDueCycle binds the id, then now; locks the cycle row until the transaction ends if the cycle
 *   is PLANNED and due by the same condition as [dueCycles], skipping a row another transaction holds, and
 *   returns all mapped cycle columns.
 * @property startPlannedCycle binds startedAt, then the id; moves a PLANNED cycle to ACTIVE.
 * @property replanCycle binds startsAt, startsAfter as the id type's Java object or null, startsAfterEnd, then
 *   the id; changes a cycle that is PLANNED.
 * @property pausePlannedCycle binds the mark as a boolean, the id, then the mark again; writes the mark of a
 *   cycle that is PLANNED and has the other value, a NULL counting as false, and increments the version. It
 *   waits for a transaction that holds a row that fits and reads the row again after it (ADR 0064).
 * @property holdLane binds now, the reason, lane, then the statuses to hold from as a string array.
 * @property releaseLane binds now (for the SCHEDULED or PENDING decision), the reason the tasks are held
 *   with, lane.
 * @property cancelLane binds now, null, lane, then the statuses to cancel as a string array.
 * @property countLane binds lane; returns the task status column and a count column named `count`.
 * @property lockFinishableCycles binds the cycle statuses a cycle may finish from as an array, then the task
 *   statuses that keep a cycle from finishing as an array; locks the rows of the cycles in those statuses
 *   that have no such task until the transaction ends, skipping rows another transaction holds, and returns
 *   their ids in the id column (ADR 0053).
 * @property finishCycles binds the FINISHED status, finishedAt, the ids [lockFinishableCycles] returned as an
 *   array of the cycle id's SQL type, then the task statuses that keep a cycle from finishing as an array.
 * @property lockExpiredCycles binds type, the FINISHED and CANCELLED cycle statuses, the instant before which a
 *   cycle counts as expired, the limit; locks the rows of such cycles that have no task left in their lane and
 *   that no PLANNED cycle names as its predecessor until the transaction ends, skipping rows another
 *   transaction holds, and returns their ids in the id column (ADR 0057).
 * @property deleteFinishedCycles binds the ids [lockExpiredCycles] returned as an array of the cycle id's SQL
 *   type; deletes those that still have no task in their lane and that no PLANNED cycle names, read after the
 *   locks were taken (ADR 0057).
 * @property callOffSuccessors binds the CANCELLED status, finishedAt, then the prefix of the creator; cancels
 *   the PLANNED cycles that are not paused, whose creator starts with the prefix, whose end asked of the
 *   predecessor is not ANY and whose predecessor is CANCELLED, skipping rows another transaction holds, and
 *   returns the id, the type and the creator column of each (ADR 0067).
 * @property newestCycle binds type, then createdBy; returns all mapped cycle columns of one cycle of that type
 *   and creator: one that has not ended before those that are FINISHED or CANCELLED, then the one created
 *   last, the larger id first among cycles of one creation time. Null for a
 *   dialect written before recurring cycles (ADR 0059).
 * @property latestCycleEnd binds type, then createdBy; returns, as [LATEST_END], the latest finish time of the
 *   cycles of that type and creator that are FINISHED or CANCELLED, null when there is none. Null for a
 *   dialect written before recurring cycles (ADR 0059).
 */
@Suppress("LongParameterList") // one parameter per statement, by design
public class CycleSql(
    public val insertCycle: String,
    public val insertCycleWithId: String,
    public val insertTasksFromQuery: (query: String, columns: List<PayloadColumn>, resourceSql: String?) -> String,
    public val findCycle: String,
    public val lockCycle: String,
    public val lockPredecessor: String,
    public val updateCycleStatus: String,
    public val dueCycles: String,
    public val lockDueCycle: String,
    public val startPlannedCycle: String,
    public val replanCycle: String,
    public val pausePlannedCycle: String,
    public val holdLane: String,
    public val releaseLane: String,
    public val cancelLane: String,
    public val countLane: String,
    public val lockFinishableCycles: String,
    public val finishCycles: String,
    public val lockExpiredCycles: String,
    public val deleteFinishedCycles: String,
    public val callOffSuccessors: String,
    public val newestCycle: String?,
    public val latestCycleEnd: String?,
) {
    /** The statements of a dialect written before recurring cycles (ADR 0059): no [newestCycle], [latestCycleEnd]. */
    public constructor(
        insertCycle: String,
        insertCycleWithId: String,
        insertTasksFromQuery: (query: String, columns: List<PayloadColumn>, resourceSql: String?) -> String,
        findCycle: String,
        lockCycle: String,
        lockPredecessor: String,
        updateCycleStatus: String,
        dueCycles: String,
        lockDueCycle: String,
        startPlannedCycle: String,
        replanCycle: String,
        pausePlannedCycle: String,
        holdLane: String,
        releaseLane: String,
        cancelLane: String,
        countLane: String,
        lockFinishableCycles: String,
        finishCycles: String,
        lockExpiredCycles: String,
        deleteFinishedCycles: String,
        callOffSuccessors: String,
    ) : this(
        insertCycle,
        insertCycleWithId,
        insertTasksFromQuery,
        findCycle,
        lockCycle,
        lockPredecessor,
        updateCycleStatus,
        dueCycles,
        lockDueCycle,
        startPlannedCycle,
        replanCycle,
        pausePlannedCycle,
        holdLane,
        releaseLane,
        cancelLane,
        countLane,
        lockFinishableCycles,
        finishCycles,
        lockExpiredCycles,
        deleteFinishedCycles,
        callOffSuccessors,
        null,
        null,
    )

    public companion object {
        /** The column alias [CycleSql.updateCycleStatus] returns the status the cycle left under. */
        public const val MOVED_FROM: String = "moved_from"

        /** The column alias [CycleSql.latestCycleEnd] returns the finish time under. */
        public const val LATEST_END: String = "latest_end"
    }
}
