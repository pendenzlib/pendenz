package io.github.pendenzlib.store.memory

import io.github.pendenzlib.Backlog
import io.github.pendenzlib.FINISHED_STATUSES
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskRecord
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.cycle.CycleQuery
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleStatusTransitionUtils
import io.github.pendenzlib.cycle.FinishedCycle
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.resource.ResourceLimit
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.CalledOffCycle
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.CycleRecurrenceStore
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.DueCycle
import io.github.pendenzlib.store.ExecutionTimeoutStore
import io.github.pendenzlib.store.ExpiredLock
import io.github.pendenzlib.store.InsertedTask
import io.github.pendenzlib.store.LikePatternUtils.createLikeRegex
import io.github.pendenzlib.store.LikePatternUtils.escapeTrailingBackslash
import io.github.pendenzlib.store.NewCycle
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.OperatorMoveUtils
import io.github.pendenzlib.store.PauseStore
import io.github.pendenzlib.store.ResourceBlockStore
import io.github.pendenzlib.store.ResourceExclusion
import io.github.pendenzlib.store.ResourceLimitStore
import io.github.pendenzlib.store.ResourceRateStore
import io.github.pendenzlib.store.StoreClaimRequest
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskRunOutcome
import io.github.pendenzlib.store.TaskStore
import java.sql.Connection
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/**
 * [TaskStore] without a database, for tests of the application (ADR 0006).
 *
 * Every operation is atomic; there are no transactions and nothing rolls
 * back. The start of a planned cycle is one such operation: the lock of
 * the store is held while the cycle source runs, so a source must not
 * wait for another thread that uses this store (ADR 0057).
 *
 * The outcome of a handler that reports its task's resource as unavailable
 * and the block of that resource are two such operations. With several
 * workers, one that polls between the two can claim the task once more
 * right after its report (ADR 0078).
 *
 * A connection handed to [wrapConnection] is ignored, so code that enqueues inside
 * its own JDBC transaction runs unchanged. Like every store, it accepts
 * only its own transaction handles.
 *
 * @param idType decides how ids are generated when the caller gives none.
 */
