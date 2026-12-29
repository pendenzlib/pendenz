package io.github.pendenzlib.schema

import io.github.pendenzlib.FINISHED_STATUSES
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.payload.JsonPayloadMapping
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import java.security.MessageDigest

/**
 * Generates PostgreSQL DDL for a [TaskTable] mapping.
 *
 * Pendenz does not run migrations. Copy the output into your Flyway or
 * Liquibase migration and adapt it: add columns, foreign keys, indexes.
 * Only the mapped columns and their types matter to the library.
 */
@Suppress("TooManyFunctions") // one generator per table the library maps, plus the task table's parts
public object PostgresDdlGenerator {
    /**
     * `CREATE TABLE` with the queue's columns and the payload columns of
     * [types], plus the index the claim query relies on and the unique index
     * for idempotency keys. Without types the table gets the default JSON
     * payload column.
     *
     * @param taskTable the name of the table and of its columns.
     */
    @JvmStatic
    public fun createTable(
        taskTable: TaskTable<*>,
        vararg types: TaskType<*>,
    ): String = createTable(taskTable, resolvePayloadColumns(types.toList()))

    /**
     * A trigger that announces every task that becomes `PENDING`, by insert
     * or by status change, on the channel [resolveNotifyChannel] names, with the
     * task type as the payload. Opt-in: run it beside [createTable] when
     * workers use `pendenz-postgres-notify`. See ADR 0014.
     *
     * @param taskTable the table the trigger is created on; function, trigger and channel are named after it.
     */
    @JvmStatic
    public fun createNotifyTrigger(taskTable: TaskTable<*>): String {
        val columns = QuotedTaskColumnMapping(taskTable)
        val quotedTable = SqlIdentifierQuoter.quoteTable(taskTable.name)
        // The function lives in the table's schema, so two tables of one name in two schemas do not collide
        val function = SqlIdentifierQuoter.quoteDerivedName(taskTable.name, "_notify")
        val trigger =
            SqlIdentifierQuoter.quoteColumn(
                SqlIdentifierQuoter.createIdentifier("", taskTable.name.substringAfterLast('.'), "_notify"),
            )
        val channel = resolveNotifyChannel(taskTable)
        return """
            |CREATE FUNCTION $function() RETURNS trigger AS ${'$'}${'$'}
            |BEGIN
            |    PERFORM pg_notify('$channel', NEW.${columns.type});
            |    RETURN NULL;
            |END ${'$'}${'$'} LANGUAGE plpgsql;
            |
            |CREATE TRIGGER $trigger
            |    AFTER INSERT OR UPDATE OF ${columns.status} ON $quotedTable
            |    FOR EACH ROW WHEN (NEW.${columns.status} = '${TaskStatus.PENDING.name}')
            |    EXECUTE FUNCTION $function();
            """.trimMargin()
    }

    /**
     * `CREATE TABLE` for the resource limit table (ADR 0017).
     *
     * @param table the name of the table and of its columns.
     */
    @JvmStatic
    public fun createResourceLimitTable(table: ResourceLimitTable): String {
        val columns = table.columnMapping
        val quotedTable = SqlIdentifierQuoter.quoteTable(table.name)
        return """
            |CREATE TABLE $quotedTable (
            |    ${SqlIdentifierQuoter.quoteColumn(columns.name)} varchar(200) PRIMARY KEY,
            |    ${SqlIdentifierQuoter.quoteColumn(
            columns.maxRunning,
        )} integer NOT NULL CHECK (${SqlIdentifierQuoter.quoteColumn(columns.maxRunning)} >= 0)
            |);
            """.trimMargin()
    }

    /**
     * `CREATE TABLE` for a resource block table (ADR 0035). The poll reads
     * every active row once, and the maintenance sweep deletes expired ones,
     * so the table stays small and needs no index beyond its key. The name is
     * twice as wide as the resource of a task, because a reported resource is
     * written with its wildcards escaped (ADR 0077).
     *
     * @param table the name of the table and of its columns.
     */
    @JvmStatic
    public fun createResourceBlockTable(table: ResourceBlockTable): String {
        val columns = table.columnMapping
        val quotedTable = SqlIdentifierQuoter.quoteTable(table.name)
        return """
            |CREATE TABLE $quotedTable (
            |    ${SqlIdentifierQuoter.quoteColumn(columns.name)} varchar(400) PRIMARY KEY,
            |    ${SqlIdentifierQuoter.quoteColumn(columns.blockedUntil)} timestamptz NOT NULL,
            |    ${SqlIdentifierQuoter.quoteColumn(columns.reason)} text NOT NULL,
            |    ${SqlIdentifierQuoter.quoteColumn(columns.blockedAt)} timestamptz NOT NULL DEFAULT now()
            |);
            """.trimMargin()
    }

