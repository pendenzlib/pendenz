package io.github.pendenzlib.schema

/**
 * Maps the resource block table (ADR 0035): one row per resource name or
 * `LIKE` pattern whose tasks are not claimed before a given time. The
 * application owns it and operators change it with SQL. Names are used
 * exactly as given, see [TaskTable].
 *
 * @property name the table's name, with its schema where the search path does not find it; `pendenz_resource_block` by
 *   default.
 * @property columnMapping the names of the table's columns; those of the generated DDL by default.
 */
public class ResourceBlockTable
    @JvmOverloads
    constructor(
        public val name: String = DEFAULT_NAME,
        public val columnMapping: ResourceBlockColumnMapping = ResourceBlockColumnMapping(),
    ) {
        init {
            require(name.isNotBlank()) { "table name must not be blank" }
        }

        override fun toString(): String = "ResourceBlockTable($name)"

        public companion object {
            public const val DEFAULT_NAME: String = "pendenz_resource_block"
        }
    }

/**
 * @property name the resource name or pattern, the primary key.
 * @property blockedUntil until when matching resources take no tasks.
 * @property reason why, as the handler or the operator gave it.
 * @property blockedAt when the block was last set or extended.
 */
public class ResourceBlockColumnMapping
    @JvmOverloads
    constructor(
        public val name: String = "name",
        public val blockedUntil: String = "blocked_until",
        public val reason: String = "reason",
        public val blockedAt: String = "blocked_at",
    ) {
        /** All column names, for a check that the table has them. */
        public val columnNames: List<String> = listOf(name, blockedUntil, reason, blockedAt)

        init {
            require(columnNames.all { it.isNotBlank() }) { "column names must not be blank" }
            require(columnNames.toSet().size == columnNames.size) { "column names must be distinct" }
        }
    }
