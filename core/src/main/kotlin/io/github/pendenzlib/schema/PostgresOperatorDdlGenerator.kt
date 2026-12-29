package io.github.pendenzlib.schema

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskStatusTransitionUtils
import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleStatusTransitionUtils
import java.time.Duration

/**
 * Views and functions for operators, generated from a mapping. The views
 * answer the questions the SQL recipes ask; the functions apply the
 * transitions of ADR 0002 with a version check, so a UI or a script can
 * restart, complete, hold, resume or cancel a task without knowing the rules.
 * All of it is optional: run it beside `createTable` when wanted.
 */
public object PostgresOperatorDdlGenerator {
    /**
     * Three views, named after the table: `_failures` groups `FAILED`
     * tasks by type, error and status reason, so that results a validator
     * refused for one reason are one row, `_stuck` lists `RUNNING` tasks
     * whose lock expired more than [stuckTolerance] ago, `_on_hold` lists every
     * task that is `ON_HOLD`, with the reason in its status reason column
     * (ADR 0054, ADR 0056).
     *
     * `_stuck` also lists `RUNNING` tasks without a deadline for their lock, whatever [stuckTolerance] is and with
     * a null `lock_overdue_duration`. A worker neither writes such a row nor takes it up; it comes from SQL of the
     * application or an operator (ADR 0091).
     *
     * @param taskTable the table the views read; they are named after it.
     */
    @JvmStatic
    @JvmOverloads
    public fun createViews(
        taskTable: TaskTable<*>,
        stuckTolerance: Duration = DEFAULT_STUCK_TOLERANCE,
    ): String {
        val columns = QuotedTaskColumnMapping(taskTable)
        val quotedTable = SqlIdentifierQuoter.quoteTable(taskTable.name)

        fun quoteViewName(suffix: String) = SqlIdentifierQuoter.quoteDerivedName(taskTable.name, suffix)
        return """
            |CREATE VIEW ${quoteViewName("_failures")} AS
            |SELECT ${columns.type}, ${columns.lastError}, ${columns.statusReason}, count(*) AS task_count,
            |    min(${columns.finishedAt}) AS first_failed_at, max(${columns.finishedAt}) AS last_failed_at
            |FROM $quotedTable
            |WHERE ${columns.status} = '${TaskStatus.FAILED.name}'
            |GROUP BY ${columns.type}, ${columns.lastError}, ${columns.statusReason};
            |
            |CREATE VIEW ${quoteViewName("_stuck")} AS
            |SELECT ${columns.id}, ${columns.type}, ${columns.lane}, ${columns.lockedBy}, ${columns.lockedUntil},
            |    now() - ${columns.lockedUntil} AS lock_overdue_duration, ${columns.attempts}
            |FROM $quotedTable
            |WHERE ${columns.status} = '${TaskStatus.RUNNING.name}'
            |  AND (${columns.lockedUntil} IS NULL
            |    OR ${columns.lockedUntil} < now() - interval '${stuckTolerance.seconds} seconds');
            |
            |CREATE VIEW ${quoteViewName("_on_hold")} AS
            |SELECT ${columns.id}, ${columns.type}, ${columns.status}, ${columns.lane}, ${columns.priority},
            |    ${columns.attempts}, ${columns.statusReason}, ${columns.lastError}, ${columns.createdBy}, ${columns.createdAt}, ${columns.finishedAt},
            |    ${columns.preview}, ${columns.result}, ${columns.provenance}
            |FROM $quotedTable
            |WHERE ${columns.status} = '${TaskStatus.ON_HOLD.name}';
            """.trimMargin()
    }

    /**
     * Functions named after the table, each taking the id and the version
     * the caller saw and returning whether the row changed: `_restart`,
     * `_complete`, `_hold(id, version, reason)`, `_resume(id, version, actor)`
     * and `_cancel(id, version, reason)` (ADR 0054). With a
     * [cycleTable], `<cycle table>_cancel(id, version)` cancels a cycle and
     * every task of it that is not finished, and `_restart` treats the
     * cycle of its task as the API does: it locks the cycle row first,
     * changes nothing in a cancelled cycle and makes a finished cycle
     * ACTIVE again (ADR 0053). Without a [cycleTable], `_restart` reads no
     * cycle. A NULL reason of `_hold` and a NULL actor of `_resume` change
     * nothing and return false; the reason of `_cancel` may be NULL, and
     * the status reason column then keeps its text. `_hold` and `_cancel`
     * write that column, `_resume`, `_restart` and `_complete` clear it,
     * and none of them writes the error column (ADR 0056). The allowed
     * source states come from `TaskStatusTransitionUtils`, the single source
     * of truth.
     *
     * @param taskTable the table with the tasks the functions change; all but the cancel of a cycle are named after
     *   it.
     */
    @JvmStatic
    @JvmOverloads
    public fun createFunctions(
        taskTable: TaskTable<*>,
        cycleTable: CycleTable<*>? = null,
    ): String {
        val functions = createTaskFunctions(taskTable, cycleTable)
        return if (cycleTable ==
            null
        ) {
            functions
        } else {
            functions + "\n\n" + createCycleCancelFunction(taskTable, cycleTable)
        }
    }

