package io.github.pendenzlib.cycle

/**
 * The resource of a cycle's tasks (ADR 0017): the type's choice, one name
 * for the run or none. A resource per row comes from the query, see
 * [CycleTaskDefinition.query].
 */
public sealed class CycleResource {
    /**
     * Whatever the task type decides. The rows of a query are not read, so a type that derives its resource
     * from the payload cannot decide for them: a start with such a query is refused unless the query has a
     * resource expression (ADR 0074).
     */
    public object Default : CycleResource()

    /**
     * Every task of the cycle runs against [name].
     *
     * @property name the name of the resource; not blank.
     * @throws IllegalArgumentException when [name] is blank.
     */
    public class Fixed(
        public val name: String,
    ) : CycleResource() {
        init {
            require(name.isNotBlank()) { "resource name must not be blank" }
        }
    }

    /** No task of the cycle has a resource, whatever the task type decides: no limit, rate or block applies. */
    public object None : CycleResource()

    public companion object {
        @JvmStatic
        public fun none(): CycleResource = None

        /**
         * Every task of the cycle runs against one resource, whatever its type says.
         *
         * @param name the name of the resource; not blank.
         * @throws IllegalArgumentException when [name] is blank.
         */
        @JvmStatic
        public fun fixed(name: String): CycleResource = Fixed(name)
    }
}

/**
 * Where the tasks of a cycle come from (ADR 0016): a SQL query the
 * application writes, or a list of payloads for small runs.
 */

public sealed class CycleTaskDefinition<P : Any> {
    /**
     * A query that yields one row per task, with the payload columns of the
     * task type in their declared order and nothing else. Pendenz wraps it
     * in `INSERT ... SELECT`, so the rows never leave the database.
     * Which cycles to read is a [CycleQuery].
     *
     * @property sql the text of the query, not blank and without parameters; it is inserted into the statement as it
     *   is.
     * @property resource a SQL expression over the query's columns, aliased `q`, for each task's resource, such as
     *   `'customer:' || q.customer_id`; null leaves the resource to the cycle and the task type. For a type that
     *   derives its resource from the payload, the start throws an [IllegalArgumentException] when neither this
     *   expression nor a [CycleResource] of the cycle decides (ADR 0074).
     */
    public class Query<P : Any>(
        public val sql: String,
        public val resource: String? = null,
    ) : CycleTaskDefinition<P>() {
        init {
            require(sql.isNotBlank()) { "the query must not be blank" }
        }
    }

    /**
     * Payloads given by the application, inserted one by one in the same transaction.
     *
     * @property payloads one task per payload; an empty list gives a cycle without tasks.
     */
    public class Payloads<P : Any>(
        public val payloads: List<P>,
    ) : CycleTaskDefinition<P>()

    public companion object {
        /** Tasks from [sql]; [resource] is an optional SQL expression per row, see [Query.resource]. */
        @JvmStatic
        @JvmOverloads
        public fun <P : Any> query(
            sql: String,
            resource: String? = null,
        ): CycleTaskDefinition<P> = Query(sql, resource)

        /**
         * One task for each payload of a list.
         *
         * @param payloads the payloads; an empty list gives a cycle without tasks.
         */
        @JvmStatic
        public fun <P : Any> of(payloads: List<P>): CycleTaskDefinition<P> = Payloads(payloads)

        /** Refuses a resource for the whole cycle beside a query that gives each task its own. */
        internal fun requireAtMostOneResource(
            tasks: CycleTaskDefinition<*>,
            resource: CycleResource,
        ) {
            require(tasks !is Query || tasks.resource == null || resource == CycleResource.Default) {
                "the query gives each task its resource; a resource for the whole cycle cannot apply as well"
            }
        }
    }
}
