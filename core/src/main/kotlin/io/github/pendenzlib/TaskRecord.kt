package io.github.pendenzlib

import java.time.Instant

/**
 * A task row, as read back: what [Pendenz.find] and [Pendenz.readTasks]
 * return. It shows the row at the time of the read and does not follow
 * later changes.
 *
 * @property id the row's id.
 * @property type the name of the task type.
 * @property status where the task stands, see [TaskStatus].
 * @property payload the payload columns by name, as stored; [TaskType.decode] turns them into the payload.
 * @property runAt when the task is due; for a retry or a deferral, the time of the next run.
 * @property attempts how many attempts the task has used, the running one included; 0 before the first. A run
 *   the handler deferred is not counted, and a restart keeps the number.
 * @property lastError the text the last failed attempt left; a success clears it. Null when there is none.
 * @property lockedBy the id of the worker that runs the task, null when none does. A cancelled task keeps it
 *   until its handler has returned.
 * @property lockedUntil when the lock of that worker expires unless a heartbeat extends it; null without a lock.
 * @property version the optimistic lock: incremented by every change of the row except one that only extends or
 *   clears a lock.
 * @property createdAt when the task was inserted.
 * @property idempotencyKey the key given at the enqueue, unique per task type; null when none was given.
 * @property createdBy who or what enqueued the task, null when not given.
 * @property payloadVersion the [TaskType.version] the payload was written with.
 * @property finishedAt when the task became SUCCEEDED, FAILED or CANCELLED; null while it is not finished.
 * @property lane the fairness group within the type, null for a task of no group; the tasks of a cycle share one.
 * @property priority higher runs first.
 * @property resource what the task runs against, for concurrency limits; null for none.
 * @property resumedBy who resumed the task last; null when nobody has. Not a history: a later resume overwrites it, and
 *   it stays through a later hold, through the resume of a paused cycle, through a cancel and a restart until a
 *   repeated enqueue that replaces the task clears it (ADR 0044, ADR 0054).
 * @property resumedAt when that resume was; null when there was none.
 * @property parentId the task whose handler enqueued this one, null for a root.
 * @property correlationId the chain this task belongs to, null when none was given.
 * @property result what the handler produced, as JSON, also when the validator refused it; null when there is none.
 * @property provenance what produced the result, as attached with [TaskContext.addProvenance]; empty when nothing was.
 * @property preview what running the task would do, computed by [TaskType.preview] at the enqueue; null for none.
 * @property statusReason why the task is held, cancelled or deferred, or why its result was refused; for a PENDING
 *   task, why its handler reported the resource it waits for as unavailable. Null when no reason was given, and in
 *   every other status; a task cancelled without a reason keeps the one it had.
 */
