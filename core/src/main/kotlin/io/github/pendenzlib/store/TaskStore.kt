package io.github.pendenzlib.store

import io.github.pendenzlib.Backlog
import io.github.pendenzlib.FINISHED_STATUSES
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskRecord
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.connection.TransactionTimeLimit
import java.sql.Connection
import java.time.Instant

/**
 * Everything Pendenz does to the task table, as plain operations inside a
 * [StoreTransaction] the store defines.
 *
 * This is the seam for other databases and for in-memory testing (ADR 0006).
 *
 * An operation that is given a transaction runs in it and does not end it: whoever opened it commits it or rolls it
 * back. [runInTransaction] and [runInReadTransaction] open one.
 *
 * @param ID the id type of the table, see [io.github.pendenzlib.schema.IdType].
 */
@Suppress("TooManyFunctions") // one function per thing the queue does to the table; splitting would hide that
public interface TaskStore<ID : Any> {
    /** The cycle operations, or null when this store is not set up for cycles (ADR 0016). */
    public val cycles: CycleStore<ID>?
        get() = null

    /** The execution timeout table, or null when execution timeouts are not enabled (ADR 0060). */
    public val executionTimeouts: ExecutionTimeoutStore?
        get() = null

    /** The pause table, or null when pauses are not enabled (ADR 0087). */
    public val pauses: PauseStore?
        get() = null

    /** The recurrence table of the cycles, or null when recurring cycles are not enabled (ADR 0059). */
    public val cycleRecurrences: CycleRecurrenceStore?
        get() = null

    /** The resource limit operations, or null when limits are not enabled (ADR 0017). */
    public val resourceLimits: ResourceLimitStore?
        get() = null

    /** The resource rate operations, or null when rates are not enabled (ADR 0040). */
    public val resourceRates: ResourceRateStore?
        get() = null

    /** The resource block operations, or null when blocks are not enabled (ADR 0035). */
    public val resourceBlocks: ResourceBlockStore?
        get() = null

    /**
     * Runs [block] inside a transaction this store manages and returns its result. A worker limits how long its
     * own transactions wait and says so with a [TransactionTimeLimit] in the coroutine context; a store that opens
     * its transactions through a `ConnectionProvider` or another store has nothing to do for it.
     */
    public suspend fun <T> runInTransaction(block: (StoreTransaction) -> T): T

    /**
     * Like [runInTransaction] for a [block] that only reads; see
     * [io.github.pendenzlib.connection.ConnectionProvider].
     */
    public suspend fun <T> runInReadTransaction(block: (StoreTransaction) -> T): T = runInTransaction(block)

    /**
     * Runs [action] once the transaction that [runInTransaction] has just
     * returned from is committed, and never when it rolls back. Called
     * right after [runInTransaction] returns, on the same thread. The default
     * runs it at once, which is right for every store whose [runInTransaction]
     * commits before it returns; a store that may join a transaction it
     * does not commit defers it to that commit (ADR 0032).
     */
    public fun runAfterCommit(action: () -> Unit) {
        action()
    }

    /**
     * Wraps a JDBC connection the caller owns. The caller commits or rolls
     * back; the store never does. A store without a database ignores it.
     *
     * @param connection the caller's connection, whose transaction the operations then join.
     */
    public fun wrapConnection(connection: Connection): StoreTransaction

    /**
     * The database's time at this call, or null, the default, for a store that has none to give: the
     * in-memory store, or a store written before this function. A worker compares it with the clock of its
     * queue (ADR 0058).
     */
    public fun readDatabaseTime(transaction: StoreTransaction): Instant? = null

    /**
     * The isolation level of [transaction], one of the constants of [Connection], or null, the default, for a
     * store that has none to name: the in-memory store, or a store written before this function. A worker reads
     * it once at its start and warns when it is not the `READ COMMITTED` the queue is written for (ADR 0080).
     */
    public fun readIsolationLevel(transaction: StoreTransaction): Int? = null

