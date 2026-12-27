package io.github.pendenzlib.schema

/** The mapped column names, quoted for use in SQL text. */
internal class QuotedTaskColumnMapping(
    taskTable: TaskTable<*>,
) {
    private val cols = taskTable.columnMapping
    val id = SqlIdentifierQuoter.quoteColumn(cols.id)
    val type = SqlIdentifierQuoter.quoteColumn(cols.type)
    val status = SqlIdentifierQuoter.quoteColumn(cols.status)
    val runAt = SqlIdentifierQuoter.quoteColumn(cols.runAt)
    val attempts = SqlIdentifierQuoter.quoteColumn(cols.attempts)
    val lastError = SqlIdentifierQuoter.quoteColumn(cols.lastError)
    val lockedBy = SqlIdentifierQuoter.quoteColumn(cols.lockedBy)
    val lockedUntil = SqlIdentifierQuoter.quoteColumn(cols.lockedUntil)
    val version = SqlIdentifierQuoter.quoteColumn(cols.version)
    val createdAt = SqlIdentifierQuoter.quoteColumn(cols.createdAt)
    val idempotencyKey = SqlIdentifierQuoter.quoteColumn(cols.idempotencyKey)
    val createdBy = SqlIdentifierQuoter.quoteColumn(cols.createdBy)
    val payloadVersion = SqlIdentifierQuoter.quoteColumn(cols.payloadVersion)
    val finishedAt = SqlIdentifierQuoter.quoteColumn(cols.finishedAt)
    val lane = SqlIdentifierQuoter.quoteColumn(cols.lane)
    val priority = SqlIdentifierQuoter.quoteColumn(cols.priority)
    val resource = SqlIdentifierQuoter.quoteColumn(cols.resource)
    val resumedBy = SqlIdentifierQuoter.quoteColumn(cols.resumedBy)
    val resumedAt = SqlIdentifierQuoter.quoteColumn(cols.resumedAt)
    val parentId = SqlIdentifierQuoter.quoteColumn(cols.parentId)
    val correlationId = SqlIdentifierQuoter.quoteColumn(cols.correlationId)
    val result = SqlIdentifierQuoter.quoteColumn(cols.result)
    val provenance = SqlIdentifierQuoter.quoteColumn(cols.provenance)
    val preview = SqlIdentifierQuoter.quoteColumn(cols.preview)
    val statusReason = SqlIdentifierQuoter.quoteColumn(cols.statusReason)
}

/** The mapped cycle column names, quoted for use in SQL text. */
internal class QuotedCycleColumnMapping(
    table: CycleTable<*>,
) {
    private val cols = table.columnMapping
    val id = SqlIdentifierQuoter.quoteColumn(cols.id)
    val type = SqlIdentifierQuoter.quoteColumn(cols.type)
    val status = SqlIdentifierQuoter.quoteColumn(cols.status)
    val description = SqlIdentifierQuoter.quoteColumn(cols.description)
    val createdAt = SqlIdentifierQuoter.quoteColumn(cols.createdAt)
    val createdBy = SqlIdentifierQuoter.quoteColumn(cols.createdBy)
    val finishedAt = SqlIdentifierQuoter.quoteColumn(cols.finishedAt)
    val version = SqlIdentifierQuoter.quoteColumn(cols.version)
    val startsAt = SqlIdentifierQuoter.quoteColumn(cols.startsAt)
    val predecessorId = SqlIdentifierQuoter.quoteColumn(cols.predecessorId)
    val awaitedPredecessorEnd = SqlIdentifierQuoter.quoteColumn(cols.awaitedPredecessorEnd)
    val startedAt = SqlIdentifierQuoter.quoteColumn(cols.startedAt)
    val paused = SqlIdentifierQuoter.quoteColumn(cols.paused)
}

/** Enum constants as a list of SQL string literals, for `IN (...)` and `CHECK` constraints. */
internal fun Iterable<Enum<*>>.toSqlList(): String = joinToString(", ") { "'${it.name}'" }