    /**
     * `CREATE TABLE` for a resource rate table (ADR 0040).
     *
     * @param table the name of the table and of its columns.
     */
    @JvmStatic
    public fun createResourceRateTable(table: ResourceRateTable): String {
        val columns = table.columnMapping
        val quotedTable = SqlIdentifierQuoter.quoteTable(table.name)
        val maxStarts = SqlIdentifierQuoter.quoteColumn(columns.maxStarts)
        val period = SqlIdentifierQuoter.quoteColumn(columns.period)
        return """
            |CREATE TABLE $quotedTable (
            |    ${SqlIdentifierQuoter.quoteColumn(columns.name)} varchar(200) PRIMARY KEY,
            |    $maxStarts integer NOT NULL CHECK ($maxStarts >= 1),
            |    $period interval NOT NULL CHECK ($period >= interval '1 millisecond')
            |);
            """.trimMargin()
    }

    /**
     * `CREATE TABLE` for the execution timeout table (ADR 0060): one row per task type with an interval of
     * a fixed length, at least one millisecond.
     *
     * @param table the name of the table and of its columns.
     */
    @JvmStatic
    public fun createExecutionTimeoutTable(table: ExecutionTimeoutTable): String {
        val columns = table.columnMapping
        val quotedTable = SqlIdentifierQuoter.quoteTable(table.name)
        val timeout = SqlIdentifierQuoter.quoteColumn(columns.timeout)
        val fixedLength = "extract(year FROM $timeout) = 0 AND extract(month FROM $timeout) = 0"
        return """
            |CREATE TABLE $quotedTable (
            |    ${SqlIdentifierQuoter.quoteColumn(columns.type)} varchar(200) PRIMARY KEY,
            |    $timeout interval NOT NULL CHECK ($timeout >= interval '1 millisecond' AND $fixedLength)
            |);
            """.trimMargin()
    }

    /**
     * `CREATE TABLE` for the pause table (ADR 0087): one row per paused task type, or one with `*` for the whole
     * queue. Every poll reads it whole, so it needs no index beyond its key.
     *
     * @param table the name of the table and of its columns.
     */
    @JvmStatic
    public fun createPauseTable(table: PauseTable): String {
        val columns = table.columnMapping
        val quotedTable = SqlIdentifierQuoter.quoteTable(table.name)
        return """
            |CREATE TABLE $quotedTable (
            |    ${SqlIdentifierQuoter.quoteColumn(columns.type)} varchar(200) PRIMARY KEY,
            |    ${SqlIdentifierQuoter.quoteColumn(columns.reason)} text NOT NULL,
            |    ${SqlIdentifierQuoter.quoteColumn(columns.pausedBy)} varchar(200),
            |    ${SqlIdentifierQuoter.quoteColumn(columns.pausedAt)} timestamptz NOT NULL DEFAULT now()
            |);
            """.trimMargin()
    }

    /**
     * `CREATE TABLE` for the recurrence table of the cycles (ADR 0059, ADR 0069): one row per task type with
     * either an interval of a fixed length, alone or with an anchor, or a cron expression.
     *
     * @param table the name of the table and of its columns.
     */
    @JvmStatic
    public fun createCycleRecurrenceTable(table: CycleRecurrenceTable): String {
        val columns = table.columnMapping
        val quotedTable = SqlIdentifierQuoter.quoteTable(table.name)
        val interval = SqlIdentifierQuoter.quoteColumn(columns.interval)
        val cron = SqlIdentifierQuoter.quoteColumn(columns.cron)
        val zone = SqlIdentifierQuoter.quoteColumn(columns.zone)
        val anchor = SqlIdentifierQuoter.quoteColumn(columns.anchor)
        val fixedLength = "extract(year FROM $interval) = 0 AND extract(month FROM $interval) = 0"
        return """
            |CREATE TABLE $quotedTable (
            |    ${SqlIdentifierQuoter.quoteColumn(columns.type)} varchar(200) PRIMARY KEY,
            |    ${SqlIdentifierQuoter.quoteColumn(columns.enabled)} boolean NOT NULL DEFAULT true,
            |    $interval interval CHECK ($interval >= interval '1 millisecond' AND $fixedLength),
            |    $cron varchar(200),
            |    $zone varchar(64),
            |    $anchor timestamptz,
            |    CHECK (($interval IS NULL) <> ($cron IS NULL)),
            |    CHECK ($zone IS NULL OR $cron IS NOT NULL),
            |    CHECK ($anchor IS NULL OR ($interval IS NOT NULL AND isfinite($anchor)))
            |);
            """.trimMargin()
    }

