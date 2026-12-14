package io.github.pendenzlib.store

import io.github.pendenzlib.Backlog
import io.github.pendenzlib.FINISHED_STATUSES
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskRecord
import io.github.pendenzlib.TaskStatus
import java.sql.Connection
import java.time.Instant

/**
 * Everything Pendenz does to the task table, as plain operations inside a
 * [StoreTransaction] the store defines.
 *
 * This is the seam for other databases and for in-memory testing (ADR 0006).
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

    /** Runs [block] inside a transaction this store manages and returns its result. */
    public suspend fun <T> transaction(block: (StoreTransaction) -> T): T

    /** Like [transaction] for a [block] that only reads; see [io.github.pendenzlib.connection.ConnectionProvider]. */
    public suspend fun <T> readTransaction(block: (StoreTransaction) -> T): T = transaction(block)

    /**
     * Runs [action] once the transaction that [transaction] has just
     * returned from is committed, and never when it rolls back. Called
     * right after [transaction] returns, on the same thread. The default
     * runs it at once, which is right for every store whose [transaction]
     * commits before it returns; a store that may join a transaction it
     * does not commit defers it to that commit (ADR 0032).
     */
    public fun afterCommit(action: () -> Unit) {
        action()
    }

    /**
     * Wraps a JDBC connection the caller owns. The caller commits or rolls
     * back; the store never does. A store without a database ignores it.
     */
    public fun adopt(connection: Connection): StoreTransaction

    /**
     * The database's time at this call, or null, the default, for a store that has none to give: the
     * in-memory store, or a store written before this function. A worker compares it with the clock of its
     * queue (ADR 0058).
     */
    public fun databaseTime(tx: StoreTransaction): Instant? = null

    /**
     * Inserts a task and returns its id, generated unless [NewTask.id] was
     * given. With an idempotency key that already exists for the type,
     * nothing is inserted and the existing task's id is returned, marked
     * as not new (ADR 0009, ADR 0032).
     */
    public fun insert(
        tx: StoreTransaction,
        task: NewTask<ID>,
    ): InsertedTask<ID>

    /**
     * Inserts [tasks] in order and returns what [insert] would have
     * returned for each, in the same order: the result of calling [insert]
     * for every task in turn within [tx]. A store may batch the writes. The
     * default calls [insert] for each task. See ADR 0046.
     */
    public fun insertAll(
        tx: StoreTransaction,
        tasks: List<NewTask<ID>>,
    ): List<InsertedTask<ID>> = tasks.map { insert(tx, it) }

    /**
     * Takes a lock on the schedule [name] of this table that lasts until the
     * transaction ends, so that two instances cannot both find no open
     * occurrence and insert one (ADR 0033). The default does nothing: the
     * idempotency key of an occurrence still keeps a fire time to one row.
     */
    public fun lockSchedule(
        tx: StoreTransaction,
        name: String,
    ) {
    }

    /**
     * The ids of up to [limit] due [TaskStatus.SCHEDULED] tasks, the longest
     * due first, without the ids in [except]. The rows stay locked for this transaction and are
     * skipped by every other one, but are not changed: [promote] moves
     * them (ADR 0050).
     */
    public fun dueIds(
        tx: StoreTransaction,
        now: Instant,
        limit: Int,
        except: Collection<ID>,
    ): List<ID>

    /**
     * Moves the tasks with these [ids] to [TaskStatus.PENDING], as far as
     * they are still [TaskStatus.SCHEDULED] and due at [now]. A row another transaction holds is skipped, not
     * waited for. Returns how many rows changed. The worker calls it after
     * [dueIds] in the poll, and alone when it looks for the rows a failed
     * promotion is due to (ADR 0050).
     */
    public fun promote(
        tx: StoreTransaction,
        ids: Collection<ID>,
        now: Instant,
    ): Int

    /**
     * Up to [limit] [TaskStatus.RUNNING] tasks of the given [types] whose
     * lock expired before [now] (ADR 0027), the longest expired first,
     * without the ids in [except]: the rows whose expired lock the worker
     * could not record and has set aside (ADR 0049, ADR 0050). The rows
     * stay locked for this transaction and are skipped by every other one,
     * but are not changed: the worker records each as a failed attempt
     * through [finish] (ADR 0026).
     */
    public fun expiredLocks(
        tx: StoreTransaction,
        types: Collection<String>,
        now: Instant,
        limit: Int,
        except: Collection<ID>,
    ): List<ExpiredLock<ID>>

    /**
     * The `(priority, type, lane)` groups that have due pending tasks of
     * the given types, highest priority first, leaving out tasks whose
     * resource [terms] excludes. See ADR 0015 and ADR 0029.
     */
    public fun dueGroups(
        tx: StoreTransaction,
        types: Collection<String>,
        terms: ClaimTerms,
    ): List<ClaimGroup>

    /**
     * Claims up to [limit] due pending tasks of one [group], oldest first, on [terms]; tasks due at the same
     * instant come in no promised order. The store does not
     * count what it claims against resource limits; with limits, the caller claims one task per call and
     * excludes what became full (ADR 0029).
     */
    public fun claimFromGroup(
        tx: StoreTransaction,
        group: ClaimGroup,
        limit: Int,
        terms: ClaimTerms,
    ): List<ClaimedTask<ID>>

    /**
     * Claims up to [limit] due pending tasks of the given types, highest priority and oldest first, whatever
     * their lane, on [terms]; tasks due at the same instant come in no promised order.
     */
    public fun claim(
        tx: StoreTransaction,
        types: Collection<String>,
        limit: Int,
        terms: ClaimTerms,
    ): List<ClaimedTask<ID>>

    /**
     * How many tasks run per resource, for resources with at least one (ADR 0029): running tasks,
     * and cancelled ones whose lock is alive at [now], since their handler has not returned (ADR 0031).
     */
    public fun runningPerResource(
        tx: StoreTransaction,
        now: Instant,
    ): Map<String, Int>

    /**
     * Moves the lock of a running task on to [lockedUntil], if [expectedVersion] still matches.
     * Returns false if the row moved on without us.
     */
    public fun heartbeat(
        tx: StoreTransaction,
        id: ID,
        expectedVersion: Long,
        lockedUntil: Instant,
    ): Boolean

    /**
     * Moves the lock of a task that was cancelled while [workerId] ran it
     * on to [lockedUntil], so its resource slot stays taken while the
     * handler has not returned (ADR 0031). Returns false when the row is no
     * such task any more.
     */
    public fun holdCancelled(
        tx: StoreTransaction,
        id: ID,
        workerId: String,
        lockedUntil: Instant,
    ): Boolean

    /** Clears the lock [workerId] kept on a cancelled task, once its handler has returned (ADR 0031). */
    public fun unlockCancelled(
        tx: StoreTransaction,
        id: ID,
        workerId: String,
    ): Boolean

    /** Clears the locks of cancelled tasks that expired before [now], left by workers that died; returns how many. */
    public fun unlockExpiredCancelled(
        tx: StoreTransaction,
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
     * counted; `HandedOver` moves the task to `ON_HOLD`, keeps the error
     * and clears result and finish time (ADR 0035, ADR 0054).
     *
     * `Rejected`, `Deferred` and `HandedOver` write their reason to the
     * status reason column; every other outcome clears it (ADR 0056).
     */
    public fun finish(
        tx: StoreTransaction,
        id: ID,
        expectedVersion: Long,
        outcome: Outcome,
        now: Instant,
    ): Boolean

    /**
     * Gives a claimed task back as [TaskStatus.PENDING] without an outcome,
     * because the worker is stopping. Same version check as [finish].
     */
    public fun release(
        tx: StoreTransaction,
        id: ID,
        expectedVersion: Long,
    ): Boolean

    /** Reads one task, mainly for operations and tests. */
    public fun find(
        tx: StoreTransaction,
        id: ID,
    ): TaskRecord<ID>?

    /** The tasks matching [query], newest first by creation time, at most [TaskQuery.limit]. */
    public fun search(
        tx: StoreTransaction,
        query: TaskQuery,
    ): List<TaskRecord<ID>>

    /**
     * One [Backlog] per task type that has rows in a status that is not finished, sorted by type; due means
     * by [now].
     */
    public fun backlog(
        tx: StoreTransaction,
        now: Instant,
    ): List<Backlog>

    /**
     * An operator's move: from one of [from] to [to], clearing the lock
     * unless [to] is CANCELLED (a running handler holds its slot until it
     * returns, ADR 0031), setting the finish time for a finished [to] and clearing it otherwise,
     * and writing the status reason column: [reason] for a move to ON_HOLD,
     * [reason] when given for one to CANCELLED, null for every other. The
     * error column is left as it is (ADR 0056). A move to
     * PENDING runs the task now: a run time after [now] becomes [now].
     * A CANCELLED row that still has its lock is not moved: its handler
     * has not returned (ADR 0053).
     * Returns the status the row left, read from the row it changed, or
     * null when no row changed. See ADR 0018, ADR 0031 and ADR 0032.
     */
    @Suppress("LongParameterList") // one parameter per aspect of the move, by design
    public fun move(
        tx: StoreTransaction,
        id: ID,
        from: Collection<TaskStatus>,
        to: TaskStatus,
        reason: String?,
        now: Instant,
    ): TaskStatus?

    /**
     * Resumes an ON_HOLD task: records [actor] and [now] as who resumed it
     * and when, clears the status reason column, and moves the task
     * to PENDING, or to SCHEDULED when its run time is still ahead.
     * Returns whether the row changed. See ADR 0054.
     */
    public fun resume(
        tx: StoreTransaction,
        id: ID,
        actor: String,
        now: Instant,
    ): Boolean

    /**
     * Resumes every ON_HOLD task in [lane] that is held with exactly
     * [reason], of whatever type, as [resume] does one; returns how many.
     */
    public fun resumeLane(
        tx: StoreTransaction,
        lane: String,
        reason: String,
        actor: String,
        now: Instant,
    ): Int

    /**
     * Deletes up to [limit] final tasks of [type] that finished before
     * [finishedBefore], counting from creation when they have no finish
     * time. Returns how many rows went.
     */
    public fun deleteFinished(
        tx: StoreTransaction,
        type: String,
        finishedBefore: Instant,
        limit: Int,
    ): Int

    /** Like [deleteFinished], but moves the rows to [archiveTable] instead. */
    public fun archiveFinished(
        tx: StoreTransaction,
        type: String,
        finishedBefore: Instant,
        limit: Int,
        archiveTable: String,
    ): Int

    /**
     * Like [deleteFinished], for the finished [statuses] only: SUCCEEDED, FAILED, CANCELLED or several of
     * them (ADR 0045, ADR 0053). The default handles all three through [deleteFinished] and refuses fewer.
     */
    public fun deleteFinished(
        tx: StoreTransaction,
        type: String,
        statuses: Set<TaskStatus>,
        finishedBefore: Instant,
        limit: Int,
    ): Int {
        requireAllFinished(statuses)
        return deleteFinished(tx, type, finishedBefore, limit)
    }

    /**
     * Like [archiveFinished], for the finished [statuses] only (ADR 0045, ADR 0053). The default handles all
     * three through [archiveFinished] and refuses fewer.
     */
    public fun archiveFinished(
        tx: StoreTransaction,
        type: String,
        statuses: Set<TaskStatus>,
        finishedBefore: Instant,
        limit: Int,
        archiveTable: String,
    ): Int {
        requireAllFinished(statuses)
        return archiveFinished(tx, type, finishedBefore, limit, archiveTable)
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
 * @property replaced true when that existing task was waiting and took the new values, because
 *   [NewTask.replaceWaiting] asked for it (ADR 0044).
 */
public class InsertedTask<ID : Any>
    @JvmOverloads
    constructor(
        public val id: ID,
        public val isNew: Boolean,
        public val replaced: Boolean = false,
    )

/**
 * A task about to be inserted.
 *
 * @property id the id the caller chose, or null to let the id type generate one.
 * @property createdAt the queue's clock at the time of enqueuing.
 * @property idempotencyKey the caller's key, unique per type, or null.
 * @property createdBy who or what enqueued the task, or null.
 * @property payload column values, see [io.github.pendenzlib.payload.PayloadMapping].
 * @property payloadVersion the schema version of [payload].
 * @property lane the fairness group within the type, or null for the singles. See ADR 0015.
 * @property priority higher runs first; 0 by default.
 * @property resource what the task runs against, or null. See ADR 0017.
 * @property parentId the task whose handler enqueued this one, or null. See ADR 0019.
 * @property correlationId the chain this task belongs to, or null.
 * @property preview what running the task would do, computed by the type at enqueue, or null. See ADR 0020.
 * @property replaceWaiting when [idempotencyKey] is taken: replace the existing row if it is PENDING or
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
    public val replaceWaiting: Boolean = false,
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
 * @property resources the resources to leave alone (ADR 0029).
 */
public class ClaimTerms
    @JvmOverloads
    constructor(
        public val workerId: String,
        public val now: Instant,
        public val lockedUntil: Instant,
        public val resources: ResourceFilter = ResourceFilter.NONE,
    )

/**
 * The resources a claim leaves alone: those at their limit, those a
 * limit of zero pauses, unless a longer pattern with a limit above zero
 * matches them too (the longest match wins, ADR 0017), and those a block
 * holds (ADR 0035), whatever else matches.
 *
 * @property full resource values whose running tasks reached their limit, and those an exact block names.
 * @property pausedPatterns `LIKE` patterns of limit rows with a limit of zero.
 * @property otherPatterns `LIKE` patterns of the remaining limit rows, which may override a shorter paused one.
 * @property blockedPatterns `LIKE` patterns of active blocks; no other pattern overrides them.
 */
public class ResourceFilter
    @JvmOverloads
    constructor(
        public val full: Set<String>,
        public val pausedPatterns: List<String>,
        public val otherPatterns: List<String>,
        public val blockedPatterns: List<String> = emptyList(),
    ) {
        public companion object {
            /** Leaves no resource alone, for stores without limits or blocks. */
            @JvmField
            public val NONE: ResourceFilter = ResourceFilter(emptySet(), emptyList(), emptyList())
        }
    }

/** A group of due tasks the claim treats as one lane: same priority, type and lane. */
public class ClaimGroup(
    public val priority: Int,
    public val type: String,
    public val lane: String?,
) {
    override fun equals(other: Any?): Boolean =
        other is ClaimGroup && other.priority == priority && other.type == type && other.lane == lane

    override fun hashCode(): Int = (priority * 31 + type.hashCode()) * 31 + lane.hashCode()

    override fun toString(): String = "ClaimGroup(priority=$priority, type=$type, lane=$lane)"
}

/**
 * A task a worker has just claimed.
 *
 * @property runAt the run time the task was due at, as it stood before the claim.
 * @property claimedAt the `now` the claim was made with.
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
)

/**
 * A running task whose lock expired: its worker stopped confirming the lock (ADR 0026).
 *
 * @property task the row as a claim returns it; its `claimedAt` is the `now` the expiry was found with.
 * @property lockedBy the worker that held the lock, null when the row named none.
 * @property lockedUntil the deadline that passed.
 */
public class ExpiredLock<ID : Any>(
    public val task: ClaimedTask<ID>,
    public val lockedBy: String?,
    public val lockedUntil: Instant,
)

/**
 * How a claimed task ended. Every outcome carries the provenance pairs
 * the handler attached (ADR 0020).
 */
public sealed interface Outcome {
    public val provenance: Map<String, String>

    /** The handler returned and the result, if any, was accepted. */
    public class Succeeded
        @JvmOverloads
        constructor(
            public val result: String? = null,
            override val provenance: Map<String, String> = emptyMap(),
        ) : Outcome

    /**
     * The handler returned, but the validator refused the result: FAILED with [reason] in the status reason
     * column and no error (ADR 0056).
     */
    public class Rejected
        @JvmOverloads
        constructor(
            public val result: String?,
            public val reason: String,
            override val provenance: Map<String, String> = emptyMap(),
        ) : Outcome

    /** The handler threw and the retry policy wants another attempt at [runAt]. */
    public class Retry
        @JvmOverloads
        constructor(
            public val runAt: Instant,
            public val error: String,
            override val provenance: Map<String, String> = emptyMap(),
        ) : Outcome

    /**
     * The handler reported that the task cannot run before [runAt] (ADR 0035): like [Retry], but the attempt
     * the claim counted is taken back. [reason] goes into the status reason column as given; the error column
     * keeps what an earlier attempt left (ADR 0056).
     */
    public class Deferred
        @JvmOverloads
        constructor(
            public val runAt: Instant,
            public val reason: String,
            override val provenance: Map<String, String> = emptyMap(),
        ) : Outcome

    /** The handler handed the task over to a person: ON_HOLD with [reason] (ADR 0035, ADR 0054). */
    public class HandedOver
        @JvmOverloads
        constructor(
            public val reason: String,
            override val provenance: Map<String, String> = emptyMap(),
        ) : Outcome

    /** The handler threw and the retry policy gave up, or the failure is not one to retry. */
    public class Failed
        @JvmOverloads
        constructor(
            public val error: String,
            override val provenance: Map<String, String> = emptyMap(),
        ) : Outcome
}
