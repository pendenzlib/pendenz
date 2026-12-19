package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.cycle.CycleLane
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.PredecessorEnd
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.ExecutionTimeoutTable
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
public object PostgresDialect : SqlDialect {
    /** `clock_timestamp()` moves within a transaction, `now()` does not. */
    override val databaseTime: String = "SELECT clock_timestamp()"

    override fun statements(
        table: TaskTable<*>,
        payloadColumns: List<PayloadColumn>,
        limitTable: ResourceLimitTable?,
        blockTable: ResourceBlockTable?,
    ): TaskSql {
        val s = Statements(table, payloadColumns, limitTable != null || blockTable != null)
        return TaskSql(
            insert = s.insert,
            insertWithId = s.insertWithId,
            findIdByKey = s.findIdByKey,
            dueIds = s.dueIds,
            promote = s.promote,
            expiredLocks = s.expiredLocks,
            claim = s.claim,
            dueGroups = s.dueGroups,
            runningPerResource = s.runningPerResource,
            claimFromLane = s.claimFromLane,
            claimWithoutLane = s.claimWithoutLane,
            heartbeat = s.heartbeat,
            holdCancelled = s.holdCancelled,
            unlockCancelled = s.unlockCancelled,
            unlockExpiredCancelled = s.unlockExpiredCancelled,
            finish = s.finish,
            defer = s.defer,
            release = s.release,
            find = s.find,
            search = s::search,
            backlog = s.backlog,
            move = s::move,
            resume = s.resume,
            resumeLane = s.resumeLane,
            deleteFinished = s.deleteFinished,
            archiveFinished = s::archiveFinished,
            lockSchedule = lockSchedule(table),
            replaceWaiting = s.replaceWaiting,
        )
    }

    override fun resourceLimitStatements(
        table: TaskTable<*>,
        limitTable: ResourceLimitTable,
    ): ResourceLimitSql {
        val lt = SqlIdentifierQuoter.quoteTable(limitTable.name)
        val name = SqlIdentifierQuoter.quoteColumn(limitTable.columnMapping.name)
        val max = SqlIdentifierQuoter.quoteColumn(limitTable.columnMapping.maxRunning)
        return ResourceLimitSql(
            setLimit =
                "INSERT INTO $lt ($name, $max) VALUES (?, ?) ON CONFLICT ($name) DO UPDATE SET $max = EXCLUDED.$max",
            seedLimit = "INSERT INTO $lt ($name, $max) VALUES (?, ?) ON CONFLICT ($name) DO NOTHING",
            removeLimit = "DELETE FROM $lt WHERE $name = ?",
            limits = "SELECT $name, $max FROM $lt ORDER BY $name",
            lockClaims = lockClaims(table),
        )
    }

    override fun resourceBlockStatements(blockTable: ResourceBlockTable): ResourceBlockSql {
        val bt = SqlIdentifierQuoter.quoteTable(blockTable.name)
        val name = SqlIdentifierQuoter.quoteColumn(blockTable.columnMapping.name)
        val until = SqlIdentifierQuoter.quoteColumn(blockTable.columnMapping.blockedUntil)
        val reason = SqlIdentifierQuoter.quoteColumn(blockTable.columnMapping.reason)
        val at = SqlIdentifierQuoter.quoteColumn(blockTable.columnMapping.blockedAt)
        return ResourceBlockSql(
            // An earlier time leaves the row alone: a block is never shortened by a second report.
            block =
                """
                INSERT INTO $bt AS block ($name, $until, $reason, $at) VALUES (?, ?, ?, ?)
                ON CONFLICT ($name) DO UPDATE
                SET $until = EXCLUDED.$until, $reason = EXCLUDED.$reason, $at = EXCLUDED.$at
                WHERE block.$until <= EXCLUDED.$until
                """.trimIndent(),
            unblock = "DELETE FROM $bt WHERE $name = ?",
            blocks = "SELECT $name, $until, $reason, $at FROM $bt ORDER BY $name",
            activeBlocks = "SELECT $name FROM $bt WHERE $until > ?",
            deleteExpired = "DELETE FROM $bt WHERE $until <= ?",
        )
    }

    override fun resourceRateStatements(
        rateTable: ResourceRateTable,
        startTable: ResourceStartTable,
    ): ResourceRateSql {
        val rt = SqlIdentifierQuoter.quoteTable(rateTable.name)
        val name = SqlIdentifierQuoter.quoteColumn(rateTable.columnMapping.name)
        val max = SqlIdentifierQuoter.quoteColumn(rateTable.columnMapping.maxStarts)
        val per = SqlIdentifierQuoter.quoteColumn(rateTable.columnMapping.per)
        val st = SqlIdentifierQuoter.quoteTable(startTable.name)
        val resource = SqlIdentifierQuoter.quoteColumn(startTable.columnMapping.resource)
        val at = SqlIdentifierQuoter.quoteColumn(startTable.columnMapping.startedAt)
        val values = "VALUES (?, ?, ? * interval '1 millisecond')"
        return ResourceRateSql(
            setRate =
                "INSERT INTO $rt ($name, $max, $per) $values " +
                    "ON CONFLICT ($name) DO UPDATE SET $max = EXCLUDED.$max, $per = EXCLUDED.$per",
            seedRate = "INSERT INTO $rt ($name, $max, $per) $values ON CONFLICT ($name) DO NOTHING",
            removeRate = "DELETE FROM $rt WHERE $name = ?",
            rates =
                "SELECT $name, $max, (extract(epoch FROM $per) * 1000)::bigint AS ${ResourceRateSql.PER_MILLIS} " +
                    "FROM $rt ORDER BY $name",
            // The first condition reads only the longest window through the index on the start time; the
            // lateral join then finds each start's rate, the longest name first, ties by name as in the poll.
            startsPerResource =
                """
                SELECT s.$resource, count(*) AS ${ResourceRateSql.STARTS_COUNT}
                FROM $st s
                CROSS JOIN LATERAL (
                    SELECT r.$per FROM $rt r WHERE s.$resource LIKE r.$name
                    ORDER BY length(r.$name) DESC, r.$name LIMIT 1
                ) m
                WHERE s.$at > CAST(? AS timestamptz) - (SELECT max($per) FROM $rt)
                  AND s.$at > CAST(? AS timestamptz) - m.$per
                GROUP BY s.$resource
                """.trimIndent(),
            recordStarts =
                "INSERT INTO $st ($resource, $at) SELECT unnest(CAST(? AS varchar[])), CAST(? AS timestamptz)",
            deleteStartsBefore = "DELETE FROM $st WHERE $at <= ?",
        )
    }

