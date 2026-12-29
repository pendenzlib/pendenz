package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.cycle.CycleQuery
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.store.CycleStore

/**
 * The statements behind [CycleStore], with `?` placeholders in the order
 * listed per statement. Task ids and cycle ids bind as the id type's Java
 * object; a lane binds as text.
 *
 * @property insertCycle binds type, status, description, createdAt, createdBy, startsAt, predecessorId as the id
 *   type's Java object or null, awaitedPredecessorEnd, startedAt, then whether the cycle is paused as a boolean;
 *   returns the id column.
 * @property insertCycleWithId binds id, then the same as [insertCycle].
 * @property insertTasksFromQuery takes the application's query, the payload columns of the task type and an
 *   optional SQL expression for the resource and returns a statement that binds type, status, runAt, createdAt,
 *   createdBy, payloadVersion, lane, priority, then the resource unless the expression was given, then
 *   correlationId, the parent's id or null and the reason of the hold or null (ADR 0054), and inserts one
 *   task per row of the query, whose columns are those payload columns in the given order.
 * @property findCycle binds id; returns all mapped cycle columns.
 * @property searchCycles takes the query and returns a statement that binds, for each filter the query sets, in
 *   this order: the types as a string array, the statuses as a string array, createdBy, the cursor's creation
 *   time and id; then the limit. Returns all mapped cycle columns, newest first: by creation time and then by
 *   id, both descending (ADR 0075).
 * @property lockCycle binds id; locks the cycle row until the transaction ends, waiting for a lock another
 *   transaction holds, and returns all mapped cycle columns (ADR 0053).
 * @property lockPredecessor binds the id; returns all mapped cycle columns and keeps the row from being
 *   deleted until the transaction ends, without keeping a change of its other columns waiting (ADR 0057).
 * @property updateCycleStatus binds the new status, finishedAt or null, id, the expected statuses as an array; returns,
 *   under [MOVED_FROM_ALIAS], the status the row had before, read from the row it locked (ADR 0032).
 * @property readDueCycles binds the task types as a string array, then now; returns the id and the type column of the
 *   PLANNED cycles of those types that are due, ordered by id. A cycle whose paused column is true is not due (ADR
 *   0064). The statuses it compares with are literals in the statement, so that an index on the planned cycles can
 *   serve it (ADR 0057). A cycle is not due while a task of its predecessor is CANCELLED and still has a lock (ADR
 *   0061).
 * @property lockDueCycle binds the id, then now; locks the cycle row until the transaction ends if the cycle
 *   is PLANNED and due by the same condition as [readDueCycles], skipping a row another transaction holds, and
 *   returns all mapped cycle columns.
 * @property startPlannedCycle binds startedAt, then the id; moves a PLANNED cycle to ACTIVE.
 * @property replanCycle binds startsAt, predecessorId as the id type's Java object or null, awaitedPredecessorEnd, then
 *   the id; changes a cycle that is PLANNED.
 * @property updatePausedMark binds the mark as a boolean, the id, then the mark again; writes the mark of a
 *   cycle that is PLANNED and has the other value, a NULL counting as false, and increments the version. It
 *   waits for a transaction that holds a row that fits and reads the row again after it (ADR 0064).
 * @property holdLane binds now, the reason, lane, then the statuses to hold from as a string array.
 * @property resumeLaneAfterPause binds now (for the SCHEDULED or PENDING decision), the reason the tasks are held
 *   with, lane.
 * @property cancelLane binds now, null as the reason, which leaves the status reason column as it is, lane, then the
 *   statuses to cancel as a string array.
 * @property countTasksByStatus binds lane; returns the task status column and a count column named `count`.
 * @property lockFinishableCycles binds the cycle statuses a cycle may finish from as an array, then the task statuses
 *   that keep a cycle from finishing as an array; locks, until the transaction ends, the rows of the cycles in those
 *   statuses that have no such task, skipping rows another transaction holds, and returns their ids in the id column
 *   (ADR 0053).
 * @property finishCycles binds the FINISHED status, finishedAt, the ids [lockFinishableCycles] returned as an
 *   array of the cycle id's SQL type, then the task statuses that keep a cycle from finishing as an array.
 * @property finishedCycles binds the FAILED task status, the ids [lockFinishableCycles] returned as an array
 *   of the cycle id's SQL type, then the FINISHED cycle status; returns, for those of the cycles that are
 *   FINISHED, the id column, the type column and under [FAILED_COUNT_ALIAS] the number of the cycle's tasks in the
 *   bound status. Run after [finishCycles] in its transaction, when that changed a row (ADR 0068).
 * @property lockExpiredCycles binds type, the FINISHED and CANCELLED cycle statuses, the instant before which a cycle
 *   counts as expired, the limit; locks, until the transaction ends, the rows of such cycles that have no task left in
 *   their lane and that no PLANNED cycle names as its predecessor, skipping rows another transaction holds, and returns
 *   their ids in the id column (ADR 0057).
 * @property deleteFinishedCycles binds the ids [lockExpiredCycles] returned as an array of the cycle id's SQL
 *   type; deletes those that still have no task in their lane and that no PLANNED cycle names, read after the
 *   locks were taken (ADR 0057).
 * @property callOffSuccessors binds the CANCELLED status, finishedAt, then the prefix of the creator; cancels the
 *   PLANNED cycles that are not paused, whose creator starts with the prefix, whose awaitedPredecessorEnd column is not
 *   ANY and whose predecessor is CANCELLED, skipping rows another transaction holds, and returns the id, the type and
 *   the creator column of each (ADR 0067).
 * @property findNewestCycle binds type, then createdBy; returns all mapped cycle columns of one cycle of that type and
 *   creator: open cycles sort before those that are FINISHED or CANCELLED, then the one created last, the larger id
 *   first among cycles of one creation time. Null for a dialect without recurring cycles (ADR 0059).
 * @property findLatestCycleEnd binds type, then createdBy; returns, as [LATEST_END_ALIAS], the latest finish time of
 *   the cycles of that type and creator that are FINISHED or CANCELLED, null when there is none. Null for a
 *   dialect without recurring cycles (ADR 0059).
 */
