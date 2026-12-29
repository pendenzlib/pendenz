package io.github.pendenzlib.schema

/**
 * Maps the concepts Pendenz needs onto a table the application owns.
 *
 * The library never assumes a table or column name. Everything is read from
 * this mapping, so the application may add columns, foreign keys and indexes
 * of its own, and may keep several task tables for different domains.
 *
 * `TaskTable(name = ...)` builds a mapping with `bigint` ids; pass an
 * [IdType] for anything else.
 *
 * Every name, of the table, its schema and its columns, is used exactly as
 * given: the library quotes all identifiers, so `Status` and `status` are
 * two columns. Lower case keeps hand-written SQL free of quotes, since
 * PostgreSQL folds unquoted names to lower case.
 *
 * @param ID the type of the id column, see [IdType].
 * @property idType the type of the id column and who generates ids.
 * @property name the table, optionally schema-qualified as `schema.table`.
 * @property columnMapping the column names for each concept.
 */
public class TaskTable<ID : Any>
    @JvmOverloads
    constructor(
        public val idType: IdType<ID>,
        public val name: String = DEFAULT_NAME,
        public val columnMapping: TaskColumnMapping = TaskColumnMapping(),
    ) {
        init {
            require(name.isNotBlank()) { "table name must not be blank" }
        }

        override fun toString(): String = "TaskTable($name, $idType)"

        public companion object {
            public const val DEFAULT_NAME: String = "pendenz_task"

            /**
             * A mapping with `bigint` ids, the default.
             *
             * @param name the table's name, with its schema where the search path does not find it; `pendenz_task` by
             *   default.
             * @param columnMapping the names of the table's columns; those of the generated DDL by default.
             */
            public operator fun invoke(
                name: String = DEFAULT_NAME,
                columnMapping: TaskColumnMapping = TaskColumnMapping(),
            ): TaskTable<Long> = TaskTable(IdType.BIGINT, name, columnMapping)
        }
    }

/**
 * Column names for the concepts Pendenz needs. Every concept must map to a
 * column; the names are the application's choice. Payload columns are not
 * here: each task type declares its own, see
 * [io.github.pendenzlib.payload.PayloadMapping].
 *
 * @property id primary key, see [IdType].
 * @property type the registered task type name.
 * @property status one of the [io.github.pendenzlib.TaskStatus] names.
 * @property runAt when the task is due.
 * @property attempts how many times a worker has claimed the task.
 * @property lastError what the most recent attempt left when it failed, null when none.
 * @property lockedBy id of the worker that holds the task, null when none.
 * @property lockedUntil until when that worker holds its lock, moved on by each heartbeat, null when none.
 *   See ADR 0027.
 * @property version optimistic lock, incremented by every change of the row except one that only extends or
 *   clears a lock.
 * @property createdAt when the row was inserted.
 * @property idempotencyKey the caller's key, unique per task type, null when none. See ADR 0009.
 * @property createdBy who or what enqueued the task, null when not given.
 * @property payloadVersion the schema version of the payload, see ADR 0010.
 * @property finishedAt when the task last reached SUCCEEDED, FAILED or CANCELLED; cleared when it moves
 *   on again, null while it has not. See ADR 0011.
 * @property lane the fairness group within a type; the tasks with null form one group. See ADR 0015.
 * @property priority higher runs first, 0 by default. See ADR 0015.
 * @property resource what the task runs against, for concurrency limits; null for none. See ADR 0017.
 * @property resumedBy who resumed the task from ON_HOLD, null while nobody has. See ADR 0054.
 * @property resumedAt when it was resumed.
 * @property parentId the task whose handler enqueued this one, null for a root. See ADR 0019.
 * @property correlationId ties a chain of tasks together; given at enqueue, inherited by follow-ups.
 * @property result what the handler produced, as JSON, null when none. See ADR 0020.
 * @property provenance what produced the result, key-value pairs as JSON.
 * @property preview what running the task would do, computed at enqueue for the screen that resumes held tasks.
 * @property statusReason the reason given for the status of the task: why it is held, cancelled or
 *   deferred, or why its result was refused; null when none was given. See ADR 0056.
 */
