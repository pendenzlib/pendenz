package io.github.pendenzlib.schema

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.SchemaCheckInput
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.RecurrenceCreatorUtils
import io.github.pendenzlib.schema.SchemaFinding.Severity
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.LikePatternUtils.createExactLikePattern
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
        val tables = pendenz.queueSchema ?: return emptyList()
        val expectedTables = ExpectedTableFactory.createExpectedTables(tables, pendenz.schemaFacts)
        return dataSource.connection.use { connection ->
            expectedTables.flatMap { it.checkColumns(PostgresCatalogReader.readColumns(connection, it.name)) }
        }
    }
}

/**
 * A column as the catalog reports it: its type, and its length where the type has one.
 *
 * @property dataType the name of the type as `information_schema` gives it, such as `character varying`.
 * @property length the most characters the column takes; null for a type without a length and one that is unbounded.
 */
internal class CatalogColumn(
    val dataType: String,
    val length: Int?,
)

/** Reads the columns of one table from PostgreSQL's catalog. */
internal object PostgresCatalogReader {
    // One row per column; one row without a column for a table that shows none to the user; no row for no table.
    // The base type and length of a domain's column are reported like those of a plain column.
    private const val COLUMNS_SQL =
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
    fun readColumns(
        connection: Connection,
        table: String,
    ): Map<String, CatalogColumn>? =
        connection.prepareStatement(COLUMNS_SQL).use { statement ->
            statement.setString(1, SqlIdentifierQuoter.quoteTable(table))
            statement.executeQuery().use { resultSet ->
                if (!resultSet.next()) return null
                buildMap {
                    do {
                        val name = resultSet.getString(NAME_COLUMN_INDEX) ?: continue
                        val length = resultSet.getInt(LENGTH_COLUMN_INDEX).takeUnless { resultSet.wasNull() }
                        put(name, CatalogColumn(resultSet.getString(TYPE_COLUMN_INDEX), length))
                    } while (resultSet.next())
                }
            }
        }

    private const val NAME_COLUMN_INDEX = 1
    private const val TYPE_COLUMN_INDEX = 2
    private const val LENGTH_COLUMN_INDEX = 3
}

/**
 * A column that has to take a value of a certain length.
 *
 * @property column the name of the column.
 * @property length how many characters the value has.
 * @property valueName what a finding calls the value.
 * @property severity how a finding is reported; a warning for a value that is not certain to be written.
 */
internal class RequiredColumnWidth(
    val column: String,
    val length: Int,
    val valueName: String,
    val severity: Severity = Severity.ERROR,
)

/**
 * A table of the queue with what the check expects of it: its columns,
 * the widths some of them need, which hold a status and which a point in
 * time. [tableKind] and [ddl] are the words and the DDL function a finding names.
 *
 * @param tableKind what a finding calls the table, such as `task table`.
 * @property name the table's name as it is mapped.
 * @param ddl the function of [PostgresDdlGenerator] a finding names for creating the table.
 * @param columns the names of the columns that have to exist.
 * @param widths the columns that have to take a value of a certain length.
 * @param statuses the columns that hold a status and are refused as `CHAR`, which pads the value.
 * @param times the columns that hold a point in time and get a warning when their type has no time zone.
 * @param intervals the columns that have to be of type `INTERVAL`.
 */
