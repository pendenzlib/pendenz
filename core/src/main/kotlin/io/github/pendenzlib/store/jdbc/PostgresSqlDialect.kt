package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.cycle.CycleQuery
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.ExecutionTimeoutTable
import io.github.pendenzlib.schema.PauseTable
import io.github.pendenzlib.schema.PostgresOperatorMoveSql
import io.github.pendenzlib.schema.QuotedCycleColumnMapping
import io.github.pendenzlib.schema.QuotedTaskColumnMapping
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.SqlIdentifierQuoter
import io.github.pendenzlib.schema.TaskTable

/** The [SqlDialect] for PostgreSQL: `SKIP LOCKED`, `jsonb`, arrays and `RETURNING`. */
public object PostgresSqlDialect : SqlDialect {
    /** `clock_timestamp()` moves within a transaction, `now()` does not. */
    override val databaseTimeSql: String = "SELECT clock_timestamp()"

    override fun createTaskSql(
        taskTable: TaskTable<*>,
        payloadColumns: List<PayloadColumn>,
        limitTable: ResourceLimitTable?,
        blockTable: ResourceBlockTable?,
    ): TaskSql {
        val filtersResources = limitTable != null || blockTable != null
        val statements = TaskStatementSql(taskTable, payloadColumns, filtersResources)
        val dueGroups = PostgresDueGroupSql(taskTable, filtersResources)
        return TaskSql(
            insert = statements.insert,
            insertWithId = statements.insertWithId,
            findIdByKey = statements.findIdByKey,
            lockDueIds = statements.lockDueIds,
            promote = statements.promote,
            lockTasksWithExpiredLock = statements.lockTasksWithExpiredLock,
            claim = statements.claim,
            readDueGroups = statements.readDueGroups,
            countRunningPerResource = statements.countRunningPerResource,
            claimFromLane = statements.claimFromLane,
            claimWithoutLane = statements.claimWithoutLane,
            extendLock = statements.extendLock,
            extendCancelledTaskLock = statements.extendCancelledTaskLock,
            unlockCancelled = statements.unlockCancelled,
            unlockExpiredCancelled = statements.unlockExpiredCancelled,
            finish = statements.finish,
            defer = statements.defer,
            releaseClaim = statements.releaseClaim,
            readPayload = statements.readPayload,
            find = statements.find,
            search = statements::createTaskSearchSql,
            readBacklog = statements.readBacklog,
            move = statements::createMoveSql,
            resume = statements.resume,
            resumeLane = statements.resumeLane,
            deleteFinished = statements.deleteFinished,
            archiveFinished = statements::createArchiveSql,
            lockSchedule = createScheduleLockSql(taskTable),
            replaceWaiting = statements.replaceWaiting,
            readFirstDueGroups = dueGroups.readFirstDueGroups,
            findClaimIndex = dueGroups.findClaimIndex,
        )
    }

    override fun createResourceLimitSql(
        taskTable: TaskTable<*>,
        limitTable: ResourceLimitTable,
    ): ResourceLimitSql {
        val quotedLimitTable = SqlIdentifierQuoter.quoteTable(limitTable.name)
        val name = SqlIdentifierQuoter.quoteColumn(limitTable.columnMapping.name)
        val maxRunning = SqlIdentifierQuoter.quoteColumn(limitTable.columnMapping.maxRunning)
        return ResourceLimitSql(
            setLimit =
                "INSERT INTO $quotedLimitTable ($name, $maxRunning) VALUES (?, ?) " +
                    "ON CONFLICT ($name) DO UPDATE SET $maxRunning = EXCLUDED.$maxRunning",
            seedLimit =
                "INSERT INTO $quotedLimitTable ($name, $maxRunning) VALUES (?, ?) ON CONFLICT ($name) DO NOTHING",
            removeLimit = "DELETE FROM $quotedLimitTable WHERE $name = ?",
            readLimits = "SELECT $name, $maxRunning FROM $quotedLimitTable ORDER BY $name",
            acquireClaimLock = createClaimLockSql(taskTable),
        )
    }

    override fun createResourceBlockSql(blockTable: ResourceBlockTable): ResourceBlockSql {
        val quotedBlockTable = SqlIdentifierQuoter.quoteTable(blockTable.name)
        val name = SqlIdentifierQuoter.quoteColumn(blockTable.columnMapping.name)
        val blockedUntil = SqlIdentifierQuoter.quoteColumn(blockTable.columnMapping.blockedUntil)
        val reason = SqlIdentifierQuoter.quoteColumn(blockTable.columnMapping.reason)
        val blockedAt = SqlIdentifierQuoter.quoteColumn(blockTable.columnMapping.blockedAt)
        return ResourceBlockSql(
            // An earlier time leaves the row alone: a block is never shortened by a second report.
            block =
                """
                INSERT INTO $quotedBlockTable AS block ($name, $blockedUntil, $reason, $blockedAt) VALUES (?, ?, ?, ?)
                ON CONFLICT ($name) DO UPDATE
                SET $blockedUntil = EXCLUDED.$blockedUntil, $reason = EXCLUDED.$reason, $blockedAt = EXCLUDED.$blockedAt
                WHERE block.$blockedUntil <= EXCLUDED.$blockedUntil
                """.trimIndent(),
            unblock = "DELETE FROM $quotedBlockTable WHERE $name = ?",
            readBlocks = "SELECT $name, $blockedUntil, $reason, $blockedAt FROM $quotedBlockTable ORDER BY $name",
            readActiveBlocks = "SELECT $name FROM $quotedBlockTable WHERE $blockedUntil > ?",
            deleteExpired = "DELETE FROM $quotedBlockTable WHERE $blockedUntil <= ?",
        )
    }