    /**
     * Inserts a task and returns its id, generated unless [NewTask.id] was given. With an idempotency key that already
     * exists for the type, nothing is inserted and the existing task's id is returned, marked as not new; a waiting
     * task takes the new payload, status, run time, lane, priority, resource, preview and status reason when
     * [NewTask.isReplacingWaiting] asks for it, and keeps its creator, creation time, parent and correlation id (ADR
     * 0009, ADR 0044).
     *
     * @param task the row to insert, checked by the queue before.
     */
    public fun insert(
        transaction: StoreTransaction,
        task: NewTask<ID>,
    ): InsertedTask<ID>

    /**
     * Inserts [tasks] in order and returns what [insert] would have
     * returned for each, in the same order: the result of calling [insert]
     * for every task in turn within [transaction]. A store may batch the writes. The
     * default calls [insert] for each task. See ADR 0046.
     */
    public fun insertAll(
        transaction: StoreTransaction,
        tasks: List<NewTask<ID>>,
    ): List<InsertedTask<ID>> = tasks.map { insert(transaction, it) }

    /**
     * Takes a lock on the schedule [name] of this table that lasts until the
     * transaction ends, so that two instances cannot both find no open
     * occurrence and insert one (ADR 0033). The default does nothing: the
     * idempotency key of an occurrence still keeps a fire time to one row.
     */
    public fun lockSchedule(
        transaction: StoreTransaction,
        name: String,
    ) {
    }

    /**
     * The ids of up to [limit] due [TaskStatus.SCHEDULED] tasks, the longest
     * due first, without the ids in [excludedIds]. The rows stay locked for this transaction and are
     * skipped by every other one, but are not changed: [promote] moves
     * them (ADR 0050).
     *
     * @param now a task is due when its run time is not after it.
     */
    public fun lockDueIds(
        transaction: StoreTransaction,
        now: Instant,
        limit: Int,
        excludedIds: Collection<ID>,
    ): List<ID>

    /**
     * Moves the tasks with these [ids] to [TaskStatus.PENDING], as far as
     * they are still [TaskStatus.SCHEDULED] and due at [now]. A row another transaction holds is skipped, not
     * waited for. Returns how many rows changed. The worker calls it after
     * [lockDueIds] in the poll, and alone when it looks for the rows a failed
     * promotion is due to (ADR 0050).
     */
    public fun promote(
        transaction: StoreTransaction,
        ids: Collection<ID>,
        now: Instant,
    ): Int

    /**
     * Up to [limit] [TaskStatus.RUNNING] tasks of the given [taskTypes] whose lock expired before [now] (ADR 0027), the
     * longest expired first, without the ids in [excludedIds]: those the worker could not record and has set aside (ADR
     * 0049, ADR 0050). The rows stay locked for this transaction and are skipped by every other one, but are not
     * changed: the worker records each as a failed attempt through [finish] (ADR 0026). It does not use their payload,
     * and the store may leave that out ([ClaimedTask.isPayloadLeftOut]).
     */
    public fun lockTasksWithExpiredLock(
        transaction: StoreTransaction,
        taskTypes: Collection<String>,
        now: Instant,
        limit: Int,
        excludedIds: Collection<ID>,
    ): List<ExpiredLock<ID>>

    /**
     * The `(priority, type, lane)` groups that have due pending tasks of
     * the given types, highest priority first, leaving out tasks whose
     * resource [request] excludes. See ADR 0015 and ADR 0029.
     *
     * @param taskTypes the names of the types the worker may claim.
     */
    public fun readDueGroups(
        transaction: StoreTransaction,
        taskTypes: Collection<String>,
        request: StoreClaimRequest,
    ): List<ClaimGroup>

    /**
     * Claims up to [limit] due pending tasks of one [group], oldest first, on [request]; tasks due at the same
     * instant come in no promised order. The store does not
     * count what it claims against resource limits; with limits, the caller claims one task per call and
     * excludes what became full (ADR 0029). A large payload may be left out as in [claim].
     */
    public fun claimFromGroup(
        transaction: StoreTransaction,
        group: ClaimGroup,
        limit: Int,
        request: StoreClaimRequest,
    ): List<ClaimedTask<ID>>