@Suppress("LongParameterList") // one parameter per statement, by design
public class CycleSql(
    public val insertCycle: String,
    public val insertCycleWithId: String,
    public val insertTasksFromQuery: (querySql: String, columns: List<PayloadColumn>, resourceSql: String?) -> String,
    public val findCycle: String,
    public val searchCycles: (query: CycleQuery) -> String,
    public val lockCycle: String,
    public val lockPredecessor: String,
    public val updateCycleStatus: String,
    public val readDueCycles: String,
    public val lockDueCycle: String,
    public val startPlannedCycle: String,
    public val replanCycle: String,
    public val updatePausedMark: String,
    public val holdLane: String,
    public val resumeLaneAfterPause: String,
    public val cancelLane: String,
    public val countTasksByStatus: String,
    public val lockFinishableCycles: String,
    public val finishCycles: String,
    public val finishedCycles: String,
    public val lockExpiredCycles: String,
    public val deleteFinishedCycles: String,
    public val callOffSuccessors: String,
    public val findNewestCycle: String?,
    public val findLatestCycleEnd: String?,
) {
    /** A builder that starts with these statements, for a dialect that replaces some of another one (ADR 0083). */
    public fun toBuilder(): Builder = Builder(this)

    /**
     * Replaces single statements of a [CycleSql]; built with [toBuilder].
     *
     * @param cycleSql what the builder starts from; a statement that is not set stays as it is.
     */
    @Suppress("TooManyFunctions") // one setter per statement, by design
    public class Builder internal constructor(
        cycleSql: CycleSql,
    ) {
        private var insertCycle: String = cycleSql.insertCycle
        private var insertCycleWithId: String = cycleSql.insertCycleWithId
        private var insertTasksFromQuery: (
            querySql: String,
            columns: List<PayloadColumn>,
            resourceSql: String?,
        ) -> String = cycleSql.insertTasksFromQuery
        private var findCycle: String = cycleSql.findCycle
        private var searchCycles: (query: CycleQuery) -> String = cycleSql.searchCycles
        private var lockCycle: String = cycleSql.lockCycle
        private var lockPredecessor: String = cycleSql.lockPredecessor
        private var updateCycleStatus: String = cycleSql.updateCycleStatus
        private var readDueCycles: String = cycleSql.readDueCycles
        private var lockDueCycle: String = cycleSql.lockDueCycle
        private var startPlannedCycle: String = cycleSql.startPlannedCycle
        private var replanCycle: String = cycleSql.replanCycle
        private var updatePausedMark: String = cycleSql.updatePausedMark
        private var holdLane: String = cycleSql.holdLane
        private var resumeLaneAfterPause: String = cycleSql.resumeLaneAfterPause
        private var cancelLane: String = cycleSql.cancelLane
        private var countTasksByStatus: String = cycleSql.countTasksByStatus
        private var lockFinishableCycles: String = cycleSql.lockFinishableCycles
        private var finishCycles: String = cycleSql.finishCycles
        private var finishedCycles: String = cycleSql.finishedCycles
        private var lockExpiredCycles: String = cycleSql.lockExpiredCycles
        private var deleteFinishedCycles: String = cycleSql.deleteFinishedCycles
        private var callOffSuccessors: String = cycleSql.callOffSuccessors
        private var findNewestCycle: String? = cycleSql.findNewestCycle
        private var findLatestCycleEnd: String? = cycleSql.findLatestCycleEnd

        public fun insertCycle(value: String): Builder = apply { insertCycle = value }

        public fun insertCycleWithId(value: String): Builder = apply { insertCycleWithId = value }

        public fun insertTasksFromQuery(
            value: (querySql: String, columns: List<PayloadColumn>, resourceSql: String?) -> String,
        ): Builder =
            apply {
                insertTasksFromQuery =
                    value
            }

        public fun findCycle(value: String): Builder = apply { findCycle = value }

        public fun searchCycles(value: (query: CycleQuery) -> String): Builder = apply { searchCycles = value }

        public fun lockCycle(value: String): Builder = apply { lockCycle = value }

        public fun lockPredecessor(value: String): Builder = apply { lockPredecessor = value }

        public fun updateCycleStatus(value: String): Builder = apply { updateCycleStatus = value }

        public fun readDueCycles(value: String): Builder = apply { readDueCycles = value }

        public fun lockDueCycle(value: String): Builder = apply { lockDueCycle = value }

        public fun startPlannedCycle(value: String): Builder = apply { startPlannedCycle = value }

        public fun replanCycle(value: String): Builder = apply { replanCycle = value }

        public fun updatePausedMark(value: String): Builder = apply { updatePausedMark = value }

        public fun holdLane(value: String): Builder = apply { holdLane = value }

        public fun resumeLaneAfterPause(value: String): Builder = apply { resumeLaneAfterPause = value }

        public fun cancelLane(value: String): Builder = apply { cancelLane = value }

        public fun countTasksByStatus(value: String): Builder = apply { countTasksByStatus = value }

        public fun lockFinishableCycles(value: String): Builder = apply { lockFinishableCycles = value }

        public fun finishCycles(value: String): Builder = apply { finishCycles = value }

        public fun finishedCycles(value: String): Builder = apply { finishedCycles = value }

        public fun lockExpiredCycles(value: String): Builder = apply { lockExpiredCycles = value }

        public fun deleteFinishedCycles(value: String): Builder = apply { deleteFinishedCycles = value }

        public fun callOffSuccessors(value: String): Builder = apply { callOffSuccessors = value }

        public fun findNewestCycle(value: String?): Builder = apply { findNewestCycle = value }

        public fun findLatestCycleEnd(value: String?): Builder = apply { findLatestCycleEnd = value }

        public fun build(): CycleSql =
            CycleSql(
                insertCycle = insertCycle,
                insertCycleWithId = insertCycleWithId,
                insertTasksFromQuery = insertTasksFromQuery,
                findCycle = findCycle,
                searchCycles = searchCycles,
                lockCycle = lockCycle,
                lockPredecessor = lockPredecessor,
                updateCycleStatus = updateCycleStatus,
                readDueCycles = readDueCycles,
                lockDueCycle = lockDueCycle,
                startPlannedCycle = startPlannedCycle,
                replanCycle = replanCycle,
                updatePausedMark = updatePausedMark,
                holdLane = holdLane,
                resumeLaneAfterPause = resumeLaneAfterPause,
                cancelLane = cancelLane,
                countTasksByStatus = countTasksByStatus,
                lockFinishableCycles = lockFinishableCycles,
                finishCycles = finishCycles,
                finishedCycles = finishedCycles,
                lockExpiredCycles = lockExpiredCycles,
                deleteFinishedCycles = deleteFinishedCycles,
                callOffSuccessors = callOffSuccessors,
                findNewestCycle = findNewestCycle,
                findLatestCycleEnd = findLatestCycleEnd,
            )
    }

    public companion object {
        /** The column alias [CycleSql.updateCycleStatus] returns the status the cycle left under. */
        public const val MOVED_FROM_ALIAS: String = "moved_from"

        /** The column alias [CycleSql.findLatestCycleEnd] returns the finish time under. */
        public const val LATEST_END_ALIAS: String = "latest_end"

        /** The column alias [CycleSql.finishedCycles] returns the number of failed tasks under. */
        public const val FAILED_COUNT_ALIAS: String = "failed"
    }
}