@Suppress("LongParameterList") // one list per kind of column the check tells apart
internal class ExpectedTable(
    private val tableKind: String,
    val name: String,
    private val ddl: String,
    private val columns: List<String>,
    private val widths: List<RequiredColumnWidth>,
    private val statuses: List<String> = emptyList(),
    private val times: List<String> = emptyList(),
    private val intervals: List<String> = emptyList(),
) {
    /** The findings for this table, given the columns the catalog has for it; null when it has no such table. */
    fun checkColumns(present: Map<String, CatalogColumn>?): List<SchemaFinding> {
        if (present == null) {
            val message = "the $tableKind $name does not exist; create it with a migration (PostgresDdlGenerator.$ddl)"
            return listOf(SchemaFinding(Severity.ERROR, name, null, message))
        }
        val missing =
            columns
                .filterNot { it in present }
                .map { SchemaFinding(Severity.ERROR, name, it, "the $tableKind $name lacks the column $it") }
        return missing + findTooNarrowColumns(present) + findWrongTypes(present)
    }

    /**
     * One finding per column at most: the first width it does not take,
     * errors before warnings. A status of `char(n)` is left to [findWrongTypes],
     * which reports it whatever its width.
     */
    private fun findTooNarrowColumns(present: Map<String, CatalogColumn>): List<SchemaFinding> =
        widths
            .sortedBy { it.severity }
            .groupBy { it.column }
            .mapNotNull { (column, needed) ->
                if (column in statuses && present[column]?.dataType == CHAR) return@mapNotNull null
                val length = present[column]?.length ?: return@mapNotNull null
                val exceedingWidth = needed.firstOrNull { it.length > length } ?: return@mapNotNull null
                val message =
                    "the $tableKind $name: the column $column takes $length characters, " +
                        "${exceedingWidth.valueName} has ${exceedingWidth.length}"
                SchemaFinding(exceedingWidth.severity, name, column, message)
            }

    private fun findWrongTypes(present: Map<String, CatalogColumn>): List<SchemaFinding> {
        val paddedStatusFindings =
            statuses.filter { present[it]?.dataType == CHAR }.map {
                val message =
                    "the $tableKind $name: the column $it is char(n), so a status is read back padded with spaces " +
                        "and is no status name; use varchar or text"
                SchemaFinding(Severity.ERROR, name, it, message)
            }
        val withoutZone =
            times.filter { present[it]?.dataType == TIMESTAMP_WITHOUT_ZONE }.map {
                val message =
                    "the $tableKind $name: the column $it is timestamp without time zone, which holds the right " +
                        "point in time only as long as every session has the same time zone; use timestamptz"
                SchemaFinding(Severity.WARNING, name, it, message)
            }
        // The statements compute with the column as an interval; with any other type every one of them fails
        val notAnInterval =
            intervals.filter { present[it] != null && present[it]?.dataType != INTERVAL }.map {
                val message =
                    "the $tableKind $name: the column $it is ${present[it]?.dataType}, and the queue reads and " +
                        "writes it as an interval; use interval"
                SchemaFinding(Severity.ERROR, name, it, message)
            }
        return paddedStatusFindings + withoutZone + notAnInterval
    }

    private companion object {
        const val CHAR = "character"
        const val TIMESTAMP_WITHOUT_ZONE = "timestamp without time zone"
        const val INTERVAL = "interval"
    }
}

/** What the check expects of each table of a queue, from its mappings and what the queue will write. */
internal object ExpectedTableFactory {
    fun createExpectedTables(
        tables: QueueSchema<*>,
        checkInput: SchemaCheckInput,
    ): List<ExpectedTable> =
        listOfNotNull(
            createTaskTable(tables, checkInput),
            tables.cycles?.let { createCycleTable(it, checkInput) },
            tables.resourceLimits?.let {
                val columns = it.columnMapping
                val widths = listOfNotNull(createSeededNameWidth(columns.name, checkInput.seededLimitNames, "limit"))
                ExpectedTable("resource limit table", it.name, "createResourceLimitTable", columns.columnNames, widths)
            },
            tables.resourceBlocks?.let {
                val widths = listOfNotNull(createReportedNameWidth(it.columnMapping.name, checkInput))
                val times = listOf(it.columnMapping.blockedUntil, it.columnMapping.blockedAt)
                val ddl = "createResourceBlockTable"
                ExpectedTable("resource block table", it.name, ddl, it.columnMapping.columnNames, widths, times = times)
            },
            tables.resourceRates?.let {
                val columns = it.columnMapping
                val widths = listOfNotNull(createSeededNameWidth(columns.name, checkInput.seededRateNames, "rate"))
                val ddl = "createResourceRateTable"
                val intervals = listOf(columns.period)
                ExpectedTable("resource rate table", it.name, ddl, columns.columnNames, widths, intervals = intervals)
            },
            tables.resourceStarts?.let {
                // A start is recorded only for a task whose resource has a rate, so the name may be written
                val widths = listOfNotNull(createResourceWidth(it.columnMapping.resource, checkInput, Severity.WARNING))
                val times = listOf(it.columnMapping.startedAt)
                val ddl = "createResourceStartTable"
                ExpectedTable("resource start table", it.name, ddl, it.columnMapping.columnNames, widths, times = times)
            },
            tables.executionTimeouts?.let {
                val columns = it.columnMapping
                // setExecutionTimeout can write a row for every registered type; it may never be called
                val widths = listOfNotNull(createTypeWidth(columns.type, checkInput, Severity.WARNING))
                val ddl = "createExecutionTimeoutTable"
                val intervals = listOf(columns.timeout)
                val kind = "execution timeout table"
                ExpectedTable(kind, it.name, ddl, columns.columnNames, widths, intervals = intervals)
            },
            tables.pauses?.let {
                val columns = it.columnMapping
                // pauses.pauseType can write a row for every registered type; it may never be called
                val widths = listOfNotNull(createTypeWidth(columns.type, checkInput, Severity.WARNING))
                val times = listOf(columns.pausedAt)
                ExpectedTable("pause table", it.name, "createPauseTable", columns.columnNames, widths, times = times)
            },
            tables.cycleRecurrences?.let {
                val columns = it.columnMapping
                // cycles.setRecurrence can write a row for every type with a cycle source; it may never be called
                val settable =
                    checkInput.recurringTypes.maxByOrNull { name -> name.length }?.let { name ->
                        val valueName = "the task type $name, which has a cycle source,"
                        RequiredColumnWidth(columns.type, name.length, valueName, Severity.WARNING)
                    }
                val seededNameWidth =
                    createSeededNameWidth(columns.type, checkInput.seededRecurrenceTypes, "recurrence")
                val widths = listOfNotNull(seededNameWidth, settable)
                val ddl = "createCycleRecurrenceTable"
                val intervals = listOf(columns.interval)
                val times = listOf(columns.anchor)
                val kind = "cycle recurrence table"
                ExpectedTable(kind, it.name, ddl, columns.columnNames, widths, times = times, intervals = intervals)
            },
        )