    /**
     * Claims up to [limit] due pending tasks of the given types, highest priority and oldest first, whatever
     * their lane, on [request]; tasks due at the same instant come in no promised order. Every claim clears
     * the status reason, which a task has while it waits behind the block it reported (ADR 0078). The store may
     * leave out a large payload and says so with [ClaimedTask.isPayloadLeftOut]; the worker then calls [readPayload].
     *
     * @param taskTypes the names of the types the worker may claim.
     */
    public fun claim(
        transaction: StoreTransaction,
        taskTypes: Collection<String>,
        limit: Int,
        request: StoreClaimRequest,
    ): List<ClaimedTask<ID>>

    /**
     * How many tasks run per resource, for resources with at least one (ADR 0029): running tasks,
     * and cancelled ones whose lock is alive at [now], since their handler has not returned (ADR 0031).
     */
    public fun countRunningPerResource(
        transaction: StoreTransaction,
        now: Instant,
    ): Map<String, Int>

    /**
     * Moves the lock of a running task on to [lockedUntil], if [expectedVersion] still matches.
     * Returns false if the row moved on without us.
     *
     * @param id the running task.
     */
    public fun extendLock(
        transaction: StoreTransaction,
        id: ID,
        expectedVersion: Long,
        lockedUntil: Instant,
    ): Boolean

    /**
     * Moves the lock of a task that was cancelled while [workerId] ran it
     * on to [lockedUntil], so its resource slot stays taken while the
     * handler has not returned (ADR 0031). Returns false when the row is no
     * such task any more.
     *
     * @param id the cancelled task.
     */
    public fun extendCancelledTaskLock(
        transaction: StoreTransaction,
        id: ID,
        workerId: String,
        lockedUntil: Instant,
    ): Boolean

    /**
     * Clears the lock [workerId] kept on a cancelled task, once its handler has returned (ADR 0031).
     *
     * @param id the cancelled task.
     */
    public fun unlockCancelled(
        transaction: StoreTransaction,
        id: ID,
        workerId: String,
    ): Boolean

    /** Clears the locks of cancelled tasks that expired before [now], left by workers that died; returns how many. */
    public fun unlockExpiredCancelled(
        transaction: StoreTransaction,
        now: Instant,
    ): Int

    /**
     * Finishes a claimed task at [now]. Only succeeds if [expectedVersion]
     * still matches, so a concurrent SQL intervention wins and the outcome
     * is dropped. The worker inserts the handler's follow-ups in the same
     * transaction when the outcome applied (ADR 0019).
     *
     * Every outcome releases the lock and stores its provenance. `Succeeded`
     * and `Rejected` store their result, clear the error and set the
     * finish time; `Retry` sets the new run time and the error and clears
     * result and finish time; `Failed` sets the error and the finish time and
     * clears the result. `Deferred` sets the new run time, keeps the error,
     * clears result and finish time and takes back the attempt the claim
     * counted; `Blocked` does the same with the status `PENDING` and [now] as
     * the run time (ADR 0078); `HandedOver` moves the task to `ON_HOLD`,
     * keeps the error and clears result and finish time (ADR 0035, ADR 0054).
     *
     * `Rejected`, `Deferred`, `Blocked` and `HandedOver` write their reason to
     * the status reason column; every other outcome clears it (ADR 0056).
     *
     * @param id the claimed task.
     * @param outcome how the run ended; it decides the status and the columns that are written.
     */
    public fun finish(
        transaction: StoreTransaction,
        id: ID,
        expectedVersion: Long,
        outcome: TaskRunOutcome,
        now: Instant,
    ): Boolean

    /**
     * Gives a claimed task back as [TaskStatus.PENDING] without an outcome,
     * because the worker is stopping. Same version check as [finish].
     *
     * @param id the claimed task.
     * @param expectedVersion the version the claim returned; a row with another one is left alone.
     */
    public fun releaseClaim(
        transaction: StoreTransaction,
        id: ID,
        expectedVersion: Long,
    ): Boolean

    /**
     * The payload columns of a task this worker claimed, by column name; null when the row is no longer `RUNNING`
     * with [expectedVersion]. The worker asks for a task whose claim left the payload out, see
     * [ClaimedTask.isPayloadLeftOut]; a store that returns every payload with the claim is not asked.
     *
     * @param id the claimed task.
     */
    public fun readPayload(
        transaction: StoreTransaction,
        id: ID,
        expectedVersion: Long,
    ): Map<String, Any?>?

