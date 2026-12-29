package io.github.pendenzlib

import io.github.pendenzlib.listener.CallerContextProvider
import java.time.Instant

/**
 * The optional attributes of an enqueue: what [Pendenz.enqueue] takes beside the type and the payload, and
 * what an [EnqueueRequest] of [Pendenz.enqueueAll] carries (ADR 0063). An instance is a value: it can be
 * kept and passed to many calls. Kotlin callers of `enqueue` usually set the attributes in a block on the
 * [Builder] instead; Java callers build one with [builder].
 *
 * @property runAt when the task is due; now when null.
 * @property id the id to store the task under; generated when null.
 * @property idempotencyKey a key unique per task type. A repeat enqueue with the same key inserts no second
 *   task and returns the existing task's id. The existing task stays as it is, or takes the new values while
 *   it waits, as [TaskType.duplicateKeyAction] says; see ADR 0009.
 * @property createdBy who or what enqueues: a user, a system, an agent. Stored for operators and handlers.
 *   [CallerContextProvider.resolveActor] when null.
 * @property lane the fairness group within the type, for example a tenant; null for a task that belongs to no group,
 *   and those share one turn. Lanes starting with `cycle:` belong to cycles and are refused. Lanes take turns at the
 *   workers, see ADR 0015.
 * @property priority higher runs first, strictly; 0 by default.
 * @property resource what the task runs against, for concurrency limits; the type's choice when null. See
 *   ADR 0017.
 * @property correlationId ties the task and its follow-ups together; see ADR 0019. [CallerContextProvider.resolveCorrelationId]
 *   when null.
 */
@Suppress("LongParameterList") // one property per concept the caller may set, by design
public class EnqueueOptions<ID : Any>(
    public val runAt: Instant? = null,
    public val id: ID? = null,
    public val idempotencyKey: String? = null,
    public val createdBy: String? = null,
    public val lane: String? = null,
    public val priority: Int = 0,
    public val resource: String? = null,
    public val correlationId: String? = null,
) {
    /** A builder that starts with the values of these options. */
    public fun toBuilder(): Builder<ID> = Builder(this)

    override fun toString(): String =
        "EnqueueOptions(runAt=$runAt, id=$id, idempotencyKey=$idempotencyKey, createdBy=$createdBy, " +
            "lane=$lane, priority=$priority, resource=$resource, correlationId=$correlationId)"

    /**
     * Collects the attributes of an enqueue. In Kotlin the properties are assigned, usually in the block of
     * `enqueue(type, payload) { ... }`; in Java the functions of the same names are chained. In the block of a
     * follow-up, [TaskContext.enqueue], the builder starts with the lane and the priority of the running task.
     *
     * @param enqueueOptions what the builder starts from; an attribute that is not set keeps its value.
     */
    public class Builder<ID : Any> internal constructor(
        enqueueOptions: EnqueueOptions<ID>,
    ) {
        /** When the task is due; now when null. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var runAt: Instant? = enqueueOptions.runAt

        /** The id to store the task under; generated when null. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var id: ID? = enqueueOptions.id

        /** See [EnqueueOptions.idempotencyKey]. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var idempotencyKey: String? = enqueueOptions.idempotencyKey

        /** See [EnqueueOptions.createdBy]. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var createdBy: String? = enqueueOptions.createdBy

        /** See [EnqueueOptions.lane]. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var lane: String? = enqueueOptions.lane

        /** Higher runs first, strictly; 0 by default. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var priority: Int = enqueueOptions.priority

        /** See [EnqueueOptions.resource]. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var resource: String? = enqueueOptions.resource

        /** See [EnqueueOptions.correlationId]. */
        @get:JvmSynthetic
        @set:JvmSynthetic
        public var correlationId: String? = enqueueOptions.correlationId

        /** Sets [EnqueueOptions.runAt]. */
        public fun runAt(runAt: Instant?): Builder<ID> = apply { this.runAt = runAt }

        /** Sets [EnqueueOptions.id]. */
        public fun id(id: ID?): Builder<ID> = apply { this.id = id }

        /** Sets [EnqueueOptions.idempotencyKey]. */
        public fun idempotencyKey(idempotencyKey: String?): Builder<ID> = apply { this.idempotencyKey = idempotencyKey }

        /** Sets [EnqueueOptions.createdBy]. */
        public fun createdBy(createdBy: String?): Builder<ID> = apply { this.createdBy = createdBy }

        /** Sets [EnqueueOptions.lane]. */
        public fun lane(lane: String?): Builder<ID> = apply { this.lane = lane }

        /** Sets [EnqueueOptions.priority]. */
        public fun priority(priority: Int): Builder<ID> = apply { this.priority = priority }

        /** Sets [EnqueueOptions.resource]. */
        public fun resource(resource: String?): Builder<ID> = apply { this.resource = resource }

        /** Sets [EnqueueOptions.correlationId]. */
        public fun correlationId(correlationId: String?): Builder<ID> = apply { this.correlationId = correlationId }

        public fun build(): EnqueueOptions<ID> =
            EnqueueOptions(runAt, id, idempotencyKey, createdBy, lane, priority, resource, correlationId)
    }

    public companion object {
        /** A builder that starts with the defaults. */
        @JvmStatic
        public fun <ID : Any> builder(): Builder<ID> = Builder(EnqueueOptions())
    }
}