    /**
     * The two-key form, Pendenz's class and the table's OID: the same lock
     * however the table is spelled, and apart from the one-key locks of the
     * application. The name is a literal because there is nothing to bind.
     */
    private fun lockClaims(table: TaskTable<*>): String {
        val name = SqlIdentifierQuoter.quoteTable(table.name).replace("'", "''")
        return "SELECT pg_advisory_xact_lock($ADVISORY_LOCK_CLASS, '$name'::regclass::oid::int)"
    }

    /**
     * The two-key form with a class of its own and a hash of the table's
     * OID and the schedule name: apart from the claim lock, and the same
     * schedule of another table is another lock. A hash collision only
     * makes two schedules wait for each other.
     */
    private fun lockSchedule(table: TaskTable<*>): String {
        val name = SqlIdentifierQuoter.quoteTable(table.name).replace("'", "''")
        return "SELECT pg_advisory_xact_lock($SCHEDULE_LOCK_CLASS, " +
            "hashtext('$name'::regclass::oid::text || '/' || ?))"
    }

    /** The first key of the claim lock: "PEND" in ASCII. */
    private const val ADVISORY_LOCK_CLASS = 0x50454E44

    /** The statuses of a cycle that has ended, as literals: FINISHED and CANCELLED. */
    private val ENDED = CycleStatus.entries.filter { it.isFinal }.joinToString(", ") { "'${it.name}'" }

    /** The first key of the schedule locks: "PSCH" in ASCII. */
    private const val SCHEDULE_LOCK_CLASS = 0x50534348

    override fun cycleStatements(
        table: TaskTable<*>,
        cycleTable: CycleTable<*>,
    ): CycleSql {
        val s = CycleStatements(table, cycleTable)
        return CycleSql(
            insertCycle = s.insertCycle,
            insertCycleWithId = s.insertCycleWithId,
            insertTasksFromQuery = s::insertTasksFromQuery,
            findCycle = s.findCycle,
            lockCycle = s.lockCycle,
            lockPredecessor = s.lockPredecessor,
            updateCycleStatus = s.updateCycleStatus,
            dueCycles = s.dueCycles,
            lockDueCycle = s.lockDueCycle,
            startPlannedCycle = s.startPlannedCycle,
            replanCycle = s.replanCycle,
            pausePlannedCycle = s.pausePlannedCycle,
            holdLane = s.holdLane,
            releaseLane = s.releaseLane,
            cancelLane = s.cancelLane,
            countLane = s.countLane,
            lockFinishableCycles = s.lockFinishableCycles,
            finishCycles = s.finishCycles,
            finishedCycles = s.finishedCycles,
            lockExpiredCycles = s.lockExpiredCycles,
            deleteFinishedCycles = s.deleteFinishedCycles,
            callOffSuccessors = s.callOffSuccessors,
            newestCycle = s.newestCycle,
            latestCycleEnd = s.latestCycleEnd,
        )
    }

    override fun executionTimeoutStatements(timeoutTable: ExecutionTimeoutTable): ExecutionTimeoutSql {
        val t = SqlIdentifierQuoter.quoteTable(timeoutTable.name)
        val type = SqlIdentifierQuoter.quoteColumn(timeoutTable.columnMapping.type)
        val timeout = SqlIdentifierQuoter.quoteColumn(timeoutTable.columnMapping.timeout)
        val max = ExecutionTimeoutSql.MAXIMUM_SECONDS
        return ExecutionTimeoutSql(
            setTimeout =
                "INSERT INTO $t ($type, $timeout) VALUES (?, CAST(? AS bigint) * interval '1 microsecond') " +
                    "ON CONFLICT ($type) DO UPDATE SET $timeout = EXCLUDED.$timeout",
            removeTimeout = "DELETE FROM $t WHERE $type = ?",
            // Microseconds, so that a value below a millisecond is told from zero, and bounded, so that no
            // interval overflows the bigint. LEAST and GREATEST ignore NULL, so a NULL of a table without
            // NOT NULL is made zero first and is a row no worker uses, not the longest timeout. The months
            // tell an interval by the calendar from one of a fixed length, a year counting as twelve
            timeouts =
                "SELECT $type, " +
                    "(GREATEST(LEAST(COALESCE(extract(epoch FROM $timeout), 0), $max), -$max) * 1000000)::bigint " +
                    "AS ${ExecutionTimeoutSql.TIMEOUT_MICROS}, " +
                    "COALESCE(extract(year FROM $timeout) * 12 + extract(month FROM $timeout), 0)::int " +
                    "AS ${ExecutionTimeoutSql.TIMEOUT_MONTHS} FROM $t ORDER BY $type",
        )
    }

