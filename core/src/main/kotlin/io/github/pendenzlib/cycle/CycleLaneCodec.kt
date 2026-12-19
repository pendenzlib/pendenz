package io.github.pendenzlib.cycle

import java.util.UUID

/**
 * The lane a cycle's tasks share: `cycle:` and the cycle's id, so that a
 * cycle 42 and a tenant lane "42" never meet (ADR 0016, revised). The
 * format is documented for operators in `docs/sql-recipes.md`.
 */
internal object CycleLaneCodec {
    const val LANE_PREFIX: String = "cycle:"

    /** Whether [lane] is a cycle's lane; only `cycles.start` and follow-ups inside a cycle use those (ADR 0018). */
    internal fun isCycleLane(lane: String?): Boolean = lane?.startsWith(LANE_PREFIX) == true

    /** The lane of the cycle with [id]. */
    fun encode(id: Any): String = LANE_PREFIX + id

    /**
     * The id of the cycle whose lane [lane] is, or null for another lane, for none, and for a cycle lane
     * whose text after the prefix is no id. Task and cycle of a queue share the id type, so [taskId] says
     * what to read the text as: the two types of [io.github.pendenzlib.schema.IdType], and the text itself
     * for a store of the application with ids that are strings.
     *
     * @throws IllegalStateException for an id type of a store of the application that cannot be read from text.
     */
    @Suppress("UNCHECKED_CAST") // the branch is chosen by the class of an ID, so what it returns is an ID
    fun <ID : Any> decode(
        lane: String?,
        taskId: ID,
    ): ID? {
        if (!isCycleLane(lane)) return null
        val text = lane!!.removePrefix(LANE_PREFIX)
        return when (taskId) {
            is Long -> text.toLongOrNull()
            is UUID -> runCatching { UUID.fromString(text) }.getOrNull()
            is String -> text
            else -> error("the cycle of a task cannot be read for ids of ${taskId::class.java.name}")
        } as ID?
    }

    /** A SQL expression for the lane of the cycle whose id is [idExpression]. */
    fun createLaneSql(idExpression: String): String = "'$LANE_PREFIX' || $idExpression::text"
}
