package io.github.pendenzlib.schema

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.store.OperatorMoveUtils

/**
 * The SET clauses of the moves in `OperatorMoveUtils`, in SQL, shared by the
 * JDBC statements and the generated operator functions so that both write
 * the same row (ADR 0031).
 *
 * Every clause reads the time and the reason from a derived table [ARGUMENTS_ALIAS]
 * with the columns [NOW_ALIAS] and [REASON_ALIAS], which the statement supplies after
 * `FROM`: bound parameters in the JDBC statements, `now()` and the
 * function's arguments in the generated functions. The clause text is
 * therefore the same in both.
 *
 * A column that a clause reads is qualified with the table. A generated
 * function has parameters and variables, a mapping may give a column one
 * of their names, and PL/pgSQL refuses a name that can be either.
 *
 * @param columns the quoted names of the columns the clauses set and read.
 * @param quotedTable what qualifies a column an expression reads: the quoted name of the task table, or its alias.
 */
internal class PostgresOperatorMoveSql(
    private val columns: QuotedTaskColumnMapping,
    private val quotedTable: String,
) {
    private val statusColumn = "$quotedTable.${columns.status}"
    private val runAtColumn = "$quotedTable.${columns.runAt}"
    private val nowSql = "$ARGUMENTS_ALIAS.$NOW_ALIAS"
    private val reasonSql = "$ARGUMENTS_ALIAS.$REASON_ALIAS"
    private val clearLockSql = "${columns.lockedBy} = NULL, ${columns.lockedUntil} = NULL"
    private val incrementVersionSql = "${columns.version} = $quotedTable.${columns.version} + 1"

    /** Moves the row to [toStatus]: finish time, lock, status reason and run time as `OperatorMoveUtils` describes. */
    fun createSetClause(toStatus: TaskStatus): String =
        listOfNotNull(
            "${columns.status} = '${toStatus.name}'",
            "${columns.finishedAt} = ${if (toStatus.isFinished) nowSql else "NULL"}",
            clearLockSql.takeUnless { OperatorMoveUtils.keepsLock(toStatus) },
            "${columns.statusReason} = ${createStatusReasonClause(toStatus)}",
            "${columns.runAt} = LEAST($runAtColumn, $nowSql)".takeIf { toStatus == TaskStatus.PENDING },
            incrementVersionSql,
        ).joinToString(", ")

    private fun createStatusReasonClause(toStatus: TaskStatus): String =
        when (toStatus) {
            TaskStatus.ON_HOLD -> reasonSql
            TaskStatus.CANCELLED -> "COALESCE($reasonSql, $quotedTable.${columns.statusReason})"
            else -> "NULL"
        }

    /**
     * The condition every move has beside its source statuses: a cancelled row that still has its lock
     * stays, because its handler has not returned (ADR 0053).
     */
    fun createMovableCondition(): String =
        "($statusColumn <> '${TaskStatus.CANCELLED.name}' OR $quotedTable.${columns.lockedBy} IS NULL)"

    /**
     * Releases the row: PENDING when due, SCHEDULED when its run time lies ahead. The status reason is
     * cleared, the error is kept.
     */
    fun createResumeClause(): String =
        listOf(
            "${columns.status} = CASE WHEN $runAtColumn > $nowSql THEN '${TaskStatus.SCHEDULED.name}' " +
                "ELSE '${TaskStatus.PENDING.name}' END",
            "${columns.statusReason} = NULL",
            "${columns.finishedAt} = NULL",
            clearLockSql,
            incrementVersionSql,
        ).joinToString(", ")

    companion object {
        const val ARGUMENTS_ALIAS = "move_arg"
        const val NOW_ALIAS = "move_now"
        const val REASON_ALIAS = "move_reason"

        /** The id and the version a generated function was called with, and the actor of `_resume`. */
        const val ID_ALIAS = "move_id"
        const val VERSION_ALIAS = "move_version"
        const val ACTOR_ALIAS = "move_actor"

        /** The derived table of a JDBC statement: binds now, then the reason or null. */
        const val BOUND_ARGUMENTS_SQL =
            "(SELECT CAST(? AS timestamptz) AS $NOW_ALIAS, CAST(? AS text) AS $REASON_ALIAS) AS $ARGUMENTS_ALIAS"

        /**
         * The derived table of a generated function, with [reason] an SQL expression such as an argument and
         * [more] further columns. It is the one place where a function names its parameters: no column of
         * the table that is updated can be meant inside it.
         */
        fun createFunctionArguments(
            reason: String = "NULL",
            more: List<String> = emptyList(),
        ): String =
            "(SELECT ${(
                listOf(
                    "now() AS $NOW_ALIAS",
                    "CAST($reason AS text) AS $REASON_ALIAS",
                ) + more
            ).joinToString()}) AS $ARGUMENTS_ALIAS"
    }
}