    override fun cycleRecurrenceStatements(
        recurrenceTable: CycleRecurrenceTable,
        cycleTable: CycleTable<*>,
    ): CycleRecurrenceSql {
        val c = recurrenceTable.columnMapping
        val t = SqlIdentifierQuoter.quoteTable(recurrenceTable.name)
        val ct = SqlIdentifierQuoter.quoteTable(cycleTable.name)
        val cycleType = SqlIdentifierQuoter.quoteColumn(cycleTable.columnMapping.type)
        val cycleCreator = SqlIdentifierQuoter.quoteColumn(cycleTable.columnMapping.createdBy)
        val cycleStatus = SqlIdentifierQuoter.quoteColumn(cycleTable.columnMapping.status)
        val type = SqlIdentifierQuoter.quoteColumn(c.type)
        val enabled = SqlIdentifierQuoter.quoteColumn(c.enabled)
        val every = SqlIdentifierQuoter.quoteColumn(c.every)
        val cron = SqlIdentifierQuoter.quoteColumn(c.cron)
        val zone = SqlIdentifierQuoter.quoteColumn(c.zone)
        val anchor = SqlIdentifierQuoter.quoteColumn(c.anchor)
        val insert =
            "INSERT INTO $t ($type, $enabled, $every, $cron, $zone, $anchor) " +
                "VALUES (?, ?, CAST(? AS bigint) * interval '1 millisecond', ?, ?, ?)"
        // The months tell an interval by the calendar from one of a fixed length; a year counts as twelve
        val row =
            "$type, $enabled, $cron, $zone, $anchor, " +
                "(extract(epoch FROM $every) * 1000)::bigint AS ${CycleRecurrenceSql.EVERY_MILLIS}, " +
                "coalesce(extract(year FROM $every) * 12 + extract(month FROM $every), 0)::int " +
                "AS ${CycleRecurrenceSql.EVERY_MONTHS}"
        return CycleRecurrenceSql(
            setRecurrence =
                "$insert ON CONFLICT ($type) DO UPDATE SET $enabled = EXCLUDED.$enabled, " +
                    "$every = EXCLUDED.$every, $cron = EXCLUDED.$cron, $zone = EXCLUDED.$zone, " +
                    "$anchor = EXCLUDED.$anchor",
            seedRecurrence = "$insert ON CONFLICT ($type) DO NOTHING",
            removeRecurrence = "DELETE FROM $t WHERE $type = ?",
            recurrences = "SELECT $row FROM $t ORDER BY $type",
            typesToPlanFor =
                """
                SELECT r.$type FROM $t r
                WHERE r.$enabled AND r.$type = ANY (?)
                  AND NOT EXISTS (
                      SELECT 1 FROM $ct c
                      WHERE c.$cycleType = r.$type AND c.$cycleCreator = ? || r.$type
                        AND c.$cycleStatus NOT IN ($ENDED))
                ORDER BY r.$type
                """.trimIndent(),
            lockEnabled = "SELECT $row FROM $t WHERE $type = ? AND $enabled FOR UPDATE SKIP LOCKED",
        )
    }

