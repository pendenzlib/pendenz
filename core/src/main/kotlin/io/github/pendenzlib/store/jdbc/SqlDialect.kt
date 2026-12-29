package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.ExecutionTimeoutTable
import io.github.pendenzlib.schema.PauseTable
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.TaskStore

/**
 * Produces the SQL that [JdbcTaskStore] runs. The store binds parameters in
 * the order [TaskSql] documents and reads columns by their mapped names;
 * everything database-specific lives here. See ADR 0008.
 */
public interface SqlDialect {
    /**
     * The statements for one mapping and the payload columns of all
     * registered task types. With a [limitTable], the claim statements skip
     * tasks whose resource is at its limit (ADR 0017); with a [blockTable],
     * tasks whose resource is blocked (ADR 0035).
     *
     * @param taskTable the task table with its column names.
     * @param payloadColumns the columns of all registered types; an insert binds them in this order.
     */
    public fun createTaskSql(
        taskTable: TaskTable<*>,
        payloadColumns: List<PayloadColumn>,
        limitTable: ResourceLimitTable?,
        blockTable: ResourceBlockTable? = null,
    ): TaskSql

    /**
     * The statements for the resource block table (ADR 0035).
     *
     * @param blockTable the table with its column names.
     */
    public fun createResourceBlockSql(blockTable: ResourceBlockTable): ResourceBlockSql

    /**
     * The statements for the resource limit table.
     *
     * @param taskTable the task table, which the claim lock belongs to.
     * @param limitTable the limit table with its column names.
     */
    public fun createResourceLimitSql(
        taskTable: TaskTable<*>,
        limitTable: ResourceLimitTable,
    ): ResourceLimitSql

    /**
     * The statements for the rate table and the start table (ADR 0040). The
     * default refuses: a dialect written before rates has none.
     *
     * @param rateTable how many starts a resource may have within a window.
     * @param startTable the table with the starts that are counted.
     */
    public fun createResourceRateSql(
        rateTable: ResourceRateTable,
        startTable: ResourceStartTable,
    ): ResourceRateSql =
        throw UnsupportedOperationException(
            "${this::class.simpleName} does not support rate limits; override createResourceRateSql in the dialect",
        )

    /**
     * The statements for the recurrence table of the cycles (ADR 0059). The
     * default refuses: a dialect written before recurring cycles has none.
     *
     * @param recurrenceTable the table with the rules.
     * @param cycleTable the cycles, searched for an open cycle of a recurrence.
     */
    public fun createCycleRecurrenceSql(
        recurrenceTable: CycleRecurrenceTable,
        cycleTable: CycleTable<*>,
    ): CycleRecurrenceSql =
        throw UnsupportedOperationException(
            "${this::class.simpleName} does not support recurring cycles; " +
                "override createCycleRecurrenceSql in the dialect",
        )

    /**
     * The statements for the execution timeout table (ADR 0060). The default
     * refuses: a dialect written before execution timeouts has none.
     *
     * @param timeoutTable the table with its column names.
     */
    public fun createExecutionTimeoutSql(timeoutTable: ExecutionTimeoutTable): ExecutionTimeoutSql =
        throw UnsupportedOperationException(
            "${this::class.simpleName} does not support execution timeouts; " +
                "override createExecutionTimeoutSql in the dialect",
        )

    /**
     * The statements for the pause table (ADR 0087). The default refuses: a dialect written before pauses has none.
     *
     * @param pauseTable the table with its column names.
     */
    public fun createPauseSql(pauseTable: PauseTable): PauseSql =
        throw UnsupportedOperationException(
            "${this::class.simpleName} does not support pauses; override createPauseSql in the dialect",
        )

    /** The statements for cycles over [taskTable], kept in [cycleTable]. See ADR 0016. */
    public fun createCycleSql(
        taskTable: TaskTable<*>,
        cycleTable: CycleTable<*>,
    ): CycleSql

    /**
     * The statement that returns the database's time of the call, not of the transaction's start, as one
     * column of one row; null, the default, for a dialect that gives none. A queue on such a dialect is not
     * compared with its database (ADR 0058).
     */
    public val databaseTimeSql: String?
        get() = null
}