    /**
     * `CREATE TABLE` for the start table of the rate limits (ADR 0040), with
     * an index on the start time: the poll reads the starts inside the
     * longest window, the maintenance sweep deletes the older ones.
     *
     * @param table the name of the table and of its columns.
     */
    @JvmStatic
    public fun createResourceStartTable(table: ResourceStartTable): String {
        val columns = table.columnMapping
        val quotedTable = SqlIdentifierQuoter.quoteTable(table.name)
        val startedAt = SqlIdentifierQuoter.quoteColumn(columns.startedAt)
        val index =
            SqlIdentifierQuoter.quoteColumn(
                SqlIdentifierQuoter.createIdentifier("", table.name.substringAfterLast('.'), "_started_idx"),
            )
        return """
            |CREATE TABLE $quotedTable (
            |    ${SqlIdentifierQuoter.quoteColumn(columns.resource)} varchar(200) NOT NULL,
            |    $startedAt timestamptz NOT NULL
            |);
            |
            |CREATE INDEX $index ON $quotedTable ($startedAt);
            """.trimMargin()
    }

    /**
     * `CREATE TABLE` for a cycle table (ADR 0016), with a partial index on the planned cycles, which the pass
     * for cycles reads (ADR 0057).
     *
     * @param table the name of the table and of its columns, with the type of its ids.
     */
    @JvmStatic
    public fun createCycleTable(table: CycleTable<*>): String {
        val columns = QuotedCycleColumnMapping(table)
        val quotedTable = SqlIdentifierQuoter.quoteTable(table.name)
        val statusCheck = CycleStatus.entries.toSqlList()
        val index =
            SqlIdentifierQuoter.quoteColumn(
                SqlIdentifierQuoter.createIdentifier("", table.name.substringAfterLast('.'), "_planned_idx"),
            )
        return """
            |CREATE TABLE $quotedTable (
            |    ${columns.id} ${table.idType.columnDefinition} PRIMARY KEY,
            |    ${columns.type} varchar(200) NOT NULL,
            |    ${columns.status} varchar(32) NOT NULL CHECK (${columns.status} IN ($statusCheck)),
            |    ${columns.description} text,
            |    ${columns.createdAt} timestamptz NOT NULL DEFAULT now(),
            |    ${columns.createdBy} varchar(200),
            |    ${columns.finishedAt} timestamptz,
            |    ${columns.version} bigint NOT NULL DEFAULT 0,
            |    ${columns.startsAt} timestamptz,
            |    ${columns.predecessorId} ${table.idType.sqlType},
            |    ${columns.awaitedPredecessorEnd} varchar(32),
            |    ${columns.startedAt} timestamptz,
            |    ${columns.paused} boolean NOT NULL DEFAULT false
            |);
            |
            |CREATE INDEX $index ON $quotedTable (${columns.id}) WHERE ${columns.status} = '${CycleStatus.PLANNED.name}';
            """.trimMargin()
    }

