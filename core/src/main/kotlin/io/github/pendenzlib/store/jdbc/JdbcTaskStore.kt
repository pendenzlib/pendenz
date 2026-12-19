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
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.CycleRecurrenceStore
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.ExecutionTimeoutStore
import io.github.pendenzlib.store.ExpiredLock
import io.github.pendenzlib.store.InsertedTask
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.ResourceBlockStore
import io.github.pendenzlib.store.ResourceExclusion
import io.github.pendenzlib.store.ResourceLimitStore
import io.github.pendenzlib.store.ResourceRateStore
import io.github.pendenzlib.store.StoreClaimRequest
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskRunOutcome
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
 * @param taskTable the mapping onto the application's table.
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
        taskTable: TaskTable<ID>,
        private val connections: ConnectionProvider,
        private val payloadColumns: List<PayloadColumn>,
        dialect: SqlDialect = PostgresSqlDialect,
        cycleTable: CycleTable<ID>? = null,
        limitTable: ResourceLimitTable? = null,
        blockTable: ResourceBlockTable? = null,
        rateTable: ResourceRateTable? = null,
        startTable: ResourceStartTable? = null,
        recurrenceTable: CycleRecurrenceTable? = null,
        timeoutTable: ExecutionTimeoutTable? = null,
    ) : TaskStore<ID> {
        private val sql: TaskSql = dialect.createTaskSql(taskTable, payloadColumns, limitTable, blockTable)
        private val idType: IdType<ID> = taskTable.idType
        private val names: TaskColumnMapping = taskTable.columnMapping
        private val inserts = JdbcTaskInserter(sql, payloadColumns, idType, names)
        private val databaseTimeSql: String? = dialect.databaseTimeSql

        init {
            requireApartFromQueueColumns(taskTable, payloadColumns)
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
                JdbcResourceLimitStore(dialect.createResourceLimitSql(taskTable, it), it.columnMapping)
            }

        override val resourceRates: ResourceRateStore? =
            rateTable?.let {
                val starts = startTable ?: ResourceStartTable()
                JdbcResourceRateStore(
                    dialect.createResourceRateSql(it, starts),
                    it.columnMapping,
                    starts.columnMapping,
                )
            }

        override val resourceBlocks: ResourceBlockStore? =
            blockTable?.let { JdbcResourceBlockStore(dialect.createResourceBlockSql(it), it.columnMapping) }

        /** Whether the claim statements carry the resource filter: with limits or blocks (ADR 0029, ADR 0035). */
        private val filtersResources = limitTable != null || blockTable != null

        override val cycles: CycleStore<ID>? =
            cycleTable?.let {
                JdbcCycleStore(dialect.createCycleSql(taskTable, it), idType, taskTable.columnMapping, it.columnMapping)
            }

        override val executionTimeouts: ExecutionTimeoutStore? =
            timeoutTable?.let { JdbcExecutionTimeoutStore(dialect.createExecutionTimeoutSql(it), it.columnMapping) }

        override val cycleRecurrences: CycleRecurrenceStore? =
            recurrenceTable?.let {
                val statements = dialect.createCycleRecurrenceSql(it, checkNotNull(cycleTable))
                JdbcCycleRecurrenceStore(statements, it.columnMapping)
            }

        override suspend fun <T> runInTransaction(block: (StoreTransaction) -> T): T =
            connections.runInTransaction { block(JdbcStoreTransaction(it)) }

        override suspend fun <T> runInReadTransaction(block: (StoreTransaction) -> T): T =
            connections.runInReadTransaction { block(JdbcStoreTransaction(it)) }

        override fun runAfterCommit(action: () -> Unit): Unit = connections.runAfterCommit(action)

        override fun adopt(connection: Connection): StoreTransaction = JdbcStoreTransaction(connection)

        override fun readDatabaseTime(transaction: StoreTransaction): Instant? =
            databaseTimeSql?.let { statement ->
                transaction.jdbc.runQuery(statement, {}) { rows ->
                    check(rows.next()) { "the statement for the database's time returned no row" }
                    rows.getObject(1, OffsetDateTime::class.java)?.toInstant()
                }
            }

        override fun insert(
            transaction: StoreTransaction,
            task: NewTask<ID>,
        ): InsertedTask<ID> = inserts.insert(transaction, task)

        override fun insertAll(
            transaction: StoreTransaction,
            tasks: List<NewTask<ID>>,
        ): List<InsertedTask<ID>> = inserts.insertAll(transaction, tasks)

        override fun lockDueIds(
            transaction: StoreTransaction,
            now: Instant,
            limit: Int,
            excludedIds: Collection<ID>,
        ): List<ID> {
            if (limit <= 0) return emptyList()
            val connection = transaction.jdbc
            return connection.runQuery(sql.lockDueIds, { bind ->
                bind.setString(TaskStatus.SCHEDULED.name)
                bind.setInstant(now)
                bind.setIdArray(connection, idType.sqlType, excludedIds)
                bind.setInt(limit)
            }) { resultSet -> buildList { while (resultSet.next()) add(resultSet.readId()) } }
        }

        override fun promote(
            transaction: StoreTransaction,
            ids: Collection<ID>,
            now: Instant,
        ): Int {
            if (ids.isEmpty()) return 0
            val connection = transaction.jdbc
            return connection.update(sql.promote) { bind ->
                bind.setString(TaskStatus.PENDING.name)
                bind.setIdArray(connection, idType.sqlType, ids)
                bind.setString(TaskStatus.SCHEDULED.name)
                bind.setInstant(now)
            }
        }

        override fun lockTasksWithExpiredLock(
            transaction: StoreTransaction,
            types: Collection<String>,
            now: Instant,
            limit: Int,
            excludedIds: Collection<ID>,
        ): List<ExpiredLock<ID>> {
            if (types.isEmpty() || limit <= 0) return emptyList()
            val connection = transaction.jdbc
            return connection.runQuery(sql.lockTasksWithExpiredLock, { bind ->
                bind.setString(TaskStatus.RUNNING.name)
                bind.setInstant(now)
                bind.setStringArray(connection, types)
                bind.setIdArray(connection, idType.sqlType, excludedIds)
                bind.setInt(limit)
            }) { resultSet ->
                buildList {
                    while (resultSet.next()) {
                        add(
                            ExpiredLock(
                                resultSet.readClaimedTask(now),
                                resultSet.getString(names.lockedBy),
                                resultSet.getInstant(names.lockedUntil)!!,
                            ),
                        )
                    }
                }
            }
        }

        override fun claim(
            transaction: StoreTransaction,
            types: Collection<String>,
            limit: Int,
            request: StoreClaimRequest,
        ): List<ClaimedTask<ID>> {
            if (types.isEmpty() || limit <= 0) return emptyList()
            val connection = transaction.jdbc
            return connection.runQuery(sql.claim, { bind ->
                bind.setString(TaskStatus.PENDING.name)
                bind.setInstant(request.now)
                bind.setStringArray(connection, types)
                bind.setResourceExclusion(connection, request.resourceExclusion)
                bind.setInt(limit)
                bind.setClaimRequest(request)
            }) { resultSet -> resultSet.readClaimedTasks(request.now) }
        }

        override fun readDueGroups(
            transaction: StoreTransaction,
            types: Collection<String>,
            request: StoreClaimRequest,
        ): List<ClaimGroup> {
            if (types.isEmpty()) return emptyList()
            val connection = transaction.jdbc
            return connection.runQuery(sql.readDueGroups, { bind ->
                bind.setString(TaskStatus.PENDING.name)
                bind.setInstant(request.now)
                bind.setStringArray(connection, types)
                bind.setResourceExclusion(connection, request.resourceExclusion)
            }) { resultSet ->
                buildList {
                    while (resultSet.next()) {
                        add(
                            ClaimGroup(
                                resultSet.getInt(names.priority),
                                resultSet.getString(names.type),
                                resultSet.getString(names.lane),
                            ),
                        )
                    }
                }
            }
        }

        override fun claimFromGroup(
            transaction: StoreTransaction,
            group: ClaimGroup,
            limit: Int,
            request: StoreClaimRequest,
        ): List<ClaimedTask<ID>> {
            if (limit <= 0) return emptyList()
            val connection = transaction.jdbc
            val lane = group.lane
            return connection.runQuery(if (lane == null) sql.claimWithoutLane else sql.claimFromLane, { bind ->
                bind.setString(TaskStatus.PENDING.name)
                bind.setInstant(request.now)
                bind.setString(group.type)
                if (lane != null) bind.setString(lane)
                bind.setInt(group.priority)
                bind.setResourceExclusion(connection, request.resourceExclusion)
                bind.setInt(limit)
                bind.setClaimRequest(request)
            }) { resultSet -> resultSet.readClaimedTasks(request.now) }
        }

        override fun countRunningPerResource(
            transaction: StoreTransaction,
            now: Instant,
        ): Map<String, Int> =
            transaction.jdbc.runQuery(sql.countRunningPerResource, { bind ->
                bind.setString(TaskStatus.RUNNING.name)
                bind.setString(TaskStatus.CANCELLED.name)
                bind.setInstant(now)
            }) { resultSet ->
                buildMap {
                    while (resultSet.next()) {
                        put(
                            resultSet.getString(names.resource),
                            resultSet.getInt(TaskSql.RUNNING_COUNT_ALIAS),
                        )
                    }
                }
            }

        /** The resource filter's four arrays, bound only where the statements carry the condition. */
        private fun SqlParameterBinder.setResourceExclusion(
            connection: Connection,
            filter: ResourceExclusion,
        ) {
            if (!filtersResources) return
            setStringArray(connection, filter.fullResources)
            setStringArray(connection, filter.pausedPatterns)
            setStringArray(connection, filter.otherPatterns)
            setStringArray(connection, filter.blockedPatterns)
        }

        private fun SqlParameterBinder.setClaimRequest(request: StoreClaimRequest) {
            setString(TaskStatus.RUNNING.name)
            setString(request.workerId)
            setInstant(request.lockedUntil)
        }

        private fun ResultSet.readClaimedTasks(claimedAt: Instant): List<ClaimedTask<ID>> =
            buildList {
                while (next()) add(readClaimedTask(claimedAt))
            }

        private fun ResultSet.readClaimedTask(claimedAt: Instant): ClaimedTask<ID> =
            ClaimedTask(
                id = readId(),
                type = getString(names.type),
                payload = readPayload(payloadColumns),
                attempt = getInt(names.attempts),
                version = getLong(names.version),
                createdBy = getString(names.createdBy),
                payloadVersion = getInt(names.payloadVersion),
                lane = getString(names.lane),
                priority = getInt(names.priority),
                resource = getString(names.resource),
                parentId = readIdOrNull(names.parentId),
                correlationId = getString(names.correlationId),
                runAt = getInstant(names.runAt)!!,
                claimedAt = claimedAt,
                createdAt = getInstant(names.createdAt)!!,
            )

        override fun extendLock(
            transaction: StoreTransaction,
            id: ID,
            expectedVersion: Long,
            lockedUntil: Instant,
        ): Boolean {
            val updated =
                transaction.jdbc.update(sql.extendLock) { bind ->
                    bind.setInstant(lockedUntil)
                    bind.setId(id)
                    bind.setLong(expectedVersion)
                    bind.setString(TaskStatus.RUNNING.name)
                }
            return updated == 1
        }

        override fun extendCancelledTaskLock(
            transaction: StoreTransaction,
            id: ID,
            workerId: String,
            lockedUntil: Instant,
        ): Boolean =
            transaction.jdbc.update(sql.extendCancelledTaskLock) { bind ->
                bind.setInstant(lockedUntil)
                bind.setId(id)
                bind.setString(workerId)
                bind.setString(TaskStatus.CANCELLED.name)
            } == 1

        override fun unlockCancelled(
            transaction: StoreTransaction,
            id: ID,
            workerId: String,
        ): Boolean =
            transaction.jdbc.update(sql.unlockCancelled) { bind ->
                bind.setId(id)
                bind.setString(workerId)
                bind.setString(TaskStatus.CANCELLED.name)
            } == 1

        override fun unlockExpiredCancelled(
            transaction: StoreTransaction,
            now: Instant,
        ): Int =
            transaction.jdbc.update(sql.unlockExpiredCancelled) { bind ->
                bind.setString(TaskStatus.CANCELLED.name)
                bind.setInstant(now)
            }

        override fun finish(
            transaction: StoreTransaction,
            id: ID,
            expectedVersion: Long,
            outcome: TaskRunOutcome,
            now: Instant,
        ): Boolean {
            if (outcome is TaskRunOutcome.Deferred) return defer(transaction, id, expectedVersion, outcome)
            // The error is what a failed attempt left; what somebody said about the outcome is the status
            // reason (ADR 0056)
            val (status, runAt, error) =
                when (outcome) {
                    is TaskRunOutcome.Succeeded -> Triple(TaskStatus.SUCCEEDED, null, null)
                    is TaskRunOutcome.Rejected -> Triple(TaskStatus.FAILED, null, null)
                    is TaskRunOutcome.Retry -> Triple(TaskStatus.SCHEDULED, outcome.runAt, outcome.error)
                    is TaskRunOutcome.Failed -> Triple(TaskStatus.FAILED, null, outcome.error)
                    is TaskRunOutcome.HandedOver -> Triple(TaskStatus.ON_HOLD, null, null)
                    is TaskRunOutcome.Deferred -> error("handled above")
                }
            val reason =
                when (outcome) {
                    is TaskRunOutcome.Rejected -> outcome.reason
                    is TaskRunOutcome.HandedOver -> outcome.reason
                    else -> null
                }
            // A refused result is a failure that keeps its result (ADR 0053)
            val result =
                when (outcome) {
                    is TaskRunOutcome.Succeeded -> outcome.result
                    is TaskRunOutcome.Rejected -> outcome.result
                    else -> null
                }
            val updated =
                transaction.jdbc.update(sql.finish) { bind ->
                    bind.setString(status.name)
                    bind.setInstant(runAt)
                    // A hand-over did not fail: the error of an earlier attempt stays
                    bind.setBoolean(outcome is TaskRunOutcome.HandedOver)
                    bind.setString(error)
                    bind.setString(reason)
                    // A retry and a hand-over leave the task open, so it has no finish time
                    bind.setInstant(now.takeIf { status.isFinished })
                    bind.setString(result)
                    bind.setString(ProvenanceJsonCodec.encode(outcome.provenance))
                    bind.setId(id)
                    bind.setLong(expectedVersion)
                    bind.setString(TaskStatus.RUNNING.name)
                }
            return updated == 1
        }

        private fun defer(
            transaction: StoreTransaction,
            id: ID,
            expectedVersion: Long,
            outcome: TaskRunOutcome.Deferred,
        ): Boolean =
            transaction.jdbc.update(sql.defer) { bind ->
                bind.setString(TaskStatus.SCHEDULED.name)
                bind.setInstant(outcome.runAt)
                bind.setString(outcome.reason)
                bind.setString(ProvenanceJsonCodec.encode(outcome.provenance))
                bind.setId(id)
                bind.setLong(expectedVersion)
                bind.setString(TaskStatus.RUNNING.name)
            } == 1

        override fun release(
            transaction: StoreTransaction,
            id: ID,
            expectedVersion: Long,
        ): Boolean {
            val updated =
                transaction.jdbc.update(sql.release) { bind ->
                    bind.setString(TaskStatus.PENDING.name)
                    bind.setId(id)
                    bind.setLong(expectedVersion)
                    bind.setString(TaskStatus.RUNNING.name)
                }
            return updated == 1
        }

        override fun lockSchedule(
            transaction: StoreTransaction,
            name: String,
        ) {
            transaction.jdbc.runQuery(
                sql.lockSchedule,
                { bind -> bind.setString(name) },
            ) { resultSet -> resultSet.next() }
        }

        override fun find(
            transaction: StoreTransaction,
            id: ID,
        ): TaskRecord<ID>? =
            transaction.jdbc.runQuery(
                sql.find,
                { bind -> bind.setId(id) },
            ) { resultSet -> if (resultSet.next()) resultSet.record() else null }

        override fun search(
            transaction: StoreTransaction,
            query: TaskQuery,
        ): List<TaskRecord<ID>> {
            val connection = transaction.jdbc
            return connection.runQuery(sql.search(query), { bind ->
                query.createdBy?.let { bind.setString(it) }
                if (query.types.isNotEmpty()) bind.setStringArray(connection, query.types.toList())
                if (query.statuses.isNotEmpty()) bind.setStringArray(connection, query.statuses.map { it.name })
                query.correlationId?.let { bind.setString(it) }
                query.lane?.let { bind.setString(it) }
                query.parentId?.let { bind.setId(it) }
                query.cursor?.let {
                    bind.setInstant(it.createdAt)
                    bind.setId(it.id)
                }
                bind.setInt(query.limit)
            }) { resultSet -> generateSequence { if (resultSet.next()) resultSet.record() else null }.toList() }
        }

        override fun readBacklog(
            transaction: StoreTransaction,
            now: Instant,
        ): List<Backlog> {
            val connection = transaction.jdbc
            val rows =
                connection.runQuery(sql.readBacklog, { bind ->
                    bind.setInstant(now)
                    bind.setStringArray(connection, Backlog.COUNTED_STATUSES.map { it.name })
                }) { resultSet ->
                    buildList {
                        while (resultSet.next()) {
                            add(
                                Backlog.Row(
                                    type = resultSet.getString(names.type),
                                    status = TaskStatus.valueOf(resultSet.getString(names.status)),
                                    count = resultSet.getLong(TaskSql.BACKLOG_COUNT_ALIAS),
                                    oldestDueAt = resultSet.getInstant(TaskSql.BACKLOG_OLDEST_DUE_ALIAS),
                                ),
                            )
                        }
                    }
                }
            return Backlog.of(rows)
        }

        private fun ResultSet.record(): TaskRecord<ID> =
            TaskRecord(
                id = readId(),
                type = getString(names.type),
                status = TaskStatus.valueOf(getString(names.status)),
                payload = readPayload(payloadColumns),
                runAt = getInstant(names.runAt)!!,
                attempts = getInt(names.attempts),
                lastError = getString(names.lastError),
                statusReason = getString(names.statusReason),
                lockedBy = getString(names.lockedBy),
                lockedUntil = getInstant(names.lockedUntil),
                version = getLong(names.version),
                createdAt = getInstant(names.createdAt)!!,
                idempotencyKey = getString(names.idempotencyKey),
                createdBy = getString(names.createdBy),
                payloadVersion = getInt(names.payloadVersion),
                finishedAt = getInstant(names.finishedAt),
                lane = getString(names.lane),
                priority = getInt(names.priority),
                resource = getString(names.resource),
                resumedBy = getString(names.resumedBy),
                resumedAt = getInstant(names.resumedAt),
                parentId = readIdOrNull(names.parentId),
                correlationId = getString(names.correlationId),
                result = getString(names.result),
                provenance = ProvenanceJsonCodec.decode(getString(names.provenance)),
                preview = getString(names.preview),
            )

        override fun move(
            transaction: StoreTransaction,
            id: ID,
            fromStatuses: Collection<TaskStatus>,
            toStatus: TaskStatus,
            reason: String?,
            now: Instant,
        ): TaskStatus? {
            val connection = transaction.jdbc
            return connection.runQuery(sql.move(toStatus), { bind ->
                bind.setInstant(now)
                bind.setString(reason)
                bind.setId(id)
                bind.setStringArray(connection, fromStatuses.map { it.name })
            }) { resultSet ->
                if (resultSet.next()) {
                    TaskStatus.valueOf(
                        resultSet.getString(TaskSql.MOVED_FROM_ALIAS),
                    )
                } else {
                    null
                }
            }
        }

        override fun resume(
            transaction: StoreTransaction,
            id: ID,
            actor: String,
            now: Instant,
        ): Boolean =
            transaction.jdbc.update(sql.resume) { bind ->
                bind.setString(actor)
                bind.setInstant(now)
                bind.setString(null)
                bind.setId(id)
            } == 1

        override fun resumeLane(
            transaction: StoreTransaction,
            lane: String,
            reason: String,
            actor: String,
            now: Instant,
        ): Int =
            transaction.jdbc.update(sql.resumeLane) { bind ->
                bind.setString(actor)
                bind.setInstant(now)
                bind.setString(reason)
                bind.setString(lane)
            }

        override fun deleteFinished(
            transaction: StoreTransaction,
            type: String,
            finishedBefore: Instant,
            limit: Int,
        ): Int = deleteFinished(transaction, type, FINISHED_STATUSES, finishedBefore, limit)

        override fun deleteFinished(
            transaction: StoreTransaction,
            type: String,
            statuses: Set<TaskStatus>,
            finishedBefore: Instant,
            limit: Int,
        ): Int =
            transaction.jdbc.update(sql.deleteFinished) { bind ->
                bind.setExpiredParameters(transaction.jdbc, type, statuses, finishedBefore, limit)
            }

        override fun archiveFinished(
            transaction: StoreTransaction,
            type: String,
            finishedBefore: Instant,
            limit: Int,
            archiveTable: String,
        ): Int = archiveFinished(transaction, type, FINISHED_STATUSES, finishedBefore, limit, archiveTable)

        override fun archiveFinished(
            transaction: StoreTransaction,
            type: String,
            statuses: Set<TaskStatus>,
            finishedBefore: Instant,
            limit: Int,
            archiveTable: String,
        ): Int =
            transaction.jdbc.update(
                sql.archiveFinished(archiveTable),
            ) { bind -> bind.setExpiredParameters(transaction.jdbc, type, statuses, finishedBefore, limit) }

        /** The statement takes the finished statuses to remove as one array (ADR 0053). */
        private fun SqlParameterBinder.setExpiredParameters(
            connection: Connection,
            type: String,
            statuses: Set<TaskStatus>,
            finishedBefore: Instant,
            limit: Int,
        ) {
            require(statuses.isNotEmpty() && statuses.all { it.isFinished }) { "retention removes finished rows only" }
            setString(type)
            setStringArray(connection, statuses.map { it.name })
            setInstant(finishedBefore)
            setInstant(finishedBefore)
            setInt(limit)
        }

        private fun ResultSet.readId(): ID = getObject(names.id, idType.javaType)

        private fun ResultSet.readIdOrNull(column: String): ID? = getObject(column, idType.javaType)
    }
