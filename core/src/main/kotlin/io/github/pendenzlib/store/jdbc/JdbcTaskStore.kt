package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.Backlog
import io.github.pendenzlib.FINISHED_STATUSES
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskRecord
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.ExecutionTimeoutTable
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskColumnMapping
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.schema.requireApartFromQueueColumns
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.ClaimTerms
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.CycleRecurrenceStore
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.ExecutionTimeoutStore
import io.github.pendenzlib.store.ExpiredLock
import io.github.pendenzlib.store.InsertedTask
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.Outcome
import io.github.pendenzlib.store.ResourceBlockStore
import io.github.pendenzlib.store.ResourceFilter
import io.github.pendenzlib.store.ResourceLimitStore
import io.github.pendenzlib.store.ResourceRateStore
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime

/**
 * [TaskStore] over plain JDBC. The SQL comes from the [SqlDialect], the
 * column names from the [TaskTable] mapping; this class binds parameters
 * and reads rows.
 *
 * @param table the mapping onto the application's table.
 * @param connections where transactions of its own come from.
 * @param payloadColumns the payload columns of every task type that uses the table: the union of their
 *   `payload.columns`, a column shared by two types listed once.
 * @param dialect the database's SQL; PostgreSQL by default.
 * @param cycleTable the cycle table mapping, or null when the application does not use cycles (ADR 0016).
 * @param limitTable the resource limit table mapping, or null when limits are not enabled (ADR 0017).
 * @param blockTable the resource block table mapping, or null when blocks are not enabled (ADR 0035).
 * @param rateTable the resource rate table mapping, or null when rates are not enabled (ADR 0040); needs
 *   [limitTable], whose claim lock and filter the rates use.
 * @param startTable the start table mapping of the rates; the default table when [rateTable] is given alone.
 * @param timeoutTable the execution timeout table mapping, or null when execution timeouts are not enabled
 *   (ADR 0060).
 * @param recurrenceTable the recurrence table mapping of the cycles, or null when recurring cycles are not
 *   enabled (ADR 0059); needs [cycleTable].
 * @throws IllegalArgumentException when a payload column has the name of a column of the queue.
 */
