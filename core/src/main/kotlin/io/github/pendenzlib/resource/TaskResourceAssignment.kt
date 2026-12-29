package io.github.pendenzlib.resource

import java.time.Duration

/**
 * How a task type names the resource its tasks run against (ADR 0017).
 * A resource is a text; a row in the resource limit table says how many
 * tasks of it may run at once, a row in the rate table how many may start
 * per window (ADR 0040). `enqueue` may override the type's choice.
 */
public sealed class TaskResourceAssignment<in P : Any> {
    /**
     * The resource of a task with this payload, or null for none.
     *
     * @param payload the payload of the task that is enqueued.
     */
    public abstract fun resolveResource(payload: P): String?

    /** A limit the type wants seeded where the limit table has no row yet, or null. */
    public open val defaultLimit: ResourceLimit? = null

    /** A rate the type wants seeded where the rate table has no row yet, or null (ADR 0040). */
    public open val defaultRate: ResourceRate? = null

    /** No resource: the tasks run as the workers' parallelism allows. The default. */
    public object None : TaskResourceAssignment<Any>() {
        override fun resolveResource(payload: Any): String? = null
    }

    /**
     * The tasks of the type run against [name], unless the enqueue names another resource, or the cycle another or
     * none.
     *
     * @property name the resource the type gives its tasks; not blank.
     * @param maxRunning how many tasks of the resource may run at once; null, the default, seeds no limit.
     * @param maxStarts how many tasks of the resource may start within [period]; null, the default, seeds no rate.
     * @param period the length of the window for [maxStarts]; given together with it or not at all.
     */
    public class Fixed
        @JvmOverloads
        constructor(
            public val name: String,
            maxRunning: Int? = null,
            maxStarts: Int? = null,
            period: Duration? = null,
        ) : TaskResourceAssignment<Any>() {
            init {
                require(name.isNotBlank()) { "resource name must not be blank" }
                requireCompleteRate(maxStarts, period)
            }

            override val defaultLimit: ResourceLimit? = maxRunning?.let { ResourceLimit(name, it) }

            override val defaultRate: ResourceRate? = createRate(name, maxStarts, period)

            override fun resolveResource(payload: Any): String = name
        }

    /**
     * The resource is derived from the payload, for example `"customer:${payload.customerId}"`.
     *
     * @param resolveResource returns the resource for a payload, or null for none.
     * @param pattern the `LIKE` pattern the limit and the rate are seeded for; needed with either, not allowed without.
     * @param maxRunning how many tasks of each resource the pattern matches may run at once; null, the default, seeds
     *   no limit.
     * @param maxStarts how many tasks of each of them may start within [period]; null, the default, seeds no rate.
     * @param period the length of the window for [maxStarts]; given together with it or not at all.
     */
    public class FromPayload<P : Any>
        @JvmOverloads
        constructor(
            resolveResource: (P) -> String?,
            pattern: String? = null,
            maxRunning: Int? = null,
            maxStarts: Int? = null,
            period: Duration? = null,
        ) : TaskResourceAssignment<P>() {
            private val deriveResource: (P) -> String? = resolveResource

            init {
                requireCompleteRate(maxStarts, period)
                require((pattern == null) == (maxRunning == null && maxStarts == null)) {
                    "a pattern goes with a limit or a rate to seed: either needs the pattern, the pattern needs one"
                }
            }

            override val defaultLimit: ResourceLimit? =
                if (pattern != null && maxRunning != null) ResourceLimit(pattern, maxRunning) else null

            override val defaultRate: ResourceRate? = pattern?.let { createRate(it, maxStarts, period) }

            override fun resolveResource(payload: P): String? = deriveResource(payload)
        }

