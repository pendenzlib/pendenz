package io.github.pendenzlib.schema

/**
 * The mapped column names, quoted for use in SQL text.
 *
 * @param taskTable the table whose mapping is quoted.
 */
internal class QuotedTaskColumnMapping(
    taskTable: TaskTable<*>,
) {
    private val plainColumns = taskTable.columnMapping
    val id = SqlIdentifierQuoter.quoteColumn(plainColumns.id)
    val type = SqlIdentifierQuoter.quoteColumn(plainColumns.type)
    val status = SqlIdentifierQuoter.quoteColumn(plainColumns.status)
    val runAt = SqlIdentifierQuoter.quoteColumn(plainColumns.runAt)
    val attempts = SqlIdentifierQuoter.quoteColumn(plainColumns.attempts)
    val lastError = SqlIdentifierQuoter.quoteColumn(plainColumns.lastError)
    val lockedBy = SqlIdentifierQuoter.quoteColumn(plainColumns.lockedBy)
    val lockedUntil = SqlIdentifierQuoter.quoteColumn(plainColumns.lockedUntil)
    val version = SqlIdentifierQuoter.quoteColumn(plainColumns.version)
    val createdAt = SqlIdentifierQuoter.quoteColumn(plainColumns.createdAt)
    val idempotencyKey = SqlIdentifierQuoter.quoteColumn(plainColumns.idempotencyKey)
    val createdBy = SqlIdentifierQuoter.quoteColumn(plainColumns.createdBy)
    val payloadVersion = SqlIdentifierQuoter.quoteColumn(plainColumns.payloadVersion)
    val finishedAt = SqlIdentifierQuoter.quoteColumn(plainColumns.finishedAt)
    val lane = SqlIdentifierQuoter.quoteColumn(plainColumns.lane)
    val priority = SqlIdentifierQuoter.quoteColumn(plainColumns.priority)
    val resource = SqlIdentifierQuoter.quoteColumn(plainColumns.resource)
    val resumedBy = SqlIdentifierQuoter.quoteColumn(plainColumns.resumedBy)
    val resumedAt = SqlIdentifierQuoter.quoteColumn(plainColumns.resumedAt)
    val parentId = SqlIdentifierQuoter.quoteColumn(plainColumns.parentId)
    val correlationId = SqlIdentifierQuoter.quoteColumn(plainColumns.correlationId)
    val result = SqlIdentifierQuoter.quoteColumn(plainColumns.result)
    val provenance = SqlIdentifierQuoter.quoteColumn(plainColumns.provenance)
    val preview = SqlIdentifierQuoter.quoteColumn(plainColumns.preview)
    val statusReason = SqlIdentifierQuoter.quoteColumn(plainColumns.statusReason)
}

/**
 * The mapped cycle column names, quoted for use in SQL text.
 *
 * @param cycleTable the table whose mapping is quoted.
 */
internal class QuotedCycleColumnMapping(
    cycleTable: CycleTable<*>,
) {
    private val plainColumns = cycleTable.columnMapping
    val id = SqlIdentifierQuoter.quoteColumn(plainColumns.id)
    val type = SqlIdentifierQuoter.quoteColumn(plainColumns.type)
    val status = SqlIdentifierQuoter.quoteColumn(plainColumns.status)
    val description = SqlIdentifierQuoter.quoteColumn(plainColumns.description)
    val createdAt = SqlIdentifierQuoter.quoteColumn(plainColumns.createdAt)
    val createdBy = SqlIdentifierQuoter.quoteColumn(plainColumns.createdBy)
    val finishedAt = SqlIdentifierQuoter.quoteColumn(plainColumns.finishedAt)
    val version = SqlIdentifierQuoter.quoteColumn(plainColumns.version)
    val startsAt = SqlIdentifierQuoter.quoteColumn(plainColumns.startsAt)
    val predecessorId = SqlIdentifierQuoter.quoteColumn(plainColumns.predecessorId)
    val awaitedPredecessorEnd = SqlIdentifierQuoter.quoteColumn(plainColumns.awaitedPredecessorEnd)
    val startedAt = SqlIdentifierQuoter.quoteColumn(plainColumns.startedAt)
    val paused = SqlIdentifierQuoter.quoteColumn(plainColumns.paused)
}

/** Enum constants as a list of SQL string literals, for `IN (...)` and `CHECK` constraints. */
internal fun Iterable<Enum<*>>.toSqlList(): String = joinToString(", ") { "'${it.name}'" }