@Suppress("TooManyFunctions", "LongParameterList") // one function per store operation, one parameter per table
public class JdbcTaskStore<ID : Any>
    @JvmOverloads
    constructor(
        table: TaskTable<ID>,
        private val connections: ConnectionProvider,
        private val payloadColumns: List<PayloadColumn>,
        dialect: SqlDialect = PostgresDialect,
        cycleTable: CycleTable<ID>? = null,
        limitTable: ResourceLimitTable? = null,
        blockTable: ResourceBlockTable? = null,
        rateTable: ResourceRateTable? = null,
        startTable: ResourceStartTable? = null,
        recurrenceTable: CycleRecurrenceTable? = null,
        timeoutTable: ExecutionTimeoutTable? = null,
    ) : TaskStore<ID> {
        private val sql: TaskSql = dialect.statements(table, payloadColumns, limitTable, blockTable)
        private val idType: IdType<ID> = table.idType
        private val names: TaskColumnMapping = table.columnMapping
        private val inserts = JdbcTaskInserts(sql, payloadColumns, idType, names)
        private val databaseTimeSql: String? = dialect.databaseTime

        init {
            requireApartFromQueueColumns(table, payloadColumns)
            require(rateTable == null || limitTable != null) {
                "rate limits use the claim lock of the resource limits; give a limitTable with the rateTable"
            }
            require(startTable == null || rateTable != null) {
                "a startTable belongs to a rateTable; give a rateTable with the startTable"
            }
            require(recurrenceTable == null || cycleTable != null) {
                "recurring cycles need cycles; give a cycleTable with the recurrenceTable"
            }
        }

        override val resourceLimits: ResourceLimitStore? =
            limitTable?.let {
                JdbcResourceLimitStore(dialect.resourceLimitStatements(table, it), it.columnMapping)
            }

        override val resourceRates: ResourceRateStore? =
            rateTable?.let {
                val starts = startTable ?: ResourceStartTable()
                JdbcResourceRateStore(
                    dialect.resourceRateStatements(it, starts),
                    it.columnMapping,
                    starts.columnMapping,
                )
            }

        override val resourceBlocks: ResourceBlockStore? =
            blockTable?.let { JdbcResourceBlockStore(dialect.resourceBlockStatements(it), it.columnMapping) }

        /** Whether the claim statements carry the resource filter: with limits or blocks (ADR 0029, ADR 0035). */
        private val filtersResources = limitTable != null || blockTable != null

        override val cycles: CycleStore<ID>? =
            cycleTable?.let {
                JdbcCycleStore(dialect.cycleStatements(table, it), idType, table.columnMapping, it.columnMapping)
            }

        override val executionTimeouts: ExecutionTimeoutStore? =
            timeoutTable?.let { JdbcExecutionTimeoutStore(dialect.executionTimeoutStatements(it), it.columnMapping) }

        override val cycleRecurrences: CycleRecurrenceStore? =
            recurrenceTable?.let {
                val statements = dialect.cycleRecurrenceStatements(it, checkNotNull(cycleTable))
                JdbcCycleRecurrenceStore(statements, it.columnMapping)
            }

        override suspend fun <T> transaction(block: (StoreTransaction) -> T): T =
            connections.inTransaction { block(JdbcTransaction(it)) }

        override suspend fun <T> readTransaction(block: (StoreTransaction) -> T): T =
            connections.inReadTransaction { block(JdbcTransaction(it)) }

        override fun afterCommit(action: () -> Unit): Unit = connections.afterCommit(action)

        override fun adopt(connection: Connection): StoreTransaction = JdbcTransaction(connection)

        override fun databaseTime(tx: StoreTransaction): Instant? =
            databaseTimeSql?.let { statement ->
                tx.jdbc.query(statement, {}) { rows ->
                    check(rows.next()) { "the statement for the database's time returned no row" }
                    rows.getObject(1, OffsetDateTime::class.java)?.toInstant()
                }
            }

        override fun insert(
            tx: StoreTransaction,
            task: NewTask<ID>,
        ): InsertedTask<ID> = inserts.insert(tx, task)

        override fun insertAll(
            tx: StoreTransaction,
            tasks: List<NewTask<ID>>,
        ): List<InsertedTask<ID>> = inserts.insertAll(tx, tasks)

        override fun dueIds(
            tx: StoreTransaction,
            now: Instant,
            limit: Int,
            except: Collection<ID>,
        ): List<ID> {
            if (limit <= 0) return emptyList()
            val connection = tx.jdbc
            return connection.query(sql.dueIds, { bind ->
                bind.string(TaskStatus.SCHEDULED.name)
                bind.instant(now)
                bind.idArray(connection, idType.sqlType, except)
                bind.int(limit)
            }) { rs -> buildList { while (rs.next()) add(rs.id()) } }
        }

        override fun promote(
            tx: StoreTransaction,
            ids: Collection<ID>,
            now: Instant,
        ): Int {
            if (ids.isEmpty()) return 0
            val connection = tx.jdbc
            return connection.update(sql.promote) { bind ->
                bind.string(TaskStatus.PENDING.name)
                bind.idArray(connection, idType.sqlType, ids)
                bind.string(TaskStatus.SCHEDULED.name)
                bind.instant(now)
            }
        }

        override fun expiredLocks(
            tx: StoreTransaction,
            types: Collection<String>,
            now: Instant,
            limit: Int,
            except: Collection<ID>,
        ): List<ExpiredLock<ID>> {
            if (types.isEmpty() || limit <= 0) return emptyList()
            val connection = tx.jdbc
            return connection.query(sql.expiredLocks, { bind ->
                bind.string(TaskStatus.RUNNING.name)
                bind.instant(now)
                bind.stringArray(connection, types)
                bind.idArray(connection, idType.sqlType, except)
                bind.int(limit)
            }) { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            ExpiredLock(
                                rs.claimedTask(now),
                                rs.getString(names.lockedBy),
                                rs.instant(names.lockedUntil)!!,
                            ),
                        )
                    }
                }
            }
        }

        override fun claim(
            tx: StoreTransaction,
            types: Collection<String>,
            limit: Int,
            terms: ClaimTerms,
        ): List<ClaimedTask<ID>> {
            if (types.isEmpty() || limit <= 0) return emptyList()
            val connection = tx.jdbc
            return connection.query(sql.claim, { bind ->
                bind.string(TaskStatus.PENDING.name)
                bind.instant(terms.now)
                bind.stringArray(connection, types)
                bind.resourceFilter(connection, terms.resources)
                bind.int(limit)
                bind.claimFor(terms)
            }) { rs -> rs.claimedTasks(terms.now) }
        }

        override fun dueGroups(
            tx: StoreTransaction,
            types: Collection<String>,
            terms: ClaimTerms,
        ): List<ClaimGroup> {
            if (types.isEmpty()) return emptyList()
            val connection = tx.jdbc
            return connection.query(sql.dueGroups, { bind ->
                bind.string(TaskStatus.PENDING.name)
                bind.instant(terms.now)
                bind.stringArray(connection, types)
                bind.resourceFilter(connection, terms.resources)
            }) { rs ->
                buildList {
                    while (rs.next()) {
                        add(ClaimGroup(rs.getInt(names.priority), rs.getString(names.type), rs.getString(names.lane)))
                    }
                }
            }
        }

        override fun claimFromGroup(
            tx: StoreTransaction,
            group: ClaimGroup,
            limit: Int,
            terms: ClaimTerms,
        ): List<ClaimedTask<ID>> {
            if (limit <= 0) return emptyList()
            val connection = tx.jdbc
            val lane = group.lane
            return connection.query(if (lane == null) sql.claimWithoutLane else sql.claimFromLane, { bind ->
                bind.string(TaskStatus.PENDING.name)
                bind.instant(terms.now)
                bind.string(group.type)
                if (lane != null) bind.string(lane)
                bind.int(group.priority)
                bind.resourceFilter(connection, terms.resources)
                bind.int(limit)
                bind.claimFor(terms)
            }) { rs -> rs.claimedTasks(terms.now) }
        }

        override fun runningPerResource(
            tx: StoreTransaction,
            now: Instant,
        ): Map<String, Int> =
            tx.jdbc.query(sql.runningPerResource, { bind ->
                bind.string(TaskStatus.RUNNING.name)
                bind.string(TaskStatus.CANCELLED.name)
                bind.instant(now)
            }) { rs ->
                buildMap {
                    while (rs.next()) put(rs.getString(names.resource), rs.getInt(TaskSql.RUNNING_COUNT))
                }
            }

        /** The resource filter's four arrays, bound only where the statements carry the condition. */
        private fun Binder.resourceFilter(
            connection: Connection,
            filter: ResourceFilter,
        ) {
            if (!filtersResources) return
            stringArray(connection, filter.full)
            stringArray(connection, filter.pausedPatterns)
            stringArray(connection, filter.otherPatterns)
            stringArray(connection, filter.blockedPatterns)
        }

        private fun Binder.claimFor(terms: ClaimTerms) {
            string(TaskStatus.RUNNING.name)
            string(terms.workerId)
            instant(terms.lockedUntil)
        }

        private fun ResultSet.claimedTasks(claimedAt: Instant): List<ClaimedTask<ID>> =
            buildList {
                while (next()) add(claimedTask(claimedAt))
            }

        private fun ResultSet.claimedTask(claimedAt: Instant): ClaimedTask<ID> =
            ClaimedTask(
                id = id(),
                type = getString(names.type),
                payload = payload(payloadColumns),
                attempt = getInt(names.attempts),
                version = getLong(names.version),
                createdBy = getString(names.createdBy),
                payloadVersion = getInt(names.payloadVersion),
                lane = getString(names.lane),
                priority = getInt(names.priority),
                resource = getString(names.resource),
                parentId = idOrNull(names.parentId),
                correlationId = getString(names.correlationId),
                runAt = instant(names.runAt)!!,
                claimedAt = claimedAt,
                createdAt = instant(names.createdAt)!!,
            )

        override fun heartbeat(
            tx: StoreTransaction,
            id: ID,
            expectedVersion: Long,
            lockedUntil: Instant,
        ): Boolean {
            val updated =
                tx.jdbc.update(sql.heartbeat) { bind ->
                    bind.instant(lockedUntil)
                    bind.id(id)
                    bind.long(expectedVersion)
                    bind.string(TaskStatus.RUNNING.name)
                }
            return updated == 1
        }

        override fun holdCancelled(
            tx: StoreTransaction,
            id: ID,
            workerId: String,
            lockedUntil: Instant,
        ): Boolean =
            tx.jdbc.update(sql.holdCancelled) { bind ->
                bind.instant(lockedUntil)
                bind.id(id)
                bind.string(workerId)
                bind.string(TaskStatus.CANCELLED.name)
            } == 1

        override fun unlockCancelled(
            tx: StoreTransaction,
            id: ID,
            workerId: String,
        ): Boolean =
            tx.jdbc.update(sql.unlockCancelled) { bind ->
                bind.id(id)
                bind.string(workerId)
                bind.string(TaskStatus.CANCELLED.name)
            } == 1

        override fun unlockExpiredCancelled(
            tx: StoreTransaction,
            now: Instant,
        ): Int =
            tx.jdbc.update(sql.unlockExpiredCancelled) { bind ->
                bind.string(TaskStatus.CANCELLED.name)
                bind.instant(now)
            }

        override fun finish(
            tx: StoreTransaction,
            id: ID,
            expectedVersion: Long,
            outcome: Outcome,
            now: Instant,
        ): Boolean {
            if (outcome is Outcome.Deferred) return defer(tx, id, expectedVersion, outcome)
            // The error is what a failed attempt left; what somebody said about the outcome is the status
            // reason (ADR 0056)
            val (status, runAt, error) =
                when (outcome) {
                    is Outcome.Succeeded -> Triple(TaskStatus.SUCCEEDED, null, null)
                    is Outcome.Rejected -> Triple(TaskStatus.FAILED, null, null)
                    is Outcome.Retry -> Triple(TaskStatus.SCHEDULED, outcome.runAt, outcome.error)
                    is Outcome.Failed -> Triple(TaskStatus.FAILED, null, outcome.error)
                    is Outcome.HandedOver -> Triple(TaskStatus.ON_HOLD, null, null)
                    is Outcome.Deferred -> error("handled above")
                }
            val reason =
                when (outcome) {
                    is Outcome.Rejected -> outcome.reason
                    is Outcome.HandedOver -> outcome.reason
                    else -> null
                }
            // A refused result is a failure that keeps its result (ADR 0053)
            val result =
                when (outcome) {
                    is Outcome.Succeeded -> outcome.result
                    is Outcome.Rejected -> outcome.result
                    else -> null
                }
            val updated =
                tx.jdbc.update(sql.finish) { bind ->
                    bind.string(status.name)
                    bind.instant(runAt)
                    // A hand-over did not fail: the error of an earlier attempt stays
                    bind.boolean(outcome is Outcome.HandedOver)
                    bind.string(error)
                    bind.string(reason)
                    // A retry and a hand-over leave the task open, so it has no finish time
                    bind.instant(now.takeIf { status.isFinished })
                    bind.string(result)
                    bind.string(ProvenanceJson.encode(outcome.provenance))
                    bind.id(id)
                    bind.long(expectedVersion)
                    bind.string(TaskStatus.RUNNING.name)
                }
            return updated == 1
        }

        private fun defer(
            tx: StoreTransaction,
            id: ID,
            expectedVersion: Long,
            outcome: Outcome.Deferred,
        ): Boolean =
            tx.jdbc.update(sql.defer) { bind ->
                bind.string(TaskStatus.SCHEDULED.name)
                bind.instant(outcome.runAt)
                bind.string(outcome.reason)
                bind.string(ProvenanceJson.encode(outcome.provenance))
                bind.id(id)
                bind.long(expectedVersion)
                bind.string(TaskStatus.RUNNING.name)
            } == 1

        override fun release(
            tx: StoreTransaction,
            id: ID,
            expectedVersion: Long,
        ): Boolean {
            val updated =
                tx.jdbc.update(sql.release) { bind ->
                    bind.string(TaskStatus.PENDING.name)
                    bind.id(id)
                    bind.long(expectedVersion)
                    bind.string(TaskStatus.RUNNING.name)
                }
            return updated == 1
        }

        override fun lockSchedule(
            tx: StoreTransaction,
            name: String,
        ) {
            tx.jdbc.query(sql.lockSchedule, { bind -> bind.string(name) }) { rs -> rs.next() }
        }

        override fun find(
            tx: StoreTransaction,
            id: ID,
        ): TaskRecord<ID>? =
            tx.jdbc.query(sql.find, { bind -> bind.id(id) }) { rs -> if (rs.next()) rs.record() else null }

        override fun search(
            tx: StoreTransaction,
            query: TaskQuery,
        ): List<TaskRecord<ID>> {
            val connection = tx.jdbc
            return connection.query(sql.search(query), { bind ->
                query.createdBy?.let { bind.string(it) }
                if (query.types.isNotEmpty()) bind.stringArray(connection, query.types.toList())
                if (query.statuses.isNotEmpty()) bind.stringArray(connection, query.statuses.map { it.name })
                query.correlationId?.let { bind.string(it) }
                query.lane?.let { bind.string(it) }
                query.parentId?.let { bind.id(it) }
                query.olderThan?.let {
                    bind.instant(it.createdAt)
                    bind.id(it.id)
                }
                bind.int(query.limit)
            }) { rs -> generateSequence { if (rs.next()) rs.record() else null }.toList() }
        }

        override fun backlog(
            tx: StoreTransaction,
            now: Instant,
        ): List<Backlog> {
            val connection = tx.jdbc
            val rows =
                connection.query(sql.backlog, { bind ->
                    bind.instant(now)
                    bind.stringArray(connection, Backlog.STATUSES.map { it.name })
                }) { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                Backlog.Row(
                                    type = rs.getString(names.type),
                                    status = TaskStatus.valueOf(rs.getString(names.status)),
                                    count = rs.getLong(TaskSql.BACKLOG_COUNT),
                                    oldestDue = rs.instant(TaskSql.BACKLOG_OLDEST_DUE),
                                ),
                            )
                        }
                    }
                }
            return Backlog.of(rows)
        }

        private fun ResultSet.record(): TaskRecord<ID> =
            TaskRecord(
                id = id(),
                type = getString(names.type),
                status = TaskStatus.valueOf(getString(names.status)),
                payload = payload(payloadColumns),
                runAt = instant(names.runAt)!!,
                attempts = getInt(names.attempts),
                lastError = getString(names.lastError),
                statusReason = getString(names.statusReason),
                lockedBy = getString(names.lockedBy),
                lockedUntil = instant(names.lockedUntil),
                version = getLong(names.version),
                createdAt = instant(names.createdAt)!!,
                idempotencyKey = getString(names.idempotencyKey),
                createdBy = getString(names.createdBy),
                payloadVersion = getInt(names.payloadVersion),
                finishedAt = instant(names.finishedAt),
                lane = getString(names.lane),
                priority = getInt(names.priority),
                resource = getString(names.resource),
                resumedBy = getString(names.resumedBy),
                resumedAt = instant(names.resumedAt),
                parentId = idOrNull(names.parentId),
                correlationId = getString(names.correlationId),
                result = getString(names.result),
                provenance = ProvenanceJson.decode(getString(names.provenance)),
                preview = getString(names.preview),
            )

        override fun move(
            tx: StoreTransaction,
            id: ID,
            from: Collection<TaskStatus>,
            to: TaskStatus,
            reason: String?,
            now: Instant,
        ): TaskStatus? {
            val connection = tx.jdbc
            return connection.query(sql.move(to), { bind ->
                bind.instant(now)
                bind.string(reason)
                bind.id(id)
                bind.stringArray(connection, from.map { it.name })
            }) { rs -> if (rs.next()) TaskStatus.valueOf(rs.getString(TaskSql.MOVED_FROM)) else null }
        }

        override fun resume(
            tx: StoreTransaction,
            id: ID,
            actor: String,
            now: Instant,
        ): Boolean =
            tx.jdbc.update(sql.resume) { bind ->
                bind.string(actor)
                bind.instant(now)
                bind.string(null)
                bind.id(id)
            } == 1

        override fun resumeLane(
            tx: StoreTransaction,
            lane: String,
            reason: String,
            actor: String,
            now: Instant,
        ): Int =
            tx.jdbc.update(sql.resumeLane) { bind ->
                bind.string(actor)
                bind.instant(now)
                bind.string(reason)
                bind.string(lane)
            }

        override fun deleteFinished(
            tx: StoreTransaction,
            type: String,
            finishedBefore: Instant,
            limit: Int,
        ): Int = deleteFinished(tx, type, FINISHED_STATUSES, finishedBefore, limit)

        override fun deleteFinished(
            tx: StoreTransaction,
            type: String,
            statuses: Set<TaskStatus>,
            finishedBefore: Instant,
            limit: Int,
        ): Int =
            tx.jdbc.update(sql.deleteFinished) { bind ->
                bind.expired(tx.jdbc, type, statuses, finishedBefore, limit)
            }

        override fun archiveFinished(
            tx: StoreTransaction,
            type: String,
            finishedBefore: Instant,
            limit: Int,
            archiveTable: String,
        ): Int = archiveFinished(tx, type, FINISHED_STATUSES, finishedBefore, limit, archiveTable)

        override fun archiveFinished(
            tx: StoreTransaction,
            type: String,
            statuses: Set<TaskStatus>,
            finishedBefore: Instant,
            limit: Int,
            archiveTable: String,
        ): Int =
            tx.jdbc.update(
                sql.archiveFinished(archiveTable),
            ) { bind -> bind.expired(tx.jdbc, type, statuses, finishedBefore, limit) }

        /** The statement takes the finished statuses to remove as one array (ADR 0053). */
        private fun Binder.expired(
            connection: Connection,
            type: String,
            statuses: Set<TaskStatus>,
            finishedBefore: Instant,
            limit: Int,
        ) {
            require(statuses.isNotEmpty() && statuses.all { it.isFinished }) { "retention removes finished rows only" }
            string(type)
            stringArray(connection, statuses.map { it.name })
            instant(finishedBefore)
            instant(finishedBefore)
            int(limit)
        }

        private fun ResultSet.id(): ID = getObject(names.id, idType.javaType)

        private fun ResultSet.idOrNull(column: String): ID? = getObject(column, idType.javaType)
    }
