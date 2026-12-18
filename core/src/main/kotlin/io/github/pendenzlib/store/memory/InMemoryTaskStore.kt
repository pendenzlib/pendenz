package io.github.pendenzlib.store.memory

import io.github.pendenzlib.Backlog
import io.github.pendenzlib.FINISHED_STATUSES
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskRecord
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.cycle.CycleLane
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleStatusTransitions
import io.github.pendenzlib.cycle.FinishedCycle
import io.github.pendenzlib.cycle.PredecessorEnd
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.resource.ResourceLimit
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.CalledOffCycle
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.ClaimTerms
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.CycleRecurrenceStore
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.DueCycle
import io.github.pendenzlib.store.ExecutionTimeoutStore
import io.github.pendenzlib.store.ExpiredLock
import io.github.pendenzlib.store.InsertedTask
import io.github.pendenzlib.store.NewCycle
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.OperatorMoves
import io.github.pendenzlib.store.Outcome
import io.github.pendenzlib.store.ResourceBlockStore
import io.github.pendenzlib.store.ResourceFilter
import io.github.pendenzlib.store.ResourceLimitStore
import io.github.pendenzlib.store.ResourceRateStore
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.likeRegex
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
 * A connection handed to [adopt] is ignored, so code that enqueues inside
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
    private val blocks = InMemoryResourceBlockStore { tx -> require(tx === NoTransaction) { foreign(tx) } }
    private val rates = InMemoryResourceRateStore { tx -> require(tx === NoTransaction) { foreign(tx) } }
    private val recurrences =
        InMemoryCycleRecurrenceStore(lock, { tx -> require(tx === NoTransaction) { foreign(tx) } }) { type, createdBy ->
            cycleRows.values.any { it.type == type && it.createdBy == createdBy && !it.status.isFinal }
        }
    private val timeouts = InMemoryExecutionTimeoutStore { tx -> require(tx === NoTransaction) { foreign(tx) } }
    private val sequence = AtomicLong()

    /** Cycles count on their own, as the cycle table's identity column does. */
    private val cycleSequence = AtomicLong()

    /** Compiled once per limit name; the claim matches them under the lock. */
    private val patterns = HashMap<String, Regex>()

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

    /** Recurrences are always available in memory, under the lock of the store (ADR 0059). */
    override val cycleRecurrences: CycleRecurrenceStore
        get() = recurrences

    /** Cycles are always available in memory; the query form is not, there is no database to run it. */
    override val cycles: CycleStore<ID>
        get() = this

    private object NoTransaction : StoreTransaction

    override suspend fun <T> transaction(block: (StoreTransaction) -> T): T = block(NoTransaction)

    override fun adopt(connection: Connection): StoreTransaction = NoTransaction

    /** Runs [block] under the lock, after making sure [tx] is this store's own handle (ADR 0006). */
    private inline fun <T> locked(
        tx: StoreTransaction,
        block: () -> T,
    ): T {
        require(tx === NoTransaction) { foreign(tx) }
        return synchronized(lock, block)
    }

    private fun foreign(tx: StoreTransaction) = "transaction ${tx::class.simpleName} is not from this store"

    private val archive = ArrayList<TaskRecord<ID>>()

    /** Every task in the store, in insertion order, as it is right now. */
    public fun tasks(): List<TaskRecord<ID>> = synchronized(lock) { rows.values.map { it.toRecord() } }

    /** Every task that retention archived, whatever the archive table was called. */
    public fun archived(): List<TaskRecord<ID>> = synchronized(lock) { archive.toList() }

    override fun insert(
        tx: StoreTransaction,
        task: NewTask<ID>,
    ): InsertedTask<ID> =
        locked(tx) {
            val key = task.idempotencyKey
            if (key != null) {
                rows.values
                    .firstOrNull { it.type == task.type && it.idempotencyKey == key }
                    ?.let { return InsertedTask(it.id, false, task.replaceWaiting && it.replaceIfWaiting(task)) }
            }
            val id = task.id ?: idType.generate() ?: idType.fromSequence(sequence.incrementAndGet())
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

    override fun dueIds(
        tx: StoreTransaction,
        now: Instant,
        limit: Int,
        except: Collection<ID>,
    ): List<ID> = locked(tx) { rows.values.dueIds(now, limit, except) }

    override fun promote(
        tx: StoreTransaction,
        ids: Collection<ID>,
        now: Instant,
    ): Int = locked(tx) { ids.mapNotNull { rows[it] }.promoteDue(now) }

    override fun expiredLocks(
        tx: StoreTransaction,
        types: Collection<String>,
        now: Instant,
        limit: Int,
        except: Collection<ID>,
    ): List<ExpiredLock<ID>> =
        locked(tx) {
            rows.values
                .withExpiredLock(types, now, limit, except)
                .map { ExpiredLock(it.claimed(it.runAt, now), it.lockedBy, it.lockedUntil!!) }
        }

    override fun claim(
        tx: StoreTransaction,
        types: Collection<String>,
        limit: Int,
        terms: ClaimTerms,
    ): List<ClaimedTask<ID>> =
        locked(tx) {
            due(terms) { it.type in types }
                .sortedWith(
                    compareByDescending<InMemoryRow<ID>> { it.priority }.thenBy { it.runAt }.thenBy { it.sequence },
                ).claimWithinLimits(limit, terms)
        }

    /** Claims in order, skipping tasks whose resource is at its limit, counting what this call claims too. */
    private fun List<InMemoryRow<ID>>.claimWithinLimits(
        limit: Int,
        terms: ClaimTerms,
    ): List<ClaimedTask<ID>> {
        val claimed = ArrayList<ClaimedTask<ID>>()
        val wanted = limit.coerceAtLeast(0)
        for (row in this) {
            if (claimed.size >= wanted) break
            if (row.mayRun(terms.now)) claimed += row.claimFor(terms.workerId, terms.now, terms.lockedUntil)
        }
        return claimed
    }

    /** Whether one more task of the row's resource may run; this store counts exactly, under its lock. */
    private fun InMemoryRow<ID>.mayRun(now: Instant): Boolean {
        val resource = resource ?: return true
        return running(resource, now) < limitFor(resource)
    }

    override fun runningPerResource(
        tx: StoreTransaction,
        now: Instant,
    ): Map<String, Int> =
        locked(tx) {
            rows.values
                .filter { it.holdsSlot(now) }
                .mapNotNull { it.resource }
                .groupingBy { it }
                .eachCount()
        }

    private fun running(
        resource: String,
        now: Instant,
    ): Int = rows.values.count { it.resource == resource && it.holdsSlot(now) }

    /** Running, or cancelled with a live lock: its handler has not returned yet (ADR 0031). */
    private fun InMemoryRow<ID>.holdsSlot(now: Instant): Boolean =
        status == TaskStatus.RUNNING ||
            (status == TaskStatus.CANCELLED && lockedUntil?.isAfter(now) == true)

    /** The longest matching limit, `LIKE` semantics with `%` and `_`; unlimited without a match. */
    private fun limitFor(resource: String): Int =
        limits.entries
            .filter { (pattern, _) -> patterns.getOrPut(pattern) { likeRegex(pattern) }.matches(resource) }
            .maxByOrNull { it.key.length }
            ?.value ?: Int.MAX_VALUE

    override fun dueGroups(
        tx: StoreTransaction,
        types: Collection<String>,
        terms: ClaimTerms,
    ): List<ClaimGroup> =
        locked(tx) {
            due(terms) { it.type in types && it.mayRun(terms.now) }
                .map { ClaimGroup(it.priority, it.type, it.lane) }
                .distinct()
                // Same order as PostgreSQL: nulls last, so the singles come after the lanes.
                .sortedWith(
                    compareByDescending<ClaimGroup> { it.priority }.thenBy { it.type }.thenBy(nullsLast()) { it.lane },
                )
        }

    override fun claimFromGroup(
        tx: StoreTransaction,
        group: ClaimGroup,
        limit: Int,
        terms: ClaimTerms,
    ): List<ClaimedTask<ID>> =
        locked(tx) {
            due(terms) { it.type == group.type && it.lane == group.lane && it.priority == group.priority }
                .sortedWith(compareBy<InMemoryRow<ID>> { it.runAt }.thenBy { it.sequence })
                .claimWithinLimits(limit, terms)
        }

    /** Pending rows due at the terms' time, leaving out the resources the terms call full. */
    private fun due(
        terms: ClaimTerms,
        matches: (InMemoryRow<ID>) -> Boolean,
    ): List<InMemoryRow<ID>> =
        rows.values.filter {
            it.status == TaskStatus.PENDING && !it.runAt.isAfter(terms.now) &&
                it.resource !in terms.resources.full && !it.blockedBy(terms.resources) && matches(it)
        }

    /** Whether a block pattern of [filter] matches the row's resource (ADR 0035). */
    private fun InMemoryRow<ID>.blockedBy(filter: ResourceFilter): Boolean {
        val resource = resource ?: return false
        return filter.blockedPatterns.any { patterns.getOrPut(it) { likeRegex(it) }.matches(resource) }
    }

    private fun InMemoryRow<ID>.claimFor(
        workerId: String,
        now: Instant,
        lockedUntil: Instant,
    ): ClaimedTask<ID> {
        val dueAt = runAt
        status = TaskStatus.RUNNING
        lockedBy = workerId
        this.lockedUntil = lockedUntil
        finishedAt = null
        attempts++
        version++
        return claimed(dueAt, now)
    }

    private fun InMemoryRow<ID>.claimed(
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
        )

    override fun heartbeat(
        tx: StoreTransaction,
        id: ID,
        expectedVersion: Long,
        lockedUntil: Instant,
    ): Boolean =
        locked(tx) {
            val row = running(id, expectedVersion) ?: return false
            row.lockedUntil = lockedUntil
            true
        }

    override fun holdCancelled(
        tx: StoreTransaction,
        id: ID,
        workerId: String,
        lockedUntil: Instant,
    ): Boolean =
        locked(tx) {
            val row = cancelledFor(id, workerId) ?: return false
            row.lockedUntil = lockedUntil
            true
        }

    override fun unlockCancelled(
        tx: StoreTransaction,
        id: ID,
        workerId: String,
    ): Boolean =
        locked(tx) {
            val row = cancelledFor(id, workerId) ?: return false
            row.lockedBy = null
            row.lockedUntil = null
            true
        }

    override fun unlockExpiredCancelled(
        tx: StoreTransaction,
        now: Instant,
    ): Int =
        locked(tx) {
            rows.values
                .filter { it.status == TaskStatus.CANCELLED && it.lockedUntil?.isBefore(now) == true }
                .onEach {
                    it.lockedBy = null
                    it.lockedUntil = null
                }.size
        }

    private fun cancelledFor(
        id: ID,
        workerId: String,
    ): InMemoryRow<ID>? = rows[id]?.takeIf { it.status == TaskStatus.CANCELLED && it.lockedBy == workerId }

    override fun finish(
        tx: StoreTransaction,
        id: ID,
        expectedVersion: Long,
        outcome: Outcome,
        now: Instant,
    ): Boolean =
        locked(tx) {
            val row = running(id, expectedVersion) ?: return false
            row.provenance = outcome.provenance
            when (outcome) {
                is Outcome.Succeeded -> row.settle(TaskStatus.SUCCEEDED, null, now, outcome.result)
                is Outcome.Rejected -> row.settle(TaskStatus.FAILED, null, now, outcome.result, outcome.reason)
                is Outcome.Failed -> row.settle(TaskStatus.FAILED, outcome.error, now, null)
                is Outcome.HandedOver -> row.settle(TaskStatus.ON_HOLD, null, null, null, outcome.reason, true)
                is Outcome.Retry -> row.settle(TaskStatus.SCHEDULED, outcome.error, null, null)
                is Outcome.Deferred -> row.settle(TaskStatus.SCHEDULED, null, null, null, outcome.reason, true)
            }
            when (outcome) {
                is Outcome.Retry -> row.runAt = outcome.runAt
                is Outcome.Deferred -> row.runAt = outcome.runAt.also { row.attempts-- }
                else -> Unit
            }
            true
        }

    override fun release(
        tx: StoreTransaction,
        id: ID,
        expectedVersion: Long,
    ): Boolean =
        locked(tx) {
            val row = running(id, expectedVersion) ?: return false
            row.status = TaskStatus.PENDING
            row.unlock()
            true
        }

    override fun find(
        tx: StoreTransaction,
        id: ID,
    ): TaskRecord<ID>? = locked(tx) { rows[id]?.toRecord() }

    override fun search(
        tx: StoreTransaction,
        query: TaskQuery,
    ): List<TaskRecord<ID>> =
        locked(tx) {
            val newestFirst =
                compareByDescending<InMemoryRow<ID>> { it.createdAt }.thenByDescending {
                    it.id
                        .comparable()
                }
            val cursor = query.olderThan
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
                        (it.createdAt == cursor.createdAt && it.id.comparable() < cursor.id.comparable())
                }.sortedWith(newestFirst)
                .take(query.limit)
                .map { it.toRecord() }
                .toList()
        }

    override fun backlog(
        tx: StoreTransaction,
        now: Instant,
    ): List<Backlog> =
        locked(tx) {
            val rows =
                rows.values
                    .filter { !it.status.isFinished }
                    .groupBy { it.type to it.status }
                    .map { (key, group) ->
                        val due = group.map { it.runAt }.filter { !it.isAfter(now) }
                        Backlog.Row(key.first, key.second, group.size.toLong(), due.minOrNull())
                    }
            Backlog.of(rows)
        }

    override fun move(
        tx: StoreTransaction,
        id: ID,
        from: Collection<TaskStatus>,
        to: TaskStatus,
        reason: String?,
        now: Instant,
    ): TaskStatus? =
        locked(tx) {
            val row = rows[id]?.takeIf { it.status in from } ?: return null
            if (!OperatorMoves.movable(row.status, row.lockedBy)) return null
            val left = row.status
            row.moveTo(to, reason, now)
            left
        }

    override fun resume(
        tx: StoreTransaction,
        id: ID,
        actor: String,
        now: Instant,
    ): Boolean =
        locked(tx) {
            val row = rows[id]?.takeIf { it.status == TaskStatus.ON_HOLD } ?: return false
            row.resume(actor, now)
            true
        }

    override fun resumeLane(
        tx: StoreTransaction,
        lane: String,
        reason: String,
        actor: String,
        now: Instant,
    ): Int =
        locked(tx) {
            rows.values
                .filter { it.lane == lane && it.status == TaskStatus.ON_HOLD && it.statusReason == reason }
                .onEach { it.resume(actor, now) }
                .size
        }

    private fun InMemoryRow<ID>.resume(
        actor: String,
        now: Instant,
    ) {
        release(now)
        resumedBy = actor
        resumedAt = now
    }

    /** An operator's move, as [OperatorMoves] describes it. */
    private fun InMemoryRow<ID>.moveTo(
        to: TaskStatus,
        reason: String?,
        now: Instant,
    ) {
        status = to
        finishedAt = now.takeIf { to.isFinished }
        statusReason = OperatorMoves.statusReason(to, reason, statusReason)
        runAt = OperatorMoves.runAt(to, runAt, now)
        if (OperatorMoves.keepsLock(to)) version++ else unlock()
    }

    /** Back to PENDING when due, to SCHEDULED when the run time lies ahead, as [OperatorMoves] describes it. */
    private fun InMemoryRow<ID>.release(now: Instant) {
        status = OperatorMoves.released(runAt, now)
        statusReason = null
        finishedAt = null
        unlock()
    }

    override fun deleteFinished(
        tx: StoreTransaction,
        type: String,
        finishedBefore: Instant,
        limit: Int,
    ): Int = deleteFinished(tx, type, FINISHED_STATUSES, finishedBefore, limit)

    override fun deleteFinished(
        tx: StoreTransaction,
        type: String,
        statuses: Set<TaskStatus>,
        finishedBefore: Instant,
        limit: Int,
    ): Int = locked(tx) { expired(type, statuses, finishedBefore, limit).onEach { rows.remove(it.id) }.size }

    override fun archiveFinished(
        tx: StoreTransaction,
        type: String,
        finishedBefore: Instant,
        limit: Int,
        archiveTable: String,
    ): Int = archiveFinished(tx, type, FINISHED_STATUSES, finishedBefore, limit, archiveTable)

    override fun archiveFinished(
        tx: StoreTransaction,
        type: String,
        statuses: Set<TaskStatus>,
        finishedBefore: Instant,
        limit: Int,
        archiveTable: String,
    ): Int =
        locked(tx) {
            expired(type, statuses, finishedBefore, limit)
                .onEach {
                    rows.remove(it.id)
                    archive += it.toRecord()
                }.size
        }

    private fun expired(
        type: String,
        statuses: Set<TaskStatus>,
        finishedBefore: Instant,
        limit: Int,
    ): List<InMemoryRow<ID>> =
        rows.values
            .filter { it.type == type && it.status.isFinished && it.status in statuses }
            .filter { (it.finishedAt ?: it.createdAt).isBefore(finishedBefore) }
            .take(limit.coerceAtLeast(0))

    override fun insertCycle(
        tx: StoreTransaction,
        cycle: NewCycle<ID>,
    ): ID =
        locked(tx) {
            requirePredecessor(cycle.startsAfter)
            val id = cycle.id ?: idType.generate() ?: idType.fromSequence(cycleSequence.incrementAndGet())
            require(id !in cycleRows) { "a cycle with id $id already exists" }
            cycleRows[id] =
                InMemoryCycleRow(
                    id,
                    cycle.type,
                    cycle.description,
                    cycle.createdAt,
                    cycle.createdBy,
                    cycle.status,
                    cycle.startsAt,
                    cycle.startsAfter,
                    cycle.startsAfterEnd,
                    cycle.startedAt,
                    cycle.paused,
                )
            id
        }

    /**
     * A cycle that has not ended goes before those that have; among several with one creation time, which
     * a clock that stands still gives, the last inserted.
     */
    override fun newestCycle(
        tx: StoreTransaction,
        type: String,
        createdBy: String,
    ): CycleRecord<ID>? =
        locked(tx) {
            cycleRows.values
                .filter { it.type == type && it.createdBy == createdBy }
                .reversed()
                .maxWithOrNull(compareBy<InMemoryCycleRow<ID>> { !it.status.isFinal }.thenBy { it.createdAt })
                ?.toRecord()
        }

    override fun latestCycleEnd(
        tx: StoreTransaction,
        type: String,
        createdBy: String,
    ): Instant? =
        locked(tx) {
            cycleRows.values
                .filter { it.type == type && it.createdBy == createdBy && it.status.isFinal }
                .mapNotNull { it.finishedAt }
                .maxOrNull()
        }

    override fun dueCycles(
        tx: StoreTransaction,
        types: Collection<String>,
        now: Instant,
    ): List<DueCycle<ID>> =
        locked(tx) {
            cycleRows.values
                .filter { it.type in types && it.isDue(now) }
                .sortedBy { it.id.comparable() }
                .map { DueCycle(it.id, it.type) }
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
    override fun <T> startOfPlannedCycle(
        tx: StoreTransaction,
        id: ID,
        start: () -> T,
    ): T =
        locked(tx) {
            val lane = CycleLane.of(id)
            val before = rows.values.filter { it.lane == lane }.mapTo(HashSet()) { it.id }
            val behind = cycleRows.values.filter { it.startsAfter == id }.mapTo(HashSet()) { it.id }
            var started = false
            try {
                start().also { started = true }
            } finally {
                if (!started) {
                    rows.values.removeIf { it.lane == lane && it.id !in before }
                    // The successors a rule planned behind the cycle in this start (ADR 0067)
                    cycleRows.values.removeIf {
                        it.status == CycleStatus.PLANNED && it.startsAfter == id && it.id !in behind
                    }
                }
            }
        }

    override fun callOffSuccessors(
        tx: StoreTransaction,
        creatorPrefix: String,
        now: Instant,
    ): List<CalledOffCycle<ID>> =
        locked(tx) {
            cycleRows.values
                .filter { it.status == CycleStatus.PLANNED && !it.paused && it.startsAfterEnd != PredecessorEnd.ANY }
                .filter { it.createdBy?.startsWith(creatorPrefix) == true }
                .filter { waiting -> waiting.startsAfter?.let { cycleRows[it]?.status } == CycleStatus.CANCELLED }
                .map {
                    it.status = CycleStatus.CANCELLED
                    it.finishedAt = now
                    it.version++
                    CalledOffCycle(it.id, it.type, it.createdBy.orEmpty())
                }
        }

    /** One process and one lock object: the row is read; [startOfPlannedCycle] holds the lock over a start. */
    override fun lockDueCycle(
        tx: StoreTransaction,
        id: ID,
        now: Instant,
    ): CycleRecord<ID>? = locked(tx) { cycleRows[id]?.takeIf { it.isDue(now) }?.toRecord() }

    override fun startPlannedCycle(
        tx: StoreTransaction,
        id: ID,
        now: Instant,
    ): Boolean =
        locked(tx) {
            val row = cycleRows[id]?.takeIf { it.status == CycleStatus.PLANNED } ?: return false
            row.status = CycleStatus.ACTIVE
            row.startedAt = now
            row.version++
            true
        }

    override fun pausePlannedCycle(
        tx: StoreTransaction,
        id: ID,
        paused: Boolean,
    ): Boolean =
        locked(tx) {
            val row = cycleRows[id]?.takeIf { it.status == CycleStatus.PLANNED && it.paused != paused } ?: return false
            row.paused = paused
            row.version++
            true
        }

    override fun replanCycle(
        tx: StoreTransaction,
        id: ID,
        startsAt: Instant?,
        startsAfter: ID?,
        startsAfterEnd: PredecessorEnd?,
    ): Boolean =
        locked(tx) {
            val row = cycleRows[id]?.takeIf { it.status == CycleStatus.PLANNED } ?: return false
            requirePredecessor(startsAfter)
            row.startsAt = startsAt
            row.startsAfter = startsAfter
            row.startsAfterEnd = startsAfterEnd
            row.version++
            true
        }

    /**
     * [lockPredecessor] keeps nothing here, so the write itself, under the lock, refuses a predecessor
     * that retention has removed since the plan read it.
     */
    private fun requirePredecessor(startsAfter: ID?) {
        require(startsAfter == null || startsAfter in cycleRows) { "there is no cycle $startsAfter to start after" }
    }

    /** Whether this planned cycle may start at [now], as the PostgreSQL dialect decides it (ADR 0057, ADR 0061). */
    private fun InMemoryCycleRow<ID>.isDue(now: Instant): Boolean {
        if (status != CycleStatus.PLANNED || paused || startsAt?.isAfter(now) == true) return false
        val after = startsAfter ?: return true
        val ended = cycleRows[after]?.status
        val asAsked =
            ended == CycleStatus.FINISHED || (ended == CycleStatus.CANCELLED && startsAfterEnd == PredecessorEnd.ANY)
        return asAsked && !hasRunningHandler(after)
    }

    /** Whether a task of the cycle [id] is cancelled and still has the lock its handler runs under (ADR 0061). */
    private fun hasRunningHandler(id: ID): Boolean {
        val lane = CycleLane.of(id)
        return rows.values.any { it.lane == lane && it.status == TaskStatus.CANCELLED && it.lockedBy != null }
    }

    override val runsQueries: Boolean
        get() = false

    override fun insertTasksFromQuery(
        tx: StoreTransaction,
        query: String,
        columns: List<PayloadColumn>,
        lane: String,
        fixed: NewTask<ID>,
        resourceSql: String?,
    ): Int = throw UnsupportedOperationException("the in-memory store cannot run a query; use CycleTasks.of(payloads)")

    override fun setLimit(
        tx: StoreTransaction,
        limit: ResourceLimit,
    ) {
        locked(tx) { limits[limit.name] = limit.maxRunning }
    }

    override fun seedLimit(
        tx: StoreTransaction,
        limit: ResourceLimit,
    ) {
        locked(tx) { limits.putIfAbsent(limit.name, limit.maxRunning) }
    }

    override fun removeLimit(
        tx: StoreTransaction,
        name: String,
    ): Boolean = locked(tx) { limits.remove(name) != null }

    override fun limits(tx: StoreTransaction): List<ResourceLimit> =
        locked(tx) { limits.map { ResourceLimit(it.key, it.value) }.sortedBy { it.name } }

    override fun lockClaims(tx: StoreTransaction) {
        // one process, one lock object: claims are exact without it
        locked(tx) {}
    }

    override fun findCycle(
        tx: StoreTransaction,
        id: ID,
    ): CycleRecord<ID>? = locked(tx) { cycleRows[id]?.toRecord() }

    /** One process and no transaction: the row is read, nothing is kept; the write checks again. */
    override fun lockPredecessor(
        tx: StoreTransaction,
        id: ID,
    ): CycleRecord<ID>? = findCycle(tx, id)

    /** One process and one lock object: the row is read, and the lock of the store is the lock. */
    override fun lockCycle(
        tx: StoreTransaction,
        lane: String,
    ): CycleRecord<ID>? = locked(tx) { cycleRows.values.firstOrNull { CycleLane.of(it.id) == lane }?.toRecord() }

    override fun updateCycleStatus(
        tx: StoreTransaction,
        id: ID,
        from: Collection<CycleStatus>,
        to: CycleStatus,
        now: Instant,
    ): CycleStatus? =
        locked(tx) {
            val row = cycleRows[id]?.takeIf { it.status in from } ?: return null
            val left = row.status
            row.status = to
            row.finishedAt = now.takeIf { to.isFinal }
            row.version++
            left
        }

    override fun holdLane(
        tx: StoreTransaction,
        lane: String,
        reason: String,
        now: Instant,
    ): Int =
        locked(tx) {
            rows.values
                .filter { it.lane == lane && it.status in OperatorMoves.pausable }
                .onEach { it.moveTo(TaskStatus.ON_HOLD, reason, now) }
                .size
        }

    override fun releaseLane(
        tx: StoreTransaction,
        lane: String,
        reason: String,
        now: Instant,
    ): Int =
        locked(tx) {
            rows.values
                .filter { it.lane == lane && it.status == TaskStatus.ON_HOLD && it.statusReason == reason }
                .onEach { it.release(now) }
                .size
        }

    override fun cancelLane(
        tx: StoreTransaction,
        lane: String,
        now: Instant,
    ): Int =
        locked(tx) {
            rows.values
                .filter { it.lane == lane && it.status in OperatorMoves.cancellable }
                .onEach { it.moveTo(TaskStatus.CANCELLED, null, now) }
                .size
        }

    override fun countLane(
        tx: StoreTransaction,
        lane: String,
    ): Map<TaskStatus, Int> =
        locked(tx) {
            rows.values
                .filter { it.lane == lane }
                .groupingBy { it.status }
                .eachCount()
        }

    override fun finishCycles(
        tx: StoreTransaction,
        now: Instant,
    ): List<FinishedCycle<ID>> =
        locked(tx) {
            cycleRows.values
                .filter { cycle ->
                    cycle.status in FINISHABLE &&
                        rows.values.none {
                            it.lane == CycleLane.of(cycle.id) && it.status in OperatorMoves.unfinished
                        }
                }.map { cycle ->
                    cycle.status = CycleStatus.FINISHED
                    cycle.finishedAt = now
                    cycle.version++
                    val lane = CycleLane.of(cycle.id)
                    val failed = rows.values.count { it.lane == lane && it.status == TaskStatus.FAILED }
                    FinishedCycle(cycle.id, cycle.type, now, failed)
                }
        }

    override fun deleteFinishedCycles(
        tx: StoreTransaction,
        type: String,
        finishedBefore: Instant,
        limit: Int,
    ): Int =
        locked(tx) {
            cycleRows.values
                .filter { cycle ->
                    cycle.type == type && cycle.status.isFinal && cycle.finishedAt?.isBefore(finishedBefore) == true &&
                        rows.values.none { it.lane == CycleLane.of(cycle.id) } &&
                        cycleRows.values.none { it.status == CycleStatus.PLANNED && it.startsAfter == cycle.id }
                }.take(limit.coerceAtLeast(0))
                .onEach { cycleRows.remove(it.id) }
                .size
        }

    private fun running(
        id: ID,
        version: Long,
    ): InMemoryRow<ID>? = rows[id]?.takeIf { it.status == TaskStatus.RUNNING && it.version == version }

    private companion object {
        val FINISHABLE = CycleStatusTransitions.sourcesOf(CycleStatus.FINISHED)
    }
}

/** Ids of every supported id type are comparable: Long and UUID. */
@Suppress("UNCHECKED_CAST")
private fun Any.comparable(): Comparable<Any> = this as Comparable<Any>