/**
 * One statement per store operation, with `?` placeholders. The binding
 * order is part of the contract and is listed per statement. Status values
 * are bound as text, instants as `OffsetDateTime` in UTC, task ids as the
 * id type's Java object.
 *
 * @property insert binds type, status, runAt, createdAt, idempotencyKey, createdBy, payloadVersion, lane,
 *   priority, resource, parentId, correlationId, preview, the reason of the hold or null for the status
 *   reason column (ADR 0054, ADR 0056), then one value per payload column in the given order;
 *   returns the id, type and idempotencyKey columns, or no row when the key already exists for the type. The
 *   JDBC store runs it as a batch for [TaskStore.insertAll] and tells the rows apart by type and key (ADR 0046).
 * @property insertWithId binds id, then the same as [insert].
 * @property findIdByKey binds type and idempotencyKey; returns the id column.
 * @property lockDueIds binds the SCHEDULED status, now, the ids to leave out as an array of
 *   the id type, the limit; returns the id column, the earliest run time first, locked with
 *   `FOR UPDATE SKIP LOCKED` (ADR 0050).
 * @property promote binds the PENDING status, the ids as an array of the id type, the SCHEDULED
 *   status, now; moves the rows with these ids that are still due, clears their status reason column, which
 *   holds the reason of a deferral (ADR 0056), and skips rows another transaction holds (ADR 0050).
 * @property lockTasksWithExpiredLock binds the RUNNING status, now, the task types as a string array, the ids to
 *   leave out as an array of the id type, the limit; returns the same columns as [claim] plus lockedBy and lockedUntil,
 *   the payload columns as null and [PAYLOAD_LEFT_OUT_ALIAS] as true, since nobody needs them (ADR 0085); the
 *   longest expired first, locked with `FOR UPDATE SKIP LOCKED` (ADR 0050).
 * @property claim clears the status reason column, as the two statements for a lane do: a PENDING task has a
 *   reason while it waits behind the block it reported (ADR 0078). Binds the PENDING status, now, the task
 *   types as a string array, [the resource filter,] the
 *   limit, the RUNNING status, the worker id, the lock deadline; returns id, type, attempts, version, createdBy,
 *   payloadVersion, lane, priority, resource, parentId, correlationId, runAt, createdAt, every payload column and
 *   [PAYLOAD_LEFT_OUT_ALIAS]: true when the payload columns are null because of their size, false for a dialect that
 *   always returns them (ADR 0085). With
 *   a limit table or a block table, the resource filter is four string arrays: the full resources, the paused
 *   patterns, the other patterns and the blocked patterns of [io.github.pendenzlib.store.ResourceExclusion]
 *   (ADR 0029, ADR 0035); without either it binds nothing.
 * @property readDueGroups binds the PENDING status, now, the task types as a string array, [the resource filter];
 *   returns priority, type and lane, highest priority first.
 * @property countRunningPerResource binds the RUNNING status, the CANCELLED status, now; returns the resource column
 *   and the count of tasks whose handler may still run as [RUNNING_COUNT_ALIAS]: running ones, and cancelled ones whose
 *   lock is still alive (ADR 0031). One row per resource with such tasks.
 * @property claimFromLane binds the PENDING status, now, type, lane, priority, [the resource filter,] the limit,
 *   the RUNNING status, the worker id, the lock deadline; returns the same columns as [claim]. Lane and priority
 *   are equality conditions, so the claim index of ADR 0028 yields the rows in run time order.
 * @property claimWithoutLane binds the same as [claimFromLane] without the lane, for tasks whose lane is null.
 * @property extendLock binds the new lock deadline, id, version, the RUNNING status.
 * @property extendCancelledTaskLock binds the new lock deadline, id, the worker id, the CANCELLED status.
 * @property unlockCancelled binds id, the worker id, the CANCELLED status.
 * @property unlockExpiredCancelled binds the CANCELLED status, now.
 * @property finish binds the new status, the new runAt or null, which keeps the stored one, whether the error column
 *   keeps its text (true for a hand-over), the error or null, the status reason or null, finishedAt or null, the result
 *   JSON or null, the provenance JSON or null, id, expected version, the RUNNING status (ADR 0056).
 * @property defer binds the new status, SCHEDULED for a deferral and PENDING for a task that waits behind the
 *   block it reported (ADR 0078), the new runAt, the reason for the status reason column, the
 *   provenance JSON or null, id, expected version, the RUNNING status; leaves the error column and takes back
 *   the attempt the claim counted (ADR 0035, ADR 0056).
 * @property releaseClaim binds the PENDING status, id, expected version, the RUNNING status.
 * @property readPayload binds id, expected version, the RUNNING status; returns every payload column, or no row
 *   (ADR 0085).
 * @property find binds id; returns all mapped columns.
 * @property search takes the query and returns a statement that binds, for each filter the query sets, in this
 *   order: createdBy, the types as a string array, the statuses as a string array, correlationId, lane, parentId,
 *   the cursor's creation time and id; then the limit. Returns the same columns as [find], newest first: by
 *   creation time and then by id, both descending.
 * @property readBacklog binds now, then the statuses to count as a string array; returns type, status, the row count
 *   as [BACKLOG_COUNT_ALIAS] and the earliest run time not after now as [BACKLOG_OLDEST_DUE_ALIAS], one row
 *   per type and status.
 * @property move takes the target status and returns a statement that binds now, the reason or null, id, then the
 *   source statuses as a string array. It writes the status, the finish time, the lock, the status reason and the run
 *   time as [TaskStore.move] says and returns, under [MOVED_FROM_ALIAS], the status the row had before, read from the
 *   row it locked (ADR 0032). A CANCELLED row whose lock holder is set is not moved (ADR 0053).
 * @property resume binds the actor, now, null for the reason, which it does not use, id; releases an ON_HOLD task to
 *   PENDING, or to SCHEDULED when its run time lies ahead, clears the status reason column and writes the actor and now
 *   to the resumedBy and resumedAt columns (ADR 0054).
 * @property resumeLane binds the actor, now, the reason, the lane; does the same as [resume] for every ON_HOLD
 *   task of the lane whose status reason column equals the reason.
 * @property deleteFinished binds type, the finished statuses to remove as one array of text (all three, or one of them,
 *   ADR 0045 and ADR 0053), twice the instant before which a task counts as expired, once for the finish time and once
 *   for the creation time of rows without one, then the limit.
 * @property archiveFinished takes the archive table name and returns a statement that binds like
 *   [deleteFinished] and moves the rows into that table.
 * @property lockSchedule binds the schedule name; takes a lock on that schedule of this table that lasts
 *   until the transaction ends (ADR 0033).
 * @property replaceWaiting binds status, runAt, payloadVersion, lane, priority, resource, preview, the reason
 *   of the hold or null, one value per payload column in the given order, then type and idempotencyKey;
 *   replaces the row with that key when it is PENDING or SCHEDULED, writes the reason or null to the
 *   status reason column, leaves the error column, clears who resumed it, raises its version and returns the
 *   id column, or no row (ADR 0044, ADR 0056). Null for a dialect without it, which then fails an enqueue
 *   that asks for a replacement.
 * @property readFirstDueGroups binds the same as [readDueGroups], then the most groups to return; returns the same
 *   columns in the same order, all groups when there are no more than that, at a cost that follows the number of
 *   groups and not the number of due tasks (ADR 0076). Null for a dialect without it; the store then runs
 *   [readDueGroups] on every poll.
 * @property findClaimIndex binds nothing; returns the name of an index of the task table that
 *   [readFirstDueGroups] can use, or no row. A store asks once, before its first read of the due groups. Null
 *   has the same effect as for [readFirstDueGroups] (ADR 0076).
 */