    /** The cycle statements, one per property. */
    private class CycleStatements(
        table: TaskTable<*>,
        cycleTable: CycleTable<*>,
    ) {
        private val t = SqlIdentifierQuoter.quoteTable(table.name)
        private val c = QuotedTaskColumnMapping(table)
        private val ct = SqlIdentifierQuoter.quoteTable(cycleTable.name)
        private val cc = QuotedCycleColumnMapping(cycleTable)
        private val moves = PostgresOperatorMoveSql(c, t)
        private val args = PostgresOperatorMoveSql.BOUND_ARGUMENTS_SQL
        private val idSqlType = table.idType.sqlType
        private val cycleColumns =
            "${cc.type}, ${cc.status}, ${cc.description}, ${cc.createdAt}, ${cc.createdBy}, ${cc.startsAt}, " +
                "${cc.startsAfter}, ${cc.startsAfterEnd}, ${cc.startedAt}, ${cc.paused}, ${cc.version}"
        private val allCycleColumns = "${cc.id}, $cycleColumns, ${cc.finishedAt}"
        private val allOfCycle = allCycleColumns.split(", ").joinToString(", ") { "cycle.$it" }

        // The statuses are literals, not parameters: only then does the planner see that the statement reads
        // planned cycles alone and take the partial index on them (ADR 0057)
        private val planned = "'${CycleStatus.PLANNED.name}'"

        /**
         * What makes the planned cycle `cycle` due at the bound time: it is not paused (ADR 0064), and its
         * start time and its predecessor allow it. The
         * predecessor has ended by its status, and no task of it is cancelled with its handler still running:
         * the predicate of `_held_idx`, with literals so that the planner sees it (ADR 0061).
         */
        private val due =
            """
            cycle.${cc.status} = $planned
              AND cycle.${cc.paused} IS NOT TRUE
              AND (cycle.${cc.startsAt} IS NULL OR cycle.${cc.startsAt} <= ?)
              AND (cycle.${cc.startsAfter} IS NULL OR EXISTS (
                SELECT 1 FROM $ct AS predecessor
                WHERE predecessor.${cc.id} = cycle.${cc.startsAfter}
                  AND (predecessor.${cc.status} = '${CycleStatus.FINISHED.name}'
                    OR (predecessor.${cc.status} = '${CycleStatus.CANCELLED.name}'
                      AND cycle.${cc.startsAfterEnd} = '${PredecessorEnd.ANY.name}'))
                  AND NOT EXISTS (
                    SELECT 1 FROM $t AS task
                    WHERE task.${c.lane} = ${CycleLane.sql("predecessor.${cc.id}")}
                      AND task.${c.status} = '${TaskStatus.CANCELLED.name}' AND task.${c.lockedBy} IS NOT NULL
                  )
              ))
            """.trimIndent()

        val insertCycle =
            """
            INSERT INTO $ct ($cycleColumns) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
            RETURNING ${cc.id}
            """.trimIndent()

        val insertCycleWithId =
            """
            INSERT INTO $ct (${cc.id}, $cycleColumns) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
            RETURNING ${cc.id}
            """.trimIndent()

        val dueCycles =
            """
            SELECT cycle.${cc.id}, cycle.${cc.type} FROM $ct AS cycle
            WHERE cycle.${cc.type} = ANY (?) AND $due
            ORDER BY cycle.${cc.id}
            """.trimIndent()

        val lockDueCycle =
            """
            SELECT $allOfCycle FROM $ct AS cycle
            WHERE cycle.${cc.id} = ? AND $due
            FOR UPDATE OF cycle SKIP LOCKED
            """.trimIndent()

        // Locks before it changes and skips what is held, so it waits for nobody; a row that was changed
        // and committed between the read and the lock is checked again as it is then. The predecessor is
        // taken as it was read: CANCELLED is final (ADR 0067)
        val callOffSuccessors =
            """
            UPDATE $ct AS cycle
            SET ${cc.status} = ?, ${cc.finishedAt} = ?, ${cc.version} = cycle.${cc.version} + 1
            WHERE cycle.${cc.id} IN (
                SELECT waiting.${cc.id} FROM $ct AS waiting
                JOIN $ct AS predecessor ON predecessor.${cc.id} = waiting.${cc.startsAfter}
                WHERE waiting.${cc.status} = $planned AND waiting.${cc.paused} IS NOT TRUE
                  AND waiting.${cc.startsAfterEnd} IS DISTINCT FROM '${PredecessorEnd.ANY.name}'
                  AND starts_with(waiting.${cc.createdBy}, ?)
                  AND predecessor.${cc.status} = '${CycleStatus.CANCELLED.name}'
                FOR UPDATE OF waiting SKIP LOCKED
            )
            RETURNING cycle.${cc.id}, cycle.${cc.type}, cycle.${cc.createdBy}
            """.trimIndent()

        val startPlannedCycle =
            """
            UPDATE $ct SET ${cc.status} = '${CycleStatus.ACTIVE.name}', ${cc.startedAt} = ?,
                ${cc.version} = ${cc.version} + 1
            WHERE ${cc.id} = ? AND ${cc.status} = $planned
            """.trimIndent()

        val replanCycle =
            """
            UPDATE $ct SET ${cc.startsAt} = ?, ${cc.startsAfter} = ?, ${cc.startsAfterEnd} = ?,
                ${cc.version} = ${cc.version} + 1
            WHERE ${cc.id} = ? AND ${cc.status} = $planned
            """.trimIndent()

        // A row that fits waits for a transaction that holds it, the start of the cycle for one, and is read
        // again after it: a pause that meets the start changes no row once the start has committed (ADR 0064)
        val pausePlannedCycle =
            """
            UPDATE $ct SET ${cc.paused} = ?, ${cc.version} = ${cc.version} + 1
            WHERE ${cc.id} = ? AND ${cc.status} = $planned AND (${cc.paused} IS TRUE) <> ?
            """.trimIndent()

        fun insertTasksFromQuery(
            query: String,
            columns: List<PayloadColumn>,
            resourceSql: String?,
        ): String {
            val payload = columns.joinToString("") { ", ${SqlIdentifierQuoter.quoteColumn(it.name)}" }
            return """
                INSERT INTO $t (${c.type}, ${c.status}, ${c.runAt}, ${c.attempts}, ${c.version}, ${c.createdAt},
                                ${c.createdBy}, ${c.payloadVersion}, ${c.lane}, ${c.priority}, ${c.resource},
                                ${c.correlationId}, ${c.parentId}, ${c.statusReason}$payload)
                SELECT ?, ?, ?, 0, 0, ?, ?, ?, ?, ?, ${resourceSql ?: "?"}, ?, CAST(? AS $idSqlType),
                       CAST(? AS text), q.*
                FROM ($query) AS q
                """.trimIndent()
        }

        val findCycle =
            """
            SELECT $allCycleColumns FROM $ct WHERE ${cc.id} = ?
            """.trimIndent()

        val newestCycle =
            """
            SELECT $allCycleColumns FROM $ct WHERE ${cc.type} = ? AND ${cc.createdBy} = ?
            ORDER BY ${cc.status} IN ($ENDED), ${cc.createdAt} DESC, ${cc.id} DESC LIMIT 1
            """.trimIndent()

        val latestCycleEnd =
            """
            SELECT max(${cc.finishedAt}) AS ${CycleSql.LATEST_END} FROM $ct
            WHERE ${cc.type} = ? AND ${cc.createdBy} = ? AND ${cc.status} IN ($ENDED)
            """.trimIndent()

        val lockCycle =
            """
            SELECT $allCycleColumns FROM $ct WHERE ${cc.id} = ? FOR UPDATE
            """.trimIndent()

        // KEY SHARE is the lock a foreign key takes on the row it points at: it holds off a DELETE and a
        // FOR UPDATE, not an UPDATE of the status
        val lockPredecessor =
            """
            SELECT $allCycleColumns FROM $ct WHERE ${cc.id} = ? FOR KEY SHARE
            """.trimIndent()

        val updateCycleStatus =
            """
            UPDATE $ct SET ${cc.status} = ?, ${cc.finishedAt} = ?, ${cc.version} = ${cc.version} + 1
            FROM (
                SELECT ${cc.id} AS moved_id, ${cc.status} AS ${CycleSql.MOVED_FROM} FROM $ct
                WHERE ${cc.id} = ? AND ${cc.status} = ANY (?) FOR UPDATE
            ) AS moved
            WHERE ${cc.id} = moved.moved_id
            RETURNING moved.${CycleSql.MOVED_FROM}
            """.trimIndent()

        val holdLane =
            """
            UPDATE $t SET ${moves.createSetClause(TaskStatus.ON_HOLD)}
            FROM $args
            WHERE ${c.lane} = ? AND ${c.status} = ANY (?)
            """.trimIndent()

        val releaseLane =
            """
            UPDATE $t SET ${moves.createReleaseClause()}
            FROM $args
            WHERE ${c.lane} = ? AND ${c.status} = '${TaskStatus.ON_HOLD.name}'
              AND ${c.statusReason} = ${PostgresOperatorMoveSql.ARGUMENTS_ALIAS}.${PostgresOperatorMoveSql.REASON_ALIAS}
            """.trimIndent()

        val cancelLane =
            """
            UPDATE $t SET ${moves.createSetClause(TaskStatus.CANCELLED)}
            FROM $args
            WHERE ${c.lane} = ? AND ${c.status} = ANY (?)
            """.trimIndent()

        val countLane =
            """
            SELECT ${c.status}, count(*) AS count FROM $t WHERE ${c.lane} = ? GROUP BY ${c.status}
            """.trimIndent()

        // Two statements (ADR 0053): the lock first, so that the second reads the tasks after every restart
        // that held a cycle row has committed or is skipped. The first locks only cycles that look finishable,
        // so a sweep leaves the rows of cycles with open tasks alone; the second decides.
        val lockFinishableCycles =
            """
            SELECT cycle.${cc.id} FROM $ct AS cycle
            WHERE cycle.${cc.status} = ANY (?) AND NOT EXISTS (
                SELECT 1 FROM $t AS task
                WHERE task.${c.lane} = ${CycleLane.sql("cycle.${cc.id}")} AND task.${c.status} = ANY (?)
            )
            FOR UPDATE OF cycle SKIP LOCKED
            """.trimIndent()

        val finishCycles =
            """
            UPDATE $ct AS cycle SET ${cc.status} = ?, ${cc.finishedAt} = ?, ${cc.version} = cycle.${cc.version} + 1
            WHERE cycle.${cc.id} = ANY (?) AND NOT EXISTS (
                SELECT 1 FROM $t AS task
                WHERE task.${c.lane} = ${CycleLane.sql("cycle.${cc.id}")} AND task.${c.status} = ANY (?)
            )
            """.trimIndent()

        // After the two above, in their transaction: which of the locked cycles were finished, each with the
        // number of its failed tasks, counted from the index on lane and status (ADR 0068)
        val finishedCycles =
            """
            SELECT cycle.${cc.id}, cycle.${cc.type},
                (SELECT count(*) FROM $t AS task
                 WHERE task.${c.lane} = ${CycleLane.sql("cycle.${cc.id}")} AND task.${c.status} = ?
                ) AS ${CycleSql.FAILED}
            FROM $ct AS cycle
            WHERE cycle.${cc.id} = ANY (?) AND cycle.${cc.status} = ?
            """.trimIndent()

        private val unused =
            """
            NOT EXISTS (SELECT 1 FROM $t AS task WHERE task.${c.lane} = ${CycleLane.sql("cycle.${cc.id}")})
              AND NOT EXISTS (
                SELECT 1 FROM $ct AS waiting
                WHERE waiting.${cc.status} = $planned AND waiting.${cc.startsAfter} = cycle.${cc.id}
              )
            """.trimIndent()

        val lockExpiredCycles =
            """
            SELECT cycle.${cc.id} FROM $ct AS cycle
            WHERE cycle.${cc.type} = ? AND cycle.${cc.status} IN (?, ?) AND cycle.${cc.finishedAt} < ?
              AND $unused
            LIMIT ?
            FOR UPDATE OF cycle SKIP LOCKED
            """.trimIndent()

        // A statement of its own, after the locks: it sees a planned cycle that was committed while the
        // statement above ran, and a plan that comes later waits for these locks and finds its cycle gone
        val deleteFinishedCycles =
            """
            DELETE FROM $ct AS cycle WHERE cycle.${cc.id} = ANY (?) AND $unused
            """.trimIndent()
    }

