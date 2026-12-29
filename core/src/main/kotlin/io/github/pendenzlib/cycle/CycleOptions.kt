package io.github.pendenzlib.cycle

import io.github.pendenzlib.listener.CallerContextProvider

/**
 * The optional attributes of a cycle that is started: what [CycleService.start] takes beside the type and the
 * tasks (ADR 0063). An instance is a value: it can be kept and passed to many calls. Kotlin callers usually
 * set the attributes in a block on the [Builder] instead; Java callers build one with [builder].
 *
 * @property description a text for operators, stored with the cycle.
 * @property createdBy who or what starts the cycle; its tasks get the same creator. [CallerContextProvider.resolveActor]
 *   when null.
 * @property priority the priority of every task of the cycle; higher runs first.
 * @property id the id to store the cycle under; generated when null.
 * @property resource what the tasks of the cycle run against; see [CycleResource].
 * @property correlationId ties the tasks of the cycle and their follow-ups together; see ADR 0019.
 *   [CallerContextProvider.resolveCorrelationId] when null.
 */
@Suppress("LongParameterList") // one property per aspect of a cycle, by design
public class CycleOptions<ID : Any>(
    public val description: String? = null,
    public val createdBy: String? = null,
    public val priority: Int = 0,
    public val id: ID? = null,
    public val resource: CycleResource = CycleResource.Default,
    public val correlationId: String? = null,
) {
    /** A builder that starts with the values of these options. */
    public fun toBuilder(): Builder<ID> = Builder(this)

    override fun toString(): String =
        "CycleOptions(description=$description, createdBy=$createdBy, priority=$priority, id=$id, " +
            "resource=$resource, correlationId=$correlationId)"

    /**
     * Collects the attributes of a cycle. In Kotlin the properties are assigned, usually in the block of
     * `cycles.start(type, tasks) { ... }`; in Java the functions of the same names are chained. In the block of
     * `TaskContext.startCycle` the builder starts with the priority of the running task.
     *
     * @param cycleOptions what the builder starts from; an attribute that is not set keeps its value.
     */
    public class Builder<ID : Any> internal constructor(
        cycleOptions: CycleOptions<ID>,
    ) {
        /** A text for operators, stored with the cycle. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var description: String? = cycleOptions.description

        /** See [CycleOptions.createdBy]. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var createdBy: String? = cycleOptions.createdBy

        /** The priority of every task of the cycle; higher runs first. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var priority: Int = cycleOptions.priority

        /** The id to store the cycle under; generated when null. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var id: ID? = cycleOptions.id

        /** What the tasks of the cycle run against; see [CycleResource]. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var resource: CycleResource = cycleOptions.resource

        /** See [CycleOptions.correlationId]. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var correlationId: String? = cycleOptions.correlationId

        /** Sets [CycleOptions.description]. */
        public fun description(description: String?): Builder<ID> = apply { this.description = description }

        /** Sets [CycleOptions.createdBy]. */
        public fun createdBy(createdBy: String?): Builder<ID> = apply { this.createdBy = createdBy }

        /** Sets [CycleOptions.priority]. */
        public fun priority(priority: Int): Builder<ID> = apply { this.priority = priority }

        /** Sets [CycleOptions.id]. */
        public fun id(id: ID?): Builder<ID> = apply { this.id = id }

        /** Sets [CycleOptions.resource]. */
        public fun resource(resource: CycleResource): Builder<ID> = apply { this.resource = resource }

        /** Sets [CycleOptions.correlationId]. */
        public fun correlationId(correlationId: String?): Builder<ID> = apply { this.correlationId = correlationId }

        public fun build(): CycleOptions<ID> =
            CycleOptions(description, createdBy, priority, id, resource, correlationId)
    }

    public companion object {
        /** A builder that starts with the defaults. */
        @JvmStatic
        public fun <ID : Any> builder(): Builder<ID> = Builder(CycleOptions())
    }
}
