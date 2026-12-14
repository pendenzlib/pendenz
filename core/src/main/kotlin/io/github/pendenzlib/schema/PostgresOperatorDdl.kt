package io.github.pendenzlib.schema

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskStatusTransitions
import io.github.pendenzlib.cycle.CycleLane
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleStatusTransitions
import java.time.Duration

/**
 * Views and functions for operators, generated from a mapping. The views
 * answer the questions the SQL recipes ask; the functions apply the
 * transitions of ADR 0002 with a version check, so a UI or a script can
 * restart, complete, hold, resume or cancel a task without knowing the rules.
 * All of it is optional: run it beside `createTable` when wanted.
 */
public object PostgresOperatorDdl {
    /**
     * Three views, named after the table: `_failures` groups `FAILED`
     * tasks by type, error and status reason, so that results a validator
     * refused for one reason are one row, `_stuck` lists `RUNNING` tasks
     * whose lock expired more than [stuckAfter] ago, `_on_hold` lists every
     * task that is `ON_HOLD`, with the reason in its status reason column
     * (ADR 0054, ADR 0056).
     */
    @JvmStatic
    @JvmOverloads
    public fun views(
        table: TaskTable<*>,
        stuckAfter: Duration = DEFAULT_STUCK_AFTER,
    ): String {
        val c = QuotedColumns(table)
        val t = SqlIdentifiers.table(table.name)

        fun view(suffix: String) = SqlIdentifiers.derived(table.name, suffix)
        return """
            |CREATE VIEW ${view("_failures")} AS
            |SELECT ${c.type}, ${c.lastError}, ${c.statusReason}, count(*) AS tasks,
            |    min(${c.finishedAt}) AS first_failed, max(${c.finishedAt}) AS last_failed
            |FROM $t
            |WHERE ${c.status} = '${TaskStatus.FAILED.name}'
            |GROUP BY ${c.type}, ${c.lastError}, ${c.statusReason};
            |
            |CREATE VIEW ${view("_stuck")} AS
            |SELECT ${c.id}, ${c.type}, ${c.lane}, ${c.lockedBy}, ${c.lockedUntil},
            |    now() - ${c.lockedUntil} AS expired_for, ${c.attempts}
            |FROM $t
            |WHERE ${c.status} = '${TaskStatus.RUNNING.name}'
            |  AND ${c.lockedUntil} < now() - interval '${stuckAfter.seconds} seconds';
            |
            |CREATE VIEW ${view("_on_hold")} AS
            |SELECT ${c.id}, ${c.type}, ${c.status}, ${c.lane}, ${c.priority},
            |    ${c.attempts}, ${c.statusReason}, ${c.lastError}, ${c.createdBy}, ${c.createdAt}, ${c.finishedAt},
            |    ${c.preview}, ${c.result}, ${c.provenance}
            |FROM $t
            |WHERE ${c.status} = '${TaskStatus.ON_HOLD.name}';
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
     * source states come from `TaskStatusTransitions`, the single source
     * of truth.
     */
    @JvmStatic
    @JvmOverloads
    public fun functions(
        table: TaskTable<*>,
        cycleTable: CycleTable<*>? = null,
    ): String {
        val functions = taskFunctions(table, cycleTable)
        return if (cycleTable == null) functions else functions + "\n\n" + cycleCancel(table, cycleTable)
    }

    private fun taskFunctions(
        table: TaskTable<*>,
        cycleTable: CycleTable<*>?,
    ): String {
        val f = Fragments(table)
        val restart = if (cycleTable == null) f.restart() else f.restartInCycle(cycleTable)
        return restart + "\n\n" + f.operatorFunctions() + "\n\n" + f.holdFunctions()
    }

    /** The pieces every generated function is built from, for one mapping. */
    private class Fragments(
        table: TaskTable<*>,
    ) {
        private val c = QuotedColumns(table)
        private val t = SqlIdentifiers.table(table.name)
        private val id = table.idType.sqlType
        private val tableName = table.name
        private val moves = PostgresMoves(c, TASK)
        private val arg = PostgresMoves.ARGS
        private val caller = listOf("task_id AS ${PostgresMoves.ID}", "expected_version AS ${PostgresMoves.VERSION}")
        val guard = "$TASK.${c.id} = $arg.${PostgresMoves.ID} AND $TASK.${c.version} = $arg.${PostgresMoves.VERSION}"
        val status = "$TASK.${c.status}"

        fun fn(suffix: String) = SqlIdentifiers.derived(tableName, suffix)

        /** The reason a function was called with, read where no column of the table can be meant (ADR 0056). */
        private val given = "$arg.${PostgresMoves.REASON}"

        /** The arguments of a function as a derived table: the only place that names its parameters. */
        fun args(
            reason: String = "NULL",
            more: List<String> = emptyList(),
        ) = PostgresMoves.functionArgs(reason, caller + more)

        fun literal(status: TaskStatus) = "'${status.name}'"

        fun from(states: Set<TaskStatus>) = states.sortedBy { it.ordinal }.sqlList()

        /** The UPDATE of one move, the same SET clause and the same condition as the API's (ADR 0031). */
        fun move(
            to: TaskStatus,
            from: Set<TaskStatus>,
            reason: String = "NULL",
            condition: String = "",
        ): String =
            """
            |    UPDATE $t AS $TASK SET ${moves.to(to)}
            |    FROM ${args(reason)}
            |    WHERE $guard AND $status IN (${from(from)}) AND ${moves.movable()}$condition;
            """.trimMargin()

        /** `_restart` for a table without cycles: the move alone. */
        fun restart(): String =
            """
            |CREATE FUNCTION ${fn("_restart")}(task_id $id, expected_version bigint) RETURNS boolean AS $$
            |BEGIN
            |${move(TaskStatus.PENDING, TaskStatusTransitions.restartable)}
            |    RETURN FOUND;
            |END $$ LANGUAGE plpgsql;
            """.trimMargin()

        /**
         * `_restart` beside a cycle table, as the API does it (ADR 0053): the cycle row is locked before the
         * task moves, a cancelled cycle refuses, a finished one is ACTIVE again. Text after the lane's prefix
         * that is no id names no cycle, as for the API, and the task is restarted as outside a cycle. The
         * variables are read through the label of their block, so that no column can be meant.
         */
        fun restartInCycle(cycleTable: CycleTable<*>): String {
            val cc = QuotedCycleColumns(cycleTable)
            val ct = SqlIdentifiers.table(cycleTable.name)
            val cycleIdType = cycleTable.idType.sqlType
            return """
                |CREATE FUNCTION ${fn("_restart")}(task_id $id, expected_version bigint) RETURNS boolean AS $$
                |<<$VARS>>
                |DECLARE
                |    lane text;
                |    cycle_id $cycleIdType;
                |    cycle_status text;
                |BEGIN
                |    SELECT $TASK.${c.lane} INTO lane FROM $t AS $TASK, ${args()}
                |    WHERE $TASK.${c.id} = $arg.${PostgresMoves.ID};
                |    IF left($VARS.lane, ${CycleLane.PREFIX.length}) = '${CycleLane.PREFIX}' THEN
                |        BEGIN
                |            cycle_id := CAST(substr($VARS.lane, ${CycleLane.PREFIX.length + 1}) AS $cycleIdType);
                |        EXCEPTION WHEN data_exception THEN
                |            cycle_id := NULL;
                |        END;
                |        SELECT $CYCLE.${cc.status} INTO cycle_status FROM $ct AS $CYCLE
                |        WHERE $CYCLE.${cc.id} = $VARS.cycle_id FOR UPDATE;
                |        IF $VARS.cycle_status = '${CycleStatus.CANCELLED.name}' THEN
                |            RETURN false;
                |        END IF;
                |    END IF;
                |${move(TaskStatus.PENDING, TaskStatusTransitions.restartable)}
                |    IF NOT FOUND THEN
                |        RETURN false;
                |    END IF;
                |    IF $VARS.cycle_status = '${CycleStatus.FINISHED.name}' THEN
                |        UPDATE $ct AS $CYCLE SET ${cc.status} = '${CycleStatus.ACTIVE.name}', ${cc.finishedAt} = NULL,
                |            ${cc.version} = $CYCLE.${cc.version} + 1
                |        WHERE $CYCLE.${cc.id} = $VARS.cycle_id;
                |    END IF;
                |    RETURN true;
                |END $$ LANGUAGE plpgsql;
                """.trimMargin()
        }

        fun operatorFunctions(): String =
            """
            |CREATE FUNCTION ${fn("_complete")}(task_id $id, expected_version bigint) RETURNS boolean AS $$
            |BEGIN
            |${move(TaskStatus.SUCCEEDED, TaskStatusTransitions.completable)}
            |    RETURN FOUND;
            |END $$ LANGUAGE plpgsql;
            |
            |CREATE FUNCTION ${fn("_cancel")}(task_id $id, expected_version bigint, reason text) RETURNS boolean AS $$
            |BEGIN
            |${move(TaskStatus.CANCELLED, TaskStatusTransitions.cancellable, "reason")}
            |    RETURN FOUND;
            |END $$ LANGUAGE plpgsql;
            """.trimMargin()

        fun holdFunctions(): String =
            """
            |CREATE FUNCTION ${fn("_hold")}(task_id $id, expected_version bigint, reason text) RETURNS boolean AS $$
            |BEGIN
            |${move(TaskStatus.ON_HOLD, TaskStatusTransitions.holdable, "reason", " AND $given IS NOT NULL")}
            |    RETURN FOUND;
            |END $$ LANGUAGE plpgsql;
            |
            |CREATE FUNCTION ${fn("_resume")}(task_id $id, expected_version bigint, actor text) RETURNS boolean AS $$
            |BEGIN
            |    UPDATE $t AS $TASK
            |    SET ${moves.release()},
            |        ${c.resumedBy} = $arg.${PostgresMoves.ACTOR}, ${c.resumedAt} = $arg.${PostgresMoves.NOW}
            |    FROM ${args(more = listOf("actor AS ${PostgresMoves.ACTOR}"))}
            |    WHERE $guard AND $status = ${literal(TaskStatus.ON_HOLD)}
            |      AND $arg.${PostgresMoves.ACTOR} IS NOT NULL;
            |    RETURN FOUND;
            |END $$ LANGUAGE plpgsql;
            """.trimMargin()
    }

    private fun cycleCancel(
        table: TaskTable<*>,
        cycleTable: CycleTable<*>,
    ): String {
        val c = QuotedColumns(table)
        val cc = QuotedCycleColumns(cycleTable)
        val t = SqlIdentifiers.table(table.name)
        val ct = SqlIdentifiers.table(cycleTable.name)
        val fn = SqlIdentifiers.derived(cycleTable.name, "_cancel")
        val cancellable = CycleStatusTransitions.sourcesOf(CycleStatus.CANCELLED).sqlList()
        val tasks = TaskStatusTransitions.cancellable.sortedBy { it.ordinal }.sqlList()
        val arg = PostgresMoves.ARGS
        val caller = listOf("cycle_id AS ${PostgresMoves.ID}", "expected_version AS ${PostgresMoves.VERSION}")
        return """
            |CREATE FUNCTION $fn(cycle_id ${cycleTable.idType.sqlType}, expected_version bigint) RETURNS boolean AS $$
            |BEGIN
            |    UPDATE $ct AS $CYCLE SET ${cc.status} = '${CycleStatus.CANCELLED.name}', ${cc.finishedAt} = now(),
            |        ${cc.version} = $CYCLE.${cc.version} + 1
            |    FROM ${PostgresMoves.functionArgs(more = caller)}
            |    WHERE $CYCLE.${cc.id} = $arg.${PostgresMoves.ID}
            |      AND $CYCLE.${cc.version} = $arg.${PostgresMoves.VERSION}
            |      AND $CYCLE.${cc.status} IN ($cancellable);
            |    IF NOT FOUND THEN
            |        RETURN false;
            |    END IF;
            |    UPDATE $t AS $TASK SET ${PostgresMoves(c, TASK).to(TaskStatus.CANCELLED)}
            |    FROM ${PostgresMoves.functionArgs(more = caller)}
            |    WHERE $TASK.${c.lane} = ${CycleLane.sql("$arg.${PostgresMoves.ID}")} AND $TASK.${c.status} IN ($tasks);
            |    RETURN true;
            |END $$ LANGUAGE plpgsql;
            """.trimMargin()
    }

    /**
     * The names a generated function gives its tables, and the label of the block of `_restart` beside a
     * cycle table, which qualifies its variables. Every column is read through one of the two aliases, so
     * the name of a table of the application is never a qualifier and cannot be taken for the label.
     */
    private const val TASK = "move_task"
    private const val CYCLE = "move_cycle"
    private const val VARS = "move_var"

    private const val DEFAULT_STUCK_MINUTES = 5L

    /** A lock expired for five minutes has outlived many polls of any worker: certainly stuck. */
    @JvmField
    public val DEFAULT_STUCK_AFTER: Duration = Duration.ofMinutes(DEFAULT_STUCK_MINUTES)
}
