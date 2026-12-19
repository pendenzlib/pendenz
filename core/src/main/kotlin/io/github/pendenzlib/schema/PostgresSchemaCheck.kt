package io.github.pendenzlib.schema

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.SchemaFacts
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.cycle.CycleLane
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.PredecessorEnd
import io.github.pendenzlib.cycle.RecurrenceMark
import io.github.pendenzlib.schema.SchemaFinding.Severity
import io.github.pendenzlib.store.CycleStore
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/**
 * Checks the schema of a queue against what the queue will write into it
 * (ADR 0051): every table and column its mapping names exists, and no
 * column is too narrow for a value the queue knows when it is built, such
 * as the status names, the registered task types and its worker id. Two
 * column types are findings whatever their width: `char(n)` for a status,
 * and `timestamp` without time zone.
 *
 * The check reads the catalog and writes nothing; the schema stays the
 * application's. Nothing in the core calls it. An application calls it at
 * startup or in a test of its migrations and decides what to do with the
 * findings; the Spring Boot starter calls it at startup.
 */
public object PostgresSchemaCheck {
    /**
     * The findings for the tables of [pendenz], read on a connection of
     * [dataSource], which is to be the one the queue was built on: the check
     * then resolves table names as the queue's statements do. Empty for a
     * schema that fits, and for a queue without tables: `inMemory()` or a
     * store of the application.
     *
     * The columns compared are those of the queue's mappings and the payload
     * columns of the registered task types. A column the user of the
     * connection has no privilege on is reported as missing, because the
     * catalog does not show it.
     *
     * @throws java.sql.SQLException when the catalog cannot be read; declared for Java callers.
     */
    @JvmStatic
    @Throws(SQLException::class)
    public fun check(
        dataSource: DataSource,
        pendenz: Pendenz<*>,
    ): List<SchemaFinding> {
        val tables = pendenz.tables ?: return emptyList()
        val expected = ExpectedTables.of(tables, pendenz.schemaFacts)
        return dataSource.connection.use { connection ->
            expected.flatMap { it.findings(Catalog.columns(connection, it.name)) }
        }
    }
}

/** A column as the catalog reports it: its type, and its length where the type has one. */
internal class CatalogColumn(
    val dataType: String,
    val length: Int?,
)

/** Reads the columns of one table from PostgreSQL's catalog. */
internal object Catalog {
    // One row per column; one row without a column for a table that shows none to the user; no row for no table.
    // The base type and length of a domain's column are reported like those of a plain column.
    private const val COLUMNS =
        """
        SELECT c.column_name, c.data_type, c.character_maximum_length
        FROM (SELECT to_regclass(?) AS oid) found
        JOIN pg_catalog.pg_class r ON r.oid = found.oid
        JOIN pg_catalog.pg_namespace n ON n.oid = r.relnamespace
        LEFT JOIN information_schema.columns c ON c.table_schema = n.nspname AND c.table_name = r.relname
        """

    /**
     * The columns of [table] by name, or null when there is no such table.
     * The name is resolved once, quoted as the queue's statements quote it:
     * of two tables of one name on the search path, the first is read. A
     * table of which the user of the connection may use no column has none.
     */
    fun columns(
        connection: Connection,
        table: String,
    ): Map<String, CatalogColumn>? =
        connection.prepareStatement(COLUMNS).use { statement ->
            statement.setString(1, SqlIdentifiers.table(table))
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                buildMap {
                    do {
                        val name = rs.getString(NAME) ?: continue
                        val length = rs.getInt(LENGTH).takeUnless { rs.wasNull() }
                        put(name, CatalogColumn(rs.getString(TYPE), length))
                    } while (rs.next())
                }
            }
        }

    private const val NAME = 1
    private const val TYPE = 2
    private const val LENGTH = 3
}

/** A column that has to take a value of [length] characters; [what] names that value in a finding. */
internal class Width(
    val column: String,
    val length: Int,
    val what: String,
    val severity: Severity = Severity.ERROR,
)

/**
 * A table of the queue with what the check expects of it: its columns,
 * the widths some of them need, which hold a status and which a point in
 * time. [kind] and [ddl] are the words and the DDL function a finding names.
 */