@Suppress("LongParameterList") // one parameter per statement, by design
public class TaskSql
    @JvmOverloads
    constructor(
        public val insert: String,
        public val insertWithId: String,
        public val findIdByKey: String,
        public val lockDueIds: String,
        public val promote: String,
        public val lockTasksWithExpiredLock: String,
        public val claim: String,
        public val readDueGroups: String,
        public val countRunningPerResource: String,
        public val claimFromLane: String,
        public val claimWithoutLane: String,
        public val extendLock: String,
        public val extendCancelledTaskLock: String,
        public val unlockCancelled: String,
        public val unlockExpiredCancelled: String,
        public val finish: String,
        public val defer: String,
        public val releaseClaim: String,
        public val readPayload: String,
        public val find: String,
        public val search: (query: TaskQuery) -> String,
        public val readBacklog: String,
        public val move: (toStatus: TaskStatus) -> String,
        public val resume: String,
        public val resumeLane: String,
        public val deleteFinished: String,
        public val archiveFinished: (archiveTable: String) -> String,
        public val lockSchedule: String,
        public val replaceWaiting: String? = null,
        public val readFirstDueGroups: String? = null,
        public val findClaimIndex: String? = null,
    ) {
        /** A builder that starts with these statements, for a dialect that replaces some of another one (ADR 0083). */
        public fun toBuilder(): Builder = Builder(this)

        /**
         * Replaces single statements of a [TaskSql]; built with [toBuilder].
         *
         * @param taskSql what the builder starts from; a statement that is not set stays as it is.
         */
        @Suppress("TooManyFunctions") // one setter per statement, by design
        public class Builder internal constructor(
            taskSql: TaskSql,
        ) {
            private var insert: String = taskSql.insert
            private var insertWithId: String = taskSql.insertWithId
            private var findIdByKey: String = taskSql.findIdByKey
            private var lockDueIds: String = taskSql.lockDueIds
            private var promote: String = taskSql.promote
            private var lockTasksWithExpiredLock: String = taskSql.lockTasksWithExpiredLock
            private var claim: String = taskSql.claim
            private var readDueGroups: String = taskSql.readDueGroups
            private var countRunningPerResource: String = taskSql.countRunningPerResource
            private var claimFromLane: String = taskSql.claimFromLane
            private var claimWithoutLane: String = taskSql.claimWithoutLane
            private var extendLock: String = taskSql.extendLock
            private var extendCancelledTaskLock: String = taskSql.extendCancelledTaskLock
            private var unlockCancelled: String = taskSql.unlockCancelled
            private var unlockExpiredCancelled: String = taskSql.unlockExpiredCancelled
            private var finish: String = taskSql.finish
            private var defer: String = taskSql.defer
            private var releaseClaim: String = taskSql.releaseClaim
            private var readPayload: String = taskSql.readPayload
            private var find: String = taskSql.find
            private var search: (query: TaskQuery) -> String = taskSql.search
            private var readBacklog: String = taskSql.readBacklog
            private var move: (toStatus: TaskStatus) -> String = taskSql.move
            private var resume: String = taskSql.resume
            private var resumeLane: String = taskSql.resumeLane
            private var deleteFinished: String = taskSql.deleteFinished
            private var archiveFinished: (archiveTable: String) -> String = taskSql.archiveFinished
            private var lockSchedule: String = taskSql.lockSchedule
            private var replaceWaiting: String? = taskSql.replaceWaiting
            private var readFirstDueGroups: String? = taskSql.readFirstDueGroups
            private var findClaimIndex: String? = taskSql.findClaimIndex

            public fun insert(value: String): Builder = apply { insert = value }

            public fun insertWithId(value: String): Builder = apply { insertWithId = value }

            public fun findIdByKey(value: String): Builder = apply { findIdByKey = value }

            public fun lockDueIds(value: String): Builder = apply { lockDueIds = value }

            public fun promote(value: String): Builder = apply { promote = value }

            public fun lockTasksWithExpiredLock(value: String): Builder = apply { lockTasksWithExpiredLock = value }

            public fun claim(value: String): Builder = apply { claim = value }

            public fun readDueGroups(value: String): Builder = apply { readDueGroups = value }

            public fun countRunningPerResource(value: String): Builder = apply { countRunningPerResource = value }

            public fun claimFromLane(value: String): Builder = apply { claimFromLane = value }

            public fun claimWithoutLane(value: String): Builder = apply { claimWithoutLane = value }

            public fun extendLock(value: String): Builder = apply { extendLock = value }

            public fun extendCancelledTaskLock(value: String): Builder = apply { extendCancelledTaskLock = value }

            public fun unlockCancelled(value: String): Builder = apply { unlockCancelled = value }

            public fun unlockExpiredCancelled(value: String): Builder = apply { unlockExpiredCancelled = value }

            public fun finish(value: String): Builder = apply { finish = value }

            public fun defer(value: String): Builder = apply { defer = value }

            public fun releaseClaim(value: String): Builder = apply { releaseClaim = value }

            public fun readPayload(value: String): Builder = apply { readPayload = value }

            public fun find(value: String): Builder = apply { find = value }

            public fun search(value: (query: TaskQuery) -> String): Builder = apply { search = value }

            public fun readBacklog(value: String): Builder = apply { readBacklog = value }

            public fun move(value: (toStatus: TaskStatus) -> String): Builder = apply { move = value }

            public fun resume(value: String): Builder = apply { resume = value }

            public fun resumeLane(value: String): Builder = apply { resumeLane = value }

            public fun deleteFinished(value: String): Builder = apply { deleteFinished = value }

            public fun archiveFinished(value: (archiveTable: String) -> String): Builder =
                apply {
                    archiveFinished =
                        value
                }

            public fun lockSchedule(value: String): Builder = apply { lockSchedule = value }

            public fun replaceWaiting(value: String?): Builder = apply { replaceWaiting = value }

            public fun readFirstDueGroups(value: String?): Builder = apply { readFirstDueGroups = value }

            public fun findClaimIndex(value: String?): Builder = apply { findClaimIndex = value }

            public fun build(): TaskSql =
                TaskSql(
                    insert = insert,
                    insertWithId = insertWithId,
                    findIdByKey = findIdByKey,
                    lockDueIds = lockDueIds,
                    promote = promote,
                    lockTasksWithExpiredLock = lockTasksWithExpiredLock,
                    claim = claim,
                    readDueGroups = readDueGroups,
                    countRunningPerResource = countRunningPerResource,
                    claimFromLane = claimFromLane,
                    claimWithoutLane = claimWithoutLane,
                    extendLock = extendLock,
                    extendCancelledTaskLock = extendCancelledTaskLock,
                    unlockCancelled = unlockCancelled,
                    unlockExpiredCancelled = unlockExpiredCancelled,
                    finish = finish,
                    defer = defer,
                    releaseClaim = releaseClaim,
                    readPayload = readPayload,
                    find = find,
                    search = search,
                    readBacklog = readBacklog,
                    move = move,
                    resume = resume,
                    resumeLane = resumeLane,
                    deleteFinished = deleteFinished,
                    archiveFinished = archiveFinished,
                    lockSchedule = lockSchedule,
                    replaceWaiting = replaceWaiting,
                    readFirstDueGroups = readFirstDueGroups,
                    findClaimIndex = findClaimIndex,
                )
        }

        public companion object {
            /** The column alias [TaskSql.countRunningPerResource] returns the count under. */
            public const val RUNNING_COUNT_ALIAS: String = "running_count"

            /** The column alias [TaskSql.readBacklog] returns the row count under. */
            public const val BACKLOG_COUNT_ALIAS: String = "backlog_count"

            /** The column alias [TaskSql.readBacklog] returns the earliest due run time under. */
            public const val BACKLOG_OLDEST_DUE_ALIAS: String = "backlog_oldest_due"

            /** The column alias [TaskSql.move] returns the status the row left under. */
            public const val MOVED_FROM_ALIAS: String = "moved_from"

            /** The column alias [TaskSql.claim] returns under whether it left the payload out. */
            public const val PAYLOAD_LEFT_OUT_ALIAS: String = "payload_left_out"
        }
    }