    /**
     * Reads one task, mainly for operations and tests.
     *
     * @param id the task to read; the result is null when there is none with this id.
     */
    public fun find(
        transaction: StoreTransaction,
        id: ID,
    ): TaskRecord<ID>?

    /** The tasks matching [query], newest first by creation time, at most [TaskQuery.limit]. */
    public fun search(
        transaction: StoreTransaction,
        query: TaskQuery,
    ): List<TaskRecord<ID>>

    /**
     * One [Backlog] per task type that has rows in a status that is not finished, sorted by type; a task is due when
     * its run time is not after [now].
     */
    public fun readBacklog(
        transaction: StoreTransaction,
        now: Instant,
    ): List<Backlog>

    /**
     * An operator's move: from one of [fromStatuses] to [toStatus], clearing the lock unless [toStatus] is CANCELLED (a
     * running handler holds its slot until it returns, ADR 0031), setting the finish time for a finished [toStatus] and
     * clearing it otherwise, and writing the status reason column: [reason], null included, for a move to ON_HOLD;
     * [reason] for one to CANCELLED, which leaves the column as it is when [reason] is null; null for every other. The
     * error column is left as it is (ADR 0056). A move to PENDING runs the task now: a run time after [now] becomes
     * [now]. A CANCELLED row that still has its lock is not moved: its handler has not returned (ADR 0053). Returns the
     * status the row left, read from the row it changed, or null when no row changed. See ADR 0018, ADR 0031 and ADR
     * 0032.
     *
     * @param id the task to move.
     */
    @Suppress("LongParameterList") // one parameter per aspect of the move, by design
    public fun move(
        transaction: StoreTransaction,
        id: ID,
        fromStatuses: Collection<TaskStatus>,
        toStatus: TaskStatus,
        reason: String?,
        now: Instant,
    ): TaskStatus?

    /**
     * Resumes an ON_HOLD task: records [actor] and [now] as who resumed it
     * and when, clears the status reason column, and moves the task
     * to PENDING, or to SCHEDULED when its run time is still ahead.
     * Returns whether the row changed. See ADR 0054.
     *
     * @param id the task to resume.
     */
    public fun resume(
        transaction: StoreTransaction,
        id: ID,
        actor: String,
        now: Instant,
    ): Boolean

    /**
     * Resumes every ON_HOLD task in [lane] that is held with exactly
     * [reason], of whatever type, as [resume] does one; returns how many.
     *
     * @param actor who resumes the tasks, written to each of them.
     * @param now the time of the resume, written to each of them; a task whose run time is after it is SCHEDULED.
     */
    public fun resumeLane(
        transaction: StoreTransaction,
        lane: String,
        reason: String,
        actor: String,
        now: Instant,
    ): Int

    /**
     * Deletes up to [limit] final tasks of [taskType] that finished before
     * [finishedBefore], counting from creation when they have no finish
     * time. Returns how many rows went.
     */
    public fun deleteFinished(
        transaction: StoreTransaction,
        taskType: String,
        finishedBefore: Instant,
        limit: Int,
    ): Int

    /**
     * Like [deleteFinished], but moves the rows to [archiveTable] instead.
     *
     * @param taskType the name of the type whose tasks are moved.
     * @param finishedBefore only tasks that finished before this time; one without a finish time counts by its
     *   creation time.
     * @param limit how many rows are moved at most.
     */
    public fun archiveFinished(
        transaction: StoreTransaction,
        taskType: String,
        finishedBefore: Instant,
        limit: Int,
        archiveTable: String,
    ): Int

    /**
     * Like [deleteFinished], for the finished [statuses] only: SUCCEEDED, FAILED, CANCELLED or several of
     * them (ADR 0045, ADR 0053). The default handles all three through [deleteFinished] and refuses fewer.
     *
     * @param taskType the name of the type whose tasks are deleted.
     * @param finishedBefore only tasks that finished before this time; one without a finish time counts by its
     *   creation time.
     * @param limit how many rows are deleted at most.
     */
    public fun deleteFinished(
        transaction: StoreTransaction,
        taskType: String,
        statuses: Set<TaskStatus>,
        finishedBefore: Instant,
        limit: Int,
    ): Int {
        requireAllFinished(statuses)
        return deleteFinished(transaction, taskType, finishedBefore, limit)
    }