@Suppress("LongParameterList") // one parameter per mapped concept, by design
public class TaskColumnMapping(
    public val id: String = "id",
    public val type: String = "task_type",
    public val status: String = "status",
    public val runAt: String = "run_at",
    public val attempts: String = "attempts",
    public val lastError: String = "last_error",
    public val lockedBy: String = "locked_by",
    public val lockedUntil: String = "locked_until",
    public val version: String = "version",
    public val createdAt: String = "created_at",
    public val idempotencyKey: String = "idempotency_key",
    public val createdBy: String = "created_by",
    public val payloadVersion: String = "payload_version",
    public val finishedAt: String = "finished_at",
    public val lane: String = "lane",
    public val priority: String = "priority",
    public val resource: String = "resource",
    public val resumedBy: String = "resumed_by",
    public val resumedAt: String = "resumed_at",
    public val parentId: String = "parent_id",
    public val correlationId: String = "correlation_id",
    public val result: String = "result",
    public val provenance: String = "provenance",
    public val preview: String = "preview",
    public val statusReason: String = "status_reason",
) {
    /** All column names, used to check the mapping for duplicates. */
    public val columnNames: List<String> =
        listOf(
            id,
            type,
            status,
            runAt,
            attempts,
            lastError,
            lockedBy,
            lockedUntil,
            version,
            createdAt,
            idempotencyKey,
            createdBy,
            payloadVersion,
            finishedAt,
            lane,
            priority,
            resource,
            resumedBy,
            resumedAt,
            parentId,
            correlationId,
            result,
            provenance,
            preview,
            statusReason,
        )

    init {
        columnNames.forEach { require(it.isNotBlank()) { "column names must not be blank" } }
        require(columnNames.toSet().size == columnNames.size) { "column names must be distinct, got $columnNames" }
    }

    /** A builder that starts from these names, to change some of them. */
    public fun toBuilder(): Builder = Builder(this)

    /**
     * Builds [TaskColumnMapping] one column at a time, for callers without named
     * arguments; every column not given keeps the name of the mapping it
     * started from, the defaults for [TaskColumnMapping.builder]. The names are
     * checked when [build] is called.
     *
     * @param columnMapping what the builder starts from; a name that is not set stays as it is.
     */
    @Suppress("TooManyFunctions") // one setter per mapped concept, the concepts dictate the count
    public class Builder internal constructor(
        columnMapping: TaskColumnMapping,
    ) {
        private var id = columnMapping.id
        private var type = columnMapping.type
        private var status = columnMapping.status
        private var runAt = columnMapping.runAt
        private var attempts = columnMapping.attempts
        private var lastError = columnMapping.lastError
        private var lockedBy = columnMapping.lockedBy
        private var lockedUntil = columnMapping.lockedUntil
        private var version = columnMapping.version
        private var createdAt = columnMapping.createdAt
        private var idempotencyKey = columnMapping.idempotencyKey
        private var createdBy = columnMapping.createdBy
        private var payloadVersion = columnMapping.payloadVersion
        private var finishedAt = columnMapping.finishedAt
        private var lane = columnMapping.lane
        private var priority = columnMapping.priority
        private var resource = columnMapping.resource
        private var resumedBy = columnMapping.resumedBy
        private var resumedAt = columnMapping.resumedAt
        private var parentId = columnMapping.parentId
        private var correlationId = columnMapping.correlationId
        private var result = columnMapping.result
        private var provenance = columnMapping.provenance
        private var preview = columnMapping.preview
        private var statusReason = columnMapping.statusReason

        public fun id(column: String): Builder = apply { id = column }

        public fun type(column: String): Builder = apply { type = column }

        public fun status(column: String): Builder = apply { status = column }

        public fun runAt(column: String): Builder = apply { runAt = column }

        public fun attempts(column: String): Builder = apply { attempts = column }

        public fun lastError(column: String): Builder = apply { lastError = column }

        public fun lockedBy(column: String): Builder = apply { lockedBy = column }

        public fun lockedUntil(column: String): Builder = apply { lockedUntil = column }

        public fun version(column: String): Builder = apply { version = column }

        public fun createdAt(column: String): Builder = apply { createdAt = column }

        public fun idempotencyKey(column: String): Builder = apply { idempotencyKey = column }

        public fun createdBy(column: String): Builder = apply { createdBy = column }

        public fun payloadVersion(column: String): Builder = apply { payloadVersion = column }

        public fun finishedAt(column: String): Builder = apply { finishedAt = column }

        public fun lane(column: String): Builder = apply { lane = column }

        public fun priority(column: String): Builder = apply { priority = column }

        public fun resource(column: String): Builder = apply { resource = column }

        public fun resumedBy(column: String): Builder = apply { resumedBy = column }

        public fun resumedAt(column: String): Builder = apply { resumedAt = column }

        public fun parentId(column: String): Builder = apply { parentId = column }

        public fun correlationId(column: String): Builder = apply { correlationId = column }

        public fun result(column: String): Builder = apply { result = column }

        public fun provenance(column: String): Builder = apply { provenance = column }

        public fun preview(column: String): Builder = apply { preview = column }

        public fun statusReason(column: String): Builder = apply { statusReason = column }

        public fun build(): TaskColumnMapping =
            TaskColumnMapping(
                id = id,
                type = type,
                status = status,
                runAt = runAt,
                attempts = attempts,
                lastError = lastError,
                lockedBy = lockedBy,
                lockedUntil = lockedUntil,
                version = version,
                createdAt = createdAt,
                idempotencyKey = idempotencyKey,
                createdBy = createdBy,
                payloadVersion = payloadVersion,
                finishedAt = finishedAt,
                lane = lane,
                priority = priority,
                resource = resource,
                resumedBy = resumedBy,
                resumedAt = resumedAt,
                parentId = parentId,
                correlationId = correlationId,
                result = result,
                provenance = provenance,
                preview = preview,
                statusReason = statusReason,
            )
    }

    public companion object {
        /** A builder that starts from the default names. */
        @JvmStatic
        public fun builder(): Builder = Builder(TaskColumnMapping())
    }
}
