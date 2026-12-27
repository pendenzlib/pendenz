package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.cycle.CycleQuery
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleStatusTransitionUtils
import io.github.pendenzlib.cycle.FinishedCycle
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.schema.CycleColumnMapping
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.TaskColumnMapping
import io.github.pendenzlib.store.CalledOffCycle
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.DueCycle
import io.github.pendenzlib.store.NewCycle
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.OperatorMoveUtils
import io.github.pendenzlib.store.StoreTransaction
import java.sql.ResultSet
import java.time.Instant

/** The [CycleStore] half of [JdbcTaskStore]: binds the [CycleSql] and reads cycle rows. */
@Suppress("TooManyFunctions") // one function per CycleStore operation, the interface dictates the count
internal class JdbcCycleStore<ID : Any>(
    private val sql: CycleSql,
    private val idType: IdType<ID>,
    private val task: TaskColumnMapping,
    private val cycle: CycleColumnMapping,
) : CycleStore<ID> {
    override fun insertCycle(
        transaction: StoreTransaction,
        cycle: NewCycle<ID>,
    ): ID {
        val id = cycle.id ?: idType.generate()
        val statement = if (id == null) sql.insertCycle else sql.insertCycleWithId
        return transaction.jdbc.runQuery(statement, { bind ->
            if (id != null) bind.setId(id)
            bind.setString(cycle.type)
            bind.setString(cycle.status.name)
            bind.setString(cycle.description)
            bind.setInstant(cycle.createdAt)
            bind.setString(cycle.createdBy)
            bind.setInstant(cycle.startsAt)
            bind.setIdOrNull(cycle.predecessorId)
            bind.setString(cycle.awaitedPredecessorEnd?.name)
            bind.setInstant(cycle.startedAt)
            bind.setBoolean(cycle.paused)
        }) { resultSet ->
            check(resultSet.next()) { "INSERT ... RETURNING produced no row" }
            resultSet.readId()
        }
    }

    override fun insertTasksFromQuery(
        transaction: StoreTransaction,
        querySql: String,
        columns: List<PayloadColumn>,
        lane: String,
        taskTemplate: NewTask<ID>,
        resourceSql: String?,
    ): Int =
        transaction.jdbc.update(sql.insertTasksFromQuery(querySql, columns, resourceSql)) { bind ->
            bind.setString(taskTemplate.type)
            bind.setString(taskTemplate.status.name)
            bind.setInstant(taskTemplate.runAt)
            bind.setInstant(taskTemplate.createdAt)
            bind.setString(taskTemplate.createdBy)
            bind.setInt(taskTemplate.payloadVersion)
            bind.setString(lane)
            bind.setInt(taskTemplate.priority)
            if (resourceSql == null) bind.setString(taskTemplate.resource)
            bind.setString(taskTemplate.correlationId)
            bind.setIdOrNull(taskTemplate.parentId)
            bind.setString(taskTemplate.statusReason)
        }

    override fun findCycle(
        transaction: StoreTransaction,
        id: ID,
    ): CycleRecord<ID>? =
        transaction.jdbc.runQuery(
            sql.findCycle,
            { bind -> bind.setId(id) },
        ) { resultSet -> if (resultSet.next()) resultSet.readCycle() else null }

    override fun searchCycles(
        transaction: StoreTransaction,
        query: CycleQuery,
    ): List<CycleRecord<ID>> {
        val connection = transaction.jdbc
        return connection.runQuery(sql.searchCycles(query), { bind ->
            if (query.types.isNotEmpty()) bind.setStringArray(connection, query.types.toList())
            if (query.statuses.isNotEmpty()) bind.setStringArray(connection, query.statuses.map { it.name })
            query.createdBy?.let { bind.setString(it) }
            query.cursor?.let {
                bind.setInstant(it.createdAt)
                bind.setId(it.id)
            }
            bind.setInt(query.limit)
        }) { resultSet -> generateSequence { if (resultSet.next()) resultSet.readCycle() else null }.toList() }
    }

    override fun findNewestCycle(
        transaction: StoreTransaction,
        type: String,
        createdBy: String,
    ): CycleRecord<ID>? {
        val statement =
            sql.findNewestCycle
                ?: throw UnsupportedOperationException("the dialect has no statement for recurring cycles")
        return transaction.jdbc.runQuery(statement, { bind ->
            bind.setString(type)
            bind.setString(createdBy)
        }) { resultSet -> if (resultSet.next()) resultSet.readCycle() else null }
    }

    override fun findLatestCycleEnd(
        transaction: StoreTransaction,
        type: String,
        createdBy: String,
    ): Instant? {
        val statement =
            sql.findLatestCycleEnd
                ?: throw UnsupportedOperationException("the dialect has no statement for recurring cycles")
        return transaction.jdbc.runQuery(statement, { bind ->
            bind.setString(type)
            bind.setString(createdBy)
        }) { resultSet -> if (resultSet.next()) resultSet.getInstant(CycleSql.LATEST_END_ALIAS) else null }
    }

    override fun lockPredecessor(
        transaction: StoreTransaction,
        id: ID,
    ): CycleRecord<ID>? =
        transaction.jdbc.runQuery(
            sql.lockPredecessor,
            { bind -> bind.setId(id) },
        ) { resultSet -> if (resultSet.next()) resultSet.readCycle() else null }

    override fun lockCycle(
        transaction: StoreTransaction,
        lane: String,
    ): CycleRecord<ID>? {
        val id = parseCycleId(lane) ?: return null
        return transaction.jdbc.runQuery(
            sql.lockCycle,
            { bind -> bind.setId(id) },
        ) { resultSet -> if (resultSet.next()) resultSet.readCycle() else null }
    }

    /** The id in a cycle's lane; null for another lane, and for text after the prefix that is no id. */
    private fun parseCycleId(lane: String): ID? =
        if (!CycleLaneCodec.isCycleLane(lane)) {
            null
        } else {
            try {
                idType.parse(lane.removePrefix(CycleLaneCodec.LANE_PREFIX))
            } catch (_: IllegalArgumentException) {
                null
            }
        }

    override fun updateCycleStatus(
        transaction: StoreTransaction,
        id: ID,
        fromStatuses: Collection<CycleStatus>,
        toStatus: CycleStatus,
        now: Instant,
    ): CycleStatus? {
        val connection = transaction.jdbc
        return connection.runQuery(sql.updateCycleStatus, { bind ->
            bind.setString(toStatus.name)
            bind.setInstant(now.takeIf { toStatus.isFinal })
            bind.setId(id)
            bind.setStringArray(connection, fromStatuses.map { it.name })
        }) { resultSet ->
            if (resultSet.next()) {
                CycleStatus.valueOf(
                    resultSet.getString(CycleSql.MOVED_FROM_ALIAS),
                )
            } else {
                null
            }
        }
    }

    override fun readDueCycles(
        transaction: StoreTransaction,
        types: Collection<String>,
        now: Instant,
    ): List<DueCycle<ID>> {
        if (types.isEmpty()) return emptyList()
        val connection = transaction.jdbc
        return connection.runQuery(sql.readDueCycles, { bind ->
            bind.setStringArray(connection, types)
            bind.setInstant(now)
        }) { resultSet ->
            buildList {
                while (resultSet.next()) add(DueCycle(resultSet.readId(), resultSet.getString(cycle.type)))
            }
        }
    }

    override fun lockDueCycle(
        transaction: StoreTransaction,
        id: ID,
        now: Instant,
    ): CycleRecord<ID>? =
        transaction.jdbc.runQuery(sql.lockDueCycle, { bind ->
            bind.setId(id)
            bind.setInstant(now)
        }) { resultSet -> if (resultSet.next()) resultSet.readCycle() else null }

    override fun startPlannedCycle(
        transaction: StoreTransaction,
        id: ID,
        now: Instant,
    ): Boolean =
        transaction.jdbc.update(sql.startPlannedCycle) { bind ->
            bind.setInstant(now)
            bind.setId(id)
        } == 1

    override fun updatePausedMark(
        transaction: StoreTransaction,
        id: ID,
        paused: Boolean,
    ): Boolean =
        transaction.jdbc.update(sql.updatePausedMark) { bind ->
            bind.setBoolean(paused)
            bind.setId(id)
            bind.setBoolean(paused)
        } == 1

    override fun replanCycle(
        transaction: StoreTransaction,
        id: ID,
        startsAt: Instant?,
        predecessorId: ID?,
        awaitedPredecessorEnd: AwaitedPredecessorEnd?,
    ): Boolean =
        transaction.jdbc.update(sql.replanCycle) { bind ->
            bind.setInstant(startsAt)
            bind.setIdOrNull(predecessorId)
            bind.setString(awaitedPredecessorEnd?.name)
            bind.setId(id)
        } == 1

    override fun holdLane(
        transaction: StoreTransaction,
        lane: String,
        reason: String,
        now: Instant,
    ): Int {
        val connection = transaction.jdbc
        return connection.update(sql.holdLane) { bind ->
            bind.setInstant(now)
            bind.setString(reason)
            bind.setString(lane)
            bind.setStringArray(connection, OperatorMoveUtils.pausableStatuses.map { it.name })
        }
    }

    override fun resumeLaneAfterPause(
        transaction: StoreTransaction,
        lane: String,
        reason: String,
        now: Instant,
    ): Int =
        transaction.jdbc.update(sql.resumeLaneAfterPause) { bind ->
            bind.setInstant(now)
            bind.setString(reason)
            bind.setString(lane)
        }

    override fun cancelLane(
        transaction: StoreTransaction,
        lane: String,
        now: Instant,
    ): Int {
        val connection = transaction.jdbc
        return connection.update(sql.cancelLane) { bind ->
            bind.setInstant(now)
            bind.setString(null)
            bind.setString(lane)
            bind.setStringArray(connection, OperatorMoveUtils.cancellableStatuses.map { it.name })
        }
    }

    override fun countTasksByStatus(
        transaction: StoreTransaction,
        lane: String,
    ): Map<TaskStatus, Int> =
        transaction.jdbc.runQuery(sql.countTasksByStatus, { bind -> bind.setString(lane) }) { resultSet ->
            buildMap {
                while (resultSet.next()) {
                    put(
                        TaskStatus.valueOf(resultSet.getString(task.status)),
                        resultSet.getInt("count"),
                    )
                }
            }
        }

    override fun finishCycles(
        transaction: StoreTransaction,
        now: Instant,
    ): List<FinishedCycle<ID>> {
        val connection = transaction.jdbc
        val finishable = CycleStatusTransitionUtils.getSourcesOf(CycleStatus.FINISHED).map { it.name }
        val unfinished = OperatorMoveUtils.unfinishedStatuses.map { it.name }
        val locked =
            connection.runQuery(sql.lockFinishableCycles, { bind ->
                bind.setStringArray(connection, finishable)
                bind.setStringArray(connection, unfinished)
            }) { resultSet -> buildList<Any> { while (resultSet.next()) add(resultSet.readId()) } }
        if (locked.isEmpty()) return emptyList()
        val changed =
            connection.update(sql.finishCycles) { bind ->
                bind.setString(CycleStatus.FINISHED.name)
                bind.setInstant(now)
                bind.setIdArray(connection, idType.sqlType, locked)
                bind.setStringArray(connection, unfinished)
            }
        if (changed == 0) return emptyList()
        // FINISHED is no status the first statement locks: a locked cycle that is FINISHED now was finished
        // by this transaction (ADR 0068)
        return connection.runQuery(sql.finishedCycles, { bind ->
            bind.setString(TaskStatus.FAILED.name)
            bind.setIdArray(connection, idType.sqlType, locked)
            bind.setString(CycleStatus.FINISHED.name)
        }) { resultSet ->
            buildList {
                while (resultSet.next()) {
                    add(
                        FinishedCycle(
                            resultSet.readId(),
                            resultSet.getString(cycle.type),
                            now,
                            resultSet.getInt(CycleSql.FAILED_COUNT_ALIAS),
                        ),
                    )
                }
            }
        }
    }

    override fun deleteFinishedCycles(
        transaction: StoreTransaction,
        type: String,
        finishedBefore: Instant,
        limit: Int,
    ): Int {
        val connection = transaction.jdbc
        val locked =
            connection.runQuery(sql.lockExpiredCycles, { bind ->
                bind.setString(type)
                bind.setString(CycleStatus.FINISHED.name)
                bind.setString(CycleStatus.CANCELLED.name)
                bind.setInstant(finishedBefore)
                bind.setInt(limit)
            }) { resultSet -> buildList<Any> { while (resultSet.next()) add(resultSet.readId()) } }
        if (locked.isEmpty()) return 0
        return connection.update(sql.deleteFinishedCycles) { bind ->
            bind.setIdArray(connection, idType.sqlType, locked)
        }
    }

    override fun callOffSuccessors(
        transaction: StoreTransaction,
        creatorPrefix: String,
        now: Instant,
    ): List<CalledOffCycle<ID>> =
        transaction.jdbc.runQuery(sql.callOffSuccessors, { bind ->
            bind.setString(CycleStatus.CANCELLED.name)
            bind.setInstant(now)
            bind.setString(creatorPrefix)
        }) { resultSet ->
            buildList {
                while (resultSet.next()) {
                    add(
                        CalledOffCycle(
                            resultSet.readId(),
                            resultSet.getString(cycle.type),
                            resultSet.getString(cycle.createdBy),
                        ),
                    )
                }
            }
        }

    private fun ResultSet.readCycle(): CycleRecord<ID> =
        CycleRecord(
            id = readId(),
            type = getString(cycle.type),
            status = CycleStatus.valueOf(getString(cycle.status)),
            description = getString(cycle.description),
            createdAt = getInstant(cycle.createdAt)!!,
            createdBy = getString(cycle.createdBy),
            finishedAt = getInstant(cycle.finishedAt),
            version = getLong(cycle.version),
            startsAt = getInstant(cycle.startsAt),
            predecessorId = getObject(cycle.predecessorId, idType.javaType),
            awaitedPredecessorEnd = getString(cycle.awaitedPredecessorEnd)?.let { parseAwaitedPredecessorEnd(it) },
            startedAt = getInstant(cycle.startedAt),
            // NULL, in a table whose column allows it, reads as false (ADR 0064)
            paused = getBoolean(cycle.paused),
        )

    /**
     * The column has no CHECK and a row may be written with SQL. A value that is no [AwaitedPredecessorEnd] reads
     * as FINISHED, which is how the statement that finds the due cycles treats it; the row stays readable,
     * so the cycle can be replanned or cancelled (ADR 0057).
     */
    private fun parseAwaitedPredecessorEnd(stored: String): AwaitedPredecessorEnd =
        AwaitedPredecessorEnd.entries.firstOrNull { it.name == stored } ?: AwaitedPredecessorEnd.FINISHED

    private fun ResultSet.readId(): ID = getObject(cycle.id, idType.javaType)
}
