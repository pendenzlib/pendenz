package io.github.pendenzlib.schema

import io.github.pendenzlib.CycleLane
import io.github.pendenzlib.CycleStatus
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.SchemaFacts
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.schema.SchemaFinding.Severity
import java.sql.Connection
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
     * A column the user of the connection has no privilege on is reported as
     * missing, because the catalog does not show it.
     *
     * @throws java.sql.SQLException when the catalog cannot be read.
     */
    @JvmStatic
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
    private const val EXISTS = "SELECT to_regclass(?) IS NOT NULL"

    // The base type and length of a domain's column are reported like those of a plain column
    private const val COLUMNS =
        """
        SELECT c.column_name, c.data_type, c.character_maximum_length
        FROM pg_catalog.pg_class r
        JOIN pg_catalog.pg_namespace n ON n.oid = r.relnamespace
        JOIN information_schema.columns c ON c.table_schema = n.nspname AND c.table_name = r.relname
        WHERE r.oid = to_regclass(?)
        """

    /**
     * The columns of [table] by name, or null when there is no such table.
     * The name is resolved once, quoted as the queue's statements quote it:
     * of two tables of one name on the search path, the first is read.
     */
    fun columns(
        connection: Connection,
        table: String,
    ): Map<String, CatalogColumn>? {
        val quoted = SqlIdentifiers.table(table)
        val exists =
            connection.prepareStatement(EXISTS).use { statement ->
                statement.setString(1, quoted)
                statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
            }
        if (!exists) return null
        return connection.prepareStatement(COLUMNS).use { statement ->
            statement.setString(1, quoted)
            statement.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val length = rs.getInt(LENGTH).takeUnless { rs.wasNull() }
                        put(rs.getString(NAME), CatalogColumn(rs.getString(TYPE), length))
                    }
                }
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
internal class ExpectedTable(
    private val kind: String,
    val name: String,
    private val ddl: String,
    private val columns: List<String>,
    private val widths: List<Width>,
    private val statuses: List<String> = emptyList(),
    private val times: List<String> = emptyList(),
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

    /** One finding per column at most: the first width it does not take, errors before warnings. */
    private fun tooNarrow(present: Map<String, CatalogColumn>): List<SchemaFinding> =
        widths
            .sortedBy { it.severity }
            .groupBy { it.column }
            .mapNotNull { (column, needed) ->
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
        return padded + withoutZone
    }

    private companion object {
        const val CHAR = "character"
        const val TIMESTAMP_WITHOUT_ZONE = "timestamp without time zone"
    }
}

/** What the check expects of each table of a queue, from its mappings and what the queue will write. */
internal object ExpectedTables {
    fun of(
        tables: QueueTables<*>,
        facts: SchemaFacts,
    ): List<ExpectedTable> {
        val resource = facts.fixedResources.maxByOrNull { it.length }

        fun resourceWidth(column: String) = resource?.let { Width(column, it.length, "the resource $it") }
        return listOfNotNull(
            task(tables, facts, resourceWidth(tables.task.columns.resource)),
            tables.cycles?.let { cycles(it, facts) },
            tables.resourceLimits?.let {
                val widths = listOfNotNull(resourceWidth(it.columns.name))
                ExpectedTable("resource limit table", it.name, "createResourceLimitTable", it.columns.all, widths)
            },
            tables.resourceBlocks?.let {
                val widths = listOfNotNull(resourceWidth(it.columns.name))
                val times = listOf(it.columns.blockedUntil, it.columns.blockedAt)
                val ddl = "createResourceBlockTable"
                ExpectedTable("resource block table", it.name, ddl, it.columns.all, widths, times = times)
            },
            tables.resourceRates?.let {
                val widths = listOfNotNull(resourceWidth(it.columns.name))
                ExpectedTable("resource rate table", it.name, "createResourceRateTable", it.columns.all, widths)
            },
            tables.resourceStarts?.let {
                val widths = listOfNotNull(resourceWidth(it.columns.resource))
                val times = listOf(it.columns.startedAt)
                val ddl = "createResourceStartTable"
                ExpectedTable("resource start table", it.name, ddl, it.columns.all, widths, times = times)
            },
        )
    }

    private fun task(
        tables: QueueTables<*>,
        facts: SchemaFacts,
        resource: Width?,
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
                creatorWidth(c.createdBy, facts),
                facts.longestScheduleKey?.let {
                    Width(c.idempotencyKey, it, "the idempotency key of a schedule's occurrence")
                },
                tables.cycles?.let { Width(c.lane, lane, "the lane of a cycle, ${CycleLane.PREFIX} and its id") },
                resource,
                Width(c.lastError, className.length, "the class name $className, written for an expired lock"),
                Width(
                    c.lastError,
                    facts.expiredLockText,
                    "the text of an expired lock, as far as it can be told,",
                    Severity.WARNING,
                ).takeIf { facts.describesErrorsByDefault },
            )
        val times = listOf(c.runAt, c.lockedUntil, c.createdAt, c.finishedAt, c.approvedAt)
        return ExpectedTable("task table", table.name, "createTable", c.all, widths, listOf(c.status), times)
    }

    private fun cycles(
        table: CycleTable<*>,
        facts: SchemaFacts,
    ): ExpectedTable {
        val c = table.columns
        val status = CycleStatus.entries.maxBy { it.name.length }.name
        val widths =
            listOfNotNull(
                Width(c.status, status.length, "the cycle status $status"),
                typeWidth(c.type, facts),
                creatorWidth(c.createdBy, facts),
            )
        val times = listOf(c.createdAt, c.finishedAt)
        return ExpectedTable("cycle table", table.name, "createCycleTable", c.all, widths, listOf(c.status), times)
    }

    private fun typeWidth(
        column: String,
        facts: SchemaFacts,
    ): Width? = facts.typeNames.maxByOrNull { it.length }?.let { Width(column, it.length, "the task type $it") }

    private fun creatorWidth(
        column: String,
        facts: SchemaFacts,
    ): Width? =
        facts.scheduleCreators.maxByOrNull { it.length }?.let {
            Width(column, it.length, "the creator $it of a schedule's occurrences")
        }
}
