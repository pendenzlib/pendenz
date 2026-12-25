package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.schema.QuotedTaskColumnMapping
import io.github.pendenzlib.schema.SqlIdentifierQuoter
import io.github.pendenzlib.schema.TaskTable

/**
 * The statements that find the due groups by walking the claim index from one group to the next, and the
 * question to the catalog whether the table has an index for it (ADR 0076).
 */
internal class PostgresDueGroupSql(
    private val taskTable: TaskTable<*>,
    private val filtersResources: Boolean,
) {
    private val columns = QuotedTaskColumnMapping(taskTable)
    private val quotedTable = SqlIdentifierQuoter.quoteTable(taskTable.name)
    private val resourceArguments =
        if (filtersResources) {
            ", ?::text[] AS full_resources, ?::text[] AS paused_patterns, ?::text[] AS other_patterns, " +
                "?::text[] AS blocked_patterns"
        } else {
            ""
        }

    /**
     * Inside a CASE, whose result the planner does not estimate from the statistics of the resource column. An
     * estimate that few tasks have a free resource makes every step look like a read of the whole index, and a
     * plan with that cost is compiled on each run (`jit_above_cost`), which takes longer than the walk.
     */
    private val withinLimit =
        if (filtersResources) {
            val condition =
                createResourceCondition(
                    columns.resource,
                    "args.full_resources",
                    "args.paused_patterns",
                    "args.other_patterns",
                    "args.blocked_patterns",
                )
            "AND CASE WHEN $condition THEN true ELSE false END"
        } else {
            ""
        }

    /**
     * Two walks, because a comparison with null finds no next row: one over the lanes, one over the priorities
     * of the tasks without a lane. Each step reads one index entry, or as many as it passes over. The limit
     * stands inside, before the sort, so that the walks end when it is reached.
     */
    val readFirstDueGroups =
        """
        WITH RECURSIVE args AS (
            SELECT ?::text AS status, ?::timestamptz AS now, ?::text[] AS types$resourceArguments
        ), handled AS (
            SELECT DISTINCT unnest(types) AS type FROM args
        ), lanes AS (
            SELECT step.* FROM args, handled CROSS JOIN LATERAL (
        ${createStep("candidate.${columns.type} = handled.type AND candidate.${columns.lane} IS NOT NULL")}
            ) AS step
            UNION ALL
            SELECT step.* FROM args, lanes CROSS JOIN LATERAL (
        ${createStep(
            "candidate.${columns.type} = lanes.${columns.type} AND " +
                "(candidate.${columns.lane}, candidate.${columns.priority}) > (lanes.${columns.lane}, lanes.${columns.priority})",
        )}
            ) AS step
        ), singles AS (
            SELECT step.* FROM args, handled CROSS JOIN LATERAL (
        ${createStep("candidate.${columns.type} = handled.type AND candidate.${columns.lane} IS NULL")}
            ) AS step
            UNION ALL
            SELECT step.* FROM args, singles CROSS JOIN LATERAL (
        ${createStep(
            "candidate.${columns.type} = singles.${columns.type} AND candidate.${columns.lane} IS NULL " +
                "AND candidate.${columns.priority} > singles.${columns.priority}",
        )}
            ) AS step
        )
        SELECT ${columns.priority}, ${columns.type}, ${columns.lane} FROM (
            SELECT * FROM lanes UNION ALL SELECT * FROM singles LIMIT ?
        ) AS found
        ORDER BY ${columns.priority} DESC, ${columns.type}, ${columns.lane}
        """.trimIndent()

    // The lane leads the order also where it is null, as in the claim of a group without a lane (ADR 0028)
    private fun createStep(position: String) =
        """
        |SELECT candidate.${columns.type}, candidate.${columns.lane}, candidate.${columns.priority}
        |FROM $quotedTable AS candidate
        |WHERE candidate.${columns.status} = args.status AND candidate.${columns.runAt} <= args.now
        |  AND $position
        |$withinLimit
        |ORDER BY candidate.${columns.lane}, candidate.${columns.priority}
        |LIMIT 1
        """.trimMargin()

    /**
     * An operator class other than the default of the type, such as `text_pattern_ops`, orders the lanes in
     * another way than the walk compares them. The names are cast to `name`, which cuts them to 63 bytes as
     * PostgreSQL does with the identifiers of the other statements.
     */
    val findClaimIndex =
        with(taskTable.columnMapping) {
            """
            SELECT index_class.relname
            FROM pg_catalog.pg_index AS index
            JOIN pg_catalog.pg_class AS index_class ON index_class.oid = index.indexrelid
            JOIN pg_catalog.pg_am AS method ON method.oid = index_class.relam
            CROSS JOIN LATERAL (
                SELECT array_agg(attribute.attname ORDER BY position) AS names,
                    bool_and(
                        index.indoption[position] = 0 AND index.indcollation[position] = attribute.attcollation
                            AND operators.opcdefault
                    ) AS is_ordered
                FROM generate_series(0, 3) AS position
                JOIN pg_catalog.pg_attribute AS attribute
                    ON attribute.attrelid = index.indrelid AND attribute.attnum = index.indkey[position]
                JOIN pg_catalog.pg_opclass AS operators ON operators.oid = index.indclass[position]
            ) AS head
            WHERE index.indrelid = to_regclass(${createLiteral(quotedTable)})
              AND index.indisvalid AND index.indpred IS NULL AND index.indnkeyatts >= 4
              AND method.amname = 'btree' AND head.is_ordered
              AND head.names IN (${createNames(
                status,
                type,
                lane,
                priority,
            )}, ${createNames(type, status, lane, priority)})
            ORDER BY index_class.relname
            LIMIT 1
            """.trimIndent()
        }

    private fun createNames(vararg names: String) = "ARRAY[${names.joinToString { createLiteral(it) }}]::name[]"

    private fun createLiteral(text: String) = "'${text.replace("'", "''")}'"

    companion object {
        /**
         * True for a candidate whose [resource] is null, or not full, not paused by a limit of zero that no
         * longer pattern overrides, and not blocked. The other parameters are SQL expressions for the arrays of
         * [io.github.pendenzlib.store.ResourceExclusion]. Reads no table, the worker computed them once for the
         * poll (ADR 0029, ADR 0035).
         */
        fun createResourceCondition(
            resource: String,
            full: String,
            paused: String,
            other: String,
            blocked: String,
        ): String =
            """
            |(candidate.$resource IS NULL OR (
            |    candidate.$resource <> ALL ($full)
            |    AND NOT EXISTS (
            |        SELECT 1 FROM unnest($paused) AS paused(pattern)
            |        WHERE candidate.$resource LIKE paused.pattern AND NOT EXISTS (
            |            SELECT 1 FROM unnest($other) AS other(pattern)
            |            WHERE length(other.pattern) > length(paused.pattern) AND candidate.$resource LIKE other.pattern
            |        )
            |    )
            |    AND NOT EXISTS (
            |        SELECT 1 FROM unnest($blocked) AS blocked(pattern) WHERE candidate.$resource LIKE blocked.pattern
            |    )
            |))
            """.trimMargin()
    }
}