    public companion object {
        @JvmStatic
        public fun none(): TaskResourceAssignment<Any> = None

        /**
         * A shared resource such as `"mail-server"`, with an optional limit and an optional rate to seed;
         * [maxStarts] and [period] go together.
         *
         * @param name the resource the type gives its tasks, unless the enqueue names another, or the cycle another or
         *   none; not blank.
         * @param maxRunning how many tasks of the resource may run at once; null, the default, seeds no limit.
         */
        @JvmStatic
        @JvmOverloads
        public fun fixed(
            name: String,
            maxRunning: Int? = null,
            maxStarts: Int? = null,
            period: Duration? = null,
        ): TaskResourceAssignment<Any> = Fixed(name, maxRunning, maxStarts, period)

        /**
         * A resource per payload, with a limit or a rate to seed for the resources [pattern] matches,
         * for example `fromPayload({ "customer:${it.id}" }, "customer:%", 2)`. Either needs the pattern; without
         * them it is null. [maxStarts] and [period] go together.
         *
         * A cycle over a query has no payload to derive it from: its query gives the resource as an expression,
         * see [io.github.pendenzlib.cycle.CycleTaskDefinition.query], and a start without one is refused (ADR 0074).
         *
         * @param resolveResource returns the resource for a payload, or null for none.
         * @param maxRunning how many tasks of each resource the pattern matches may run at once; null, the default,
         *   seeds no limit.
         */
        @JvmStatic
        @JvmOverloads
        public fun <P : Any> fromPayload(
            resolveResource: (P) -> String?,
            pattern: String? = null,
            maxRunning: Int? = null,
            maxStarts: Int? = null,
            period: Duration? = null,
        ): TaskResourceAssignment<P> = FromPayload(resolveResource, pattern, maxRunning, maxStarts, period)
    }
}

private fun requireCompleteRate(
    maxStarts: Int?,
    period: Duration?,
) = require((maxStarts == null) == (period == null)) {
    "maxStarts and period go together: a rate to seed needs both, none needs neither"
}

private fun createRate(
    name: String,
    maxStarts: Int?,
    period: Duration?,
): ResourceRate? = if (maxStarts != null && period != null) ResourceRate(name, maxStarts, period) else null

private const val NANOS_PER_MILLI = 1_000_000

/**
 * A row of the resource limit table: how many tasks of each resource matching [name] may run at once.
 *
 * @property name an exact resource name or a `LIKE` pattern such as `customer:%`.
 * @property maxRunning how many tasks of one resource may run at once; 0 stops it.
 */
public class ResourceLimit(
    public val name: String,
    public val maxRunning: Int,
) {
    init {
        require(name.isNotBlank()) { "resource name must not be blank" }
        require(maxRunning >= 0) { "maxRunning must not be negative" }
    }

    override fun equals(other: Any?): Boolean =
        other is ResourceLimit && other.name == name && other.maxRunning == maxRunning

    override fun hashCode(): Int = name.hashCode() * 31 + maxRunning

    override fun toString(): String = "ResourceLimit($name <= $maxRunning)"
}

/**
 * A row of the resource rate table: at most [maxStarts] tasks of each resource matching [name] are claimed within any
 * window of length [period] (ADR 0040).
 *
 * @property name an exact resource name or a `LIKE` pattern such as `partner-api:%`.
 * @property maxStarts how many tasks of one resource may be claimed within one window; at least 1.
 * @property period the length of the window, in whole milliseconds and at least one.
 */
public class ResourceRate(
    public val name: String,
    public val maxStarts: Int,
    public val period: Duration,
) {
    init {
        require(name.isNotBlank()) { "resource name must not be blank" }
        require(maxStarts >= 1) { "maxStarts must be at least 1; a limit of 0 or a block pauses a resource" }
        require(period.toMillis() >= 1) { "period must be at least 1 ms, was $period" }
        require(period.nano % NANOS_PER_MILLI == 0) { "period must be whole milliseconds, was $period" }
    }

    override fun equals(other: Any?): Boolean =
        other is ResourceRate && other.name == name && other.maxStarts == maxStarts && other.period == period

    override fun hashCode(): Int = (name.hashCode() * 31 + maxStarts) * 31 + period.hashCode()

    override fun toString(): String = "ResourceRate($name <= $maxStarts per $period)"
}