    private fun createTaskTable(
        tables: QueueSchema<*>,
        checkInput: SchemaCheckInput,
    ): ExpectedTable {
        val table = tables.tasks
        val columns = table.columnMapping
        val status = TaskStatus.entries.maxBy { it.name.length }.name
        val className = SchemaCheckInput.EXPIRED_LOCK_CLASS_NAME
        val lane = CycleLaneCodec.LANE_PREFIX.length + table.idType.maxTextLength
        val workerId = checkInput.workerId
        val widths =
            listOfNotNull(
                RequiredColumnWidth(columns.status, status.length, "the status $status"),
                createTypeWidth(columns.type, checkInput),
                RequiredColumnWidth(columns.lockedBy, workerId.length, "the worker id $workerId"),
                createCreatorWidth(columns.createdBy, checkInput, Severity.ERROR),
                createRecurrenceCreatorWidth(columns.createdBy, checkInput),
                createSuccessorCreatorWidth(columns.createdBy, checkInput),
                checkInput.maxScheduleKeyLength?.let {
                    RequiredColumnWidth(columns.idempotencyKey, it, "the idempotency key of a schedule's occurrence")
                },
                tables.cycles?.let {
                    RequiredColumnWidth(
                        columns.lane,
                        lane,
                        "the lane of a cycle, ${CycleLaneCodec.LANE_PREFIX} and its id",
                    )
                },
                // The one reason the queue writes by itself; every other comes from the application (ADR 0056)
                tables.cycles?.let {
                    val paused = CycleStore.PAUSED_REASON
                    RequiredColumnWidth(
                        columns.statusReason,
                        paused.length,
                        "the reason of a paused cycle, $paused,",
                        Severity.WARNING,
                    )
                },
                createResourceWidth(columns.resource, checkInput, Severity.ERROR),
                RequiredColumnWidth(
                    columns.lastError,
                    className.length,
                    "the class name $className, written for an expired lock",
                ),
                RequiredColumnWidth(
                    columns.lastError,
                    checkInput.expiredLockTextLength,
                    "the text of an expired lock, as far as it can be told,",
                    Severity.WARNING,
                ).takeIf { checkInput.describesErrorsByDefault },
            )
        val times = listOf(columns.runAt, columns.lockedUntil, columns.createdAt, columns.finishedAt, columns.resumedAt)
        val columnNames = columns.columnNames + checkInput.payloadColumns
        return ExpectedTable(
            "task table",
            table.name,
            "createTable",
            columnNames,
            widths,
            listOf(columns.status),
            times,
        )
    }

