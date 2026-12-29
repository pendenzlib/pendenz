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
import io.github.pendenzlib.schema.PauseTable
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskColumnMapping
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.schema.requireNoQueueColumnNames
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.CycleRecurrenceStore
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.ExecutionTimeoutStore
import io.github.pendenzlib.store.ExpiredLock
import io.github.pendenzlib.store.InsertedTask
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.PauseStore
import io.github.pendenzlib.store.ResourceBlockStore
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
 * @param sqlDialect the database's SQL; PostgreSQL by default.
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
 * @param pauseTable the pause table mapping, or null when pauses are not enabled (ADR 0087).
 * @throws IllegalArgumentException when a payload column has the name of a column of the queue, or a column
 *   of either kind the name `payload_left_out`, which the claim returns itself.
 */
@Suppress("TooManyFunctions", "LongParameterList") // one function per store operation, one parameter per table
public class JdbcTaskStore<ID : Any>
    @JvmOverloads
    constructor(
        taskTable: TaskTable<ID>,
        private val connections: ConnectionProvider,
        private val payloadColumns: List<PayloadColumn>,
        sqlDialect: SqlDialect = PostgresSqlDialect,
        cycleTable: CycleTable<ID>? = null,
        limitTable: ResourceLimitTable? = null,
        blockTable: ResourceBlockTable? = null,
        rateTable: ResourceRateTable? = null,
        startTable: ResourceStartTable? = null,
        recurrenceTable: CycleRecurrenceTable? = null,
        timeoutTable: ExecutionTimeoutTable? = null,
        pauseTable: PauseTable? = null,
    ) : TaskStore<ID> {
        private val sql: TaskSql = sqlDialect.createTaskSql(taskTable, payloadColumns, limitTable, blockTable)
        private val idType: IdType<ID> = taskTable.idType
        private val taskColumns: TaskColumnMapping = taskTable.columnMapping
        private val taskInserter = JdbcTaskInserter(sql, payloadColumns, idType, taskColumns)
        private val databaseTimeSql: String? = sqlDialect.databaseTimeSql

        init {
            requireNoQueueColumnNames(taskTable, payloadColumns)
            // The driver finds a column of a result whatever its case
            val columnNames = taskColumns.columnNames + payloadColumns.map { it.name }
            require(columnNames.none { it.equals(TaskSql.PAYLOAD_LEFT_OUT_ALIAS, ignoreCase = true) }) {
                "the claim returns a column ${TaskSql.PAYLOAD_LEFT_OUT_ALIAS} of its own; rename the one in the table"
            }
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
                JdbcResourceLimitStore(sqlDialect.createResourceLimitSql(taskTable, it), it.columnMapping)
            }

        override val resourceRates: ResourceRateStore? =
            rateTable?.let {
                val starts = startTable ?: ResourceStartTable()
                JdbcResourceRateStore(
                    sqlDialect.createResourceRateSql(it, starts),
                    it.columnMapping,
                    starts.columnMapping,
                )
            }

        override val resourceBlocks: ResourceBlockStore? =
            blockTable?.let { JdbcResourceBlockStore(sqlDialect.createResourceBlockSql(it), it.columnMapping) }

        /** Whether the claim statements carry the resource filter: with limits or blocks (ADR 0029, ADR 0035). */
        private val filtersResources = limitTable != null || blockTable != null
        private val dueGroupReader = JdbcDueGroupReader(sql, taskTable, filtersResources)

        override val cycles: CycleStore<ID>? =
            cycleTable?.let {
                JdbcCycleStore(
                    sqlDialect.createCycleSql(taskTable, it),
                    idType,
                    taskTable.columnMapping,
                    it.columnMapping,
                )
            }

        override val executionTimeouts: ExecutionTimeoutStore? =
            timeoutTable?.let { JdbcExecutionTimeoutStore(sqlDialect.createExecutionTimeoutSql(it), it.columnMapping) }

        override val pauses: PauseStore? =
            pauseTable?.let { JdbcPauseStore(sqlDialect.createPauseSql(it), it.columnMapping) }

        override val cycleRecurrences: CycleRecurrenceStore? =
            recurrenceTable?.let {
                val statements = sqlDialect.createCycleRecurrenceSql(it, checkNotNull(cycleTable))
                JdbcCycleRecurrenceStore(statements, it.columnMapping)
            }

        override suspend fun <T> runInTransaction(block: (StoreTransaction) -> T): T =
            connections.runInTransaction { block(JdbcStoreTransaction(it)) }

        override suspend fun <T> runInReadTransaction(block: (StoreTransaction) -> T): T =
            connections.runInReadTransaction { block(JdbcStoreTransaction(it)) }

        override fun runAfterCommit(action: () -> Unit): Unit = connections.runAfterCommit(action)

        override fun wrapConnection(connection: Connection): StoreTransaction = JdbcStoreTransaction(connection)

        override fun readDatabaseTime(transaction: StoreTransaction): Instant? =
            databaseTimeSql?.let { statement ->
                transaction.jdbc.runQuery(statement, {}) { rows ->
                    check(rows.next()) { "the statement for the database's time returned no row" }
                    rows.getObject(1, OffsetDateTime::class.java)?.toInstant()
                }
            }

        override fun readIsolationLevel(transaction: StoreTransaction): Int = transaction.jdbc.transactionIsolation

        override fun insert(
            transaction: StoreTransaction,
            task: NewTask<ID>,
        ): InsertedTask<ID> = taskInserter.insert(transaction, task)

        override fun insertAll(
            transaction: StoreTransaction,
            tasks: List<NewTask<ID>>,
        ): List<InsertedTask<ID>> = taskInserter.insertAll(transaction, tasks)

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
            taskTypes: Collection<String>,
            now: Instant,
            limit: Int,
            excludedIds: Collection<ID>,
        ): List<ExpiredLock<ID>> {
            if (taskTypes.isEmpty() || limit <= 0) return emptyList()
            val connection = transaction.jdbc
            return connection.runQuery(sql.lockTasksWithExpiredLock, { bind ->
                bind.setString(TaskStatus.RUNNING.name)
                bind.setInstant(now)
                bind.setStringArray(connection, taskTypes)
                bind.setIdArray(connection, idType.sqlType, excludedIds)
                bind.setInt(limit)
            }) { resultSet ->
                buildList {
                    while (resultSet.next()) {
                        add(
                            ExpiredLock(
                                resultSet.readClaimedTask(now),
                                resultSet.getString(taskColumns.lockedBy),
                                resultSet.getInstant(taskColumns.lockedUntil)!!,
                            ),
                        )
                    }
                }
            }
        }

        override fun claim(
            transaction: StoreTransaction,
            taskTypes: Collection<String>,
            limit: Int,
            request: StoreClaimRequest,
        ): List<ClaimedTask<ID>> {
            if (taskTypes.isEmpty() || limit <= 0) return emptyList()
            val connection = transaction.jdbc
            return connection.runQuery(sql.claim, { bind ->
                bind.setString(TaskStatus.PENDING.name)
                bind.setInstant(request.now)
                bind.setStringArray(connection, taskTypes)
                if (filtersResources) bind.setResourceExclusion(connection, request.resourceExclusion)
                bind.setInt(limit)
                bind.setClaimRequest(request)
            }) { resultSet -> resultSet.readClaimedTasks(request.now) }
        }

        override fun readDueGroups(
            transaction: StoreTransaction,
            taskTypes: Collection<String>,
            request: StoreClaimRequest,
        ): List<ClaimGroup> {
            if (taskTypes.isEmpty()) return emptyList()
            return dueGroupReader.readDueGroups(transaction.jdbc, taskTypes, request)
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
                bind.setString(group.taskType)
                if (lane != null) bind.setString(lane)
                bind.setInt(group.priority)
                if (filtersResources) bind.setResourceExclusion(connection, request.resourceExclusion)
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
                            resultSet.getString(taskColumns.resource),
                            resultSet.getInt(TaskSql.RUNNING_COUNT_ALIAS),
                        )
                    }
                }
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

        private fun ResultSet.readClaimedTask(claimedAt: Instant): ClaimedTask<ID> {
            val isPayloadLeftOut = getBoolean(TaskSql.PAYLOAD_LEFT_OUT_ALIAS)
            return ClaimedTask(
                id = readId(),
                type = getString(taskColumns.type),
                // Columns left out are null without a type, which the driver refuses to convert
                payload = if (isPayloadLeftOut) emptyMap() else readPayload(payloadColumns),
                attempt = getInt(taskColumns.attempts),
                version = getLong(taskColumns.version),
                createdBy = getString(taskColumns.createdBy),
                payloadVersion = getInt(taskColumns.payloadVersion),
                lane = getString(taskColumns.lane),
                priority = getInt(taskColumns.priority),
                resource = getString(taskColumns.resource),
                parentId = readIdOrNull(taskColumns.parentId),
                correlationId = getString(taskColumns.correlationId),
                runAt = getInstant(taskColumns.runAt)!!,
                claimedAt = claimedAt,
                createdAt = getInstant(taskColumns.createdAt)!!,
                isPayloadLeftOut = isPayloadLeftOut,
            )
        }

        override fun readPayload(
            transaction: StoreTransaction,
            id: ID,
            expectedVersion: Long,
        ): Map<String, Any?>? =
            transaction.jdbc.runQuery(sql.readPayload, { bind ->
                bind.setId(id)
                bind.setLong(expectedVersion)
                bind.setString(TaskStatus.RUNNING.name)
            }) { resultSet -> if (resultSet.next()) resultSet.readPayload(payloadColumns) else null }

        override fun extendLock(
            transaction: StoreTransaction,
            id: ID,
            expectedVersion: Long,
            lockedUntil: Instant,
        ): Boolean {
            val updatedRowCount =
                transaction.jdbc.update(sql.extendLock) { bind ->
                    bind.setInstant(lockedUntil)
                    bind.setId(id)
                    bind.setLong(expectedVersion)
                    bind.setString(TaskStatus.RUNNING.name)
                }
            return updatedRowCount == 1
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
        ): Boolean =
            when (outcome) {
                is TaskRunOutcome.Deferred, is TaskRunOutcome.Blocked -> {
                    finishWithoutAttempt(transaction, id, expectedVersion, outcome, now)
                }

                else -> {
                    finishAttempt(transaction, id, expectedVersion, outcome, now)
                }
            }

        /** Writes an outcome that keeps the attempt the claim counted. */
        private fun finishAttempt(
            transaction: StoreTransaction,
            id: ID,
            expectedVersion: Long,
            outcome: TaskRunOutcome,
            now: Instant,
        ): Boolean {
            // The error is what a failed attempt left; the reason given for the outcome is the status
            // reason (ADR 0056)
            val (status, runAt, error) =
                when (outcome) {
                    is TaskRunOutcome.Succeeded -> Triple(TaskStatus.SUCCEEDED, null, null)
                    is TaskRunOutcome.Rejected -> Triple(TaskStatus.FAILED, null, null)
                    is TaskRunOutcome.Retry -> Triple(TaskStatus.SCHEDULED, outcome.runAt, outcome.error)
                    is TaskRunOutcome.Failed -> Triple(TaskStatus.FAILED, null, outcome.error)
                    is TaskRunOutcome.HandedOver -> Triple(TaskStatus.ON_HOLD, null, null)
                    is TaskRunOutcome.Deferred, is TaskRunOutcome.Blocked -> error("written by defer")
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
            val updatedRowCount =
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
            return updatedRowCount == 1
        }

        /** Writes an outcome that takes the attempt back: the task waits for a time or behind a block. */
        private fun finishWithoutAttempt(
            transaction: StoreTransaction,
            id: ID,
            expectedVersion: Long,
            outcome: TaskRunOutcome,
            now: Instant,
        ): Boolean {
            val (status, runAt, reason) =
                when (outcome) {
                    is TaskRunOutcome.Deferred -> Triple(TaskStatus.SCHEDULED, outcome.runAt, outcome.reason)
                    is TaskRunOutcome.Blocked -> Triple(TaskStatus.PENDING, now, outcome.reason)
                    else -> error("not a deferral: ${outcome::class.simpleName}")
                }
            return transaction.jdbc.update(sql.defer) { bind ->
                bind.setString(status.name)
                bind.setInstant(runAt)
                bind.setString(reason)
                bind.setString(ProvenanceJsonCodec.encode(outcome.provenance))
                bind.setId(id)
                bind.setLong(expectedVersion)
                bind.setString(TaskStatus.RUNNING.name)
            } == 1
        }

        override fun releaseClaim(
            transaction: StoreTransaction,
            id: ID,
            expectedVersion: Long,
        ): Boolean {
            val updatedRowCount =
                transaction.jdbc.update(sql.releaseClaim) { bind ->
                    bind.setString(TaskStatus.PENDING.name)
                    bind.setId(id)
                    bind.setLong(expectedVersion)
                    bind.setString(TaskStatus.RUNNING.name)
                }
            return updatedRowCount == 1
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
            ) { resultSet -> if (resultSet.next()) resultSet.readRecord() else null }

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
            }) { resultSet -> generateSequence { if (resultSet.next()) resultSet.readRecord() else null }.toList() }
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
                                Backlog.BacklogCountRow(
                                    taskType = resultSet.getString(taskColumns.type),
                                    status = TaskStatus.valueOf(resultSet.getString(taskColumns.status)),
                                    count = resultSet.getLong(TaskSql.BACKLOG_COUNT_ALIAS),
                                    oldestDueAt = resultSet.getInstant(TaskSql.BACKLOG_OLDEST_DUE_ALIAS),
                                ),
                            )
                        }
                    }
                }
            return Backlog.of(rows)
        }

        private fun ResultSet.readRecord(): TaskRecord<ID> =
            TaskRecord(
                id = readId(),
                type = getString(taskColumns.type),
                status = TaskStatus.valueOf(getString(taskColumns.status)),
                payload = readPayload(payloadColumns),
                runAt = getInstant(taskColumns.runAt)!!,
                attempts = getInt(taskColumns.attempts),
                lastError = getString(taskColumns.lastError),
                statusReason = getString(taskColumns.statusReason),
                lockedBy = getString(taskColumns.lockedBy),
                lockedUntil = getInstant(taskColumns.lockedUntil),
                version = getLong(taskColumns.version),
                createdAt = getInstant(taskColumns.createdAt)!!,
                idempotencyKey = getString(taskColumns.idempotencyKey),
                createdBy = getString(taskColumns.createdBy),
                payloadVersion = getInt(taskColumns.payloadVersion),
                finishedAt = getInstant(taskColumns.finishedAt),
                lane = getString(taskColumns.lane),
                priority = getInt(taskColumns.priority),
                resource = getString(taskColumns.resource),
                resumedBy = getString(taskColumns.resumedBy),
                resumedAt = getInstant(taskColumns.resumedAt),
                parentId = readIdOrNull(taskColumns.parentId),
                correlationId = getString(taskColumns.correlationId),
                result = getString(taskColumns.result),
                provenance = ProvenanceJsonCodec.decode(getString(taskColumns.provenance)),
                preview = getString(taskColumns.preview),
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
            taskType: String,
            finishedBefore: Instant,
            limit: Int,
        ): Int = deleteFinished(transaction, taskType, FINISHED_STATUSES, finishedBefore, limit)

        override fun deleteFinished(
            transaction: StoreTransaction,
            taskType: String,
            statuses: Set<TaskStatus>,
            finishedBefore: Instant,
            limit: Int,
        ): Int =
            transaction.jdbc.update(sql.deleteFinished) { bind ->
                bind.setRetentionParameters(transaction.jdbc, taskType, statuses, finishedBefore, limit)
            }

        override fun archiveFinished(
            transaction: StoreTransaction,
            taskType: String,
            finishedBefore: Instant,
            limit: Int,
            archiveTable: String,
        ): Int = archiveFinished(transaction, taskType, FINISHED_STATUSES, finishedBefore, limit, archiveTable)

        override fun archiveFinished(
            transaction: StoreTransaction,
            taskType: String,
            statuses: Set<TaskStatus>,
            finishedBefore: Instant,
            limit: Int,
            archiveTable: String,
        ): Int =
            transaction.jdbc.update(
                sql.archiveFinished(archiveTable),
            ) { bind -> bind.setRetentionParameters(transaction.jdbc, taskType, statuses, finishedBefore, limit) }

        /** The statement takes the finished statuses to remove as one array (ADR 0053). */
        private fun SqlParameterBinder.setRetentionParameters(
            connection: Connection,
            taskType: String,
            statuses: Set<TaskStatus>,
            finishedBefore: Instant,
            limit: Int,
        ) {
            require(statuses.isNotEmpty() && statuses.all { it.isFinished }) { "retention removes finished rows only" }
            setString(taskType)
            setStringArray(connection, statuses.map { it.name })
            setInstant(finishedBefore)
            setInstant(finishedBefore)
            setInt(limit)
        }

        private fun ResultSet.readId(): ID = getObject(taskColumns.id, idType.javaType)

        private fun ResultSet.readIdOrNull(column: String): ID? = getObject(column, idType.javaType)

        public companion object {
            /**
             * A builder for the optional tables and the dialect (ADR 0083); [payloadColumns] are the columns of every
             * task type that uses the table. Unless set, the dialect is that of PostgreSQL and every table is null.
             *
             * @param taskTable the task table with its column names.
             * @param connectionProvider where the store gets the connections for its own transactions.
             */
            @JvmStatic
            public fun <ID : Any> builder(
                taskTable: TaskTable<ID>,
                connectionProvider: ConnectionProvider,
                payloadColumns: List<PayloadColumn>,
            ): Builder<ID> = Builder(taskTable, connectionProvider, payloadColumns)
        }

        /**
         * Builds a [JdbcTaskStore]; what is not set has the default named at [builder].
         *
         * @param taskTable the task table with its column names.
         * @param connectionProvider where the store gets the connections for its own transactions.
         * @param payloadColumns the columns of every task type that uses the table.
         */
        public class Builder<ID : Any> internal constructor(
            private val taskTable: TaskTable<ID>,
            private val connectionProvider: ConnectionProvider,
            private val payloadColumns: List<PayloadColumn>,
        ) {
            private var sqlDialect: SqlDialect = PostgresSqlDialect
            private var cycleTable: CycleTable<ID>? = null
            private var limitTable: ResourceLimitTable? = null
            private var blockTable: ResourceBlockTable? = null
            private var rateTable: ResourceRateTable? = null
            private var startTable: ResourceStartTable? = null
            private var recurrenceTable: CycleRecurrenceTable? = null
            private var timeoutTable: ExecutionTimeoutTable? = null
            private var pauseTable: PauseTable? = null

            public fun dialect(value: SqlDialect): Builder<ID> = apply { sqlDialect = value }

            public fun cycleTable(value: CycleTable<ID>?): Builder<ID> = apply { cycleTable = value }

            public fun limitTable(value: ResourceLimitTable?): Builder<ID> = apply { limitTable = value }

            public fun blockTable(value: ResourceBlockTable?): Builder<ID> = apply { blockTable = value }

            public fun rateTable(value: ResourceRateTable?): Builder<ID> = apply { rateTable = value }

            public fun startTable(value: ResourceStartTable?): Builder<ID> = apply { startTable = value }

            public fun recurrenceTable(value: CycleRecurrenceTable?): Builder<ID> = apply { recurrenceTable = value }

            public fun timeoutTable(value: ExecutionTimeoutTable?): Builder<ID> = apply { timeoutTable = value }

            public fun pauseTable(value: PauseTable?): Builder<ID> = apply { pauseTable = value }

            /** @throws IllegalArgumentException as the constructor does, for a table without the one it needs. */
            public fun build(): JdbcTaskStore<ID> =
                JdbcTaskStore(
                    taskTable = taskTable,
                    connections = connectionProvider,
                    payloadColumns = payloadColumns,
                    sqlDialect = sqlDialect,
                    cycleTable = cycleTable,
                    limitTable = limitTable,
                    blockTable = blockTable,
                    rateTable = rateTable,
                    startTable = startTable,
                    recurrenceTable = recurrenceTable,
                    timeoutTable = timeoutTable,
                    pauseTable = pauseTable,
                )
        }
    }