    override fun createResourceRateSql(
        rateTable: ResourceRateTable,
        startTable: ResourceStartTable,
    ): ResourceRateSql {
        val quotedRateTable = SqlIdentifierQuoter.quoteTable(rateTable.name)
        val name = SqlIdentifierQuoter.quoteColumn(rateTable.columnMapping.name)
        val maxStarts = SqlIdentifierQuoter.quoteColumn(rateTable.columnMapping.maxStarts)
        val period = SqlIdentifierQuoter.quoteColumn(rateTable.columnMapping.period)
        val quotedStartTable = SqlIdentifierQuoter.quoteTable(startTable.name)
        val resource = SqlIdentifierQuoter.quoteColumn(startTable.columnMapping.resource)
        val startedAt = SqlIdentifierQuoter.quoteColumn(startTable.columnMapping.startedAt)
        val values = "VALUES (?, ?, ? * interval '1 millisecond')"
        return ResourceRateSql(
            setRate =
                "INSERT INTO $quotedRateTable ($name, $maxStarts, $period) $values " +
                    "ON CONFLICT ($name) DO UPDATE SET $maxStarts = EXCLUDED.$maxStarts, $period = EXCLUDED.$period",
            seedRate =
                "INSERT INTO $quotedRateTable ($name, $maxStarts, $period) $values ON CONFLICT ($name) DO NOTHING",
            removeRate = "DELETE FROM $quotedRateTable WHERE $name = ?",
            readRates =
                "SELECT $name, $maxStarts, (extract(epoch FROM $period) * 1000)::bigint " +
                    "AS ${ResourceRateSql.PERIOD_MILLIS_ALIAS} FROM $quotedRateTable ORDER BY $name",
            // The first condition reads only the longest window through the index on the start time; the
            // lateral join then finds each start's rate, the longest name first, ties by name as in the poll.
            // PostgreSQL refuses a pattern that ends in a single backslash, so such a name is read with it doubled.
            // The prefix keeps the name of the subquery apart from the tables of an application.
            countStartsPerResource =
                """
                WITH pendenz_rate_pattern AS MATERIALIZED (
                    SELECT $name AS name, $period AS period,
                        $name || repeat(chr(92), (length($name) - length(rtrim($name, chr(92)))) % 2) AS pattern
                    FROM $quotedRateTable
                )
                SELECT s.$resource, count(*) AS ${ResourceRateSql.STARTS_COUNT_ALIAS}
                FROM $quotedStartTable s
                CROSS JOIN LATERAL (
                    SELECT r.period FROM pendenz_rate_pattern r WHERE s.$resource LIKE r.pattern
                    ORDER BY length(r.pattern) DESC, r.name LIMIT 1
                ) m
                WHERE s.$startedAt > CAST(? AS timestamptz) - (SELECT max(period) FROM pendenz_rate_pattern)
                  AND s.$startedAt > CAST(? AS timestamptz) - m.period
                GROUP BY s.$resource
                """.trimIndent(),
            recordStarts =
                "INSERT INTO $quotedStartTable ($resource, $startedAt) " +
                    "SELECT unnest(CAST(? AS varchar[])), CAST(? AS timestamptz)",
            deleteStartsBefore = "DELETE FROM $quotedStartTable WHERE $startedAt <= ?",
        )
    }

    /**
     * The two-key form, Pendenz's class and the table's OID: the same lock
     * however the table is spelled, and apart from the one-key locks of the
     * application. The name is a literal because there is nothing to bind.
     */
    private fun createClaimLockSql(taskTable: TaskTable<*>): String {
        val name = SqlIdentifierQuoter.quoteTable(taskTable.name).replace("'", "''")
        return "SELECT pg_advisory_xact_lock($ADVISORY_LOCK_CLASS, '$name'::regclass::oid::int)"
    }

    /**
     * The two-key form with a class of its own and a hash of the table's
     * OID and the schedule name: apart from the claim lock, and the same
     * schedule of another table is another lock. A hash collision only
     * makes two schedules wait for each other.
     */
    private fun createScheduleLockSql(taskTable: TaskTable<*>): String {
        val name = SqlIdentifierQuoter.quoteTable(taskTable.name).replace("'", "''")
        return "SELECT pg_advisory_xact_lock($SCHEDULE_LOCK_CLASS, " +
            "hashtext('$name'::regclass::oid::text || '/' || ?))"
    }

    /** The first key of the claim lock: "PEND" in ASCII. */
    private const val ADVISORY_LOCK_CLASS = 0x50454E44

    /** The statuses of a cycle that has ended, as literals: FINISHED and CANCELLED. */
    private val ENDED = CycleStatus.entries.filter { it.isFinal }.joinToString(", ") { "'${it.name}'" }

    /** The first key of the schedule locks: "PSCH" in ASCII. */
    private const val SCHEDULE_LOCK_CLASS = 0x50534348

    /**
     * The most bytes of payload, as text, that a claim returns for a task; the worker reads a larger one apart (ADR
     * 0085). Below it, one statement costs less than two; above it, a poll could return more than the memory holds.
     */
    private const val MAX_CLAIMED_PAYLOAD_BYTES_PER_TASK = 100_000

    override fun createCycleSql(
        taskTable: TaskTable<*>,
        cycleTable: CycleTable<*>,
    ): CycleSql {
        val statements = CycleStatementSql(taskTable, cycleTable)
        return CycleSql(
            insertCycle = statements.insertCycle,
            insertCycleWithId = statements.insertCycleWithId,
            insertTasksFromQuery = statements::createInsertFromQuerySql,
            findCycle = statements.findCycle,
            searchCycles = statements::createCycleSearchSql,
            lockCycle = statements.lockCycle,
            lockPredecessor = statements.lockPredecessor,
            updateCycleStatus = statements.updateCycleStatus,
            readDueCycles = statements.readDueCycles,
            lockDueCycle = statements.lockDueCycle,
            startPlannedCycle = statements.startPlannedCycle,
            replanCycle = statements.replanCycle,
            updatePausedMark = statements.updatePausedMark,
            holdLane = statements.holdLane,
            resumeLaneAfterPause = statements.resumeLaneAfterPause,
            cancelLane = statements.cancelLane,
            countTasksByStatus = statements.countTasksByStatus,
            lockFinishableCycles = statements.lockFinishableCycles,
            finishCycles = statements.finishCycles,
            finishedCycles = statements.finishedCycles,
            lockExpiredCycles = statements.lockExpiredCycles,
            deleteFinishedCycles = statements.deleteFinishedCycles,
            callOffSuccessors = statements.callOffSuccessors,
            findNewestCycle = statements.findNewestCycle,
            findLatestCycleEnd = statements.findLatestCycleEnd,
        )
    }

    override fun createExecutionTimeoutSql(timeoutTable: ExecutionTimeoutTable): ExecutionTimeoutSql {
        val quotedTable = SqlIdentifierQuoter.quoteTable(timeoutTable.name)
        val type = SqlIdentifierQuoter.quoteColumn(timeoutTable.columnMapping.type)
        val timeout = SqlIdentifierQuoter.quoteColumn(timeoutTable.columnMapping.timeout)
        val maxSeconds = ExecutionTimeoutSql.MAX_TIMEOUT_SECONDS
        return ExecutionTimeoutSql(
            setTimeout =
                "INSERT INTO $quotedTable ($type, $timeout) VALUES (?, CAST(? AS bigint) * interval '1 microsecond') " +
                    "ON CONFLICT ($type) DO UPDATE SET $timeout = EXCLUDED.$timeout",
            removeTimeout = "DELETE FROM $quotedTable WHERE $type = ?",
            // Microseconds, so that a value below a millisecond is told from zero, and bounded, so that no
            // interval overflows the bigint. LEAST and GREATEST ignore NULL, so a NULL of a table without
            // NOT NULL is made zero first and is a row no worker uses, not the longest timeout. The months
            // tell an interval by the calendar from one of a fixed length, a year counting as twelve
            readTimeouts =
                "SELECT $type, " +
                    "(GREATEST(LEAST(COALESCE(extract(epoch FROM $timeout), 0), $maxSeconds), -$maxSeconds) " +
                    "* 1000000)::bigint " +
                    "AS ${ExecutionTimeoutSql.TIMEOUT_MICROS_ALIAS}, " +
                    "COALESCE(extract(year FROM $timeout) * 12 + extract(month FROM $timeout), 0)::int " +
                    "AS ${ExecutionTimeoutSql.TIMEOUT_MONTHS_ALIAS} FROM $quotedTable ORDER BY $type",
        )
    }

