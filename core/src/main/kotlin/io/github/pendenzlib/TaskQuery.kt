package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleLaneCodec
import java.time.Instant

/**
 * Which tasks [Pendenz.readTasks] returns: those matching every given filter,
 * newest first, at most [limit]. An empty set or a null value does not
 * filter. For the next page, ask with [continueAfter] and the last task of this
 * one; the pages neither skip nor repeat a task while new ones arrive.
 */
@Suppress("LongParameterList") // one parameter per filter, by design
public class TaskQuery
    @JvmOverloads
    constructor(
        /** Only tasks this actor created; follow-ups carry their parent's creator (ADR 0019). */
        public val createdBy: String? = null,
        public val types: Set<String> = emptySet(),
        public val statuses: Set<TaskStatus> = emptySet(),
        public val correlationId: String? = null,
        public val limit: Int = DEFAULT_LIMIT,
        /** Only tasks in this lane, such as a cycle's. */
        public val lane: String? = null,
        /** Only follow-ups of the task with this id (ADR 0019). */
        public val parentId: Any? = null,
        /** Only tasks older than this one in the query's order; see [continueAfter]. */
        public val cursor: TaskCursor? = null,
    ) {
        init {
            require(limit in 1..MAX_LIMIT) { "limit must be between 1 and $MAX_LIMIT, was $limit" }
        }

        /** The same query for the page after [lastTask], the last task of the page before. */
        public fun continueAfter(lastTask: TaskRecord<*>): TaskQuery =
            TaskQuery(
                createdBy,
                types,
                statuses,
                correlationId,
                limit,
                lane,
                parentId,
                TaskCursor(lastTask.createdAt, lastTask.id),
            )

        /** A builder that starts from this query, to change some of its filters. */
        public fun toBuilder(): Builder = Builder(this)

        /**
         * Builds a [TaskQuery] one filter at a time, each under its name,
         * for callers without named arguments; every filter not given
         * keeps the value of the query the builder started from, no
         * filter for [TaskQuery.builder]. The limit is checked when
         * [build] is called.
         */
        @Suppress("TooManyFunctions") // one setter per filter, two for the filters that take several values
        public class Builder internal constructor(
            query: TaskQuery,
        ) {
            private var createdBy = query.createdBy
            private var types = query.types
            private var statuses = query.statuses
            private var correlationId = query.correlationId
            private var limit = query.limit
            private var lane = query.lane
            private var parentId = query.parentId
            private var cursor = query.cursor

            /** Only tasks this actor created; null does not filter. */
            public fun createdBy(actor: String?): Builder = apply { createdBy = actor }

            /** Only tasks of these types; none does not filter. */
            public fun types(vararg names: String): Builder = apply { types = names.toSet() }

            /** Only tasks of these types; an empty collection does not filter. */
            public fun types(names: Collection<String>): Builder = apply { types = names.toSet() }

            /** Only tasks in one of these statuses; none does not filter. */
            public fun statuses(vararg values: TaskStatus): Builder = apply { statuses = values.toSet() }

            /** Only tasks in one of these statuses; an empty collection does not filter. */
            public fun statuses(values: Collection<TaskStatus>): Builder = apply { statuses = values.toSet() }

            /** Only tasks with this correlation id; null does not filter. */
            public fun correlationId(id: String?): Builder = apply { correlationId = id }

            /** At most this many tasks, between 1 and [MAX_LIMIT]. */
            public fun limit(count: Int): Builder = apply { limit = count }

            /** Only tasks in this lane; null does not filter. Replaces a lane set with [cycle]. */
            public fun lane(name: String?): Builder = apply { lane = name }

            /**
             * Only the tasks of the cycle with this id: sets the lane the
             * cycle's tasks share (ADR 0016). Replaces a lane set with
             * [lane].
             */
            public fun cycle(id: Any): Builder = apply { lane = CycleLaneCodec.encode(id) }

            /** Only follow-ups of the task with this id; null does not filter. */
            public fun parentId(id: Any?): Builder = apply { parentId = id }

            /** Only tasks older than this position; [TaskQuery.continueAfter] sets it from a task. */
            public fun cursor(value: TaskCursor?): Builder = apply { cursor = value }

            public fun build(): TaskQuery =
                TaskQuery(
                    createdBy = createdBy,
                    types = types,
                    statuses = statuses,
                    correlationId = correlationId,
                    limit = limit,
                    lane = lane,
                    parentId = parentId,
                    cursor = cursor,
                )
        }

        public companion object {
            /** A builder that starts from a query without filters and the default limit. */
            @JvmStatic
            public fun builder(): Builder = Builder(TaskQuery())

            public const val DEFAULT_LIMIT: Int = 50
            public const val MAX_LIMIT: Int = 1000
        }
    }

/** A position in the order of [TaskQuery]: newest first, by creation time and then by id. */
public class TaskCursor(
    public val createdAt: Instant,
    public val id: Any,
) {
    override fun toString(): String = "TaskCursor(createdAt=$createdAt, id=$id)"
}