    /** One statement per property, so each reads as a whole. */
    private class Statements(
        table: TaskTable<*>,
        payloadColumns: List<PayloadColumn>,
        filtersResources: Boolean,
    ) {
        private val t = SqlIdentifierQuoter.quoteTable(table.name)
        private val c = QuotedTaskColumnMapping(table)
        private val moves = PostgresOperatorMoveSql(c, t)
        private val args = PostgresOperatorMoveSql.BOUND_ARGUMENTS_SQL

        /**
         * With a limit or a block table: the candidate's resource is null, or not full, not paused by a limit
         * of zero that no longer pattern overrides, and not blocked. Binds the full resources, the paused
         * patterns, the other patterns and the blocked patterns as arrays; reads no table, the worker computed
         * them once for the poll (ADR 0029, ADR 0035).
         */
        private val withinLimit =
            if (!filtersResources) {
                ""
            } else {
                """
                |AND (candidate.${c.resource} IS NULL OR (
                |    candidate.${c.resource} <> ALL (?)
                |    AND NOT EXISTS (
                |        SELECT 1 FROM unnest(?::text[]) AS paused(pattern)
                |        WHERE candidate.${c.resource} LIKE paused.pattern AND NOT EXISTS (
                |            SELECT 1 FROM unnest(?::text[]) AS other(pattern)
                |            WHERE length(other.pattern) > length(paused.pattern) AND candidate.${c.resource} LIKE other.pattern
                |        )
                |    )
                |    AND NOT EXISTS (
                |        SELECT 1 FROM unnest(?::text[]) AS blocked(pattern) WHERE candidate.${c.resource} LIKE blocked.pattern
                |    )
                |))
                """.trimMargin().prependIndent("      ")
            }
        private val payload = payloadColumns.joinToString("") { ", ${SqlIdentifierQuoter.quoteColumn(it.name)}" }
        private val payloadInTask =
            payloadColumns.joinToString(
                "",
            ) { ", task.${SqlIdentifierQuoter.quoteColumn(it.name)}" }
        private val payloadValues =
            payloadColumns.joinToString("") { if (it.sqlType == SqlType.JSONB) ", ?::jsonb" else ", ?" }
        private val insertColumns =
            "${c.type}, ${c.status}, ${c.runAt}, ${c.attempts}, ${c.version}, ${c.createdAt}, " +
                "${c.idempotencyKey}, ${c.createdBy}, ${c.payloadVersion}, ${c.lane}, ${c.priority}, " +
                "${c.resource}, ${c.parentId}, ${c.correlationId}, ${c.preview}, ${c.statusReason}$payload"
        private val claimed =
            "task.${c.id}, task.${c.type}, task.${c.attempts}, task.${c.version}, task.${c.createdBy}, " +
                "task.${c.payloadVersion}, task.${c.lane}, task.${c.priority}, task.${c.resource}, " +
                "task.${c.parentId}, task.${c.correlationId}, task.${c.runAt}, task.${c.createdAt}$payloadInTask"
        private val onDuplicateKey = "ON CONFLICT (${c.type}, ${c.idempotencyKey}) DO NOTHING"

        val insert =
            """
            INSERT INTO $t ($insertColumns)
            VALUES (?, ?, ?, 0, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?$payloadValues)
            $onDuplicateKey
            RETURNING ${c.id}, ${c.type}, ${c.idempotencyKey}
            """.trimIndent()

        val insertWithId =
            """
            INSERT INTO $t (${c.id}, $insertColumns)
            VALUES (?, ?, ?, ?, 0, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?$payloadValues)
            $onDuplicateKey
            RETURNING ${c.id}, ${c.type}, ${c.idempotencyKey}
            """.trimIndent()

        val findIdByKey =
            """
            SELECT ${c.id} FROM $t WHERE ${c.type} = ? AND ${c.idempotencyKey} = ?
            """.trimIndent()

        private val payloadSet =
            payloadColumns.joinToString("") {
                ", ${SqlIdentifierQuoter.quoteColumn(it.name)} = " +
                    if (it.sqlType == SqlType.JSONB) "?::jsonb" else "?"
            }

        // Who resumed belonged to the old payload; the rule of the type holds the new one again, with its reason
        // in the status reason column, and one that is not held clears it; the error column stays (ADR 0044,
        // ADR 0054, ADR 0056).
        val replaceWaiting =
            """
            UPDATE $t SET ${c.status} = ?, ${c.runAt} = ?, ${c.payloadVersion} = ?, ${c.lane} = ?, ${c.priority} = ?,
                ${c.resource} = ?, ${c.preview} = ?, ${c.statusReason} = ?,
                ${c.resumedBy} = NULL, ${c.resumedAt} = NULL,
                ${c.version} = ${c.version} + 1$payloadSet
            WHERE ${c.type} = ? AND ${c.idempotencyKey} = ?
              AND ${c.status} IN ('${TaskStatus.PENDING.name}', '${TaskStatus.SCHEDULED.name}')
            RETURNING ${c.id}
            """.trimIndent()

        // Rows another transaction holds are promoted by a later poll; waiting for them would stall the claim
        val dueIds =
            """
            SELECT ${c.id} FROM $t
            WHERE ${c.status} = ? AND ${c.runAt} <= ? AND ${c.id} <> ALL (?)
            ORDER BY ${c.runAt}
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """.trimIndent()

        // The lock is in the statement, so that it also serves a pass that has no read before it (ADR 0050)
        val promote =
            """
            UPDATE $t SET ${c.status} = ?, ${c.statusReason} = NULL, ${c.version} = ${c.version} + 1
            WHERE ${c.id} IN (
                SELECT ${c.id} FROM $t
                WHERE ${c.id} = ANY (?) AND ${c.status} = ? AND ${c.runAt} <= ?
                FOR UPDATE SKIP LOCKED
            )
            """.trimIndent()

        val expiredLocks =
            """
            SELECT $claimed, task.${c.lockedBy}, task.${c.lockedUntil} FROM $t AS task
            WHERE task.${c.status} = ? AND task.${c.lockedUntil} < ? AND task.${c.type} = ANY (?)
              AND task.${c.id} <> ALL (?)
            ORDER BY task.${c.lockedUntil}
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """.trimIndent()

        val claim =
            """
            WITH candidates AS (
                SELECT ${c.id} FROM $t AS candidate
                WHERE ${c.status} = ? AND ${c.runAt} <= ? AND ${c.type} = ANY (?)
            $withinLimit
                ORDER BY ${c.priority} DESC, ${c.runAt}, ${c.id}
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            )
            UPDATE $t AS task
            SET ${c.status} = ?, ${c.lockedBy} = ?, ${c.lockedUntil} = ?, ${c.finishedAt} = NULL,
                ${c.attempts} = task.${c.attempts} + 1, ${c.version} = task.${c.version} + 1
            FROM candidates
            WHERE task.${c.id} = candidates.${c.id}
            RETURNING $claimed
            """.trimIndent()

        val dueGroups =
            """
            SELECT DISTINCT ${c.priority}, ${c.type}, ${c.lane} FROM $t AS candidate
            WHERE ${c.status} = ? AND ${c.runAt} <= ? AND ${c.type} = ANY (?)
            $withinLimit
            ORDER BY ${c.priority} DESC, ${c.type}, ${c.lane}
            """.trimIndent()

        // A cancelled task whose handler has not returned holds its slot through its live lock (ADR 0031).
        // Each branch matches the predicate of one partial index, `_running_idx` and `_held_idx` (ADR 0028).
        val runningPerResource =
            """
            SELECT ${c.resource}, count(*) AS ${TaskSql.RUNNING_COUNT} FROM $t
            WHERE ${c.resource} IS NOT NULL
              AND (${c.status} = ? OR (${c.status} = ? AND ${c.lockedBy} IS NOT NULL AND ${c.lockedUntil} > ?))
            GROUP BY ${c.resource}
            """.trimIndent()

        // Two statements instead of `lane IS NOT DISTINCT FROM ?`, which no B-tree index can serve (ADR 0028).
        // The lane leads the order although it is fixed: the planner treats `IS NULL` as no constant, and
        // would sort instead of reading the claim index in order.
        val claimFromLane = claimFromGroup("${c.lane} = ?")
        val claimWithoutLane = claimFromGroup("${c.lane} IS NULL")

        private fun claimFromGroup(lane: String) =
            """
            WITH candidates AS (
                SELECT ${c.id} FROM $t AS candidate
                WHERE ${c.status} = ? AND ${c.runAt} <= ?
                  AND ${c.type} = ? AND $lane AND ${c.priority} = ?
            $withinLimit
                ORDER BY ${c.lane}, ${c.runAt}, ${c.id}
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            )
            UPDATE $t AS task
            SET ${c.status} = ?, ${c.lockedBy} = ?, ${c.lockedUntil} = ?, ${c.finishedAt} = NULL,
                ${c.attempts} = task.${c.attempts} + 1, ${c.version} = task.${c.version} + 1
            FROM candidates
            WHERE task.${c.id} = candidates.${c.id}
            RETURNING $claimed
            """.trimIndent()

        val heartbeat =
            """
            UPDATE $t SET ${c.lockedUntil} = ?
            WHERE ${c.id} = ? AND ${c.version} = ? AND ${c.status} = ?
            """.trimIndent()

        val holdCancelled =
            """
            UPDATE $t SET ${c.lockedUntil} = ?
            WHERE ${c.id} = ? AND ${c.lockedBy} = ? AND ${c.status} = ?
            """.trimIndent()

        val unlockCancelled =
            """
            UPDATE $t SET ${c.lockedBy} = NULL, ${c.lockedUntil} = NULL
            WHERE ${c.id} = ? AND ${c.lockedBy} = ? AND ${c.status} = ?
            """.trimIndent()

        val unlockExpiredCancelled =
            """
            UPDATE $t SET ${c.lockedBy} = NULL, ${c.lockedUntil} = NULL
            WHERE ${c.status} = ? AND ${c.lockedBy} IS NOT NULL AND ${c.lockedUntil} < ?
            """.trimIndent()

        val finish =
            """
            UPDATE $t
            SET ${c.status} = ?, ${c.lockedBy} = NULL, ${c.lockedUntil} = NULL,
                ${c.runAt} = COALESCE(?, ${c.runAt}),
                ${c.lastError} = CASE WHEN ? THEN ${c.lastError} ELSE ? END, ${c.statusReason} = ?,
                ${c.finishedAt} = ?,
                ${c.result} = ?::jsonb, ${c.provenance} = ?::jsonb, ${c.version} = ${c.version} + 1
            WHERE ${c.id} = ? AND ${c.version} = ? AND ${c.status} = ?
            """.trimIndent()

        val defer =
            """
            UPDATE $t
            SET ${c.status} = ?, ${c.lockedBy} = NULL, ${c.lockedUntil} = NULL,
                ${c.runAt} = ?, ${c.statusReason} = ?, ${c.finishedAt} = NULL,
                ${c.result} = NULL, ${c.provenance} = ?::jsonb,
                ${c.attempts} = greatest(${c.attempts} - 1, 0), ${c.version} = ${c.version} + 1
            WHERE ${c.id} = ? AND ${c.version} = ? AND ${c.status} = ?
            """.trimIndent()

        val release =
            """
            UPDATE $t
            SET ${c.status} = ?, ${c.lockedBy} = NULL, ${c.lockedUntil} = NULL, ${c.version} = ${c.version} + 1
            WHERE ${c.id} = ? AND ${c.version} = ? AND ${c.status} = ?
            """.trimIndent()

        private val selectRecord =
            """
            SELECT ${c.id}, ${c.type}, ${c.status}, ${c.runAt}, ${c.attempts},
                   ${c.lastError}, ${c.lockedBy}, ${c.lockedUntil}, ${c.version}, ${c.createdAt}, ${c.idempotencyKey},
                   ${c.createdBy}, ${c.payloadVersion}, ${c.finishedAt}, ${c.lane}, ${c.priority}, ${c.resource},
                   ${c.resumedBy}, ${c.resumedAt}, ${c.parentId}, ${c.correlationId}, ${c.result}, ${c.provenance},
                   ${c.preview}, ${c.statusReason}$payload
            FROM $t
            """.trimIndent()

        val find = "$selectRecord WHERE ${c.id} = ?"

        fun search(query: TaskQuery): String {
            val conditions =
                listOfNotNull(
                    "${c.createdBy} = ?".takeIf { query.createdBy != null },
                    "${c.type} = ANY (?)".takeIf { query.types.isNotEmpty() },
                    "${c.status} = ANY (?)".takeIf { query.statuses.isNotEmpty() },
                    "${c.correlationId} = ?".takeIf { query.correlationId != null },
                    "${c.lane} = ?".takeIf { query.lane != null },
                    "${c.parentId} = ?".takeIf { query.parentId != null },
                    "(${c.createdAt}, ${c.id}) < (?, ?)".takeIf { query.olderThan != null },
                )
            val where = if (conditions.isEmpty()) "" else " WHERE " + conditions.joinToString(" AND ")
            return "$selectRecord$where ORDER BY ${c.createdAt} DESC, ${c.id} DESC LIMIT ?"
        }

        val backlog =
            """
            SELECT ${c.type}, ${c.status}, count(*) AS ${TaskSql.BACKLOG_COUNT},
                   min(${c.runAt}) FILTER (WHERE ${c.runAt} <= ?) AS ${TaskSql.BACKLOG_OLDEST_DUE}
            FROM $t WHERE ${c.status} = ANY (?)
            GROUP BY ${c.type}, ${c.status}
            """.trimIndent()

        fun move(to: TaskStatus): String =
            """
            UPDATE $t SET ${moves.createSetClause(to)}
            FROM $args, (
                SELECT ${c.id} AS moved_id, ${c.status} AS ${TaskSql.MOVED_FROM} FROM $t
                WHERE ${c.id} = ? AND ${c.status} = ANY (?) AND ${moves.createMovableCondition()} FOR UPDATE
            ) AS moved
            WHERE ${c.id} = moved.moved_id
            RETURNING moved.${TaskSql.MOVED_FROM}
            """.trimIndent()

        private val resumeSet =
            """
            SET ${moves.createReleaseClause()}, ${c.resumedBy} = ?,
                ${c.resumedAt} = ${PostgresOperatorMoveSql.ARGUMENTS_ALIAS}.${PostgresOperatorMoveSql.NOW_ALIAS}
            FROM $args
            """.trimIndent()

        val resume =
            """
            UPDATE $t
            $resumeSet
            WHERE ${c.id} = ? AND ${c.status} = '${TaskStatus.ON_HOLD.name}'
            """.trimIndent()

        val resumeLane =
            """
            UPDATE $t
            $resumeSet
            WHERE ${c.lane} = ? AND ${c.status} = '${TaskStatus.ON_HOLD.name}'
              AND ${c.statusReason} = ${PostgresOperatorMoveSql.ARGUMENTS_ALIAS}.${PostgresOperatorMoveSql.REASON_ALIAS}
            """.trimIndent()

        private val expired =
            """
            SELECT ${c.id} FROM $t
            WHERE ${c.type} = ? AND ${c.status} = ANY (?)
              AND (${c.finishedAt} < ? OR (${c.finishedAt} IS NULL AND ${c.createdAt} < ?))
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """.trimIndent()

        val deleteFinished =
            """
            DELETE FROM $t WHERE ${c.id} IN ($expired)
            """.trimIndent()

        fun archiveFinished(archiveTable: String): String =
            """
            WITH moved AS (DELETE FROM $t WHERE ${c.id} IN ($expired) RETURNING *)
            INSERT INTO ${SqlIdentifierQuoter.quoteTable(archiveTable)} SELECT * FROM moved
            """.trimIndent()
    }
}
