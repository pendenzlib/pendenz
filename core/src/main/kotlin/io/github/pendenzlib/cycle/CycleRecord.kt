package io.github.pendenzlib.cycle

import java.time.Instant

/**
 * A cycle row, as read back.
 *
 * @property id the row's id.
 * @property taskType the name of the type of the cycle's tasks.
 * @property status where the cycle stands, see [CycleStatus].
 * @property description the text the cycle was started or planned with, for people; null when none was given.
 * @property createdAt when the row was inserted: at the start, or at the plan of a planned cycle.
 * @property createdBy who or what started or planned the cycle; null when neither the call nor the caller context named
 *   anybody. For a cycle a handler started it is the creator of the running task, which may be null.
 * @property finishedAt when the cycle became FINISHED or CANCELLED; null while it has not ended.
 * @property version the optimistic lock, incremented by every change of the row.
 * @property startsAt the time before which a planned cycle does not start, or null (ADR 0057).
 * @property predecessorId the cycle a planned cycle waits for, or null.
 * @property awaitedPredecessorEnd how that cycle has to have ended; null without one, and for a row written with SQL
 *   that left it out, which is treated like [AwaitedPredecessorEnd.FINISHED].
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
         *
         * @param id the row's id.
         * @param taskType the name of the type of the cycle's tasks.
         * @param status where the cycle stands.
         * @param createdAt when the row was inserted.
         */
        @JvmStatic
        public fun <ID : Any> builder(
            id: ID,
            taskType: String,
            status: CycleStatus,
            createdAt: Instant,
        ): Builder<ID> = Builder(id, taskType, status, createdAt)
    }

    /**
     * Builds a [CycleRecord]; what is not set has the default named at [builder].
     *
     * @param id the row's id.
     * @param taskType the name of the type of the cycle's tasks.
     * @param status where the cycle stands.
     * @param createdAt when the row was inserted.
     */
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