    /**
     * Like [archiveFinished], for the finished [statuses] only (ADR 0045, ADR 0053). The default handles all
     * three through [archiveFinished] and refuses fewer.
     *
     * @param taskType the name of the type whose tasks are moved.
     * @param finishedBefore only tasks that finished before this time; one without a finish time counts by its
     *   creation time.
     * @param limit how many rows are moved at most.
     * @param archiveTable the table the rows are moved to.
     */
    public fun archiveFinished(
        transaction: StoreTransaction,
        taskType: String,
        statuses: Set<TaskStatus>,
        finishedBefore: Instant,
        limit: Int,
        archiveTable: String,
    ): Int {
        requireAllFinished(statuses)
        return archiveFinished(transaction, taskType, finishedBefore, limit, archiveTable)
    }

    private fun requireAllFinished(statuses: Set<TaskStatus>) {
        if (statuses != FINISHED_STATUSES) {
            throw UnsupportedOperationException(
                "${this::class.simpleName} removes SUCCEEDED, FAILED and CANCELLED rows only together; " +
                    "Retention.byStatus needs a store that overrides the overloads with statuses",
            )
        }
    }
}

/**
 * A unit of work in one [TaskStore]. Each store implements its own and
 * accepts no other; the handle carries no operations of its own.
 */
public interface StoreTransaction

/**
 * What [TaskStore.insert] did.
 *
 * @property id the task's id, of the new row or of the one that holds the idempotency key.
 * @property isNew false when a task with the same idempotency key existed and no row was inserted.
 * @property isReplacement true when that existing task was waiting and took the new values, because
 *   [NewTask.isReplacingWaiting] asked for it (ADR 0044).
 */
public class InsertedTask<ID : Any>
    @JvmOverloads
    constructor(
        public val id: ID,
        public val isNew: Boolean,
        public val isReplacement: Boolean = false,
    )

/**
 * A task about to be inserted.
 *
 * @property id the id the caller chose, or null to let the id type generate one.
 * @property type the name of the task type.
 * @property payload column values, see [io.github.pendenzlib.payload.PayloadMapping].
 * @property runAt the time before which the task does not run.
 * @property status PENDING when it may run at once, SCHEDULED when [runAt] is ahead, ON_HOLD when a rule holds it.
 * @property createdAt the queue's clock at the time of enqueuing.
 * @property idempotencyKey the caller's key, unique per type, or null.
 * @property createdBy who or what enqueued the task, or null.
 * @property payloadVersion the schema version of [payload].
 * @property lane the fairness group within the type, or null for a task of no group. See ADR 0015.
 * @property priority higher runs first; 0 by default.
 * @property resource what the task runs against, or null. See ADR 0017.
 * @property parentId the task whose handler enqueued this one, or null. See ADR 0019.
 * @property correlationId the chain this task belongs to, or null.
 * @property preview what running the task would do, computed by the type at enqueue, or null. See ADR 0020.
 * @property isReplacingWaiting when [idempotencyKey] is taken: replace the existing row if it is PENDING or
 *   SCHEDULED, instead of leaving it. See ADR 0044.
 * @property statusReason why the task is held, written to the status reason column; set exactly when
 *   [status] is ON_HOLD. See ADR 0054 and ADR 0056.
 */
@Suppress("LongParameterList") // one parameter per concept the caller may set, by design
public class NewTask<ID : Any>(
    public val id: ID?,
    public val type: String,
    public val payload: Map<String, Any?>,
    public val runAt: Instant,
    public val status: TaskStatus,
    public val createdAt: Instant,
    public val idempotencyKey: String? = null,
    public val createdBy: String? = null,
    public val payloadVersion: Int = 1,
    public val lane: String? = null,
    public val priority: Int = 0,
    public val resource: String? = null,
    public val parentId: ID? = null,
    public val correlationId: String? = null,
    public val preview: String? = null,
    public val isReplacingWaiting: Boolean = false,
    public val statusReason: String? = null,
) {
    init {
        require((status == TaskStatus.ON_HOLD) == (statusReason != null)) {
            "a task is inserted ON_HOLD with a reason, and with a reason only ON_HOLD"
        }
    }
}