@Suppress("LongParameterList") // one list per kind of column the check tells apart
internal class ExpectedTable(
    private val kind: String,
    val name: String,
    private val ddl: String,
    private val columns: List<String>,
    private val widths: List<Width>,
    private val statuses: List<String> = emptyList(),
    private val times: List<String> = emptyList(),
    private val intervals: List<String> = emptyList(),
) {
    /** The findings for this table, given the columns the catalog has for it; null when it has no such table. */
    fun findings(present: Map<String, CatalogColumn>?): List<SchemaFinding> {
        if (present == null) {
            val message = "the $kind $name does not exist; create it with a migration (PostgresDdl.$ddl)"
            return listOf(SchemaFinding(Severity.ERROR, name, null, message))
        }
        val missing =
            columns
                .filterNot { it in present }
                .map { SchemaFinding(Severity.ERROR, name, it, "the $kind $name lacks the column $it") }
        return missing + tooNarrow(present) + wrongType(present)
    }

    /**
     * One finding per column at most: the first width it does not take,
     * errors before warnings. A status of `char(n)` is left to [wrongType],
     * which reports it whatever its width.
     */
    private fun tooNarrow(present: Map<String, CatalogColumn>): List<SchemaFinding> =
        widths
            .sortedBy { it.severity }
            .groupBy { it.column }
            .mapNotNull { (column, needed) ->
                if (column in statuses && present[column]?.dataType == CHAR) return@mapNotNull null
                val length = present[column]?.length ?: return@mapNotNull null
                val first = needed.firstOrNull { it.length > length } ?: return@mapNotNull null
                val message =
                    "the $kind $name: the column $column takes $length characters, " +
                        "${first.what} has ${first.length}"
                SchemaFinding(first.severity, name, column, message)
            }

    private fun wrongType(present: Map<String, CatalogColumn>): List<SchemaFinding> {
        val padded =
            statuses.filter { present[it]?.dataType == CHAR }.map {
                val message =
                    "the $kind $name: the column $it is char(n), so a status is read back padded with spaces " +
                        "and is no status name; use varchar or text"
                SchemaFinding(Severity.ERROR, name, it, message)
            }
        val withoutZone =
            times.filter { present[it]?.dataType == TIMESTAMP_WITHOUT_ZONE }.map {
                val message =
                    "the $kind $name: the column $it is timestamp without time zone, which holds the right " +
                        "point in time only as long as every session has the same time zone; use timestamptz"
                SchemaFinding(Severity.WARNING, name, it, message)
            }
        // The statements compute with the column as an interval; with any other type every one of them fails
        val notAnInterval =
            intervals.filter { present[it] != null && present[it]?.dataType != INTERVAL }.map {
                val message =
                    "the $kind $name: the column $it is ${present[it]?.dataType}, and the queue reads and writes " +
                        "it as an interval; use interval"
                SchemaFinding(Severity.ERROR, name, it, message)
            }
        return padded + withoutZone + notAnInterval
    }

    private companion object {
        const val CHAR = "character"
        const val TIMESTAMP_WITHOUT_ZONE = "timestamp without time zone"
        const val INTERVAL = "interval"
    }
}

/** What the check expects of each table of a queue, from its mappings and what the queue will write. */
internal object ExpectedTables {
    fun of(
        tables: QueueTables<*>,
        facts: SchemaFacts,
    ): List<ExpectedTable> =
        listOfNotNull(
            task(tables, facts),
            tables.cycles?.let { cycles(it, facts) },
            tables.resourceLimits?.let {
                val widths = listOfNotNull(seeded(it.columns.name, facts.seededLimits, "limit"))
                ExpectedTable("resource limit table", it.name, "createResourceLimitTable", it.columns.all, widths)
            },
            tables.resourceBlocks?.let {
                // A handler blocks a resource when it reports it unavailable, so the name may be written
                val widths = listOfNotNull(resource(it.columns.name, facts, Severity.WARNING))
                val times = listOf(it.columns.blockedUntil, it.columns.blockedAt)
                val ddl = "createResourceBlockTable"
                ExpectedTable("resource block table", it.name, ddl, it.columns.all, widths, times = times)
            },
            tables.resourceRates?.let {
                val widths = listOfNotNull(seeded(it.columns.name, facts.seededRates, "rate"))
                val ddl = "createResourceRateTable"
                val intervals = listOf(it.columns.per)
                ExpectedTable("resource rate table", it.name, ddl, it.columns.all, widths, intervals = intervals)
            },
            tables.resourceStarts?.let {
                // A start is recorded only for a task whose resource has a rate, so the name may be written
                val widths = listOfNotNull(resource(it.columns.resource, facts, Severity.WARNING))
                val times = listOf(it.columns.startedAt)
                val ddl = "createResourceStartTable"
                ExpectedTable("resource start table", it.name, ddl, it.columns.all, widths, times = times)
            },
            tables.executionTimeouts?.let {
                // setExecutionTimeout can write a row for every registered type; it may never be called
                val widths = listOfNotNull(typeWidth(it.columns.type, facts, Severity.WARNING))
                val ddl = "createExecutionTimeoutTable"
                val intervals = listOf(it.columns.timeout)
                ExpectedTable("execution timeout table", it.name, ddl, it.columns.all, widths, intervals = intervals)
            },
            tables.cycleRecurrences?.let {
                // cycles.setRecurrence can write a row for every type with a cycle source; it may never be called
                val settable =
                    facts.recurringTypes.maxByOrNull { name -> name.length }?.let { name ->
                        val what = "the task type $name, which has a cycle source,"
                        Width(it.columns.type, name.length, what, Severity.WARNING)
                    }
                val widths = listOfNotNull(seeded(it.columns.type, facts.seededRecurrences, "recurrence"), settable)
                val ddl = "createCycleRecurrenceTable"
                val intervals = listOf(it.columns.every)
                val times = listOf(it.columns.anchor)
                ExpectedTable(
                    "cycle recurrence table",
                    it.name,
                    ddl,
                    it.columns.all,
                    widths,
                    times = times,
                    intervals = intervals,
                )
            },
        )

