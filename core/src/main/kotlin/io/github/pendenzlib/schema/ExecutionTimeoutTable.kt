package io.github.pendenzlib.schema

/**
 * Maps the execution timeout table (ADR 0060): one row per task type
 * whose runs get another timeout than the code gives them. The
 * application owns it and operators change it with SQL. Names are used
 * exactly as given, see [TaskTable].
 *
 * @property name the table's name, with its schema where the search path does not find it; `pendenz_execution_timeout`
 *   by default.
 * @property columnMapping the names of the table's columns; those of the generated DDL by default.
 */
public class ExecutionTimeoutTable
    @JvmOverloads
    constructor(
        public val name: String = DEFAULT_NAME,
        public val columnMapping: ExecutionTimeoutColumnMapping = ExecutionTimeoutColumnMapping(),
    ) {
        init {
            require(name.isNotBlank()) { "table name must not be blank" }
        }

        override fun toString(): String = "ExecutionTimeoutTable($name)"

        public companion object {
            public const val DEFAULT_NAME: String = "pendenz_execution_timeout"
        }
    }

/**
 * @property type the name of the task type, the primary key.
 * @property timeout how long one run of a handler of the type may take, an `interval`.
 */
public class ExecutionTimeoutColumnMapping
    @JvmOverloads
    constructor(
        public val type: String = "task_type",
        public val timeout: String = "execution_timeout",
    ) {
        /** All column names, for a check that the table has them. */
        public val columnNames: List<String> = listOf(type, timeout)

        init {
            require(columnNames.all { it.isNotBlank() }) { "column names must not be blank" }
            require(columnNames.toSet().size == columnNames.size) { "column names must be distinct" }
        }
    }