/**
 * Who claims, when, and which resources are off limits.
 *
 * @property workerId who claims.
 * @property now the worker's clock; tasks due at or before it may be claimed.
 * @property lockedUntil the deadline written into each claimed row (ADR 0027).
 * @property resourceExclusion the resources to leave alone (ADR 0029).
 */
public class StoreClaimRequest
    @JvmOverloads
    constructor(
        public val workerId: String,
        public val now: Instant,
        public val lockedUntil: Instant,
        public val resourceExclusion: ResourceExclusion = ResourceExclusion.NONE,
    )

/**
 * The resources a claim leaves alone: those at their limit, those a
 * limit of zero pauses, unless a longer pattern with a limit above zero
 * matches them too (the longest match wins, ADR 0017), and those a block
 * holds (ADR 0035), whatever else matches.
 *
 * @property fullResources resource values whose running tasks reached their limit, and those an exact block names.
 * @property pausedPatterns `LIKE` patterns of limit rows with a limit of zero.
 * @property otherPatterns `LIKE` patterns of the remaining limit rows, which may override a shorter paused one.
 * @property blockedPatterns `LIKE` patterns of active blocks; no other pattern overrides them.
 */
public class ResourceExclusion
    @JvmOverloads
    constructor(
        public val fullResources: Set<String>,
        public val pausedPatterns: List<String>,
        public val otherPatterns: List<String>,
        public val blockedPatterns: List<String> = emptyList(),
    ) {
        public companion object {
            /** Leaves no resource alone, for stores without limits or blocks. */
            @JvmField
            public val NONE: ResourceExclusion = ResourceExclusion(emptySet(), emptyList(), emptyList())
        }
    }

/**
 * A group of due tasks the claim treats as one lane: same priority, type and lane.
 *
 * @property priority the priority of every task in the group; higher is claimed first.
 * @property taskType the name of their type.
 * @property lane their lane, or null for the tasks without one.
 */
public class ClaimGroup(
    public val priority: Int,
    public val taskType: String,
    public val lane: String?,
) {
    override fun equals(other: Any?): Boolean =
        other is ClaimGroup && other.priority == priority && other.taskType == taskType && other.lane == lane

    override fun hashCode(): Int = (priority * 31 + taskType.hashCode()) * 31 + lane.hashCode()

    override fun toString(): String = "ClaimGroup(priority=$priority, taskType=$taskType, lane=$lane)"
}

/**
 * A task a worker has just claimed.
 *
 * @property id the task's id, with which the outcome is written.
 * @property type the name of the task type, which finds the handler.
 * @property payload the column values, see [io.github.pendenzlib.payload.PayloadMapping]; empty when
 *   [isPayloadLeftOut].
 * @property attempt the number of this attempt, 1 for the first; the claim has counted it.
 * @property version the version of the row after the claim; a write with it fails once somebody else has changed the
 *   row.
 * @property createdBy who or what enqueued the task, or null.
 * @property payloadVersion the schema version the payload was written with.
 * @property lane the fairness group within the type, or null for none.
 * @property priority higher runs first.
 * @property resource what the task runs against, or null for none; its running tasks count against the limit whose name
 *   or pattern matches it, of several the longest.
 * @property parentId the task whose handler enqueued this one, or null.
 * @property correlationId the chain this task belongs to, or null.
 * @property runAt the run time the task was due at, as it stood before the claim.
 * @property claimedAt the `now` the claim was made with; in an [ExpiredLock], the `now` the lock was found expired
 *   with.
 * @property createdAt when the task was enqueued.
 * @property isPayloadLeftOut whether the store left out the payload: because of its size, or in a row of
 *   [TaskStore.lockTasksWithExpiredLock], whose payload is not used. After a claim the worker reads it with
 *   [TaskStore.readPayload] before it calls the handler. False for a store that returns every payload. See ADR 0085.
 */