    private fun task(
        tables: QueueTables<*>,
        facts: SchemaFacts,
    ): ExpectedTable {
        val table = tables.task
        val c = table.columns
        val status = TaskStatus.entries.maxBy { it.name.length }.name
        val className = SchemaFacts.EXPIRED_LOCK_CLASS_NAME
        val lane = CycleLane.PREFIX.length + table.idType.longestText
        val widths =
            listOfNotNull(
                Width(c.status, status.length, "the status $status"),
                typeWidth(c.type, facts),
                Width(c.lockedBy, facts.workerId.length, "the worker id ${facts.workerId}"),
                creatorWidth(c.createdBy, facts, Severity.ERROR),
                recurrenceWidth(c.createdBy, facts),
                successorWidth(c.createdBy, facts),
                facts.longestScheduleKey?.let {
                    Width(c.idempotencyKey, it, "the idempotency key of a schedule's occurrence")
                },
                tables.cycles?.let { Width(c.lane, lane, "the lane of a cycle, ${CycleLane.PREFIX} and its id") },
                // The one reason the queue writes by itself; every other comes from the application (ADR 0056)
                tables.cycles?.let {
                    val paused = CycleStore.PAUSED_REASON
                    Width(c.statusReason, paused.length, "the reason of a paused cycle, $paused,", Severity.WARNING)
                },
                resource(c.resource, facts, Severity.ERROR),
                Width(c.lastError, className.length, "the class name $className, written for an expired lock"),
                Width(
                    c.lastError,
                    facts.expiredLockText,
                    "the text of an expired lock, as far as it can be told,",
                    Severity.WARNING,
                ).takeIf { facts.describesErrorsByDefault },
            )
        val times = listOf(c.runAt, c.lockedUntil, c.createdAt, c.finishedAt, c.resumedAt)
        val columns = c.all + facts.payloadColumns
        return ExpectedTable("task table", table.name, "createTable", columns, widths, listOf(c.status), times)
    }

    private fun cycles(
        table: CycleTable<*>,
        facts: SchemaFacts,
    ): ExpectedTable {
        val c = table.columns
        val status = CycleStatus.entries.maxBy { it.name.length }.name
        val end = PredecessorEnd.entries.maxBy { it.name.length }.name
        val widths =
            listOfNotNull(
                Width(c.status, status.length, "the cycle status $status"),
                Width(c.startsAfterEnd, end.length, "the end $end asked of a predecessor"),
                typeWidth(c.type, facts),
                // Only a cycle that the handler of a scheduled task starts takes the schedule's creator
                creatorWidth(c.createdBy, facts, Severity.WARNING),
                recurrenceWidth(c.createdBy, facts),
                successorWidth(c.createdBy, facts),
            )
        val times = listOf(c.createdAt, c.finishedAt, c.startsAt, c.startedAt)
        return ExpectedTable("cycle table", table.name, "createCycleTable", c.all, widths, listOf(c.status), times)
    }

    private fun typeWidth(
        column: String,
        facts: SchemaFacts,
        severity: Severity = Severity.ERROR,
    ): Width? =
        facts.typeNames.maxByOrNull { it.length }?.let { Width(column, it.length, "the task type $it", severity) }

    private fun creatorWidth(
        column: String,
        facts: SchemaFacts,
        severity: Severity,
    ): Width? =
        facts.scheduleCreators.maxByOrNull { it.length }?.let {
            Width(column, it.length, "the creator $it of a schedule's occurrences", severity)
        }

    /** A recurrence plans only for a type whose row is in the table, so the creator may be written. */
    private fun recurrenceWidth(
        column: String,
        facts: SchemaFacts,
    ): Width? =
        facts.recurringTypes.maxByOrNull { it.length }?.let {
            val creator = RecurrenceMark.creator(it)
            Width(column, creator.length, "the creator $creator of a recurrence's cycles", Severity.WARNING)
        }

    /** A rule is code: every start of its predecessor type writes the creator, and the tasks get it (ADR 0067). */
    private fun successorWidth(
        column: String,
        facts: SchemaFacts,
    ): Width? =
        facts.successorCreators.maxByOrNull { it.length }?.let {
            Width(column, it.length, "the creator $it of the cycles a rule of cycleAfter plans")
        }

    /** The longest resource name fixed on a task type: every task of the type has it. */
    private fun resource(
        column: String,
        facts: SchemaFacts,
        severity: Severity,
    ): Width? =
        facts.fixedResources.maxByOrNull { it.length }?.let { Width(column, it.length, "the resource $it", severity) }

    /** The longest name the queue seeds into a limit, rate or recurrence table when a worker starts. */
    private fun seeded(
        column: String,
        names: List<String>,
        what: String,
    ): Width? = names.maxByOrNull { it.length }?.let { Width(column, it.length, "the $what $it of a task type") }
}