@Suppress("LongParameterList") // one parameter per mapped column, by design
public class TaskRecord<ID : Any>(
    public val id: ID,
    public val type: String,
    public val status: TaskStatus,
    public val payload: Map<String, Any?>,
    public val runAt: Instant,
    public val attempts: Int,
    public val lastError: String?,
    public val lockedBy: String?,
    public val lockedUntil: Instant?,
    public val version: Long,
    public val createdAt: Instant,
    public val idempotencyKey: String?,
    public val createdBy: String?,
    public val payloadVersion: Int,
    public val finishedAt: Instant?,
    public val lane: String?,
    public val priority: Int,
    public val resource: String?,
    public val resumedBy: String?,
    public val resumedAt: Instant?,
    public val parentId: ID?,
    public val correlationId: String?,
    public val result: String?,
    public val provenance: Map<String, String>,
    public val preview: String?,
    public val statusReason: String?,
) {
    override fun toString(): String =
        "TaskRecord(id=$id, type=$type, status=$status, attempts=$attempts, lane=$lane, lastError=$lastError)"

    public companion object {
        /**
         * A builder for a test that needs a record without a store (ADR 0083). What is not set has the value of a new
         * row: `runAt` is [createdAt], attempts, version and priority are 0, the payload version is 1, payload and
         * provenance are empty and everything else is null. It does not check that the values fit each other.
         *
         * @param id the row's id.
         * @param type the name of the task type.
         * @param status where the task stands.
         */
        @JvmStatic
        public fun <ID : Any> builder(
            id: ID,
            type: String,
            status: TaskStatus,
            createdAt: Instant,
        ): Builder<ID> = Builder(id, type, status, createdAt)
    }

    /**
     * Builds a [TaskRecord]; what is not set has the default named at [builder].
     *
     * @param id the row's id.
     * @param type the name of the task type.
     * @param status where the task stands.
     * @param createdAt when the task was inserted; also its run time unless one is set.
     */
    @Suppress("TooManyFunctions") // one setter per value, by design
    public class Builder<ID : Any> internal constructor(
        private val id: ID,
        private val type: String,
        private val status: TaskStatus,
        private val createdAt: Instant,
    ) {
        private var payload: Map<String, Any?> = emptyMap()
        private var runAt: Instant = createdAt
        private var attempts: Int = 0
        private var lastError: String? = null
        private var lockedBy: String? = null
        private var lockedUntil: Instant? = null
        private var version: Long = 0
        private var idempotencyKey: String? = null
        private var createdBy: String? = null
        private var payloadVersion: Int = 1
        private var finishedAt: Instant? = null
        private var lane: String? = null
        private var priority: Int = 0
        private var resource: String? = null
        private var resumedBy: String? = null
        private var resumedAt: Instant? = null
        private var parentId: ID? = null
        private var correlationId: String? = null
        private var result: String? = null
        private var provenance: Map<String, String> = emptyMap()
        private var preview: String? = null
        private var statusReason: String? = null

        public fun payload(value: Map<String, Any?>): Builder<ID> = apply { payload = value }

        public fun runAt(value: Instant): Builder<ID> = apply { runAt = value }

        public fun attempts(value: Int): Builder<ID> = apply { attempts = value }

        public fun lastError(value: String?): Builder<ID> = apply { lastError = value }

        public fun lockedBy(value: String?): Builder<ID> = apply { lockedBy = value }

        public fun lockedUntil(value: Instant?): Builder<ID> = apply { lockedUntil = value }

        public fun version(value: Long): Builder<ID> = apply { version = value }

        public fun idempotencyKey(value: String?): Builder<ID> = apply { idempotencyKey = value }

        public fun createdBy(value: String?): Builder<ID> = apply { createdBy = value }

        public fun payloadVersion(value: Int): Builder<ID> = apply { payloadVersion = value }

        public fun finishedAt(value: Instant?): Builder<ID> = apply { finishedAt = value }

        public fun lane(value: String?): Builder<ID> = apply { lane = value }

        public fun priority(value: Int): Builder<ID> = apply { priority = value }

        public fun resource(value: String?): Builder<ID> = apply { resource = value }

        public fun resumedBy(value: String?): Builder<ID> = apply { resumedBy = value }

        public fun resumedAt(value: Instant?): Builder<ID> = apply { resumedAt = value }

        public fun parentId(value: ID?): Builder<ID> = apply { parentId = value }

        public fun correlationId(value: String?): Builder<ID> = apply { correlationId = value }

        public fun result(value: String?): Builder<ID> = apply { result = value }

        public fun provenance(value: Map<String, String>): Builder<ID> = apply { provenance = value }

        public fun preview(value: String?): Builder<ID> = apply { preview = value }

        public fun statusReason(value: String?): Builder<ID> = apply { statusReason = value }

        public fun build(): TaskRecord<ID> =
            TaskRecord(
                id = id,
                type = type,
                status = status,
                payload = payload,
                runAt = runAt,
                attempts = attempts,
                lastError = lastError,
                lockedBy = lockedBy,
                lockedUntil = lockedUntil,
                version = version,
                createdAt = createdAt,
                idempotencyKey = idempotencyKey,
                createdBy = createdBy,
                payloadVersion = payloadVersion,
                finishedAt = finishedAt,
                lane = lane,
                priority = priority,
                resource = resource,
                resumedBy = resumedBy,
                resumedAt = resumedAt,
                parentId = parentId,
                correlationId = correlationId,
                result = result,
                provenance = provenance,
                preview = preview,
                statusReason = statusReason,
            )
    }
}