@Suppress("LongParameterList") // one parameter per column the handler may need, by design
public class ClaimedTask<ID : Any>(
    public val id: ID,
    public val type: String,
    public val payload: Map<String, Any?>,
    public val attempt: Int,
    public val version: Long,
    public val createdBy: String?,
    public val payloadVersion: Int,
    public val lane: String?,
    public val priority: Int,
    public val resource: String?,
    public val parentId: ID?,
    public val correlationId: String?,
    public val runAt: Instant,
    public val claimedAt: Instant,
    public val createdAt: Instant,
    public val isPayloadLeftOut: Boolean,
)

/**
 * A running task whose lock expired: its worker stopped confirming the lock (ADR 0026).
 *
 * @property task the row as a claim returns it, with or without its payload;
 *   its `claimedAt` is the `now` the expiry was found with.
 * @property lockedBy the worker that held the lock, null when the row named none.
 * @property lockedUntil the deadline that passed.
 */
public class ExpiredLock<ID : Any>(
    public val task: ClaimedTask<ID>,
    public val lockedBy: String?,
    public val lockedUntil: Instant,
)

/**
 * How a claimed task ended. Every outcome carries the provenance the handler attached, names and values that say what
 * produced the result, such as a model and its version; empty when it attached none, when the lock expired, or when the
 * database refused it (ADR 0020).
 */
public sealed interface TaskRunOutcome {
    public val provenance: Map<String, String>

    /**
     * The handler returned and the result, if any, was accepted.
     *
     * @property result the encoded result for the result column; null when the handler returned none.
     */
    public class Succeeded
        @JvmOverloads
        constructor(
            public val result: String? = null,
            override val provenance: Map<String, String> = emptyMap(),
        ) : TaskRunOutcome

    /**
     * The handler returned, but the validator refused the result: FAILED with [reason] in the status reason
     * column and no error (ADR 0056).
     *
     * @property result the encoded result that was refused, stored for people; null when there is none.
     * @property reason what the validator said.
     */
    public class Rejected
        @JvmOverloads
        constructor(
            public val result: String?,
            public val reason: String,
            override val provenance: Map<String, String> = emptyMap(),
        ) : TaskRunOutcome

    /**
     * The attempt failed, for example because the handler threw or the lock expired, and the retry policy wants another
     * one at [runAt].
     *
     * @property runAt when the task is due again.
     * @property error the text for the error column.
     */
    public class Retry
        @JvmOverloads
        constructor(
            public val runAt: Instant,
            public val error: String,
            override val provenance: Map<String, String> = emptyMap(),
        ) : TaskRunOutcome

    /**
     * The handler reported that the task cannot run before [runAt] (ADR 0035): like [Retry], but the attempt
     * the claim counted is taken back. [reason] goes into the status reason column as given; the error column
     * keeps what an earlier attempt left (ADR 0056).
     *
     * @property runAt when the task is due again.
     * @property reason why it cannot run before.
     */
    public class Deferred
        @JvmOverloads
        constructor(
            public val runAt: Instant,
            public val reason: String,
            override val provenance: Map<String, String> = emptyMap(),
        ) : TaskRunOutcome

    /**
     * The handler reported the task's own resource as unavailable, and the same transaction blocks that
     * resource (ADR 0078): the task is PENDING and waits behind the block. Its run time is the `now` of
     * [TaskStore.finish], so it stands behind what was due before, and the attempt the claim counted is taken
     * back. [reason] goes into the status reason column, which the next claim clears; the error column keeps
     * what an earlier attempt left.
     *
     * @property reason why the resource is unavailable.
     */
    public class Blocked
        @JvmOverloads
        constructor(
            public val reason: String,
            override val provenance: Map<String, String> = emptyMap(),
        ) : TaskRunOutcome

    /**
     * The handler handed the task over to an operator: ON_HOLD with [reason] (ADR 0035, ADR 0054).
     *
     * @property reason what the operator is told.
     */
    public class HandedOver
        @JvmOverloads
        constructor(
            public val reason: String,
            override val provenance: Map<String, String> = emptyMap(),
        ) : TaskRunOutcome

    /**
     * The attempt failed, for example because the handler threw or the lock expired, and the retry policy gave up, or
     * the failure is not one to retry.
     *
     * @property error the text for the error column.
     */
    public class Failed
        @JvmOverloads
        constructor(
            public val error: String,
            override val provenance: Map<String, String> = emptyMap(),
        ) : TaskRunOutcome
}
