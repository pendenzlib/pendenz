package io.github.pendenzlib.cycle

import java.time.Instant

/**
 * A cycle row, as read back.
 *
 * @property startsAt the time before which a planned cycle does not start, or null (ADR 0057).
 * @property predecessorId the cycle a planned cycle waits for, or null.
 * @property awaitedPredecessorEnd how that cycle has to have ended; null without one, and for a row written with SQL
 *   that left it out, which reads as [AwaitedPredecessorEnd.FINISHED].
 * @property startedAt when the cycle got its tasks; null while it is PLANNED and for a planned cycle that was
 *   cancelled.
 * @property paused whether the cycle, while it is PLANNED, is kept from starting (ADR 0064). Not the status
 *   [CycleStatus.PAUSED], which a started cycle has; without meaning for a cycle that is not PLANNED.
 */
@Suppress("LongParameterList") // one parameter per mapped column, by design
public class CycleRecord<ID : Any>(
    public val id: ID,
    public val taskType: String,
    public val status: CycleStatus,
    public val description: String?,
    public val createdAt: Instant,
    public val createdBy: String?,
    public val finishedAt: Instant?,
    public val version: Long,
    public val startsAt: Instant?,
    public val predecessorId: ID?,
    public val awaitedPredecessorEnd: AwaitedPredecessorEnd?,
    public val startedAt: Instant?,
    public val paused: Boolean,
) {
    override fun toString(): String =
        "CycleRecord(id=$id, taskType=$taskType, status=$status, description=$description)"

    public companion object {
        /**
         * A builder for a test that needs a record without a store (ADR 0083). What is not set has the value of a new
         * row: the version is 0, `paused` is false and everything else is null. It does not check that the values fit
         * each other.
         */
        @JvmStatic
        public fun <ID : Any> builder(
            id: ID,
            taskType: String,
            status: CycleStatus,
            createdAt: Instant,
        ): Builder<ID> = Builder(id, taskType, status, createdAt)
    }

    /** Builds a [CycleRecord]; what is not set has the default named at [builder]. */
    public class Builder<ID : Any> internal constructor(
        private val id: ID,
        private val taskType: String,
        private val status: CycleStatus,
        private val createdAt: Instant,
    ) {
        private var description: String? = null
        private var createdBy: String? = null
        private var finishedAt: Instant? = null
        private var version: Long = 0
        private var startsAt: Instant? = null
        private var predecessorId: ID? = null
        private var awaitedPredecessorEnd: AwaitedPredecessorEnd? = null
        private var startedAt: Instant? = null
        private var paused: Boolean = false

        public fun description(value: String?): Builder<ID> = apply { description = value }

        public fun createdBy(value: String?): Builder<ID> = apply { createdBy = value }

        public fun finishedAt(value: Instant?): Builder<ID> = apply { finishedAt = value }

        public fun version(value: Long): Builder<ID> = apply { version = value }

        public fun startsAt(value: Instant?): Builder<ID> = apply { startsAt = value }

        public fun predecessorId(value: ID?): Builder<ID> = apply { predecessorId = value }

        public fun awaitedPredecessorEnd(value: AwaitedPredecessorEnd?): Builder<ID> =
            apply {
                awaitedPredecessorEnd =
                    value
            }

        public fun startedAt(value: Instant?): Builder<ID> = apply { startedAt = value }

        public fun paused(value: Boolean): Builder<ID> = apply { paused = value }

        public fun build(): CycleRecord<ID> =
            CycleRecord(
                id = id,
                taskType = taskType,
                status = status,
                description = description,
                createdAt = createdAt,
                createdBy = createdBy,
                finishedAt = finishedAt,
                version = version,
                startsAt = startsAt,
                predecessorId = predecessorId,
                awaitedPredecessorEnd = awaitedPredecessorEnd,
                startedAt = startedAt,
                paused = paused,
            )
    }
}