@Suppress("TooManyFunctions", "LargeClass") // one function per store operation; the interfaces dictate count and size
public class InMemoryTaskStore<ID : Any>(
    private val idType: IdType<ID>,
) : TaskStore<ID>,
    CycleStore<ID>,
    ResourceLimitStore {
    private val lock = Any()
    private val rows = LinkedHashMap<ID, InMemoryRow<ID>>()
    private val cycleRows = LinkedHashMap<ID, InMemoryCycleRow<ID>>()
    private val limits = LinkedHashMap<String, Int>()
    private val blocks =
        InMemoryResourceBlockStore { transaction ->
            require(transaction === NoTransaction) { formatForeignTransactionMessage(transaction) }
        }
    private val rates =
        InMemoryResourceRateStore { transaction ->
            require(transaction === NoTransaction) { formatForeignTransactionMessage(transaction) }
        }
    private val recurrences =
        InMemoryCycleRecurrenceStore(lock, { transaction ->
            require(transaction === NoTransaction) {
                formatForeignTransactionMessage(transaction)
            }
        }) { type, createdBy ->
            cycleRows.values.any { it.taskType == type && it.createdBy == createdBy && !it.status.isFinal }
        }
    private val timeouts =
        InMemoryExecutionTimeoutStore { transaction ->
            require(transaction === NoTransaction) { formatForeignTransactionMessage(transaction) }
        }
    private val pauseStore =
        InMemoryPauseStore { transaction ->
            require(transaction === NoTransaction) { formatForeignTransactionMessage(transaction) }
        }
    private val sequence = AtomicLong()

    /** Cycles count on their own, as the cycle table's identity column does. */
    private val cycleSequence = AtomicLong()

    /** Compiled once per limit name; the claim matches them under the lock. */
    private val regexByPattern = HashMap<String, Regex>()

    /** Limits are always available in memory; one process needs no lock to make them exact. */
    override val resourceLimits: ResourceLimitStore
        get() = this

    /** Rates are always available in memory (ADR 0040). */
    override val resourceRates: ResourceRateStore
        get() = rates

    /** Blocks are always available in memory (ADR 0035). */
    override val resourceBlocks: ResourceBlockStore
        get() = blocks

    /** Execution timeouts are always available in memory (ADR 0060). */
    override val executionTimeouts: ExecutionTimeoutStore
        get() = timeouts

    /** Pauses are always available in memory (ADR 0087). */
    override val pauses: PauseStore
        get() = pauseStore

    /** Recurrences are always available in memory, under the lock of the store (ADR 0059). */
    override val cycleRecurrences: CycleRecurrenceStore
        get() = recurrences

    /** Cycles are always available in memory; the query form is not, there is no database to run it. */
    override val cycles: CycleStore<ID>
        get() = this

    private object NoTransaction : StoreTransaction

    override suspend fun <T> runInTransaction(block: (StoreTransaction) -> T): T = block(NoTransaction)

    override fun wrapConnection(connection: Connection): StoreTransaction = NoTransaction

    /** Runs [block] under the lock, after making sure [transaction] is this store's own handle (ADR 0006). */
    private inline fun <T> runLocked(
        transaction: StoreTransaction,
        block: () -> T,
    ): T {
        require(transaction === NoTransaction) { formatForeignTransactionMessage(transaction) }
        return synchronized(lock, block)
    }

    private fun formatForeignTransactionMessage(transaction: StoreTransaction) =
        "transaction ${transaction::class.simpleName} is not from this store"

    private val archivedTasks = ArrayList<TaskRecord<ID>>()

    /** Every task in the store, in insertion order, as it is right now. */
    public fun getTasks(): List<TaskRecord<ID>> = synchronized(lock) { rows.values.map { it.toRecord() } }

    /** Every task that retention archived, whatever the archive table was called. */
    public fun getArchivedTasks(): List<TaskRecord<ID>> = synchronized(lock) { archivedTasks.toList() }

    override fun insert(
        transaction: StoreTransaction,
        task: NewTask<ID>,
    ): InsertedTask<ID> =
        runLocked(transaction) {
            val key = task.idempotencyKey
            if (key != null) {
                rows.values
                    .firstOrNull { it.type == task.type && it.idempotencyKey == key }
                    ?.let { return InsertedTask(it.id, false, task.isReplacingWaiting && it.replaceIfWaiting(task)) }
            }
            val id = task.id ?: idType.generate() ?: idType.createFromSequence(sequence.incrementAndGet())
            require(id !in rows) { "a task with id $id already exists" }
            rows[id] =
                InMemoryRow(
                    id,
                    task.type,
                    task.status,
                    // A copy, so that a caller who changes its map afterwards does not change the stored task
                    task.payload.toMap(),
                    task.runAt,
                    task.createdAt,
                    key,
                    task.createdBy,
                    task.payloadVersion,
                    task.lane,
                    task.priority,
                    task.resource,
                    task.parentId,
                    task.correlationId,
                    task.preview,
                ).also { it.statusReason = task.statusReason }
            InsertedTask(id, isNew = true)
        }

    override fun lockDueIds(
        transaction: StoreTransaction,
        now: Instant,
        limit: Int,
        excludedIds: Collection<ID>,
    ): List<ID> = runLocked(transaction) { rows.values.findDueIds(now, limit, excludedIds) }

    override fun promote(
        transaction: StoreTransaction,
        ids: Collection<ID>,
        now: Instant,
    ): Int = runLocked(transaction) { ids.mapNotNull { rows[it] }.promoteDueRows(now) }

    override fun lockTasksWithExpiredLock(
        transaction: StoreTransaction,
        taskTypes: Collection<String>,
        now: Instant,
        limit: Int,
        excludedIds: Collection<ID>,
    ): List<ExpiredLock<ID>> =
        runLocked(transaction) {
            rows.values
                .findWithExpiredLock(taskTypes, now, limit, excludedIds)
                .map { ExpiredLock(it.toClaimedTask(it.runAt, now), it.lockedBy, it.lockedUntil!!) }
        }

    override fun claim(
        transaction: StoreTransaction,
        taskTypes: Collection<String>,
        limit: Int,
        request: StoreClaimRequest,
    ): List<ClaimedTask<ID>> =
        runLocked(transaction) {
            findDueRows(request) { it.type in taskTypes }
                .sortedWith(
                    compareByDescending<InMemoryRow<ID>> { it.priority }.thenBy { it.runAt }.thenBy { it.sequence },
                ).claimWithinLimits(limit, request)
        }

    /** Claims in order, skipping tasks whose resource is at its limit, counting what this call claims too. */
    private fun List<InMemoryRow<ID>>.claimWithinLimits(
        limit: Int,
        request: StoreClaimRequest,
    ): List<ClaimedTask<ID>> {
        val claimedTasks = ArrayList<ClaimedTask<ID>>()
        val claimLimit = limit.coerceAtLeast(0)
        for (row in this) {
            if (claimedTasks.size >= claimLimit) break
            if (row.isWithinResourceLimit(request.now)) {
                claimedTasks +=
                    row.claimForWorker(request.workerId, request.now, request.lockedUntil)
            }
        }
        return claimedTasks
    }

    /** Whether one more task of the row's resource may run; this store counts exactly, under its lock. */
    private fun InMemoryRow<ID>.isWithinResourceLimit(now: Instant): Boolean {
        val resource = resource ?: return true
        return countRunning(resource, now) < resolveLimit(resource)
    }

    override fun countRunningPerResource(
        transaction: StoreTransaction,
        now: Instant,
    ): Map<String, Int> =
        runLocked(transaction) {
            rows.values
                .filter { it.holdsSlot(now) }
                .mapNotNull { it.resource }
                .groupingBy { it }
                .eachCount()
        }

    private fun countRunning(
        resource: String,
        now: Instant,
    ): Int = rows.values.count { it.resource == resource && it.holdsSlot(now) }

    /** Running, or cancelled with a live lock: its handler has not returned yet (ADR 0031). */
    private fun InMemoryRow<ID>.holdsSlot(now: Instant): Boolean =
        status == TaskStatus.RUNNING ||
            (status == TaskStatus.CANCELLED && lockedUntil?.isAfter(now) == true)

    /**
     * The longest matching limit, `LIKE` semantics with `%` and `_`; unlimited without a match. Of names of equal
     * length a limit of zero wins, since only a longer name overrides a pause (ADR 0029), then the first by name.
     */
    private fun resolveLimit(resource: String): Int =
        limits.entries
            .filter { (pattern, _) -> regexByPattern.getOrPut(pattern) { createLikeRegex(pattern) }.matches(resource) }
            .minWithOrNull(
                compareByDescending<Map.Entry<String, Int>> { escapeTrailingBackslash(it.key).length }
                    .thenByDescending { it.value == 0 }
                    .thenBy { it.key },
            )?.value ?: Int.MAX_VALUE

    override fun readDueGroups(
        transaction: StoreTransaction,
        taskTypes: Collection<String>,
        request: StoreClaimRequest,
    ): List<ClaimGroup> =
        runLocked(transaction) {
            findDueRows(request) { it.type in taskTypes && it.isWithinResourceLimit(request.now) }
                .map { ClaimGroup(it.priority, it.type, it.lane) }
                .distinct()
                // Same order as PostgreSQL: nulls last, so the singles come after the lanes.
                .sortedWith(
                    compareByDescending<ClaimGroup> { it.priority }.thenBy { it.taskType }.thenBy(
                        nullsLast(),
                    ) { it.lane },
                )
        }

    override fun claimFromGroup(
        transaction: StoreTransaction,
        group: ClaimGroup,
        limit: Int,
        request: StoreClaimRequest,
    ): List<ClaimedTask<ID>> =
        runLocked(transaction) {
            findDueRows(request) { it.type == group.taskType && it.lane == group.lane && it.priority == group.priority }
                .sortedWith(compareBy<InMemoryRow<ID>> { it.runAt }.thenBy { it.sequence })
                .claimWithinLimits(limit, request)
        }

    /** Pending rows due at the request's time, leaving out the resources its exclusion names. */
    private fun findDueRows(
        request: StoreClaimRequest,
        matches: (InMemoryRow<ID>) -> Boolean,
    ): List<InMemoryRow<ID>> =
        rows.values.filter {
            it.status == TaskStatus.PENDING && !it.runAt.isAfter(request.now) &&
                it.resource !in request.resourceExclusion.fullResources &&
                !it.isBlockedBy(request.resourceExclusion) &&
                matches(it)
        }

    /** Whether a block pattern of [filter] matches the row's resource (ADR 0035). */
    private fun InMemoryRow<ID>.isBlockedBy(filter: ResourceExclusion): Boolean {
        val resource = resource ?: return false
        return filter.blockedPatterns.any { regexByPattern.getOrPut(it) { createLikeRegex(it) }.matches(resource) }
    }

    private fun InMemoryRow<ID>.claimForWorker(
        workerId: String,
        now: Instant,
        lockedUntil: Instant,
    ): ClaimedTask<ID> {
        val dueAt = runAt
        status = TaskStatus.RUNNING
        lockedBy = workerId
        this.lockedUntil = lockedUntil
        finishedAt = null
        statusReason = null
        attempts++
        version++
        return toClaimedTask(dueAt, now)
    }

    private fun InMemoryRow<ID>.toClaimedTask(
        dueAt: Instant,
        claimedAt: Instant,
    ): ClaimedTask<ID> =
        ClaimedTask(
            id,
            type,
            payload,
            attempts,
            version,
            createdBy,
            payloadVersion,
            lane,
            priority,
            resource,
            parentId,
            correlationId,
            dueAt,
            claimedAt,
            createdAt,
            isPayloadLeftOut = false,
        )

    override fun readPayload(
        transaction: StoreTransaction,
        id: ID,
        expectedVersion: Long,
    ): Map<String, Any?>? =
        runLocked(transaction) {
            rows[id]?.takeIf { it.status == TaskStatus.RUNNING && it.version == expectedVersion }?.payload
        }

    override fun extendLock(
        transaction: StoreTransaction,
        id: ID,
        expectedVersion: Long,
        lockedUntil: Instant,
    ): Boolean =
        runLocked(transaction) {
            val row = findRunningRow(id, expectedVersion) ?: return false
            row.lockedUntil = lockedUntil
            true
        }

    override fun extendCancelledTaskLock(
        transaction: StoreTransaction,
        id: ID,
        workerId: String,
        lockedUntil: Instant,
    ): Boolean =
        runLocked(transaction) {
            val row = findCancelledRow(id, workerId) ?: return false
            row.lockedUntil = lockedUntil
            true
        }

    override fun unlockCancelled(
        transaction: StoreTransaction,
        id: ID,
        workerId: String,
    ): Boolean =
        runLocked(transaction) {
            val row = findCancelledRow(id, workerId) ?: return false
            row.lockedBy = null
            row.lockedUntil = null
            true
        }

    override fun unlockExpiredCancelled(
        transaction: StoreTransaction,
        now: Instant,
    ): Int =
        runLocked(transaction) {
            rows.values
                .filter { it.status == TaskStatus.CANCELLED && it.lockedUntil?.isBefore(now) == true }
                .onEach {
                    it.lockedBy = null
                    it.lockedUntil = null
                }.size
        }

    private fun findCancelledRow(
        id: ID,
        workerId: String,
    ): InMemoryRow<ID>? = rows[id]?.takeIf { it.status == TaskStatus.CANCELLED && it.lockedBy == workerId }

    override fun finish(
        transaction: StoreTransaction,
        id: ID,
        expectedVersion: Long,
        outcome: TaskRunOutcome,
        now: Instant,
    ): Boolean =
        runLocked(transaction) {
            val row = findRunningRow(id, expectedVersion) ?: return false
            row.provenance = outcome.provenance
            when (outcome) {
                is TaskRunOutcome.Succeeded -> {
                    row.writeOutcome(TaskStatus.SUCCEEDED, null, now, outcome.result)
                }

                is TaskRunOutcome.Rejected -> {
                    row.writeOutcome(TaskStatus.FAILED, null, now, outcome.result, outcome.reason)
                }

                is TaskRunOutcome.Failed -> {
                    row.writeOutcome(TaskStatus.FAILED, outcome.error, now, null)
                }

                is TaskRunOutcome.HandedOver -> {
                    row.writeOutcome(TaskStatus.ON_HOLD, null, null, null, outcome.reason, true)
                }

                is TaskRunOutcome.Retry -> {
                    row.writeOutcome(TaskStatus.SCHEDULED, outcome.error, null, null)
                    row.runAt = outcome.runAt
                }

                is TaskRunOutcome.Deferred -> {
                    row.writeOutcome(TaskStatus.SCHEDULED, null, null, null, outcome.reason, true)
                    row.runAt = outcome.runAt.also { row.attempts-- }
                }

                is TaskRunOutcome.Blocked -> {
                    row.writeOutcome(TaskStatus.PENDING, null, null, null, outcome.reason, true)
                    row.runAt = now.also { row.attempts-- }
                }
            }
            true
        }

    override fun releaseClaim(
        transaction: StoreTransaction,
        id: ID,
        expectedVersion: Long,
    ): Boolean =
        runLocked(transaction) {
            val row = findRunningRow(id, expectedVersion) ?: return false
            row.status = TaskStatus.PENDING
            row.unlock()
            true
        }

    override fun find(
        transaction: StoreTransaction,
        id: ID,
    ): TaskRecord<ID>? = runLocked(transaction) { rows[id]?.toRecord() }

    override fun search(
        transaction: StoreTransaction,
        query: TaskQuery,
    ): List<TaskRecord<ID>> =
        runLocked(transaction) {
            val newestFirst =
                compareByDescending<InMemoryRow<ID>> { it.createdAt }.thenByDescending {
                    it.id
                        .asComparable()
                }
            val cursor = query.cursor
            rows.values
                .asSequence()
                .filter { query.createdBy == null || it.createdBy == query.createdBy }
                .filter { query.types.isEmpty() || it.type in query.types }
                .filter { query.statuses.isEmpty() || it.status in query.statuses }
                .filter { query.correlationId == null || it.correlationId == query.correlationId }
                .filter { query.lane == null || it.lane == query.lane }
                .filter { query.parentId == null || it.parentId == query.parentId }
                .filter {
                    cursor == null ||
                        it.createdAt < cursor.createdAt ||
                        (it.createdAt == cursor.createdAt && it.id.asComparable() < cursor.id.asComparable())
                }.sortedWith(newestFirst)
                .take(query.limit)
                .map { it.toRecord() }
                .toList()
        }

    override fun readBacklog(
        transaction: StoreTransaction,
        now: Instant,
    ): List<Backlog> =
        runLocked(transaction) {
            val rows =
                rows.values
                    .filter { !it.status.isFinished }
                    .groupBy { it.type to it.status }
                    .map { (key, group) ->
                        val dueRunTimes = group.map { it.runAt }.filter { !it.isAfter(now) }
                        Backlog.BacklogCountRow(key.first, key.second, group.size.toLong(), dueRunTimes.minOrNull())
                    }
            Backlog.of(rows)
        }

    override fun move(
        transaction: StoreTransaction,
        id: ID,
        fromStatuses: Collection<TaskStatus>,
        toStatus: TaskStatus,
        reason: String?,
        now: Instant,
    ): TaskStatus? =
        runLocked(transaction) {
            val row = rows[id]?.takeIf { it.status in fromStatuses } ?: return null
            if (!OperatorMoveUtils.isMovable(row.status, row.lockedBy)) return null
            val previousStatus = row.status
            row.moveTo(toStatus, reason, now)
            previousStatus
        }

    override fun resume(
        transaction: StoreTransaction,
        id: ID,
        actor: String,
        now: Instant,
    ): Boolean =
        runLocked(transaction) {
            val row = rows[id]?.takeIf { it.status == TaskStatus.ON_HOLD } ?: return false
            row.resume(actor, now)
            true
        }

    override fun resumeLane(
        transaction: StoreTransaction,
        lane: String,
        reason: String,
        actor: String,
        now: Instant,
    ): Int =
        runLocked(transaction) {
            rows.values
                .filter { it.lane == lane && it.status == TaskStatus.ON_HOLD && it.statusReason == reason }
                .onEach { it.resume(actor, now) }
                .size
        }

    private fun InMemoryRow<ID>.resume(
        actor: String,
        now: Instant,
    ) {
        resumeRow(now)
        resumedBy = actor
        resumedAt = now
    }

    /** An operator's move, as [OperatorMoveUtils] describes it. */
    private fun InMemoryRow<ID>.moveTo(
        toStatus: TaskStatus,
        reason: String?,
        now: Instant,
    ) {
        status = toStatus
        finishedAt = now.takeIf { toStatus.isFinished }
        statusReason = OperatorMoveUtils.resolveStatusReason(toStatus, reason, statusReason)
        runAt = OperatorMoveUtils.resolveRunTime(toStatus, runAt, now)
        if (OperatorMoveUtils.keepsLock(toStatus)) version++ else unlock()
    }

    /** Back to PENDING when due, to SCHEDULED when the run time lies ahead, as [OperatorMoveUtils] describes it. */
    private fun InMemoryRow<ID>.resumeRow(now: Instant) {
        status = OperatorMoveUtils.resolveResumeStatus(runAt, now)
        statusReason = null
        finishedAt = null
        unlock()
    }

    override fun deleteFinished(
        transaction: StoreTransaction,
        taskType: String,
        finishedBefore: Instant,
        limit: Int,
    ): Int = deleteFinished(transaction, taskType, FINISHED_STATUSES, finishedBefore, limit)

    override fun deleteFinished(
        transaction: StoreTransaction,
        taskType: String,
        statuses: Set<TaskStatus>,
        finishedBefore: Instant,
        limit: Int,
    ): Int =
        runLocked(transaction) {
            findRowsPastRetention(taskType, statuses, finishedBefore, limit).onEach { rows.remove(it.id) }.size
        }

    override fun archiveFinished(
        transaction: StoreTransaction,
        taskType: String,
        finishedBefore: Instant,
        limit: Int,
        archiveTable: String,
    ): Int = archiveFinished(transaction, taskType, FINISHED_STATUSES, finishedBefore, limit, archiveTable)

    override fun archiveFinished(
        transaction: StoreTransaction,
        taskType: String,
        statuses: Set<TaskStatus>,
        finishedBefore: Instant,
        limit: Int,
        archiveTable: String,
    ): Int =
        runLocked(transaction) {
            findRowsPastRetention(taskType, statuses, finishedBefore, limit)
                .onEach {
                    rows.remove(it.id)
                    archivedTasks += it.toRecord()
                }.size
        }

    private fun findRowsPastRetention(
        taskType: String,
        statuses: Set<TaskStatus>,
        finishedBefore: Instant,
        limit: Int,
    ): List<InMemoryRow<ID>> =
        rows.values
            .filter { it.type == taskType && it.status.isFinished && it.status in statuses }
            .filter { (it.finishedAt ?: it.createdAt).isBefore(finishedBefore) }
            .take(limit.coerceAtLeast(0))

    override fun insertCycle(
        transaction: StoreTransaction,
        cycle: NewCycle<ID>,
    ): ID =
        runLocked(transaction) {
            requirePredecessor(cycle.predecessorId)
            val id = cycle.id ?: idType.generate() ?: idType.createFromSequence(cycleSequence.incrementAndGet())
            require(id !in cycleRows) { "a cycle with id $id already exists" }
            cycleRows[id] =
                InMemoryCycleRow(
                    id,
                    cycle.taskType,
                    cycle.description,
                    cycle.createdAt,
                    cycle.createdBy,
                    cycle.status,
                    cycle.startsAt,
                    cycle.predecessorId,
                    cycle.awaitedPredecessorEnd,
                    cycle.startedAt,
                    cycle.paused,
                )
            id
        }

    override fun searchCycles(
        transaction: StoreTransaction,
        query: CycleQuery,
    ): List<CycleRecord<ID>> =
        runLocked(transaction) {
            val cursor = query.cursor
            cycleRows.values
                .asSequence()
                .filter { query.taskTypes.isEmpty() || it.taskType in query.taskTypes }
                .filter { query.statuses.isEmpty() || it.status in query.statuses }
                .filter { query.createdBy == null || it.createdBy == query.createdBy }
                .filter {
                    cursor == null ||
                        it.createdAt < cursor.createdAt ||
                        (it.createdAt == cursor.createdAt && it.id.asComparable() < cursor.id.asComparable())
                }.sortedWith(
                    compareByDescending<InMemoryCycleRow<ID>> { it.createdAt }
                        .thenByDescending { it.id.asComparable() },
                ).take(query.limit)
                .map { it.toRecord() }
                .toList()
        }

    /**
     * A cycle that has not ended goes before those that have; among several with one creation time, which
     * a clock that stands still gives, the last inserted.
     */
    override fun findNewestCycle(
        transaction: StoreTransaction,
        taskType: String,
        createdBy: String,
    ): CycleRecord<ID>? =
        runLocked(transaction) {
            cycleRows.values
                .filter { it.taskType == taskType && it.createdBy == createdBy }
                .reversed()
                .maxWithOrNull(compareBy<InMemoryCycleRow<ID>> { !it.status.isFinal }.thenBy { it.createdAt })
                ?.toRecord()
        }

    override fun findLatestCycleEnd(
        transaction: StoreTransaction,
        taskType: String,
        createdBy: String,
    ): Instant? =
        runLocked(transaction) {
            cycleRows.values
                .filter { it.taskType == taskType && it.createdBy == createdBy && it.status.isFinal }
                .mapNotNull { it.finishedAt }
                .maxOrNull()
        }

    override fun readDueCycles(
        transaction: StoreTransaction,
        taskTypes: Collection<String>,
        now: Instant,
    ): List<DueCycle<ID>> =
        runLocked(transaction) {
            cycleRows.values
                .filter { it.taskType in taskTypes && it.isDue(now) }
                .sortedBy { it.id.asComparable() }
                .map { DueCycle(it.id, it.taskType) }
        }

    /**
     * Nothing rolls back here and a lock lasts for one call, so the start is one call: the lock of the
     * store is held over [start]. Every other call on the store waits until the start has made the cycle
     * ACTIVE or has failed, and the tasks a failed start inserted into the cycle's lane are removed, with
     * the planned cycles it inserted behind the cycle (ADR 0067).
     *
     * [start] calls the cycle source, code of the application. A source that waits for another thread
     * that uses this store does not return: that thread waits for the lock the start holds.
     */
    override fun <T> runExclusiveCycleStart(
        transaction: StoreTransaction,
        id: ID,
        start: () -> T,
    ): T =
        runLocked(transaction) {
            val lane = CycleLaneCodec.encode(id)
            val before = rows.values.filter { it.lane == lane }.mapTo(HashSet()) { it.id }
            val behind = cycleRows.values.filter { it.predecessorId == id }.mapTo(HashSet()) { it.id }
            var isStarted = false
            try {
                start().also { isStarted = true }
            } finally {
                if (!isStarted) {
                    rows.values.removeIf { it.lane == lane && it.id !in before }
                    // The successors a rule planned behind the cycle in this start (ADR 0067)
                    cycleRows.values.removeIf {
                        it.status == CycleStatus.PLANNED && it.predecessorId == id && it.id !in behind
                    }
                }
            }
        }

    override fun callOffSuccessors(
        transaction: StoreTransaction,
        creatorPrefix: String,
        now: Instant,
    ): List<CalledOffCycle<ID>> =
        runLocked(transaction) {
            cycleRows.values
                .filter {
                    it.status == CycleStatus.PLANNED && !it.paused &&
                        it.awaitedPredecessorEnd != AwaitedPredecessorEnd.ANY
                }.filter { it.createdBy?.startsWith(creatorPrefix) == true }
                .filter { waiting -> waiting.predecessorId?.let { cycleRows[it]?.status } == CycleStatus.CANCELLED }
                .map {
                    it.status = CycleStatus.CANCELLED
                    it.finishedAt = now
                    it.version++
                    CalledOffCycle(it.id, it.taskType, it.createdBy.orEmpty())
                }
        }

    /** One process and one lock object: the row is read; [runExclusiveCycleStart] holds the lock over a start. */
    override fun lockDueCycle(
        transaction: StoreTransaction,
        id: ID,
        now: Instant,
    ): CycleRecord<ID>? = runLocked(transaction) { cycleRows[id]?.takeIf { it.isDue(now) }?.toRecord() }

    override fun startPlannedCycle(
        transaction: StoreTransaction,
        id: ID,
        now: Instant,
    ): Boolean =
        runLocked(transaction) {
            val row = cycleRows[id]?.takeIf { it.status == CycleStatus.PLANNED } ?: return false
            row.status = CycleStatus.ACTIVE
            row.startedAt = now
            row.version++
            true
        }

    override fun updatePausedMark(
        transaction: StoreTransaction,
        id: ID,
        paused: Boolean,
    ): Boolean =
        runLocked(transaction) {
            val row = cycleRows[id]?.takeIf { it.status == CycleStatus.PLANNED && it.paused != paused } ?: return false
            row.paused = paused
            row.version++
            true
        }

    override fun replanCycle(
        transaction: StoreTransaction,
        id: ID,
        startsAt: Instant?,
        predecessorId: ID?,
        awaitedPredecessorEnd: AwaitedPredecessorEnd?,
    ): Boolean =
        runLocked(transaction) {
            val row = cycleRows[id]?.takeIf { it.status == CycleStatus.PLANNED } ?: return false
            requirePredecessor(predecessorId)
            row.startsAt = startsAt
            row.predecessorId = predecessorId
            row.awaitedPredecessorEnd = awaitedPredecessorEnd
            row.version++
            true
        }

    /**
     * [lockPredecessor] keeps nothing here, so the write itself, under the lock, refuses a predecessor
     * that retention has removed since the plan read it.
     */
    private fun requirePredecessor(predecessorId: ID?) {
        require(
            predecessorId == null || predecessorId in cycleRows,
        ) { "there is no cycle $predecessorId to start after" }
    }

    /** Whether this planned cycle may start at [now], as the PostgreSQL dialect decides it (ADR 0057, ADR 0061). */
    private fun InMemoryCycleRow<ID>.isDue(now: Instant): Boolean {
        if (status != CycleStatus.PLANNED || paused || startsAt?.isAfter(now) == true) return false
        val after = predecessorId ?: return true
        val predecessorStatus = cycleRows[after]?.status
        val asAsked =
            predecessorStatus == CycleStatus.FINISHED ||
                (predecessorStatus == CycleStatus.CANCELLED && awaitedPredecessorEnd == AwaitedPredecessorEnd.ANY)
        return asAsked && !hasRunningHandler(after)
    }

    /** Whether a task of the cycle [id] is cancelled and still has the lock its handler runs under (ADR 0061). */
    private fun hasRunningHandler(id: ID): Boolean {
        val lane = CycleLaneCodec.encode(id)
        return rows.values.any { it.lane == lane && it.status == TaskStatus.CANCELLED && it.lockedBy != null }
    }

    override val isQueryInsertSupported: Boolean
        get() = false

    override fun insertTasksFromQuery(
        transaction: StoreTransaction,
        querySql: String,
        columns: List<PayloadColumn>,
        lane: String,
        taskTemplate: NewTask<ID>,
        resourceSql: String?,
    ): Int =
        throw UnsupportedOperationException(
            "the in-memory store cannot run a query; use CycleTaskDefinition.of(payloads)",
        )

    override fun setLimit(
        transaction: StoreTransaction,
        limit: ResourceLimit,
    ) {
        runLocked(transaction) { limits[limit.name] = limit.maxRunning }
    }

    override fun seedLimit(
        transaction: StoreTransaction,
        limit: ResourceLimit,
    ) {
        runLocked(transaction) { limits.putIfAbsent(limit.name, limit.maxRunning) }
    }

    override fun removeLimit(
        transaction: StoreTransaction,
        name: String,
    ): Boolean = runLocked(transaction) { limits.remove(name) != null }

    override fun readLimits(transaction: StoreTransaction): List<ResourceLimit> =
        runLocked(transaction) { limits.map { ResourceLimit(it.key, it.value) }.sortedBy { it.name } }

    override fun acquireClaimLock(transaction: StoreTransaction) {
        // one process, one lock object: claims are exact without it
        runLocked(transaction) {}
    }

    override fun findCycle(
        transaction: StoreTransaction,
        id: ID,
    ): CycleRecord<ID>? = runLocked(transaction) { cycleRows[id]?.toRecord() }

    /** One process and no transaction: the row is read, nothing is kept; the write checks again. */
    override fun lockPredecessor(
        transaction: StoreTransaction,
        id: ID,
    ): CycleRecord<ID>? = findCycle(transaction, id)

    /** One process and one lock object: the row is read, and the lock of the store is the lock. */
    override fun lockCycle(
        transaction: StoreTransaction,
        lane: String,
    ): CycleRecord<ID>? =
        runLocked(transaction) {
            cycleRows.values.firstOrNull { CycleLaneCodec.encode(it.id) == lane }?.toRecord()
        }

    override fun updateCycleStatus(
        transaction: StoreTransaction,
        id: ID,
        fromStatuses: Collection<CycleStatus>,
        toStatus: CycleStatus,
        now: Instant,
    ): CycleStatus? =
        runLocked(transaction) {
            val row = cycleRows[id]?.takeIf { it.status in fromStatuses } ?: return null
            val previousStatus = row.status
            row.status = toStatus
            row.finishedAt = now.takeIf { toStatus.isFinal }
            row.version++
            previousStatus
        }

    override fun holdLane(
        transaction: StoreTransaction,
        lane: String,
        reason: String,
        now: Instant,
    ): Int =
        runLocked(transaction) {
            rows.values
                .filter { it.lane == lane && it.status in OperatorMoveUtils.pausableStatuses }
                .onEach { it.moveTo(TaskStatus.ON_HOLD, reason, now) }
                .size
        }

    override fun resumeLaneAfterPause(
        transaction: StoreTransaction,
        lane: String,
        reason: String,
        now: Instant,
    ): Int =
        runLocked(transaction) {
            rows.values
                .filter { it.lane == lane && it.status == TaskStatus.ON_HOLD && it.statusReason == reason }
                .onEach { it.resumeRow(now) }
                .size
        }

    override fun cancelLane(
        transaction: StoreTransaction,
        lane: String,
        now: Instant,
    ): Int =
        runLocked(transaction) {
            rows.values
                .filter { it.lane == lane && it.status in OperatorMoveUtils.cancellableStatuses }
                .onEach { it.moveTo(TaskStatus.CANCELLED, null, now) }
                .size
        }

    override fun countTasksByStatus(
        transaction: StoreTransaction,
        lane: String,
    ): Map<TaskStatus, Int> =
        runLocked(transaction) {
            rows.values
                .filter { it.lane == lane }
                .groupingBy { it.status }
                .eachCount()
        }

    override fun finishCycles(
        transaction: StoreTransaction,
        now: Instant,
    ): List<FinishedCycle<ID>> =
        runLocked(transaction) {
            cycleRows.values
                .filter { cycle ->
                    cycle.status in FINISHABLE_STATUSES &&
                        rows.values.none {
                            it.lane == CycleLaneCodec.encode(cycle.id) &&
                                it.status in OperatorMoveUtils.unfinishedStatuses
                        }
                }.map { cycle ->
                    cycle.status = CycleStatus.FINISHED
                    cycle.finishedAt = now
                    cycle.version++
                    val lane = CycleLaneCodec.encode(cycle.id)
                    val failedTaskCount = rows.values.count { it.lane == lane && it.status == TaskStatus.FAILED }
                    FinishedCycle(cycle.id, cycle.taskType, now, failedTaskCount)
                }
        }

    override fun deleteFinishedCycles(
        transaction: StoreTransaction,
        taskType: String,
        finishedBefore: Instant,
        limit: Int,
    ): Int =
        runLocked(transaction) {
            cycleRows.values
                .filter { cycle ->
                    cycle.taskType == taskType && cycle.status.isFinal &&
                        cycle.finishedAt?.isBefore(finishedBefore) == true &&
                        rows.values.none { it.lane == CycleLaneCodec.encode(cycle.id) } &&
                        cycleRows.values.none { it.status == CycleStatus.PLANNED && it.predecessorId == cycle.id }
                }.take(limit.coerceAtLeast(0))
                .onEach { cycleRows.remove(it.id) }
                .size
        }

    private fun findRunningRow(
        id: ID,
        version: Long,
    ): InMemoryRow<ID>? = rows[id]?.takeIf { it.status == TaskStatus.RUNNING && it.version == version }

    private companion object {
        val FINISHABLE_STATUSES = CycleStatusTransitionUtils.getSourcesOf(CycleStatus.FINISHED)
    }
}

/** Ids of every supported id type are comparable: Long and UUID. */
@Suppress("UNCHECKED_CAST")
private fun Any.asComparable(): Comparable<Any> = this as Comparable<Any>