    private fun createTaskFunctions(
        taskTable: TaskTable<*>,
        cycleTable: CycleTable<*>?,
    ): String {
        val f = OperatorFunctionSql(taskTable)
        val restart = if (cycleTable == null) f.createRestartFunction() else f.createRestartInCycleFunction(cycleTable)
        return restart + "\n\n" + f.createCompleteAndCancelFunctions() + "\n\n" + f.createHoldAndResumeFunctions()
    }

    /**
     * The pieces every generated function is built from, for one mapping.
     *
     * @param taskTable the table with the tasks the functions change; the functions for tasks are named after it.
     */
    private class OperatorFunctionSql(
        taskTable: TaskTable<*>,
    ) {
        private val columns = QuotedTaskColumnMapping(taskTable)
        private val quotedTable = SqlIdentifierQuoter.quoteTable(taskTable.name)
        private val idSqlType = taskTable.idType.sqlType
        private val tableName = taskTable.name
        private val operatorMoveSql = PostgresOperatorMoveSql(columns, TASK_ALIAS)
        private val argumentsAlias = PostgresOperatorMoveSql.ARGUMENTS_ALIAS
        private val identityArguments =
            listOf(
                "task_id AS ${PostgresOperatorMoveSql.ID_ALIAS}",
                "expected_version AS ${PostgresOperatorMoveSql.VERSION_ALIAS}",
            )
        val guardSql =
            "$TASK_ALIAS.${columns.id} = $argumentsAlias.${PostgresOperatorMoveSql.ID_ALIAS} AND " +
                "$TASK_ALIAS.${columns.version} = $argumentsAlias.${PostgresOperatorMoveSql.VERSION_ALIAS}"
        val statusColumn = "$TASK_ALIAS.${columns.status}"

        fun quoteFunctionName(suffix: String) = SqlIdentifierQuoter.quoteDerivedName(tableName, suffix)

        /** The reason a function was called with, read where no column of the table can be meant (ADR 0056). */
        private val givenReasonSql = "$argumentsAlias.${PostgresOperatorMoveSql.REASON_ALIAS}"

        /** The arguments of a function as a derived table: the only place that names its parameters. */
        fun createArguments(
            reason: String = "NULL",
            more: List<String> = emptyList(),
        ) = PostgresOperatorMoveSql.createFunctionArguments(reason, identityArguments + more)

        fun formatLiteral(status: TaskStatus) = "'${status.name}'"

        fun formatStatusList(states: Set<TaskStatus>) = states.sortedBy { it.ordinal }.toSqlList()

        /** The UPDATE of one move, the same SET clause and the same condition as the API's (ADR 0031). */
        fun createMoveUpdate(
            toStatus: TaskStatus,
            fromStatuses: Set<TaskStatus>,
            reason: String = "NULL",
            condition: String = "",
        ): String =
            """
            |    UPDATE $quotedTable AS $TASK_ALIAS SET ${operatorMoveSql.createSetClause(toStatus)}
            |    FROM ${createArguments(reason)}
            |    WHERE $guardSql AND $statusColumn IN (${formatStatusList(
                fromStatuses,
            )}) AND ${operatorMoveSql.createMovableCondition()}$condition;
            """.trimMargin()

        /** `_restart` for a table without cycles: the move alone. */
        fun createRestartFunction(): String =
            """
            |CREATE FUNCTION ${quoteFunctionName(
                "_restart",
            )}(task_id $idSqlType, expected_version bigint) RETURNS boolean AS $$
            |BEGIN
            |${createMoveUpdate(TaskStatus.PENDING, TaskStatusTransitionUtils.restartableStatuses)}
            |    RETURN FOUND;
            |END $$ LANGUAGE plpgsql;
            """.trimMargin()

        /**
         * `_restart` beside a cycle table, as the API does it (ADR 0053): the cycle row is locked before the
         * task moves, a cancelled cycle refuses, a finished one is ACTIVE again. Text after the lane's prefix
         * that is no id names no cycle, as for the API, and the task is restarted as outside a cycle. The
         * variables are read through the label of their block, so that no column can be meant.
         */
        fun createRestartInCycleFunction(cycleTable: CycleTable<*>): String {
            val cycleColumns = QuotedCycleColumnMapping(cycleTable)
            val quotedCycleTable = SqlIdentifierQuoter.quoteTable(cycleTable.name)
            val cycleIdType = cycleTable.idType.sqlType
            return """
                |CREATE FUNCTION ${quoteFunctionName(
                "_restart",
            )}(task_id $idSqlType, expected_version bigint) RETURNS boolean AS $$
                |<<$VARIABLE_BLOCK_LABEL>>
                |DECLARE
                |    lane text;
                |    cycle_id $cycleIdType;
                |    cycle_status text;
                |BEGIN
                |    SELECT $TASK_ALIAS.${columns.lane} INTO lane FROM $quotedTable AS $TASK_ALIAS, ${createArguments()}
                |    WHERE $TASK_ALIAS.${columns.id} = $argumentsAlias.${PostgresOperatorMoveSql.ID_ALIAS};
                |    IF left($VARIABLE_BLOCK_LABEL.lane, ${CycleLaneCodec.LANE_PREFIX.length}) = '${CycleLaneCodec.LANE_PREFIX}' THEN
                |        BEGIN
                |            cycle_id := CAST(substr($VARIABLE_BLOCK_LABEL.lane, ${CycleLaneCodec.LANE_PREFIX.length + 1}) AS $cycleIdType);
                |        EXCEPTION WHEN data_exception THEN
                |            cycle_id := NULL;
                |        END;
                |        SELECT $CYCLE_ALIAS.${cycleColumns.status} INTO cycle_status FROM $quotedCycleTable AS $CYCLE_ALIAS
                |        WHERE $CYCLE_ALIAS.${cycleColumns.id} = $VARIABLE_BLOCK_LABEL.cycle_id FOR UPDATE;
                |        IF $VARIABLE_BLOCK_LABEL.cycle_status = '${CycleStatus.CANCELLED.name}' THEN
                |            RETURN false;
                |        END IF;
                |    END IF;
                |${createMoveUpdate(TaskStatus.PENDING, TaskStatusTransitionUtils.restartableStatuses)}
                |    IF NOT FOUND THEN
                |        RETURN false;
                |    END IF;
                |    IF $VARIABLE_BLOCK_LABEL.cycle_status = '${CycleStatus.FINISHED.name}' THEN
                |        UPDATE $quotedCycleTable AS $CYCLE_ALIAS SET ${cycleColumns.status} = '${CycleStatus.ACTIVE.name}', ${cycleColumns.finishedAt} = NULL,
                |            ${cycleColumns.version} = $CYCLE_ALIAS.${cycleColumns.version} + 1
                |        WHERE $CYCLE_ALIAS.${cycleColumns.id} = $VARIABLE_BLOCK_LABEL.cycle_id;
                |    END IF;
                |    RETURN true;
                |END $$ LANGUAGE plpgsql;
                """.trimMargin()
        }

        fun createCompleteAndCancelFunctions(): String =
            """
            |CREATE FUNCTION ${quoteFunctionName(
                "_complete",
            )}(task_id $idSqlType, expected_version bigint) RETURNS boolean AS $$
            |BEGIN
            |${createMoveUpdate(TaskStatus.SUCCEEDED, TaskStatusTransitionUtils.completableStatuses)}
            |    RETURN FOUND;
            |END $$ LANGUAGE plpgsql;
            |
            |CREATE FUNCTION ${quoteFunctionName(
                "_cancel",
            )}(task_id $idSqlType, expected_version bigint, reason text) RETURNS boolean AS $$
            |BEGIN
            |${createMoveUpdate(TaskStatus.CANCELLED, TaskStatusTransitionUtils.cancellableStatuses, "reason")}
            |    RETURN FOUND;
            |END $$ LANGUAGE plpgsql;
            """.trimMargin()

        fun createHoldAndResumeFunctions(): String =
            """
            |CREATE FUNCTION ${quoteFunctionName(
                "_hold",
            )}(task_id $idSqlType, expected_version bigint, reason text) RETURNS boolean AS $$
            |BEGIN
            |${createMoveUpdate(
                TaskStatus.ON_HOLD,
                TaskStatusTransitionUtils.holdableStatuses,
                "reason",
                " AND $givenReasonSql IS NOT NULL",
            )}
            |    RETURN FOUND;
            |END $$ LANGUAGE plpgsql;
            |
            |CREATE FUNCTION ${quoteFunctionName(
                "_resume",
            )}(task_id $idSqlType, expected_version bigint, actor text) RETURNS boolean AS $$
            |BEGIN
            |    UPDATE $quotedTable AS $TASK_ALIAS
            |    SET ${operatorMoveSql.createResumeClause()},
            |        ${columns.resumedBy} = $argumentsAlias.${PostgresOperatorMoveSql.ACTOR_ALIAS}, ${columns.resumedAt} = $argumentsAlias.${PostgresOperatorMoveSql.NOW_ALIAS}
            |    FROM ${createArguments(more = listOf("actor AS ${PostgresOperatorMoveSql.ACTOR_ALIAS}"))}
            |    WHERE $guardSql AND $statusColumn = ${formatLiteral(TaskStatus.ON_HOLD)}
            |      AND $argumentsAlias.${PostgresOperatorMoveSql.ACTOR_ALIAS} IS NOT NULL;
            |    RETURN FOUND;
            |END $$ LANGUAGE plpgsql;
            """.trimMargin()
    }