    override fun createPauseSql(pauseTable: PauseTable): PauseSql {
        val quotedTable = SqlIdentifierQuoter.quoteTable(pauseTable.name)
        val type = SqlIdentifierQuoter.quoteColumn(pauseTable.columnMapping.type)
        val reason = SqlIdentifierQuoter.quoteColumn(pauseTable.columnMapping.reason)
        val pausedBy = SqlIdentifierQuoter.quoteColumn(pauseTable.columnMapping.pausedBy)
        val pausedAt = SqlIdentifierQuoter.quoteColumn(pauseTable.columnMapping.pausedAt)
        return PauseSql(
            pause =
                "INSERT INTO $quotedTable ($type, $reason, $pausedBy, $pausedAt) VALUES (?, ?, ?, ?) " +
                    "ON CONFLICT ($type) DO NOTHING",
            resume = "DELETE FROM $quotedTable WHERE $type = ?",
            readPauses = "SELECT $type, $reason, $pausedBy, $pausedAt FROM $quotedTable ORDER BY $type",
            readPausedTypes = "SELECT $type FROM $quotedTable",
        )
    }

    override fun createCycleRecurrenceSql(
        recurrenceTable: CycleRecurrenceTable,
        cycleTable: CycleTable<*>,
    ): CycleRecurrenceSql {
        val columns = recurrenceTable.columnMapping
        val quotedTable = SqlIdentifierQuoter.quoteTable(recurrenceTable.name)
        val quotedCycleTable = SqlIdentifierQuoter.quoteTable(cycleTable.name)
        val cycleType = SqlIdentifierQuoter.quoteColumn(cycleTable.columnMapping.type)
        val cycleCreator = SqlIdentifierQuoter.quoteColumn(cycleTable.columnMapping.createdBy)
        val cycleStatus = SqlIdentifierQuoter.quoteColumn(cycleTable.columnMapping.status)
        val type = SqlIdentifierQuoter.quoteColumn(columns.type)
        val enabled = SqlIdentifierQuoter.quoteColumn(columns.enabled)
        val interval = SqlIdentifierQuoter.quoteColumn(columns.interval)
        val cron = SqlIdentifierQuoter.quoteColumn(columns.cron)
        val zone = SqlIdentifierQuoter.quoteColumn(columns.zone)
        val anchor = SqlIdentifierQuoter.quoteColumn(columns.anchor)
        val insert =
            "INSERT INTO $quotedTable ($type, $enabled, $interval, $cron, $zone, $anchor) " +
                "VALUES (?, ?, CAST(? AS bigint) * interval '1 millisecond', ?, ?, ?)"
        // The months tell an interval by the calendar from one of a fixed length; a year counts as twelve
        val row =
            "$type, $enabled, $cron, $zone, $anchor, " +
                "(extract(epoch FROM $interval) * 1000)::bigint AS ${CycleRecurrenceSql.INTERVAL_MILLIS_ALIAS}, " +
                "coalesce(extract(year FROM $interval) * 12 + extract(month FROM $interval), 0)::int " +
                "AS ${CycleRecurrenceSql.INTERVAL_MONTHS_ALIAS}"
        return CycleRecurrenceSql(
            setRecurrence =
                "$insert ON CONFLICT ($type) DO UPDATE SET $enabled = EXCLUDED.$enabled, " +
                    "$interval = EXCLUDED.$interval, $cron = EXCLUDED.$cron, $zone = EXCLUDED.$zone, " +
                    "$anchor = EXCLUDED.$anchor",
            seedRecurrence = "$insert ON CONFLICT ($type) DO NOTHING",
            removeRecurrence = "DELETE FROM $quotedTable WHERE $type = ?",
            readRecurrences = "SELECT $row FROM $quotedTable ORDER BY $type",
            readTypesWithoutOpenCycle =
                """
                SELECT r.$type FROM $quotedTable r
                WHERE r.$enabled AND r.$type = ANY (?)
                  AND NOT EXISTS (
                      SELECT 1 FROM $quotedCycleTable c
                      WHERE c.$cycleType = r.$type AND c.$cycleCreator = ? || r.$type
                        AND c.$cycleStatus NOT IN ($ENDED))
                ORDER BY r.$type
                """.trimIndent(),
            // Writes the row unchanged: a transaction whose snapshot is older than another's plan then fails
            // under REPEATABLE READ, where a lock alone leaves it a free row and no sight of that plan
            lockEnabledRecurrence =
                """
                UPDATE $quotedTable SET $enabled = $enabled
                WHERE $type = (
                    SELECT $type FROM $quotedTable WHERE $type = ? AND $enabled FOR UPDATE SKIP LOCKED)
                RETURNING $row
                """.trimIndent(),
        )
    }

