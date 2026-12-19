package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.cycle.CycleLane
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleStatusTransitions
import io.github.pendenzlib.cycle.FinishedCycle
import io.github.pendenzlib.cycle.PredecessorEnd
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.schema.CycleColumnMapping
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.TaskColumnMapping
import io.github.pendenzlib.store.CalledOffCycle
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.DueCycle
import io.github.pendenzlib.store.NewCycle
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.OperatorMoves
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
        tx: StoreTransaction,
        cycle: NewCycle<ID>,
    ): ID {
        val id = cycle.id ?: idType.generate()
        val statement = if (id == null) sql.insertCycle else sql.insertCycleWithId
        return tx.jdbc.query(statement, { bind ->
            if (id != null) bind.id(id)
            bind.string(cycle.type)
            bind.string(cycle.status.name)
            bind.string(cycle.description)
            bind.instant(cycle.createdAt)
            bind.string(cycle.createdBy)
            bind.instant(cycle.startsAt)
            bind.idOrNull(cycle.startsAfter)
            bind.string(cycle.startsAfterEnd?.name)
            bind.instant(cycle.startedAt)
            bind.boolean(cycle.paused)
        }) { rs ->
            check(rs.next()) { "INSERT ... RETURNING produced no row" }
            rs.id()
        }
    }

    override fun insertTasksFromQuery(
        tx: StoreTransaction,
        query: String,
        columns: List<PayloadColumn>,
        lane: String,
        fixed: NewTask<ID>,
        resourceSql: String?,
    ): Int =
        tx.jdbc.update(sql.insertTasksFromQuery(query, columns, resourceSql)) { bind ->
            bind.string(fixed.type)
            bind.string(fixed.status.name)
            bind.instant(fixed.runAt)
            bind.instant(fixed.createdAt)
            bind.string(fixed.createdBy)
            bind.int(fixed.payloadVersion)
            bind.string(lane)
            bind.int(fixed.priority)
            if (resourceSql == null) bind.string(fixed.resource)
            bind.string(fixed.correlationId)
            bind.idOrNull(fixed.parentId)
            bind.string(fixed.statusReason)
        }

    override fun findCycle(
        tx: StoreTransaction,
        id: ID,
    ): CycleRecord<ID>? =
        tx.jdbc.query(sql.findCycle, { bind -> bind.id(id) }) { rs -> if (rs.next()) rs.cycle() else null }

    override fun newestCycle(
        tx: StoreTransaction,
        type: String,
        createdBy: String,
    ): CycleRecord<ID>? {
        val statement =
            sql.newestCycle ?: throw UnsupportedOperationException("the dialect has no statement for recurring cycles")
        return tx.jdbc.query(statement, { bind ->
            bind.string(type)
            bind.string(createdBy)
        }) { rs -> if (rs.next()) rs.cycle() else null }
    }

    override fun latestCycleEnd(
        tx: StoreTransaction,
        type: String,
        createdBy: String,
    ): Instant? {
        val statement =
            sql.latestCycleEnd
                ?: throw UnsupportedOperationException("the dialect has no statement for recurring cycles")
        return tx.jdbc.query(statement, { bind ->
            bind.string(type)
            bind.string(createdBy)
        }) { rs -> if (rs.next()) rs.instant(CycleSql.LATEST_END) else null }
    }

    override fun lockPredecessor(
        tx: StoreTransaction,
        id: ID,
    ): CycleRecord<ID>? =
        tx.jdbc.query(sql.lockPredecessor, { bind -> bind.id(id) }) { rs -> if (rs.next()) rs.cycle() else null }

    override fun lockCycle(
        tx: StoreTransaction,
        lane: String,
    ): CycleRecord<ID>? {
        val id = cycleIdOf(lane) ?: return null
        return tx.jdbc.query(sql.lockCycle, { bind -> bind.id(id) }) { rs -> if (rs.next()) rs.cycle() else null }
    }

    /** The id in a cycle's lane; null for another lane, and for text after the prefix that is no id. */
    private fun cycleIdOf(lane: String): ID? =
        if (!CycleLane.isCycleLane(lane)) {
            null
        } else {
            try {
                idType.parse(lane.removePrefix(CycleLane.PREFIX))
            } catch (_: IllegalArgumentException) {
                null
            }
        }

    override fun updateCycleStatus(
        tx: StoreTransaction,
        id: ID,
        from: Collection<CycleStatus>,
        to: CycleStatus,
        now: Instant,
    ): CycleStatus? {
        val connection = tx.jdbc
        return connection.query(sql.updateCycleStatus, { bind ->
            bind.string(to.name)
            bind.instant(now.takeIf { to.isFinal })
            bind.id(id)
            bind.stringArray(connection, from.map { it.name })
        }) { rs -> if (rs.next()) CycleStatus.valueOf(rs.getString(CycleSql.MOVED_FROM)) else null }
    }

    override fun dueCycles(
        tx: StoreTransaction,
        types: Collection<String>,
        now: Instant,
    ): List<DueCycle<ID>> {
        if (types.isEmpty()) return emptyList()
        val connection = tx.jdbc
        return connection.query(sql.dueCycles, { bind ->
            bind.stringArray(connection, types)
            bind.instant(now)
        }) { rs -> buildList { while (rs.next()) add(DueCycle(rs.id(), rs.getString(cycle.type))) } }
    }

    override fun lockDueCycle(
        tx: StoreTransaction,
        id: ID,
        now: Instant,
    ): CycleRecord<ID>? =
        tx.jdbc.query(sql.lockDueCycle, { bind ->
            bind.id(id)
            bind.instant(now)
        }) { rs -> if (rs.next()) rs.cycle() else null }

    override fun startPlannedCycle(
        tx: StoreTransaction,
        id: ID,
        now: Instant,
    ): Boolean =
        tx.jdbc.update(sql.startPlannedCycle) { bind ->
            bind.instant(now)
            bind.id(id)
        } == 1

    override fun pausePlannedCycle(
        tx: StoreTransaction,
        id: ID,
        paused: Boolean,
    ): Boolean =
        tx.jdbc.update(sql.pausePlannedCycle) { bind ->
            bind.boolean(paused)
            bind.id(id)
            bind.boolean(paused)
        } == 1

    override fun replanCycle(
        tx: StoreTransaction,
        id: ID,
        startsAt: Instant?,
        startsAfter: ID?,
        startsAfterEnd: PredecessorEnd?,
    ): Boolean =
        tx.jdbc.update(sql.replanCycle) { bind ->
            bind.instant(startsAt)
            bind.idOrNull(startsAfter)
            bind.string(startsAfterEnd?.name)
            bind.id(id)
        } == 1

    override fun holdLane(
        tx: StoreTransaction,
        lane: String,
        reason: String,
        now: Instant,
    ): Int {
        val connection = tx.jdbc
        return connection.update(sql.holdLane) { bind ->
            bind.instant(now)
            bind.string(reason)
            bind.string(lane)
            bind.stringArray(connection, OperatorMoves.pausable.map { it.name })
        }
    }

    override fun releaseLane(
        tx: StoreTransaction,
        lane: String,
        reason: String,
        now: Instant,
    ): Int =
        tx.jdbc.update(sql.releaseLane) { bind ->
            bind.instant(now)
            bind.string(reason)
            bind.string(lane)
        }

    override fun cancelLane(
        tx: StoreTransaction,
        lane: String,
        now: Instant,
    ): Int {
        val connection = tx.jdbc
        return connection.update(sql.cancelLane) { bind ->
            bind.instant(now)
            bind.string(null)
            bind.string(lane)
            bind.stringArray(connection, OperatorMoves.cancellable.map { it.name })
        }
    }

    override fun countLane(
        tx: StoreTransaction,
        lane: String,
    ): Map<TaskStatus, Int> =
        tx.jdbc.query(sql.countLane, { bind -> bind.string(lane) }) { rs ->
            buildMap {
                while (rs.next()) put(TaskStatus.valueOf(rs.getString(task.status)), rs.getInt("count"))
            }
        }

    override fun finishCycles(
        tx: StoreTransaction,
        now: Instant,
    ): List<FinishedCycle<ID>> {
        val connection = tx.jdbc
        val finishable = CycleStatusTransitions.sourcesOf(CycleStatus.FINISHED).map { it.name }
        val unfinished = OperatorMoves.unfinished.map { it.name }
        val locked =
            connection.query(sql.lockFinishableCycles, { bind ->
                bind.stringArray(connection, finishable)
                bind.stringArray(connection, unfinished)
            }) { rs -> buildList<Any> { while (rs.next()) add(rs.id()) } }
        if (locked.isEmpty()) return emptyList()
        val changed =
            connection.update(sql.finishCycles) { bind ->
                bind.string(CycleStatus.FINISHED.name)
                bind.instant(now)
                bind.idArray(connection, idType.sqlType, locked)
                bind.stringArray(connection, unfinished)
            }
        if (changed == 0) return emptyList()
        // FINISHED is no status the first statement locks: a locked cycle that is FINISHED now was finished
        // by this transaction (ADR 0068)
        return connection.query(sql.finishedCycles, { bind ->
            bind.string(TaskStatus.FAILED.name)
            bind.idArray(connection, idType.sqlType, locked)
            bind.string(CycleStatus.FINISHED.name)
        }) { rs ->
            buildList {
                while (rs.next()) {
                    add(FinishedCycle(rs.id(), rs.getString(cycle.type), now, rs.getInt(CycleSql.FAILED)))
                }
            }
        }
    }

    override fun deleteFinishedCycles(
        tx: StoreTransaction,
        type: String,
        finishedBefore: Instant,
        limit: Int,
    ): Int {
        val connection = tx.jdbc
        val locked =
            connection.query(sql.lockExpiredCycles, { bind ->
                bind.string(type)
                bind.string(CycleStatus.FINISHED.name)
                bind.string(CycleStatus.CANCELLED.name)
                bind.instant(finishedBefore)
                bind.int(limit)
            }) { rs -> buildList<Any> { while (rs.next()) add(rs.id()) } }
        if (locked.isEmpty()) return 0
        return connection.update(sql.deleteFinishedCycles) { bind ->
            bind.idArray(connection, idType.sqlType, locked)
        }
    }

    override fun callOffSuccessors(
        tx: StoreTransaction,
        creatorPrefix: String,
        now: Instant,
    ): List<CalledOffCycle<ID>> =
        tx.jdbc.query(sql.callOffSuccessors, { bind ->
            bind.string(CycleStatus.CANCELLED.name)
            bind.instant(now)
            bind.string(creatorPrefix)
        }) { rs ->
            buildList {
                while (rs.next()) add(CalledOffCycle(rs.id(), rs.getString(cycle.type), rs.getString(cycle.createdBy)))
            }
        }

    private fun ResultSet.cycle(): CycleRecord<ID> =
        CycleRecord(
            id = id(),
            type = getString(cycle.type),
            status = CycleStatus.valueOf(getString(cycle.status)),
            description = getString(cycle.description),
            createdAt = instant(cycle.createdAt)!!,
            createdBy = getString(cycle.createdBy),
            finishedAt = instant(cycle.finishedAt),
            version = getLong(cycle.version),
            startsAt = instant(cycle.startsAt),
            startsAfter = getObject(cycle.startsAfter, idType.javaType),
            startsAfterEnd = getString(cycle.startsAfterEnd)?.let { predecessorEnd(it) },
            startedAt = instant(cycle.startedAt),
            // NULL, in a table whose column allows it, reads as false (ADR 0064)
            paused = getBoolean(cycle.paused),
        )

    /**
     * The column has no CHECK and a row may be written with SQL. A value that is no [PredecessorEnd] reads
     * as FINISHED, which is how the statement that finds the due cycles treats it; the row stays readable,
     * so the cycle can be replanned or cancelled (ADR 0057).
     */
    private fun predecessorEnd(stored: String): PredecessorEnd =
        PredecessorEnd.entries.firstOrNull { it.name == stored } ?: PredecessorEnd.FINISHED

    private fun ResultSet.id(): ID = getObject(cycle.id, idType.javaType)
}
