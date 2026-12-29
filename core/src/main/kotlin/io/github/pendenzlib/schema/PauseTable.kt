package io.github.pendenzlib.schema

/**
 * Maps the pause table (ADR 0087): one row per paused task type, or one for the whole queue. The application owns
 * it and operators change it with SQL. Names are used exactly as given, see [TaskTable].
 *
 * @property name the table's name, with its schema where the search path does not find it; `pendenz_pause` by default.
 * @property columnMapping the names of the table's columns; those of the generated DDL by default.
 */
public class PauseTable
    @JvmOverloads
    constructor(
        public val name: String = DEFAULT_NAME,
        public val columnMapping: PauseColumnMapping = PauseColumnMapping(),
    ) {
        init {
            require(name.isNotBlank()) { "table name must not be blank" }
        }

        override fun toString(): String = "PauseTable($name)"

        public companion object {
            public const val DEFAULT_NAME: String = "pendenz_pause"
        }
    }

/**
 * @property type the name of the paused task type, or `*` for the whole queue; the primary key.
 * @property reason why the type is paused.
 * @property pausedBy who paused it; may be null.
 * @property pausedAt when it was paused.
 */
public class PauseColumnMapping
    @JvmOverloads
    constructor(
        public val type: String = "task_type",
        public val reason: String = "reason",
        public val pausedBy: String = "paused_by",
        public val pausedAt: String = "paused_at",
    ) {
        /** All column names, for a check that the table has them. */
        public val columnNames: List<String> = listOf(type, reason, pausedBy, pausedAt)

        init {
            require(columnNames.all { it.isNotBlank() }) { "column names must not be blank" }
            require(columnNames.toSet().size == columnNames.size) { "column names must be distinct" }
        }
    }