    private fun createCycleCancelFunction(
        taskTable: TaskTable<*>,
        cycleTable: CycleTable<*>,
    ): String {
        val columns = QuotedTaskColumnMapping(taskTable)
        val cycleColumns = QuotedCycleColumnMapping(cycleTable)
        val quotedTable = SqlIdentifierQuoter.quoteTable(taskTable.name)
        val quotedCycleTable = SqlIdentifierQuoter.quoteTable(cycleTable.name)
        val quotedFunction = SqlIdentifierQuoter.quoteDerivedName(cycleTable.name, "_cancel")
        val cancellable = CycleStatusTransitionUtils.getSourcesOf(CycleStatus.CANCELLED).toSqlList()
        val tasks = TaskStatusTransitionUtils.cancellableStatuses.sortedBy { it.ordinal }.toSqlList()
        val arg = PostgresOperatorMoveSql.ARGUMENTS_ALIAS
        val caller =
            listOf(
                "cycle_id AS ${PostgresOperatorMoveSql.ID_ALIAS}",
                "expected_version AS ${PostgresOperatorMoveSql.VERSION_ALIAS}",
            )
        return """
            |CREATE FUNCTION $quotedFunction(cycle_id ${cycleTable.idType.sqlType}, expected_version bigint) RETURNS boolean AS $$
            |BEGIN
            |    UPDATE $quotedCycleTable AS $CYCLE_ALIAS SET ${cycleColumns.status} = '${CycleStatus.CANCELLED.name}', ${cycleColumns.finishedAt} = now(),
            |        ${cycleColumns.version} = $CYCLE_ALIAS.${cycleColumns.version} + 1
            |    FROM ${PostgresOperatorMoveSql.createFunctionArguments(more = caller)}
            |    WHERE $CYCLE_ALIAS.${cycleColumns.id} = $arg.${PostgresOperatorMoveSql.ID_ALIAS}
            |      AND $CYCLE_ALIAS.${cycleColumns.version} = $arg.${PostgresOperatorMoveSql.VERSION_ALIAS}
            |      AND $CYCLE_ALIAS.${cycleColumns.status} IN ($cancellable);
            |    IF NOT FOUND THEN
            |        RETURN false;
            |    END IF;
            |    UPDATE $quotedTable AS $TASK_ALIAS SET ${PostgresOperatorMoveSql(
            columns,
            TASK_ALIAS,
        ).createSetClause(TaskStatus.CANCELLED)}
            |    FROM ${PostgresOperatorMoveSql.createFunctionArguments(more = caller)}
            |    WHERE $TASK_ALIAS.${columns.lane} = ${CycleLaneCodec.createLaneSql(
            "$arg.${PostgresOperatorMoveSql.ID_ALIAS}",
        )} AND $TASK_ALIAS.${columns.status} IN ($tasks);
            |    RETURN true;
            |END $$ LANGUAGE plpgsql;
            """.trimMargin()
    }

    /**
     * The names a generated function gives its tables, and the label of the block of `_restart` beside a
     * cycle table, which qualifies its variables. Every column is read through one of the two aliases, so
     * the name of a table of the application is never a qualifier and cannot be taken for the label.
     */
    private const val TASK_ALIAS = "move_task"
    private const val CYCLE_ALIAS = "move_cycle"
    private const val VARIABLE_BLOCK_LABEL = "move_var"

    private const val DEFAULT_STUCK_MINUTES = 5L

    /** A lock expired for five minutes has outlived many polls of any worker: certainly stuck. */
    @JvmField
    public val DEFAULT_STUCK_TOLERANCE: Duration = Duration.ofMinutes(DEFAULT_STUCK_MINUTES)
}