    /**
     * A view with one row per cycle: `task_count`, a count per task status
     * (`pending_count` and so on), `oldest_due_at`, `last_finished_at`,
     * and at its end the plan and the start of the cycle (ADR 0057) and whether a planned cycle is
     * paused (ADR 0064). A planned cycle is a row with zero tasks. Named
     * after the cycle table with `_progress` appended.
     *
     * `oldest_due_at` is the run time of the oldest `PENDING` task of the
     * cycle. It leaves out a `SCHEDULED` task whose run time has passed and
     * which no worker has promoted yet; `Backlog.oldestDueAt` counts it.
     *
     * @param taskTable the tasks that are counted.
     * @param cycleTable the cycles, one row each; the view is named after it.
     */
    @JvmStatic
    public fun createCycleProgressView(
        taskTable: TaskTable<*>,
        cycleTable: CycleTable<*>,
    ): String {
        val columns = QuotedTaskColumnMapping(taskTable)
        val cycleColumns = QuotedCycleColumnMapping(cycleTable)
        val quotedTable = SqlIdentifierQuoter.quoteTable(taskTable.name)
        val quotedCycleTable = SqlIdentifierQuoter.quoteTable(cycleTable.name)
        val view = SqlIdentifierQuoter.quoteDerivedName(cycleTable.name, "_progress")
        val counts =
            TaskStatus.entries.joinToString(",\n|    ") {
                "count(*) FILTER (WHERE task.${columns.status} = '${it.name}') AS ${SqlIdentifierQuoter.quoteColumn(
                    "${it.name.lowercase()}_count",
                )}"
            }
        return """
            |CREATE VIEW $view AS
            |SELECT cycle.${cycleColumns.id}, cycle.${cycleColumns.type}, cycle.${cycleColumns.status}, cycle.${cycleColumns.description},
            |    cycle.${cycleColumns.createdAt}, cycle.${cycleColumns.createdBy}, cycle.${cycleColumns.finishedAt},
            |    count(task.${columns.id}) AS task_count,
            |    $counts,
            |    min(task.${columns.runAt}) FILTER (WHERE task.${columns.status} = 'PENDING') AS oldest_due_at,
            |    max(task.${columns.finishedAt}) AS last_finished_at,
            |    cycle.${cycleColumns.startsAt}, cycle.${cycleColumns.predecessorId}, cycle.${cycleColumns.awaitedPredecessorEnd}, cycle.${cycleColumns.startedAt},
            |    cycle.${cycleColumns.paused}
            |FROM $quotedCycleTable AS cycle
            |LEFT JOIN $quotedTable AS task ON task.${columns.lane} = ${CycleLaneCodec.createLaneSql(
            "cycle.${cycleColumns.id}",
        )}
            |GROUP BY cycle.${cycleColumns.id};
            """.trimMargin()
    }

    /**
     * The channel a table's trigger announces on: `pendenz_` plus the table
     * name with its schema, if it has one, and anything but letters, digits and
     * underscores replaced, so `billing.task` announces on `pendenz_billing_task`.
     * A name longer than PostgreSQL's 63 bytes is cut and given a hash of the
     * table name, so trigger and listener still meet (ADR 0028).
     *
     * @param taskTable the table whose name gives the channel.
     */
    @JvmStatic
    public fun resolveNotifyChannel(taskTable: TaskTable<*>): String =
        SqlIdentifierQuoter.createIdentifier("pendenz_", taskTable.name.replace(Regex("[^A-Za-z0-9_]"), "_"), "")

    /**
     * `CREATE TABLE` for the queue's columns and the given payload columns, followed by [createIndexes].
     *
     * @param taskTable the name of the table and of its columns.
     * @param payloadColumns the columns of the task types that use the table, after those of the queue; an empty
     *   collection adds none.
     * @throws IllegalArgumentException when a payload column has the name of a column of the queue.
     */
    @JvmStatic
    public fun createTable(
        taskTable: TaskTable<*>,
        payloadColumns: Collection<PayloadColumn>,
    ): String {
        requireNoQueueColumnNames(taskTable, payloadColumns)
        val columns = QuotedTaskColumnMapping(taskTable)
        val quotedTable = SqlIdentifierQuoter.quoteTable(taskTable.name)
        val statusCheck = TaskStatus.entries.toSqlList()
        val payload =
            payloadColumns.joinToString("") {
                ",\n|    ${SqlIdentifierQuoter.quoteColumn(it.name)} ${it.sqlType.ddl}"
            }
        return """
            |CREATE TABLE $quotedTable (
            |    ${columns.id} ${taskTable.idType.columnDefinition} PRIMARY KEY,
            |    ${columns.type} varchar(200) NOT NULL,
            |    ${columns.status} varchar(32) NOT NULL CHECK (${columns.status} IN ($statusCheck)),
            |    ${columns.runAt} timestamptz NOT NULL,
            |    ${columns.attempts} integer NOT NULL DEFAULT 0,
            |    ${columns.lastError} text,
            |    ${columns.statusReason} text,
            |    ${columns.lockedBy} varchar(200),
            |    ${columns.lockedUntil} timestamptz,
            |    ${columns.version} bigint NOT NULL DEFAULT 0,
            |    ${columns.createdAt} timestamptz NOT NULL DEFAULT now(),
            |    ${columns.idempotencyKey} varchar(200),
            |    ${columns.createdBy} varchar(200),
            |    ${columns.payloadVersion} integer NOT NULL DEFAULT 1,
            |    ${columns.finishedAt} timestamptz,
            |    ${columns.lane} varchar(200),
            |    ${columns.priority} integer NOT NULL DEFAULT 0,
            |    ${columns.resource} varchar(200),
            |    ${columns.resumedBy} varchar(200),
            |    ${columns.resumedAt} timestamptz,
            |    ${columns.parentId} ${taskTable.idType.sqlType},
            |    ${columns.correlationId} varchar(200),
            |    ${columns.result} jsonb,
            |    ${columns.provenance} jsonb,
            |    ${columns.preview} text$payload
            |);
            """.trimMargin() + "\n\n" + createIndexes(taskTable)
    }

    /**
     * The indexes the library's queries rely on (ADR 0028), on their own for
     * a table written by hand or one Pendenz is added to. Each is named after
     * the table: claim, due tasks, running tasks, cancelled tasks whose
     * handler still holds the lock, lanes, retention, creator, correlation
     * and the unique index for idempotency keys.
     *
     * @param taskTable the table the indexes are created on, with its column names.
     */
    @JvmStatic
    public fun createIndexes(taskTable: TaskTable<*>): String {
        val columns = QuotedTaskColumnMapping(taskTable)
        val quotedTable = SqlIdentifierQuoter.quoteTable(taskTable.name)
        val bareName = taskTable.name.substringAfterLast('.')

        fun quoteIndexName(suffix: String) =
            SqlIdentifierQuoter.quoteColumn(SqlIdentifierQuoter.createIdentifier("", bareName, suffix))

        fun createStatusCondition(states: Collection<TaskStatus>) =
            "${columns.status} IN (${states.joinToString { "'${it.name}'" }})"

        fun createStatusCondition(vararg states: TaskStatus) = createStatusCondition(states.asList())
        val claimColumns =
            listOf(
                columns.status,
                columns.type,
                columns.lane,
                columns.priority,
                columns.runAt,
                columns.id,
            ).joinToString()
        val due = createStatusCondition(TaskStatus.SCHEDULED)
        val running = createStatusCondition(TaskStatus.RUNNING)
        // Cancelled while running, the handler not yet returned (ADR 0031). `locked_by`, not `locked_until`, in
        // the predicate: the heartbeat writes only `locked_until` and stays a HOT update.
        val cancelledLockCondition = "${createStatusCondition(
            TaskStatus.CANCELLED,
        )} AND ${columns.lockedBy} IS NOT NULL"
        val finishedCondition = createStatusCondition(FINISHED_STATUSES)
        val creatorOrder = "${columns.createdBy}, ${columns.createdAt} DESC, ${columns.id} DESC"
        return """
            |CREATE INDEX ${quoteIndexName("_claim_idx")} ON $quotedTable ($claimColumns) INCLUDE (${columns.resource});
            |CREATE INDEX ${quoteIndexName("_due_idx")} ON $quotedTable (${columns.runAt}) WHERE $due;
            |CREATE INDEX ${quoteIndexName("_running_idx")} ON $quotedTable (${columns.resource}) WHERE $running;
            |CREATE INDEX ${quoteIndexName(
            "_held_idx",
        )} ON $quotedTable (${columns.resource}) WHERE $cancelledLockCondition;
            |CREATE INDEX ${quoteIndexName("_lane_idx")}
            |    ON $quotedTable (${columns.lane}, ${columns.status}) WHERE ${columns.lane} IS NOT NULL;
            |CREATE INDEX ${quoteIndexName(
            "_retention_idx",
        )} ON $quotedTable (${columns.type}, ${columns.finishedAt}) WHERE $finishedCondition;
            |CREATE INDEX ${quoteIndexName(
            "_creator_idx",
        )} ON $quotedTable ($creatorOrder) WHERE ${columns.createdBy} IS NOT NULL;
            |CREATE INDEX ${quoteIndexName("_correlation_idx")}
            |    ON $quotedTable (${columns.correlationId}) WHERE ${columns.correlationId} IS NOT NULL;
            |CREATE UNIQUE INDEX ${quoteIndexName(
            "_idempotency_idx",
        )} ON $quotedTable (${columns.type}, ${columns.idempotencyKey});
            """.trimMargin()
    }
}