    /**
     * The cycle statements, one per property.
     *
     * @param taskTable the table with the tasks of the cycles.
     * @param cycleTable the table with one row per cycle, which the lanes of the tasks refer to.
     */
    private class CycleStatementSql(
        taskTable: TaskTable<*>,
        cycleTable: CycleTable<*>,
    ) {
        private val quotedTable = SqlIdentifierQuoter.quoteTable(taskTable.name)
        private val taskColumns = QuotedTaskColumnMapping(taskTable)
        private val quotedCycleTable = SqlIdentifierQuoter.quoteTable(cycleTable.name)
        private val cycleColumns = QuotedCycleColumnMapping(cycleTable)
        private val operatorMoveSql = PostgresOperatorMoveSql(taskColumns, quotedTable)
        private val operatorArgumentsSql = PostgresOperatorMoveSql.BOUND_ARGUMENTS_SQL
        private val idSqlType = taskTable.idType.sqlType
        private val cycleColumnList =
            listOf(
                cycleColumns.type,
                cycleColumns.status,
                cycleColumns.description,
                cycleColumns.createdAt,
                cycleColumns.createdBy,
                cycleColumns.startsAt,
                cycleColumns.predecessorId,
                cycleColumns.awaitedPredecessorEnd,
                cycleColumns.startedAt,
                cycleColumns.paused,
                cycleColumns.version,
            ).joinToString(", ")
        private val allCycleColumns = "${cycleColumns.id}, $cycleColumnList, ${cycleColumns.finishedAt}"
        private val qualifiedCycleColumns = allCycleColumns.split(", ").joinToString(", ") { "cycle.$it" }

        // The statuses are literals, not parameters: only then does the planner see that the statement reads
        // planned cycles alone and take the partial index on them (ADR 0057)
        private val plannedStatusSql = "'${CycleStatus.PLANNED.name}'"

        /**
         * What makes the planned cycle `cycle` due at the bound time: it is not paused (ADR 0064), and its
         * start time and its predecessor allow it. The
         * predecessor has ended by its status, and no task of it is cancelled with its handler still running:
         * the predicate of `_held_idx`, with literals so that the planner sees it (ADR 0061).
         */
        private val dueCondition =
            """
            cycle.${cycleColumns.status} = $plannedStatusSql
              AND cycle.${cycleColumns.paused} IS NOT TRUE
              AND (cycle.${cycleColumns.startsAt} IS NULL OR cycle.${cycleColumns.startsAt} <= ?)
              AND (cycle.${cycleColumns.predecessorId} IS NULL OR EXISTS (
                SELECT 1 FROM $quotedCycleTable AS predecessor
                WHERE predecessor.${cycleColumns.id} = cycle.${cycleColumns.predecessorId}
                  AND (predecessor.${cycleColumns.status} = '${CycleStatus.FINISHED.name}'
                    OR (predecessor.${cycleColumns.status} = '${CycleStatus.CANCELLED.name}'
                      AND cycle.${cycleColumns.awaitedPredecessorEnd} = '${AwaitedPredecessorEnd.ANY.name}'))
                  AND NOT EXISTS (
                    SELECT 1 FROM $quotedTable AS task
                    WHERE task.${taskColumns.lane} = ${CycleLaneCodec.createLaneSql("predecessor.${cycleColumns.id}")}
                      AND task.${taskColumns.status} = '${TaskStatus.CANCELLED.name}' AND task.${taskColumns.lockedBy} IS NOT NULL
                  )
              ))
            """.trimIndent()

        val insertCycle =
            """
            INSERT INTO $quotedCycleTable ($cycleColumnList) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
            RETURNING ${cycleColumns.id}
            """.trimIndent()

        val insertCycleWithId =
            """
            INSERT INTO $quotedCycleTable (${cycleColumns.id}, $cycleColumnList) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
            RETURNING ${cycleColumns.id}
            """.trimIndent()

        val readDueCycles =
            """
            SELECT cycle.${cycleColumns.id}, cycle.${cycleColumns.type} FROM $quotedCycleTable AS cycle
            WHERE cycle.${cycleColumns.type} = ANY (?) AND $dueCondition
            ORDER BY cycle.${cycleColumns.id}
            """.trimIndent()

        val lockDueCycle =
            """
            SELECT $qualifiedCycleColumns FROM $quotedCycleTable AS cycle
            WHERE cycle.${cycleColumns.id} = ? AND $dueCondition
            FOR UPDATE OF cycle SKIP LOCKED
            """.trimIndent()

        // Locks before it changes and skips what is held, so it waits for nobody; a row that was changed
        // and committed between the read and the lock is checked again as it is then. The predecessor is
        // taken as it was read: CANCELLED is final (ADR 0067)
        val callOffSuccessors =
            """
            UPDATE $quotedCycleTable AS cycle
            SET ${cycleColumns.status} = ?, ${cycleColumns.finishedAt} = ?, ${cycleColumns.version} = cycle.${cycleColumns.version} + 1
            WHERE cycle.${cycleColumns.id} IN (
                SELECT waiting.${cycleColumns.id} FROM $quotedCycleTable AS waiting
                JOIN $quotedCycleTable AS predecessor ON predecessor.${cycleColumns.id} = waiting.${cycleColumns.predecessorId}
                WHERE waiting.${cycleColumns.status} = $plannedStatusSql AND waiting.${cycleColumns.paused} IS NOT TRUE
                  AND waiting.${cycleColumns.awaitedPredecessorEnd} IS DISTINCT FROM '${AwaitedPredecessorEnd.ANY.name}'
                  AND starts_with(waiting.${cycleColumns.createdBy}, ?)
                  AND predecessor.${cycleColumns.status} = '${CycleStatus.CANCELLED.name}'
                FOR UPDATE OF waiting SKIP LOCKED
            )
            RETURNING cycle.${cycleColumns.id}, cycle.${cycleColumns.type}, cycle.${cycleColumns.createdBy}
            """.trimIndent()

        val startPlannedCycle =
            """
            UPDATE $quotedCycleTable SET ${cycleColumns.status} = '${CycleStatus.ACTIVE.name}', ${cycleColumns.startedAt} = ?,
                ${cycleColumns.version} = ${cycleColumns.version} + 1
            WHERE ${cycleColumns.id} = ? AND ${cycleColumns.status} = $plannedStatusSql
            """.trimIndent()

        val replanCycle =
            """
            UPDATE $quotedCycleTable SET ${cycleColumns.startsAt} = ?, ${cycleColumns.predecessorId} = ?, ${cycleColumns.awaitedPredecessorEnd} = ?,
                ${cycleColumns.version} = ${cycleColumns.version} + 1
            WHERE ${cycleColumns.id} = ? AND ${cycleColumns.status} = $plannedStatusSql
            """.trimIndent()

        // A row that fits waits for a transaction that holds it, the start of the cycle for one, and is read
        // again after it: a pause that meets the start changes no row once the start has committed (ADR 0064)
        val updatePausedMark =
            """
            UPDATE $quotedCycleTable SET ${cycleColumns.paused} = ?, ${cycleColumns.version} = ${cycleColumns.version} + 1
            WHERE ${cycleColumns.id} = ? AND ${cycleColumns.status} = $plannedStatusSql AND (${cycleColumns.paused} IS TRUE) <> ?
            """.trimIndent()

        fun createInsertFromQuerySql(
            querySql: String,
            columns: List<PayloadColumn>,
            resourceSql: String?,
        ): String {
            val payload = columns.joinToString("") { ", ${SqlIdentifierQuoter.quoteColumn(it.name)}" }
            return """
                INSERT INTO $quotedTable (${taskColumns.type}, ${taskColumns.status}, ${taskColumns.runAt}, ${taskColumns.attempts}, ${taskColumns.version}, ${taskColumns.createdAt},
                                ${taskColumns.createdBy}, ${taskColumns.payloadVersion}, ${taskColumns.lane}, ${taskColumns.priority}, ${taskColumns.resource},
                                ${taskColumns.correlationId}, ${taskColumns.parentId}, ${taskColumns.statusReason}$payload)
                SELECT ?, ?, ?, 0, 0, ?, ?, ?, ?, ?, ${resourceSql ?: "?"}, ?, CAST(? AS $idSqlType),
                       CAST(? AS text), q.*
                FROM ($querySql) AS q
                """.trimIndent()
        }

        val findCycle =
            """
            SELECT $allCycleColumns FROM $quotedCycleTable WHERE ${cycleColumns.id} = ?
            """.trimIndent()

        fun createCycleSearchSql(query: CycleQuery): String {
            val conditions =
                listOfNotNull(
                    "${cycleColumns.type} = ANY (?)".takeIf { query.taskTypes.isNotEmpty() },
                    "${cycleColumns.status} = ANY (?)".takeIf { query.statuses.isNotEmpty() },
                    "${cycleColumns.createdBy} = ?".takeIf { query.createdBy != null },
                    "(${cycleColumns.createdAt}, ${cycleColumns.id}) < (?, ?)".takeIf { query.cursor != null },
                )
            val where = if (conditions.isEmpty()) "" else " WHERE " + conditions.joinToString(" AND ")
            return "SELECT $allCycleColumns FROM $quotedCycleTable$where " +
                "ORDER BY ${cycleColumns.createdAt} DESC, ${cycleColumns.id} DESC LIMIT ?"
        }

        val findNewestCycle =
            """
            SELECT $allCycleColumns FROM $quotedCycleTable WHERE ${cycleColumns.type} = ? AND ${cycleColumns.createdBy} = ?
            ORDER BY ${cycleColumns.status} IN ($ENDED), ${cycleColumns.createdAt} DESC, ${cycleColumns.id} DESC LIMIT 1
            """.trimIndent()

        val findLatestCycleEnd =
            """
            SELECT max(${cycleColumns.finishedAt}) AS ${CycleSql.LATEST_END_ALIAS} FROM $quotedCycleTable
            WHERE ${cycleColumns.type} = ? AND ${cycleColumns.createdBy} = ? AND ${cycleColumns.status} IN ($ENDED)
            """.trimIndent()

        val lockCycle =
            """
            SELECT $allCycleColumns FROM $quotedCycleTable WHERE ${cycleColumns.id} = ? FOR UPDATE
            """.trimIndent()

        // KEY SHARE is the lock a foreign key takes on the row it points at: it holds off a DELETE and a
        // FOR UPDATE, not an UPDATE of the status
        val lockPredecessor =
            """
            SELECT $allCycleColumns FROM $quotedCycleTable WHERE ${cycleColumns.id} = ? FOR KEY SHARE
            """.trimIndent()

        val updateCycleStatus =
            """
            UPDATE $quotedCycleTable SET ${cycleColumns.status} = ?, ${cycleColumns.finishedAt} = ?, ${cycleColumns.version} = ${cycleColumns.version} + 1
            FROM (
                SELECT ${cycleColumns.id} AS moved_id, ${cycleColumns.status} AS ${CycleSql.MOVED_FROM_ALIAS} FROM $quotedCycleTable
                WHERE ${cycleColumns.id} = ? AND ${cycleColumns.status} = ANY (?) FOR UPDATE
            ) AS moved
            WHERE ${cycleColumns.id} = moved.moved_id
            RETURNING moved.${CycleSql.MOVED_FROM_ALIAS}
            """.trimIndent()

        val holdLane =
            """
            UPDATE $quotedTable SET ${operatorMoveSql.createSetClause(TaskStatus.ON_HOLD)}
            FROM $operatorArgumentsSql
            WHERE ${taskColumns.lane} = ? AND ${taskColumns.status} = ANY (?)
            """.trimIndent()

        val resumeLaneAfterPause =
            """
            UPDATE $quotedTable SET ${operatorMoveSql.createResumeClause()}
            FROM $operatorArgumentsSql
            WHERE ${taskColumns.lane} = ? AND ${taskColumns.status} = '${TaskStatus.ON_HOLD.name}'
              AND ${taskColumns.statusReason} = ${PostgresOperatorMoveSql.ARGUMENTS_ALIAS}.${PostgresOperatorMoveSql.REASON_ALIAS}
            """.trimIndent()

        val cancelLane =
            """
            UPDATE $quotedTable SET ${operatorMoveSql.createSetClause(TaskStatus.CANCELLED)}
            FROM $operatorArgumentsSql
            WHERE ${taskColumns.lane} = ? AND ${taskColumns.status} = ANY (?)
            """.trimIndent()

        val countTasksByStatus =
            """
            SELECT ${taskColumns.status}, count(*) AS count FROM $quotedTable WHERE ${taskColumns.lane} = ? GROUP BY ${taskColumns.status}
            """.trimIndent()

        // Two statements (ADR 0053): the lock first, so that the second reads the tasks after every restart
        // that held a cycle row has committed or is skipped. The first locks only cycles that look finishable,
        // so a sweep leaves the rows of cycles with open tasks alone; the second decides.
        val lockFinishableCycles =
            """
            SELECT cycle.${cycleColumns.id} FROM $quotedCycleTable AS cycle
            WHERE cycle.${cycleColumns.status} = ANY (?) AND NOT EXISTS (
                SELECT 1 FROM $quotedTable AS task
                WHERE task.${taskColumns.lane} = ${CycleLaneCodec.createLaneSql(
                "cycle.${cycleColumns.id}",
            )} AND task.${taskColumns.status} = ANY (?)
            )
            FOR UPDATE OF cycle SKIP LOCKED
            """.trimIndent()

        val finishCycles =
            """
            UPDATE $quotedCycleTable AS cycle SET ${cycleColumns.status} = ?, ${cycleColumns.finishedAt} = ?, ${cycleColumns.version} = cycle.${cycleColumns.version} + 1
            WHERE cycle.${cycleColumns.id} = ANY (?) AND NOT EXISTS (
                SELECT 1 FROM $quotedTable AS task
                WHERE task.${taskColumns.lane} = ${CycleLaneCodec.createLaneSql(
                "cycle.${cycleColumns.id}",
            )} AND task.${taskColumns.status} = ANY (?)
            )
            """.trimIndent()

        // After the two above, in their transaction: which of the locked cycles were finished, each with the
        // number of its failed tasks, counted from the index on lane and status (ADR 0068)
        val finishedCycles =
            """
            SELECT cycle.${cycleColumns.id}, cycle.${cycleColumns.type},
                (SELECT count(*) FROM $quotedTable AS task
                 WHERE task.${taskColumns.lane} = ${CycleLaneCodec.createLaneSql(
                "cycle.${cycleColumns.id}",
            )} AND task.${taskColumns.status} = ?
                ) AS ${CycleSql.FAILED_COUNT_ALIAS}
            FROM $quotedCycleTable AS cycle
            WHERE cycle.${cycleColumns.id} = ANY (?) AND cycle.${cycleColumns.status} = ?
            """.trimIndent()

        private val unusedCycleCondition =
            """
            NOT EXISTS (SELECT 1 FROM $quotedTable AS task WHERE task.${taskColumns.lane} = ${CycleLaneCodec.createLaneSql(
                "cycle.${cycleColumns.id}",
            )})
              AND NOT EXISTS (
                SELECT 1 FROM $quotedCycleTable AS waiting
                WHERE waiting.${cycleColumns.status} = $plannedStatusSql AND waiting.${cycleColumns.predecessorId} = cycle.${cycleColumns.id}
              )
            """.trimIndent()

        val lockExpiredCycles =
            """
            SELECT cycle.${cycleColumns.id} FROM $quotedCycleTable AS cycle
            WHERE cycle.${cycleColumns.type} = ? AND cycle.${cycleColumns.status} IN (?, ?) AND cycle.${cycleColumns.finishedAt} < ?
              AND $unusedCycleCondition
            LIMIT ?
            FOR UPDATE OF cycle SKIP LOCKED
            """.trimIndent()

        // A statement of its own, after the locks: it sees a planned cycle that was committed while the
        // statement above ran, and a plan that comes later waits for these locks and finds its cycle gone
        val deleteFinishedCycles =
            """
            DELETE FROM $quotedCycleTable AS cycle WHERE cycle.${cycleColumns.id} = ANY (?) AND $unusedCycleCondition
            """.trimIndent()
    }

