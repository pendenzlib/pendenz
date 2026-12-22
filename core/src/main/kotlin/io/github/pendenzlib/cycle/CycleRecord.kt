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
    public val type: String,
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
    override fun toString(): String = "CycleRecord(id=$id, type=$type, status=$status, description=$description)"
}