/**
 * The union of the payload columns of [types], or the default JSON column
 * when there are none. Two types may share a column of the same type.
 *
 * @throws IllegalArgumentException when two types declare one name with different types.
 */
internal fun resolvePayloadColumns(types: Collection<TaskType<*>>): List<PayloadColumn> {
    if (types.isEmpty()) return listOf(PayloadColumn(JsonPayloadMapping.DEFAULT_COLUMN, SqlType.JSONB))
    val byName = LinkedHashMap<String, PayloadColumn>()
    types.flatMap { it.payloadMapping.columns }.forEach { column ->
        val known = byName.putIfAbsent(column.name, column)
        require(known == null || known.sqlType == column.sqlType) {
            "payload column '${column.name}' is declared as ${known?.sqlType} and as ${column.sqlType}; " +
                "task types that share a table declare a column of one name with one type"
        }
    }
    return byName.values.toList()
}

/** A payload column named like a column of the queue would appear twice in the table and in every insert. */
internal fun requireNoQueueColumnNames(
    taskTable: TaskTable<*>,
    payloadColumns: Collection<PayloadColumn>,
) {
    val clashes = payloadColumns.map { it.name }.filter { it in taskTable.columnMapping.columnNames }
    require(clashes.isEmpty()) {
        "payload columns $clashes are also columns of the queue in table ${taskTable.name}; " +
            "rename the payload columns, or give the queue's columns other names in the table mapping"
    }
}

