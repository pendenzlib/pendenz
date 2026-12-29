package io.github.pendenzlib.cycle

import java.time.Instant

/**
 * Which cycles [CycleService.read] returns: those matching every given filter, newest first by creation, at
 * most [limit] (ADR 0075). An empty set or a null value does not filter. For the next page, ask with
 * [continueAfter] and the last cycle of this one; the pages repeat no cycle while new ones arrive.
 *
 * Not to be confused with [CycleTaskDefinition.Query], the SQL that yields the tasks of a cycle.
 *
 * @property taskTypes only cycles of the task types with these names, which need not be registered on this queue.
 * @property statuses only cycles in one of these statuses.
 * @property createdBy only cycles with exactly this creator. The cycles of a recurrence have `recurrence:` and the name
 *   of their type (ADR 0059), those a rule of `cycleAfter` planned `successor:` and the type of the predecessor (ADR
 *   0067). A cycle that a handler starts has the creator of its task (ADR 0047), so the cycles started from such a
 *   cycle match too, of whatever type: give [taskTypes] as well. A cycle of the same type that such a handler started
 *   still matches.
 * @property limit how many cycles are returned at most, 1 to 1,000; 50 by default.
 * @property cursor only cycles older than this one in the query's order; see [continueAfter].
 */
public class CycleQuery
    @JvmOverloads
    constructor(
        public val taskTypes: Set<String> = emptySet(),
        public val statuses: Set<CycleStatus> = emptySet(),
        public val createdBy: String? = null,
        public val limit: Int = DEFAULT_LIMIT,
        public val cursor: CycleCursor? = null,
    ) {
        init {
            require(limit in 1..MAX_LIMIT) { "limit must be between 1 and $MAX_LIMIT, was $limit" }
        }

        /**
         * The same query for the page after [lastCycle], the last cycle of the page before. That cycle may have
         * been deleted since.
         */
        public fun continueAfter(lastCycle: CycleRecord<*>): CycleQuery =
            CycleQuery(taskTypes, statuses, createdBy, limit, CycleCursor(lastCycle.createdAt, lastCycle.id))

        /** A builder that starts from this query, to change some of its filters. */
        public fun toBuilder(): Builder = Builder(this)

        /**
         * Builds a [CycleQuery] one filter at a time, each under its name, for callers without named arguments;
         * every filter not given keeps the value of the query the builder started from, no filter for
         * [CycleQuery.builder]. The limit is checked when [build] is called.
         *
         * @param query what the builder starts from; a filter that is not set keeps its value.
         */
        public class Builder internal constructor(
            query: CycleQuery,
        ) {
            private var types = query.taskTypes
            private var statuses = query.statuses
            private var createdBy = query.createdBy
            private var limit = query.limit
            private var cursor = query.cursor

            /** Only cycles of these types; none does not filter. */
            public fun types(vararg names: String): Builder = apply { types = names.toSet() }

            /** Only cycles of these types; an empty collection does not filter. */
            public fun types(names: Collection<String>): Builder = apply { types = names.toSet() }

            /** Only cycles in one of these statuses; none does not filter. */
            public fun statuses(vararg values: CycleStatus): Builder = apply { statuses = values.toSet() }

            /** Only cycles in one of these statuses; an empty collection does not filter. */
            public fun statuses(values: Collection<CycleStatus>): Builder = apply { statuses = values.toSet() }

            /** Only cycles with exactly this creator; null does not filter. */
            public fun createdBy(actor: String?): Builder = apply { createdBy = actor }

            /** At most this many cycles, between 1 and [MAX_LIMIT]. */
            public fun limit(count: Int): Builder = apply { limit = count }

            /** Only cycles older than this position; [CycleQuery.continueAfter] sets it from a cycle. */
            public fun cursor(value: CycleCursor?): Builder = apply { cursor = value }

            public fun build(): CycleQuery = CycleQuery(types, statuses, createdBy, limit, cursor)
        }

        public companion object {
            /** A builder that starts from a query without filters and the default limit. */
            @JvmStatic
            public fun builder(): Builder = Builder(CycleQuery())

            public const val DEFAULT_LIMIT: Int = 50
            public const val MAX_LIMIT: Int = 1000
        }
    }

/**
 * A position in the order of [CycleQuery]: newest first, by creation time and then by id. The id is of the id
 * type of the queue. PostgreSQL refuses one of another type; the in-memory store compares ids only between cycles
 * of the same creation time and fails only then.
 *
 * @property createdAt the creation time of the cycle the position is at.
 * @property id the id of that cycle, which orders cycles of the same creation time.
 */
public class CycleCursor(
    public val createdAt: Instant,
    public val id: Any,
) {
    override fun toString(): String = "CycleCursor(createdAt=$createdAt, id=$id)"
}
