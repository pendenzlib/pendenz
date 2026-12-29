package io.github.pendenzlib.cycle

import io.github.pendenzlib.listener.CallerContextProvider
import java.time.Instant

/**
 * The optional attributes of a cycle that is planned: what [CycleService.plan] takes beside the type (ADR 0057,
 * ADR 0063). An instance is a value: it can be kept and passed to many calls. Kotlin callers usually set the
 * attributes in a block on the [Builder] instead; Java callers build one with [builder].
 *
 * @property startsAt the cycle starts no earlier than this; no such condition when null.
 * @property predecessorId the cycle starts after this cycle has ended; no predecessor when null.
 * @property awaitedPredecessorEnd which end of the predecessor counts; [AwaitedPredecessorEnd.FINISHED] when null and
 *   [predecessorId] is set.
 * @property description a text for operators, stored with the cycle.
 * @property createdBy who or what plans the cycle. [CallerContextProvider.resolveActor] when null.
 * @property id the id to store the cycle under; generated when null.
 * @property paused whether the cycle is planned paused: the pass does not start it until [CycleService.resume]
 *   (ADR 0064). The mark is written with the row, so no pass sees the cycle without it.
 */
@Suppress("LongParameterList") // one property per aspect of a plan, by design
public class PlanOptions<ID : Any>(
    public val startsAt: Instant? = null,
    public val predecessorId: ID? = null,
    public val awaitedPredecessorEnd: AwaitedPredecessorEnd? = null,
    public val description: String? = null,
    public val createdBy: String? = null,
    public val id: ID? = null,
    public val paused: Boolean = false,
) {
    /** A builder that starts with the values of these options. */
    public fun toBuilder(): Builder<ID> = Builder(this)

    override fun toString(): String =
        "PlanOptions(startsAt=$startsAt, predecessorId=$predecessorId, awaitedPredecessorEnd=$awaitedPredecessorEnd, " +
            "description=$description, createdBy=$createdBy, id=$id, paused=$paused)"

    /**
     * Collects the attributes of a plan. In Kotlin the properties are assigned, usually in the block of
     * `cycles.plan(type) { ... }`; in Java the functions of the same names are chained.
     *
     * @param planOptions what the builder starts from; an attribute that is not set keeps its value.
     */
    public class Builder<ID : Any> internal constructor(
        planOptions: PlanOptions<ID>,
    ) {
        /** The cycle starts no earlier than this; no such condition when null. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var startsAt: Instant? = planOptions.startsAt

        /** The cycle starts after this cycle has ended; no predecessor when null. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var predecessorId: ID? = planOptions.predecessorId

        /** See [PlanOptions.awaitedPredecessorEnd]. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var awaitedPredecessorEnd: AwaitedPredecessorEnd? = planOptions.awaitedPredecessorEnd

        /** A text for operators, stored with the cycle. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var description: String? = planOptions.description

        /** Who or what plans the cycle. [CallerContextProvider.resolveActor] when null. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var createdBy: String? = planOptions.createdBy

        /** The id to store the cycle under; generated when null. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var id: ID? = planOptions.id

        /** See [PlanOptions.paused]. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var paused: Boolean = planOptions.paused

        /** Sets [PlanOptions.startsAt]. */
        public fun startsAt(startsAt: Instant?): Builder<ID> = apply { this.startsAt = startsAt }

        /** Sets [PlanOptions.predecessorId]. */
        public fun predecessorId(predecessorId: ID?): Builder<ID> = apply { this.predecessorId = predecessorId }

        /** Sets [PlanOptions.awaitedPredecessorEnd]. */
        public fun awaitedPredecessorEnd(awaitedPredecessorEnd: AwaitedPredecessorEnd?): Builder<ID> =
            apply {
                this.awaitedPredecessorEnd =
                    awaitedPredecessorEnd
            }

        /** Sets [PlanOptions.description]. */
        public fun description(description: String?): Builder<ID> = apply { this.description = description }

        /** Sets [PlanOptions.createdBy]. */
        public fun createdBy(createdBy: String?): Builder<ID> = apply { this.createdBy = createdBy }

        /** Sets [PlanOptions.id]. */
        public fun id(id: ID?): Builder<ID> = apply { this.id = id }

        /** Sets [PlanOptions.paused]. */
        public fun paused(paused: Boolean): Builder<ID> = apply { this.paused = paused }

        public fun build(): PlanOptions<ID> =
            PlanOptions(startsAt, predecessorId, awaitedPredecessorEnd, description, createdBy, id, paused)
    }

    public companion object {
        /** A builder that starts with the defaults. */
        @JvmStatic
        public fun <ID : Any> builder(): Builder<ID> = Builder(PlanOptions())
    }
}