/** Quotes identifiers so that mixed case and reserved words survive. */
internal object SqlIdentifierQuoter {
    /** The most bytes PostgreSQL keeps of an identifier; it cuts longer ones silently. */
    private const val MAX_IDENTIFIER_BYTES = 63
    private const val HASH_LENGTH = 8

    fun quoteColumn(name: String): String = quote(name)

    fun quoteTable(name: String): String = name.split('.').joinToString(".") { quote(it) }

    /** A view or function named after [tableName] plus [suffix], in the table's schema, quoted. */
    fun quoteDerivedName(
        tableName: String,
        suffix: String,
    ): String {
        val schema = tableName.substringBeforeLast('.', "")
        val name = createIdentifier("", tableName.substringAfterLast('.'), suffix)
        return quoteTable(if (schema.isEmpty()) name else "$schema.$name")
    }

    /**
     * [prefix], [base] and [suffix] as one identifier of at most 63 bytes. When
     * it would be longer, [base] is cut and a hash of the whole [base] keeps the
     * name unique per table and the same wherever it is derived (ADR 0028).
     */
    fun createIdentifier(
        prefix: String,
        base: String,
        suffix: String,
    ): String {
        val fullIdentifier = prefix + base + suffix
        if (fullIdentifier.calculateUtf8Size() <= MAX_IDENTIFIER_BYTES) return fullIdentifier
        val hash = "_" + calculateSha256(base).take(HASH_LENGTH)
        val budget = MAX_IDENTIFIER_BYTES - prefix.calculateUtf8Size() - hash.length - suffix.calculateUtf8Size()
        require(budget > 0) { "prefix and suffix leave no room for the table name: $prefix...$suffix" }
        return prefix + base.cutToBytes(budget) + hash + suffix
    }

    private fun String.calculateUtf8Size(): Int = toByteArray(Charsets.UTF_8).size

    /** The longest prefix of whole code points that fits into [bytes] bytes of UTF-8. */
    private fun String.cutToBytes(bytes: Int): String {
        val cut = StringBuilder()
        for (codePoint in codePoints()) {
            val nextCharacter = String(Character.toChars(codePoint))
            if ((cut.toString() + nextCharacter).calculateUtf8Size() > bytes) break
            cut.append(nextCharacter)
        }
        return cut.toString()
    }

    private fun calculateSha256(text: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun quote(part: String): String {
        require(!part.contains('"')) { "identifier must not contain a double quote: $part" }
        return "\"$part\""
    }
}