    private fun createCycleTable(
        table: CycleTable<*>,
        checkInput: SchemaCheckInput,
    ): ExpectedTable {
        val columns = table.columnMapping
        val status = CycleStatus.entries.maxBy { it.name.length }.name
        val end = AwaitedPredecessorEnd.entries.maxBy { it.name.length }.name
        val widths =
            listOfNotNull(
                RequiredColumnWidth(columns.status, status.length, "the cycle status $status"),
                RequiredColumnWidth(columns.awaitedPredecessorEnd, end.length, "the end $end asked of a predecessor"),
                createTypeWidth(columns.type, checkInput),
                // Only a cycle that the handler of a scheduled task starts takes the schedule's creator
                createCreatorWidth(columns.createdBy, checkInput, Severity.WARNING),
                createRecurrenceCreatorWidth(columns.createdBy, checkInput),
                createSuccessorCreatorWidth(columns.createdBy, checkInput),
            )
        val times = listOf(columns.createdAt, columns.finishedAt, columns.startsAt, columns.startedAt)
        return ExpectedTable(
            "cycle table",
            table.name,
            "createCycleTable",
            columns.columnNames,
            widths,
            listOf(columns.status),
            times,
        )
    }

    private fun createTypeWidth(
        column: String,
        checkInput: SchemaCheckInput,
        severity: Severity = Severity.ERROR,
    ): RequiredColumnWidth? =
        checkInput.typeNames.maxByOrNull { it.length }?.let {
            RequiredColumnWidth(
                column,
                it.length,
                "the task type $it",
                severity,
            )
        }

    private fun createCreatorWidth(
        column: String,
        checkInput: SchemaCheckInput,
        severity: Severity,
    ): RequiredColumnWidth? =
        checkInput.scheduleCreators.maxByOrNull { it.length }?.let {
            RequiredColumnWidth(column, it.length, "the creator $it of a schedule's occurrences", severity)
        }

    /** A recurrence plans only for a type whose row is in the table, so the creator may be written. */
    private fun createRecurrenceCreatorWidth(
        column: String,
        checkInput: SchemaCheckInput,
    ): RequiredColumnWidth? =
        checkInput.recurringTypes.maxByOrNull { it.length }?.let {
            val creator = RecurrenceCreatorUtils.formatCreator(it)
            RequiredColumnWidth(
                column,
                creator.length,
                "the creator $creator of a recurrence's cycles",
                Severity.WARNING,
            )
        }

    /** A rule is code: every start of its predecessor type writes the creator, and the tasks get it (ADR 0067). */
    private fun createSuccessorCreatorWidth(
        column: String,
        checkInput: SchemaCheckInput,
    ): RequiredColumnWidth? =
        checkInput.successorCreators.maxByOrNull { it.length }?.let {
            RequiredColumnWidth(column, it.length, "the creator $it of the cycles a rule of cycleAfter plans")
        }

    /** The longest resource name fixed on a task type: every task of the type has it. */
    private fun createResourceWidth(
        column: String,
        checkInput: SchemaCheckInput,
        severity: Severity,
    ): RequiredColumnWidth? =
        checkInput.fixedResourceNames
            .maxByOrNull {
                it.length
            }?.let { RequiredColumnWidth(column, it.length, "the resource $it", severity) }

    /**
     * The longest name a block of a fixed resource has. A handler blocks a resource when it reports it
     * unavailable, so the name may be written; it is written escaped (ADR 0077).
     */
    private fun createReportedNameWidth(
        column: String,
        checkInput: SchemaCheckInput,
    ): RequiredColumnWidth? =
        checkInput.fixedResourceNames
            .maxByOrNull { createExactLikePattern(it).length }
            ?.let {
                val name = createExactLikePattern(it)
                val valueName = if (name == it) "the resource $it" else "the resource $it, escaped as $name,"
                RequiredColumnWidth(column, name.length, valueName, Severity.WARNING)
            }

    /** The longest name the queue seeds into a limit, rate or recurrence table when a worker starts. */
    private fun createSeededNameWidth(
        column: String,
        names: List<String>,
        rowKind: String,
    ): RequiredColumnWidth? =
        names.maxByOrNull { it.length }?.let {
            RequiredColumnWidth(
                column,
                it.length,
                "the $rowKind $it of a task type",
            )
        }
}
