package io.github.pendenzlib.javaapi

import io.github.pendenzlib.cycle.PredecessorEnd
import java.time.Instant

/**
 * The optional parts of planning a cycle (ADR 0057), for callers without
 * named arguments; immutable like [EnqueueOptions]:
 * `PlanOptions.<Long>defaults().startsAt(firstOfJanuary).description("January invoices")`.
 * Without a start time and a predecessor the cycle starts with the next
 * pass for cycles.
 */
@Suppress("LongParameterList") // one property per optional part of a plan
public class PlanOptions<ID : Any> private constructor(
    internal val startsAt: Instant? = null,
    internal val startsAfter: ID? = null,
    internal val startsAfterEnd: PredecessorEnd? = null,
    internal val description: String? = null,
    internal val createdBy: String? = null,
    internal val id: ID? = null,
) {
    /** The time before which the cycle does not start. */
    public fun startsAt(startsAt: Instant): PlanOptions<ID> = copy(startsAt = startsAt)

    /** The cycle that has to be FINISHED before this one starts. */
    public fun startsAfter(cycle: ID): PlanOptions<ID> = copy(startsAfter = cycle, startsAfterEnd = null)

    /** The cycle that has to have ended before this one starts, and how: see [PredecessorEnd]. */
    public fun startsAfter(
        cycle: ID,
        end: PredecessorEnd,
    ): PlanOptions<ID> = copy(startsAfter = cycle, startsAfterEnd = end)

    /** What the cycle is for, shown in its row and progress view. */
    public fun description(description: String): PlanOptions<ID> = copy(description = description)

    /** Who or what plans the cycle; its tasks get it as their creator. */
    public fun createdBy(createdBy: String): PlanOptions<ID> = copy(createdBy = createdBy)

    /** The id to store the cycle under; generated when not set. */
    public fun id(id: ID): PlanOptions<ID> = copy(id = id)

    @Suppress("LongParameterList")
    private fun copy(
        startsAt: Instant? = this.startsAt,
        startsAfter: ID? = this.startsAfter,
        startsAfterEnd: PredecessorEnd? = this.startsAfterEnd,
        description: String? = this.description,
        createdBy: String? = this.createdBy,
        id: ID? = this.id,
    ) = PlanOptions(startsAt, startsAfter, startsAfterEnd, description, createdBy, id)

    public companion object {
        /** Options with nothing set. */
        @JvmStatic
        public fun <ID : Any> defaults(): PlanOptions<ID> = PlanOptions()
    }
}
