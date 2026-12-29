package io.github.pendenzlib.schema

/**
 * Maps the recurrence table of the cycles (ADR 0059): one row per task
 * type with the rule by which the cycles of that type recur, and a switch.
 * The application owns it and operators change it with SQL. Names are used
 * exactly as given, see [TaskTable].
 *
 * @property name the table's name, with its schema where the search path does not find it; `pendenz_cycle_recurrence`
 *   by default.
 * @property columnMapping the names of the table's columns; those of the generated DDL by default.
 */
public class CycleRecurrenceTable
    @JvmOverloads
    constructor(
        public val name: String = DEFAULT_NAME,
        public val columnMapping: CycleRecurrenceColumnMapping = CycleRecurrenceColumnMapping(),
    ) {
        init {
            require(name.isNotBlank()) { "table name must not be blank" }
        }

        override fun toString(): String = "CycleRecurrenceTable($name)"

        public companion object {
            public const val DEFAULT_NAME: String = "pendenz_cycle_recurrence"
        }
    }

/**
 * @property type the name of the task type, the primary key.
 * @property enabled whether the recurrence plans cycles, a `boolean`.
 * @property interval the time between the end of one cycle and the start of the next, or with an [anchor] between
 *   two starts, an `interval`; null beside a [cron].
 * @property cron the cron expression of the fire times; null beside an [interval].
 * @property zone the time zone the [cron] is read in; null means UTC.
 * @property anchor the first start of a recurrence at a fixed interval, a `timestamptz`; with it, cycles start
 *   at the anchor and every [interval] after it (ADR 0069). Null for the other rules.
 */
public class CycleRecurrenceColumnMapping
    @JvmOverloads
    constructor(
        public val type: String = "task_type",
        public val enabled: String = "enabled",
        public val interval: String = "interval",
        public val cron: String = "cron",
        public val zone: String = "zone",
        public val anchor: String = "anchor",
    ) {
        /** All column names, for a check that the table has them. */
        public val columnNames: List<String> = listOf(type, enabled, interval, cron, zone, anchor)

        init {
            require(columnNames.all { it.isNotBlank() }) { "column names must not be blank" }
            require(columnNames.toSet().size == columnNames.size) { "column names must be distinct" }
        }
    }
