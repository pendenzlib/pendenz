package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.StoreClaimRequest
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The read of the due groups for [JdbcTaskStore] (ADR 0076): by walking the claim index while there are at
 * most [MAX_WALKED_GROUPS] groups, and by [TaskSql.readDueGroups] above that, on a table without an index for
 * the walk, and with a dialect that has no statements for it.
 */
internal class JdbcDueGroupReader(
    private val sql: TaskSql,
    private val taskTable: TaskTable<*>,
    private val filtersResources: Boolean,
) {
    private val log = LoggerFactory.getLogger(JdbcDueGroupReader::class.java)
    private val names = taskTable.columnMapping

    /** Null until the catalog has answered; a query that fails leaves it so, and the next read asks again. */
    @Volatile
    private var hasClaimIndex: Boolean? = null
    private val missingIndexLogged = AtomicBoolean()

    fun readDueGroups(
        connection: Connection,
        types: Collection<String>,
        request: StoreClaimRequest,
    ): List<ClaimGroup> {
        val walk = sql.readFirstDueGroups
        if (walk != null && readClaimIndexPresence(connection)) {
            val first = connection.readGroups(walk, types, request, MAX_WALKED_GROUPS + 1)
            if (first.size <= MAX_WALKED_GROUPS) return first
        }
        return connection.readGroups(sql.readDueGroups, types, request, limit = null)
    }

    private fun readClaimIndexPresence(connection: Connection): Boolean {
        val statement = sql.findClaimIndex ?: return false
        hasClaimIndex?.let { return it }
        val found = connection.runQuery(statement, {}) { it.next() }
        hasClaimIndex = found
        // Two workers of one store may ask at the same time; the entry is written once
        if (!found && missingIndexLogged.compareAndSet(false, true)) logMissingIndex()
        return found
    }

    private fun logMissingIndex() {
        log.info(
            "table {} has no index for the walk over its due groups: one that begins with ({}, {}, {}, {}), " +
                "the first two of type text or varchar; " +
                "every poll reads all due tasks to find their groups, so a long backlog slows the polls",
            taskTable.name,
            names.status,
            names.type,
            names.lane,
            names.priority,
        )
    }

    private fun Connection.readGroups(
        statement: String,
        types: Collection<String>,
        request: StoreClaimRequest,
        limit: Int?,
    ): List<ClaimGroup> =
        runQuery(statement, { bind ->
            bind.setString(TaskStatus.PENDING.name)
            bind.setInstant(request.now)
            bind.setStringArray(this, types)
            if (filtersResources) bind.setResourceExclusion(this, request.resourceExclusion)
            if (limit != null) bind.setInt(limit)
        }) { resultSet -> buildList { while (resultSet.next()) add(resultSet.readGroup()) } }

    private fun ResultSet.readGroup() = ClaimGroup(getInt(names.priority), getString(names.type), getString(names.lane))

    private companion object {
        /** Above this number of groups the read of every due row is the faster one for short backlogs (ADR 0076). */
        const val MAX_WALKED_GROUPS = 250
    }
}
