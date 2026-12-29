package io.github.pendenzlib.schema

/**
 * Maps the concepts a cycle needs onto a table the application owns (ADR
 * 0016). The id type is the task table's: a cycle's id, as text, is the
 * lane of its tasks. Names are used exactly as given, see [TaskTable].
 *
 * @property idType the type of the id column, the same as the task table's.
 * @property name the table, optionally schema-qualified.
 * @property columnMapping the column names for each concept.
 */
public class CycleTable<ID : Any>
    @JvmOverloads
    constructor(
        public val idType: IdType<ID>,
        public val name: String = DEFAULT_NAME,
        public val columnMapping: CycleColumnMapping = CycleColumnMapping(),
    ) {
        init {
            require(name.isNotBlank()) { "table name must not be blank" }
        }

        override fun toString(): String = "CycleTable($name, $idType)"

        public companion object {
            public const val DEFAULT_NAME: String = "pendenz_cycle"

            /**
             * A mapping with `bigint` ids, the default.
             *
             * @param name the table's name, with its schema where the search path does not find it; `pendenz_cycle` by
             *   default.
             * @param columnMapping the names of the table's columns; those of the generated DDL by default.
             */
            public operator fun invoke(
                name: String = DEFAULT_NAME,
                columnMapping: CycleColumnMapping = CycleColumnMapping(),
            ): CycleTable<Long> = CycleTable(IdType.BIGINT, name, columnMapping)
        }
    }

/**
 * Column names for the concepts a cycle needs.
 *
 * @property id primary key.
 * @property type the task type of the cycle's tasks.
 * @property status one of the [io.github.pendenzlib.cycle.CycleStatus] names.
 * @property description what the run is, for operators.
 * @property createdAt when the row was inserted: at the start of a cycle, or when a planned one was planned.
 * @property createdBy who or what started it.
 * @property finishedAt when it was finished or cancelled.
 * @property version optimistic lock, incremented on every write.
 * @property startsAt the time before which a planned cycle does not start (ADR 0057).
 * @property predecessorId the id of the cycle a planned cycle waits for.
 * @property awaitedPredecessorEnd one of the [io.github.pendenzlib.cycle.AwaitedPredecessorEnd] names: how that
 *   cycle has to have ended.
 * @property startedAt when the cycle got its tasks.
 * @property paused whether a planned cycle is kept from starting (ADR 0064); NULL reads as false.
 */
@Suppress("LongParameterList") // one parameter per mapped concept, by design
public class CycleColumnMapping(
    public val id: String = "id",
    public val type: String = "task_type",
    public val status: String = "status",
    public val description: String = "description",
    public val createdAt: String = "created_at",
    public val createdBy: String = "created_by",
    public val finishedAt: String = "finished_at",
    public val version: String = "version",
    public val startsAt: String = "starts_at",
    public val predecessorId: String = "predecessor_id",
    public val awaitedPredecessorEnd: String = "awaited_predecessor_end",
    public val startedAt: String = "started_at",
    public val paused: String = "paused",
) {
    public val columnNames: List<String> =
        listOf(
            id,
            type,
            status,
            description,
            createdAt,
            createdBy,
            finishedAt,
            version,
            startsAt,
            predecessorId,
            awaitedPredecessorEnd,
            startedAt,
            paused,
        )

    init {
        columnNames.forEach { require(it.isNotBlank()) { "column names must not be blank" } }
        require(columnNames.toSet().size == columnNames.size) { "column names must be distinct, got $columnNames" }
    }

    /** A builder that starts from these names, to change some of them. */
    public fun toBuilder(): Builder = Builder(this)

    /**
     * Builds [CycleColumnMapping] one column at a time, for callers without named
     * arguments; every column not given keeps the name of the mapping it
     * started from, the defaults for [CycleColumnMapping.builder]. The names are
     * checked when [build] is called.
     *
     * @param columnMapping what the builder starts from; a name that is not set stays as it is.
     */
    @Suppress("TooManyFunctions") // one setter per mapped concept, the concepts dictate the count
    public class Builder internal constructor(
        columnMapping: CycleColumnMapping,
    ) {
        private var id = columnMapping.id
        private var type = columnMapping.type
        private var status = columnMapping.status
        private var description = columnMapping.description
        private var createdAt = columnMapping.createdAt
        private var createdBy = columnMapping.createdBy
        private var finishedAt = columnMapping.finishedAt
        private var version = columnMapping.version
        private var startsAt = columnMapping.startsAt
        private var predecessorId = columnMapping.predecessorId
        private var awaitedPredecessorEnd = columnMapping.awaitedPredecessorEnd
        private var startedAt = columnMapping.startedAt
        private var paused = columnMapping.paused

        public fun id(column: String): Builder = apply { id = column }

        public fun type(column: String): Builder = apply { type = column }

        public fun status(column: String): Builder = apply { status = column }

        public fun description(column: String): Builder = apply { description = column }

        public fun createdAt(column: String): Builder = apply { createdAt = column }

        public fun createdBy(column: String): Builder = apply { createdBy = column }

        public fun finishedAt(column: String): Builder = apply { finishedAt = column }

        public fun version(column: String): Builder = apply { version = column }

        public fun startsAt(column: String): Builder = apply { startsAt = column }

        public fun predecessorId(column: String): Builder = apply { predecessorId = column }

        public fun awaitedPredecessorEnd(column: String): Builder = apply { awaitedPredecessorEnd = column }

        public fun startedAt(column: String): Builder = apply { startedAt = column }

        public fun paused(column: String): Builder = apply { paused = column }

        public fun build(): CycleColumnMapping =
            CycleColumnMapping(
                id = id,
                type = type,
                status = status,
                description = description,
                createdAt = createdAt,
                createdBy = createdBy,
                finishedAt = finishedAt,
                version = version,
                startsAt = startsAt,
                predecessorId = predecessorId,
                awaitedPredecessorEnd = awaitedPredecessorEnd,
                startedAt = startedAt,
                paused = paused,
            )
    }

    public companion object {
        /** A builder that starts from the default names. */
        @JvmStatic
        public fun builder(): Builder = Builder(CycleColumnMapping())
    }
}
