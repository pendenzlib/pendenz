package io.github.pendenzlib.store.memory

import io.github.pendenzlib.TaskRecord
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.store.NewTask
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/** A task as [InMemoryTaskStore] keeps it: the columns of the task table as properties. */
@Suppress("LongParameterList") // one parameter per column, by design
internal class InMemoryRow<ID : Any>(
    val id: ID,
    val type: String,
    var status: TaskStatus,
    var payload: Map<String, Any?>,
    var runAt: Instant,
    val createdAt: Instant,
    val idempotencyKey: String?,
    val createdBy: String?,
    var payloadVersion: Int,
    var lane: String?,
    var priority: Int,
    var resource: String?,
    val parentId: ID?,
    val correlationId: String?,
    var preview: String?,
) {
    val sequence: Long = ordinal.incrementAndGet()
    var result: String? = null
    var provenance: Map<String, String> = emptyMap()
    var attempts: Int = 0
    var lastError: String? = null
    var statusReason: String? = null
    var lockedBy: String? = null
    var lockedUntil: Instant? = null
    var version: Long = 0
    var finishedAt: Instant? = null
    var resumedBy: String? = null
    var resumedAt: Instant? = null

    /** Takes [task]'s values when this row waits, as the PostgreSQL dialect does (ADR 0044). */
    fun replaceIfWaiting(task: NewTask<ID>): Boolean {
        if (status != TaskStatus.PENDING && status != TaskStatus.SCHEDULED) return false
        status = task.status
        runAt = task.runAt
        payload = task.payload.toMap()
        payloadVersion = task.payloadVersion
        lane = task.lane
        priority = task.priority
        resource = task.resource
        preview = task.preview
        statusReason = task.statusReason
        resumedBy = null
        resumedAt = null
        version++
        return true
    }

    /** Becomes PENDING, as the promotion of a due task writes it. */
    fun promote() {
        status = TaskStatus.PENDING
        statusReason = null
        version++
    }

    fun unlock() {
        lockedBy = null
        lockedUntil = null
        version++
    }

    /**
     * Writes an outcome's status, error, status reason, finish time and result, and gives up the lock.
     * A hand-over and a deferral did not fail and keep the error of an earlier attempt (ADR 0056).
     */
    fun settle(
        status: TaskStatus,
        error: String?,
        finishedAt: Instant?,
        result: String?,
        reason: String? = null,
        keepsError: Boolean = false,
    ) {
        this.status = status
        if (!keepsError) lastError = error
        statusReason = reason
        this.finishedAt = finishedAt
        this.result = result
        unlock()
    }

    fun toRecord() =
        TaskRecord(
            id,
            type,
            status,
            payload,
            runAt,
            attempts,
            lastError,
            lockedBy,
            lockedUntil,
            version,
            createdAt,
            idempotencyKey,
            createdBy,
            payloadVersion,
            finishedAt,
            lane,
            priority,
            resource,
            resumedBy,
            resumedAt,
            parentId,
            correlationId,
            result,
            provenance,
            preview,
            statusReason,
        )

    private companion object {
        val ordinal = AtomicLong()
    }
}

/** A cycle as [InMemoryTaskStore] keeps it. */
@Suppress("LongParameterList") // one parameter per column, by design
internal class InMemoryCycleRow<ID : Any>(
    val id: ID,
    val type: String,
    val description: String?,
    val createdAt: Instant,
    val createdBy: String?,
    var status: CycleStatus,
    var startsAt: Instant?,
    var predecessorId: ID?,
    var awaitedPredecessorEnd: AwaitedPredecessorEnd?,
    var startedAt: Instant?,
    var paused: Boolean,
) {
    var finishedAt: Instant? = null
    var version: Long = 0

    fun toRecord() =
        CycleRecord(
            id,
            type,
            status,
            description,
            createdAt,
            createdBy,
            finishedAt,
            version,
            startsAt,
            predecessorId,
            awaitedPredecessorEnd,
            startedAt,
            paused,
        )
}

private fun InMemoryRow<*>.isDueForPromotion(now: Instant) = status == TaskStatus.SCHEDULED && !runAt.isAfter(now)

/**
 * The ids of up to [limit] rows a promotion at [now] takes, the longest due first, without [excludedIds]
 * (ADR 0050).
 */
internal fun <ID : Any> Collection<InMemoryRow<ID>>.findDueIds(
    now: Instant,
    limit: Int,
    excludedIds: Collection<ID>,
): List<ID> {
    val leftOut = excludedIds.toSet()
    return filter { it.isDueForPromotion(now) && it.id !in leftOut }
        .sortedWith(compareBy<InMemoryRow<ID>> { it.runAt }.thenBy { it.sequence })
        .take(limit.coerceAtLeast(0))
        .map { it.id }
}

/**
 * Promotes the rows among these that are due at [now] and returns how
 * many (ADR 0050). A row given twice is promoted and counted once, as a
 * statement with `= ANY (?)` does.
 */
internal fun Collection<InMemoryRow<*>>.promoteDue(now: Instant): Int =
    toSet().filter { it.isDueForPromotion(now) }.onEach { it.promote() }.size

/**
 * Up to [limit] running rows of these [types] whose lock expired before
 * [now], the longest expired first, without the ids in [excludedIds].
 */
internal fun <ID : Any> Collection<InMemoryRow<ID>>.findWithExpiredLock(
    types: Collection<String>,
    now: Instant,
    limit: Int,
    excludedIds: Collection<ID>,
): List<InMemoryRow<ID>> {
    val leftOut = excludedIds.toSet()
    return filter { it.status == TaskStatus.RUNNING && it.type in types && it.lockedUntil?.isBefore(now) == true }
        .filter { it.id !in leftOut }
        .sortedBy { it.lockedUntil }
        .take(limit.coerceAtLeast(0))
}