    /**
     * One statement per property, so each reads as a whole.
     *
     * @param taskTable the table the statements read and write.
     * @param payloadColumns the payload columns of all registered types, inserted and returned with a task.
     * @param filtersResources whether the claim leaves out resources, with parameters for their names.
     */
    private class TaskStatementSql(
        taskTable: TaskTable<*>,
        payloadColumns: List<PayloadColumn>,
        filtersResources: Boolean,
    ) {
        private val quotedTable = SqlIdentifierQuoter.quoteTable(taskTable.name)
        private val taskColumns = QuotedTaskColumnMapping(taskTable)
        private val operatorMoveSql = PostgresOperatorMoveSql(taskColumns, quotedTable)
        private val operatorArgumentsSql = PostgresOperatorMoveSql.BOUND_ARGUMENTS_SQL

        /** The resource condition with a limit or a block table; binds the four arrays of the filter. */
        private val withinLimit =
            if (filtersResources) {
                "AND " +
                    PostgresDueGroupSql.createResourceCondition(
                        taskColumns.resource,
                        "?",
                        "?::text[]",
                        "?::text[]",
                        "?::text[]",
                    )
            } else {
                ""
            }
        private val payloadColumnsSql =
            payloadColumns.joinToString(
                "",
            ) { ", ${SqlIdentifierQuoter.quoteColumn(it.name)}" }
        private val payloadValues =
            payloadColumns.joinToString("") { if (it.sqlType == SqlType.JSONB) ", ?::jsonb" else ", ?" }
        private val insertColumns =
            listOf(
                taskColumns.type,
                taskColumns.status,
                taskColumns.runAt,
                taskColumns.attempts,
                taskColumns.version,
                taskColumns.createdAt,
                taskColumns.idempotencyKey,
                taskColumns.createdBy,
                taskColumns.payloadVersion,
                taskColumns.lane,
                taskColumns.priority,
                taskColumns.resource,
                taskColumns.parentId,
                taskColumns.correlationId,
                taskColumns.preview,
                taskColumns.statusReason,
            ).joinToString(", ") + payloadColumnsSql
        private val claimedColumns =
            listOf(
                taskColumns.id,
                taskColumns.type,
                taskColumns.attempts,
                taskColumns.version,
                taskColumns.createdBy,
                taskColumns.payloadVersion,
                taskColumns.lane,
                taskColumns.priority,
                taskColumns.resource,
                taskColumns.parentId,
                taskColumns.correlationId,
                taskColumns.runAt,
                taskColumns.createdAt,
            )
        private val payloadNames = payloadColumns.map { SqlIdentifierQuoter.quoteColumn(it.name) }
        private val payloadTextColumnsSql =
            payloadColumns
                .filter { it.sqlType == SqlType.TEXT || it.sqlType == SqlType.JSONB }
                .map { SqlIdentifierQuoter.quoteColumn(it.name) }
        private val claimedColumnsSql = (claimedColumns + payloadNames).joinToString(", ") { "task.$it" }
        private val claimedColumnsWithoutPayloadSql =
            claimedColumns.joinToString(", ") { "task.$it" } +
                payloadNames.joinToString("") { ", NULL AS $it" } +
                ", true AS ${TaskSql.PAYLOAD_LEFT_OUT_ALIAS}"
        private val selectClaimed = createClaimedSelect()

        /**
         * What a claim returns of the rows in `claimed`: the payload columns are null when their text has more than
         * [MAX_CLAIMED_PAYLOAD_BYTES_PER_TASK] (ADR 0085). `OFFSET 0` keeps the planner from putting the text of a
         * column into each expression that names it, which would make it again for each. The text is not made in the
         * `RETURNING` list of `claimed`: the server keeps those rows until the statement ends, and with a large text
         * they could exceed its `temp_file_limit`.
         */
        private fun createClaimedSelect(): String {
            val columns = claimedColumns.joinToString(", ") { "claimed.$it" }
            if (payloadTextColumnsSql.isEmpty()) {
                val values = payloadNames.joinToString("") { ", claimed.$it" }
                return "SELECT $columns$values, false AS ${TaskSql.PAYLOAD_LEFT_OUT_ALIAS} FROM claimed"
            }
            val texts = payloadTextColumnsSql.joinToString(", ") { "claimed.$it::text AS $it" }
            val size = payloadTextColumnsSql.joinToString(" + ") { "coalesce(octet_length(texts.$it), 0)::bigint" }
            val payload =
                payloadNames.joinToString(", ") {
                    val source = if (it in payloadTextColumnsSql) "texts" else "claimed"
                    "CASE WHEN $size <= $MAX_CLAIMED_PAYLOAD_BYTES_PER_TASK THEN $source.$it END AS $it"
                }
            return """
                SELECT $columns, $payload,
                       $size > $MAX_CLAIMED_PAYLOAD_BYTES_PER_TASK AS ${TaskSql.PAYLOAD_LEFT_OUT_ALIAS}
                FROM claimed,
                     LATERAL (SELECT $texts OFFSET 0) AS texts
                """.trimIndent()
        }

        private val onDuplicateKey = "ON CONFLICT (${taskColumns.type}, ${taskColumns.idempotencyKey}) DO NOTHING"

        val insert =
            """
            INSERT INTO $quotedTable ($insertColumns)
            VALUES (?, ?, ?, 0, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?$payloadValues)
            $onDuplicateKey
            RETURNING ${taskColumns.id}, ${taskColumns.type}, ${taskColumns.idempotencyKey}
            """.trimIndent()

        val insertWithId =
            """
            INSERT INTO $quotedTable (${taskColumns.id}, $insertColumns)
            VALUES (?, ?, ?, ?, 0, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?$payloadValues)
            $onDuplicateKey
            RETURNING ${taskColumns.id}, ${taskColumns.type}, ${taskColumns.idempotencyKey}
            """.trimIndent()

        val findIdByKey =
            """
            SELECT ${taskColumns.id} FROM $quotedTable WHERE ${taskColumns.type} = ? AND ${taskColumns.idempotencyKey} = ?
            """.trimIndent()

        private val setPayloadSql =
            payloadColumns.joinToString("") {
                ", ${SqlIdentifierQuoter.quoteColumn(it.name)} = " +
                    if (it.sqlType == SqlType.JSONB) "?::jsonb" else "?"
            }

        // Who resumed belonged to the old payload; the rule of the type holds the new one again, with its reason
        // in the status reason column, and one that is not held clears it; the error column stays (ADR 0044,
        // ADR 0054, ADR 0056).
        val replaceWaiting =
            """
            UPDATE $quotedTable SET ${taskColumns.status} = ?, ${taskColumns.runAt} = ?, ${taskColumns.payloadVersion} = ?, ${taskColumns.lane} = ?, ${taskColumns.priority} = ?,
                ${taskColumns.resource} = ?, ${taskColumns.preview} = ?, ${taskColumns.statusReason} = ?,
                ${taskColumns.resumedBy} = NULL, ${taskColumns.resumedAt} = NULL,
                ${taskColumns.version} = ${taskColumns.version} + 1$setPayloadSql
            WHERE ${taskColumns.type} = ? AND ${taskColumns.idempotencyKey} = ?
              AND ${taskColumns.status} IN ('${TaskStatus.PENDING.name}', '${TaskStatus.SCHEDULED.name}')
            RETURNING ${taskColumns.id}
            """.trimIndent()

        // Rows another transaction holds are promoted by a later poll; waiting for them would stall the claim
        val lockDueIds =
            """
            SELECT ${taskColumns.id} FROM $quotedTable
            WHERE ${taskColumns.status} = ? AND ${taskColumns.runAt} <= ? AND ${taskColumns.id} <> ALL (?)
            ORDER BY ${taskColumns.runAt}
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """.trimIndent()

        // The lock is in the statement, so that it also serves a pass that has no read before it (ADR 0050)
        val promote =
            """
            UPDATE $quotedTable SET ${taskColumns.status} = ?, ${taskColumns.statusReason} = NULL, ${taskColumns.version} = ${taskColumns.version} + 1
            WHERE ${taskColumns.id} IN (
                SELECT ${taskColumns.id} FROM $quotedTable
                WHERE ${taskColumns.id} = ANY (?) AND ${taskColumns.status} = ? AND ${taskColumns.runAt} <= ?
                FOR UPDATE SKIP LOCKED
            )
            """.trimIndent()

        val lockTasksWithExpiredLock =
            """
            SELECT $claimedColumnsWithoutPayloadSql, task.${taskColumns.lockedBy}, task.${taskColumns.lockedUntil} FROM $quotedTable AS task
            WHERE task.${taskColumns.status} = ? AND task.${taskColumns.lockedUntil} < ? AND task.${taskColumns.type} = ANY (?)
              AND task.${taskColumns.id} <> ALL (?)
            ORDER BY task.${taskColumns.lockedUntil}
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """.trimIndent()

        val claim =
            """
            WITH candidates AS (
                SELECT ${taskColumns.id} FROM $quotedTable AS candidate
                WHERE ${taskColumns.status} = ? AND ${taskColumns.runAt} <= ? AND ${taskColumns.type} = ANY (?)
            $withinLimit
                ORDER BY ${taskColumns.priority} DESC, ${taskColumns.runAt}, ${taskColumns.id}
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            ), claimed AS (
                UPDATE $quotedTable AS task
                SET ${taskColumns.status} = ?, ${taskColumns.lockedBy} = ?, ${taskColumns.lockedUntil} = ?, ${taskColumns.finishedAt} = NULL,
                    ${taskColumns.statusReason} = NULL, ${taskColumns.attempts} = task.${taskColumns.attempts} + 1, ${taskColumns.version} = task.${taskColumns.version} + 1
                FROM candidates
                WHERE task.${taskColumns.id} = candidates.${taskColumns.id}
                RETURNING $claimedColumnsSql
            )
            $selectClaimed
            """.trimIndent()

        val readDueGroups =
            """
            SELECT DISTINCT ${taskColumns.priority}, ${taskColumns.type}, ${taskColumns.lane} FROM $quotedTable AS candidate
            WHERE ${taskColumns.status} = ? AND ${taskColumns.runAt} <= ? AND ${taskColumns.type} = ANY (?)
            $withinLimit
            ORDER BY ${taskColumns.priority} DESC, ${taskColumns.type}, ${taskColumns.lane}
            """.trimIndent()

        // A cancelled task whose handler has not returned holds its slot through its live lock (ADR 0031).
        // Each branch matches the predicate of one partial index, `_running_idx` and `_held_idx` (ADR 0028).
        val countRunningPerResource =
            """
            SELECT ${taskColumns.resource}, count(*) AS ${TaskSql.RUNNING_COUNT_ALIAS} FROM $quotedTable
            WHERE ${taskColumns.resource} IS NOT NULL
              AND (${taskColumns.status} = ? OR (${taskColumns.status} = ? AND ${taskColumns.lockedBy} IS NOT NULL AND ${taskColumns.lockedUntil} > ?))
            GROUP BY ${taskColumns.resource}
            """.trimIndent()

        // Two statements instead of `lane IS NOT DISTINCT FROM ?`, which no B-tree index can serve (ADR 0028).
        // The lane leads the order although it is fixed: the planner treats `IS NULL` as no constant, and
        // would sort instead of reading the claim index in order.
        val claimFromLane = createGroupClaimSql("${taskColumns.lane} = ?")
        val claimWithoutLane = createGroupClaimSql("${taskColumns.lane} IS NULL")

        private fun createGroupClaimSql(lane: String) =
            """
            WITH candidates AS (
                SELECT ${taskColumns.id} FROM $quotedTable AS candidate
                WHERE ${taskColumns.status} = ? AND ${taskColumns.runAt} <= ?
                  AND ${taskColumns.type} = ? AND $lane AND ${taskColumns.priority} = ?
            $withinLimit
                ORDER BY ${taskColumns.lane}, ${taskColumns.runAt}, ${taskColumns.id}
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            ), claimed AS (
                UPDATE $quotedTable AS task
                SET ${taskColumns.status} = ?, ${taskColumns.lockedBy} = ?, ${taskColumns.lockedUntil} = ?, ${taskColumns.finishedAt} = NULL,
                    ${taskColumns.statusReason} = NULL, ${taskColumns.attempts} = task.${taskColumns.attempts} + 1, ${taskColumns.version} = task.${taskColumns.version} + 1
                FROM candidates
                WHERE task.${taskColumns.id} = candidates.${taskColumns.id}
                RETURNING $claimedColumnsSql
            )
            $selectClaimed
            """.trimIndent()

        val extendLock =
            """
            UPDATE $quotedTable SET ${taskColumns.lockedUntil} = ?
            WHERE ${taskColumns.id} = ? AND ${taskColumns.version} = ? AND ${taskColumns.status} = ?
            """.trimIndent()

        val extendCancelledTaskLock =
            """
            UPDATE $quotedTable SET ${taskColumns.lockedUntil} = ?
            WHERE ${taskColumns.id} = ? AND ${taskColumns.lockedBy} = ? AND ${taskColumns.status} = ?
            """.trimIndent()

        val unlockCancelled =
            """
            UPDATE $quotedTable SET ${taskColumns.lockedBy} = NULL, ${taskColumns.lockedUntil} = NULL
            WHERE ${taskColumns.id} = ? AND ${taskColumns.lockedBy} = ? AND ${taskColumns.status} = ?
            """.trimIndent()

        val unlockExpiredCancelled =
            """
            UPDATE $quotedTable SET ${taskColumns.lockedBy} = NULL, ${taskColumns.lockedUntil} = NULL
            WHERE ${taskColumns.status} = ? AND ${taskColumns.lockedBy} IS NOT NULL AND ${taskColumns.lockedUntil} < ?
            """.trimIndent()

        val finish =
            """
            UPDATE $quotedTable
            SET ${taskColumns.status} = ?, ${taskColumns.lockedBy} = NULL, ${taskColumns.lockedUntil} = NULL,
                ${taskColumns.runAt} = COALESCE(?, ${taskColumns.runAt}),
                ${taskColumns.lastError} = CASE WHEN ? THEN ${taskColumns.lastError} ELSE ? END, ${taskColumns.statusReason} = ?,
                ${taskColumns.finishedAt} = ?,
                ${taskColumns.result} = ?::jsonb, ${taskColumns.provenance} = ?::jsonb, ${taskColumns.version} = ${taskColumns.version} + 1
            WHERE ${taskColumns.id} = ? AND ${taskColumns.version} = ? AND ${taskColumns.status} = ?
            """.trimIndent()

        val defer =
            """
            UPDATE $quotedTable
            SET ${taskColumns.status} = ?, ${taskColumns.lockedBy} = NULL, ${taskColumns.lockedUntil} = NULL,
                ${taskColumns.runAt} = ?, ${taskColumns.statusReason} = ?, ${taskColumns.finishedAt} = NULL,
                ${taskColumns.result} = NULL, ${taskColumns.provenance} = ?::jsonb,
                ${taskColumns.attempts} = greatest(${taskColumns.attempts} - 1, 0), ${taskColumns.version} = ${taskColumns.version} + 1
            WHERE ${taskColumns.id} = ? AND ${taskColumns.version} = ? AND ${taskColumns.status} = ?
            """.trimIndent()

        val releaseClaim =
            """
            UPDATE $quotedTable
            SET ${taskColumns.status} = ?, ${taskColumns.lockedBy} = NULL, ${taskColumns.lockedUntil} = NULL, ${taskColumns.version} = ${taskColumns.version} + 1
            WHERE ${taskColumns.id} = ? AND ${taskColumns.version} = ? AND ${taskColumns.status} = ?
            """.trimIndent()

        val readPayload =
            """
            SELECT ${payloadNames.joinToString(", ")} FROM $quotedTable
            WHERE ${taskColumns.id} = ? AND ${taskColumns.version} = ? AND ${taskColumns.status} = ?
            """.trimIndent()

        private val selectRecord =
            """
            SELECT ${taskColumns.id}, ${taskColumns.type}, ${taskColumns.status}, ${taskColumns.runAt}, ${taskColumns.attempts},
                   ${taskColumns.lastError}, ${taskColumns.lockedBy}, ${taskColumns.lockedUntil}, ${taskColumns.version}, ${taskColumns.createdAt}, ${taskColumns.idempotencyKey},
                   ${taskColumns.createdBy}, ${taskColumns.payloadVersion}, ${taskColumns.finishedAt}, ${taskColumns.lane}, ${taskColumns.priority}, ${taskColumns.resource},
                   ${taskColumns.resumedBy}, ${taskColumns.resumedAt}, ${taskColumns.parentId}, ${taskColumns.correlationId}, ${taskColumns.result}, ${taskColumns.provenance},
                   ${taskColumns.preview}, ${taskColumns.statusReason}$payloadColumnsSql
            FROM $quotedTable
            """.trimIndent()

        val find = "$selectRecord WHERE ${taskColumns.id} = ?"

        fun createTaskSearchSql(query: TaskQuery): String {
            val conditions =
                listOfNotNull(
                    "${taskColumns.createdBy} = ?".takeIf { query.createdBy != null },
                    "${taskColumns.type} = ANY (?)".takeIf { query.types.isNotEmpty() },
                    "${taskColumns.status} = ANY (?)".takeIf { query.statuses.isNotEmpty() },
                    "${taskColumns.correlationId} = ?".takeIf { query.correlationId != null },
                    "${taskColumns.lane} = ?".takeIf { query.lane != null },
                    "${taskColumns.parentId} = ?".takeIf { query.parentId != null },
                    "(${taskColumns.createdAt}, ${taskColumns.id}) < (?, ?)".takeIf { query.cursor != null },
                )
            val where = if (conditions.isEmpty()) "" else " WHERE " + conditions.joinToString(" AND ")
            return "$selectRecord$where ORDER BY ${taskColumns.createdAt} DESC, ${taskColumns.id} DESC LIMIT ?"
        }

        val readBacklog =
            """
            SELECT ${taskColumns.type}, ${taskColumns.status}, count(*) AS ${TaskSql.BACKLOG_COUNT_ALIAS},
                   min(${taskColumns.runAt}) FILTER (WHERE ${taskColumns.runAt} <= ?) AS ${TaskSql.BACKLOG_OLDEST_DUE_ALIAS}
            FROM $quotedTable WHERE ${taskColumns.status} = ANY (?)
            GROUP BY ${taskColumns.type}, ${taskColumns.status}
            """.trimIndent()

        fun createMoveSql(toStatus: TaskStatus): String =
            """
            UPDATE $quotedTable SET ${operatorMoveSql.createSetClause(toStatus)}
            FROM $operatorArgumentsSql, (
                SELECT ${taskColumns.id} AS moved_id, ${taskColumns.status} AS ${TaskSql.MOVED_FROM_ALIAS} FROM $quotedTable
                WHERE ${taskColumns.id} = ? AND ${taskColumns.status} = ANY (?) AND ${operatorMoveSql.createMovableCondition()} FOR UPDATE
            ) AS moved
            WHERE ${taskColumns.id} = moved.moved_id
            RETURNING moved.${TaskSql.MOVED_FROM_ALIAS}
            """.trimIndent()

        private val setResumedSql =
            """
            SET ${operatorMoveSql.createResumeClause()}, ${taskColumns.resumedBy} = ?,
                ${taskColumns.resumedAt} = ${PostgresOperatorMoveSql.ARGUMENTS_ALIAS}.${PostgresOperatorMoveSql.NOW_ALIAS}
            FROM $operatorArgumentsSql
            """.trimIndent()

        val resume =
            """
            UPDATE $quotedTable
            $setResumedSql
            WHERE ${taskColumns.id} = ? AND ${taskColumns.status} = '${TaskStatus.ON_HOLD.name}'
            """.trimIndent()

        val resumeLane =
            """
            UPDATE $quotedTable
            $setResumedSql
            WHERE ${taskColumns.lane} = ? AND ${taskColumns.status} = '${TaskStatus.ON_HOLD.name}'
              AND ${taskColumns.statusReason} = ${PostgresOperatorMoveSql.ARGUMENTS_ALIAS}.${PostgresOperatorMoveSql.REASON_ALIAS}
            """.trimIndent()

        private val selectPastRetentionSql =
            """
            SELECT ${taskColumns.id} FROM $quotedTable
            WHERE ${taskColumns.type} = ? AND ${taskColumns.status} = ANY (?)
              AND (${taskColumns.finishedAt} < ? OR (${taskColumns.finishedAt} IS NULL AND ${taskColumns.createdAt} < ?))
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """.trimIndent()

        val deleteFinished =
            """
            DELETE FROM $quotedTable WHERE ${taskColumns.id} IN ($selectPastRetentionSql)
            """.trimIndent()

        fun createArchiveSql(archiveTable: String): String =
            """
            WITH moved AS (DELETE FROM $quotedTable WHERE ${taskColumns.id} IN ($selectPastRetentionSql) RETURNING *)
            INSERT INTO ${SqlIdentifierQuoter.quoteTable(archiveTable)} SELECT * FROM moved
            """.trimIndent()
    }
}
