package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.TaskColumnMapping
import io.github.pendenzlib.store.InsertedTask
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.StoreTransaction
import java.sql.ResultSet
import java.sql.Statement

/**
 * The inserts of [JdbcTaskStore]: one task, or a list as JDBC batches, and
 * what follows when a key is taken (ADR 0009, ADR 0044, ADR 0046).
 *
 * @param sql the statements of the dialect for the task table.
 * @param payloadColumns the payload columns of all registered types, in the order the insert binds them.
 * @param idType generates an id where the application does that, and binds and reads it.
 * @param taskColumns the names of the task table's columns, to read them from a result.
 */
internal class JdbcTaskInserter<ID : Any>(
    private val sql: TaskSql,
    private val payloadColumns: List<PayloadColumn>,
    private val idType: IdType<ID>,
    private val taskColumns: TaskColumnMapping,
) {
    fun insert(
        transaction: StoreTransaction,
        task: NewTask<ID>,
    ): InsertedTask<ID> {
        requireKnownPayload(task)
        val id = task.id ?: idType.generate()
        val statement = if (id == null) sql.insert else sql.insertWithId
        val insertedId =
            transaction.jdbc.runQuery(
                statement,
                { bind -> bindInsert(bind, task, id) },
            ) { resultSet -> if (resultSet.next()) resultSet.readId() else null }
        return if (insertedId !=
            null
        ) {
            InsertedTask(insertedId, isNew = true)
        } else {
            resolveTakenIdempotencyKey(transaction, task)
        }
    }

    /**
     * One JDBC batch per run of tasks that share a statement, so the order holds. A row whose key was taken
     * returns nothing; the returned rows are matched to the tasks by type and key (ADR 0046).
     */
    fun insertAll(
        transaction: StoreTransaction,
        tasks: List<NewTask<ID>>,
    ): List<InsertedTask<ID>> {
        tasks.forEach(::requireKnownPayload)
        val ids = tasks.map { it.id ?: idType.generate() }
        val insertedIds = arrayOfNulls<Any>(tasks.size)
        var start = 0
        while (start < tasks.size) {
            val withId = ids[start] != null
            var end = start
            while (end < tasks.size && (ids[end] != null) == withId) end++
            insertBatch(
                transaction,
                tasks,
                ids,
                start until end,
                if (withId) sql.insertWithId else sql.insert,
                insertedIds,
            )
            start = end
        }
        @Suppress("UNCHECKED_CAST") // filled with ids read through rs.id()
        return tasks.mapIndexed { index, task ->
            (insertedIds[index] as ID?)?.let { InsertedTask(it, isNew = true) }
                ?: resolveTakenIdempotencyKey(transaction, task)
        }
    }

    @Suppress("LongParameterList") // the batch's tasks, their ids, the range and where to put what came back
    private fun insertBatch(
        transaction: StoreTransaction,
        tasks: List<NewTask<ID>>,
        ids: List<ID?>,
        range: IntRange,
        statement: String,
        insertedIds: Array<Any?>,
    ) {
        transaction.jdbc.prepareStatement(statement, Statement.RETURN_GENERATED_KEYS).use { stmt ->
            range.forEach { index ->
                bindInsert(SqlParameterBinder(stmt), tasks[index], ids[index])
                stmt.addBatch()
            }
            stmt.executeBatch()
            stmt.generatedKeys.use { resultSet -> assignReturnedIds(resultSet, tasks, range, insertedIds) }
        }
    }

    /**
     * Walks the returned rows and the tasks of [range] in order. A task without a row had its key taken and is
     * skipped; a task without a key always returns one.
     */
    private fun assignReturnedIds(
        resultSet: ResultSet,
        tasks: List<NewTask<ID>>,
        range: IntRange,
        insertedIds: Array<Any?>,
    ) {
        var nextIndex = range.first
        while (resultSet.next()) {
            val type = resultSet.getString(taskColumns.type)
            val key = resultSet.getString(taskColumns.idempotencyKey)
            while (nextIndex <= range.last &&
                !(tasks[nextIndex].type == type && tasks[nextIndex].idempotencyKey == key)
            ) {
                check(
                    tasks[nextIndex].idempotencyKey != null,
                ) { "task of type '${tasks[nextIndex].type}' returned no row" }
                nextIndex++
            }
            check(
                nextIndex <= range.last,
            ) { "the batch returned a row of type '$type' and key '$key' it did not insert" }
            insertedIds[nextIndex++] = resultSet.readId()
        }
    }

    private fun requireKnownPayload(task: NewTask<ID>) {
        val unknown = task.payload.keys - payloadColumns.map { it.name }.toSet()
        require(unknown.isEmpty()) {
            "payload columns $unknown are not among this store's columns; " +
                "build the store with every task type's columns"
        }
    }

    /** Binds [task] to an insert statement, with [id] first when the statement takes one. */
    private fun bindInsert(
        bind: SqlParameterBinder,
        task: NewTask<ID>,
        id: ID?,
    ) {
        if (id != null) bind.setId(id)
        bind.setString(task.type)
        bind.setString(task.status.name)
        bind.setInstant(task.runAt)
        bind.setInstant(task.createdAt)
        bind.setString(task.idempotencyKey)
        bind.setString(task.createdBy)
        bind.setInt(task.payloadVersion)
        bind.setString(task.lane)
        bind.setInt(task.priority)
        bind.setString(task.resource)
        bind.setIdOrNull(task.parentId)
        bind.setString(task.correlationId)
        bind.setString(task.preview)
        bind.setString(task.statusReason)
        payloadColumns.forEach { bind.setPayload(it, task.payload[it.name]) }
    }

    /** What an insert that stored no row returns: the replaced waiting task, or the one holding the key. */
    private fun resolveTakenIdempotencyKey(
        transaction: StoreTransaction,
        task: NewTask<ID>,
    ): InsertedTask<ID> {
        val key = checkNotNull(task.idempotencyKey) { "INSERT ... RETURNING produced no row" }
        if (task.isReplacingWaiting) {
            replaceWaitingTask(
                transaction,
                task,
                key,
            )?.let { return InsertedTask(it, false, true) }
        }
        val existing =
            transaction.jdbc.runQuery(sql.findIdByKey, { bind ->
                bind.setString(task.type)
                bind.setString(key)
            }) { resultSet ->
                check(resultSet.next()) { "task of type '${task.type}' with idempotency key '$key' vanished" }
                resultSet.readId()
            }
        return InsertedTask(existing, isNew = false)
    }

    /** Replaces the waiting row that holds [key] with [task]; null when there is none (ADR 0044). */
    private fun replaceWaitingTask(
        transaction: StoreTransaction,
        task: NewTask<ID>,
        key: String,
    ): ID? {
        val statement =
            checkNotNull(sql.replaceWaiting) {
                "the SQL dialect has no replaceWaiting statement; task type '${task.type}' replaces waiting tasks"
            }
        return transaction.jdbc.runQuery(statement, { bind ->
            bind.setString(task.status.name)
            bind.setInstant(task.runAt)
            bind.setInt(task.payloadVersion)
            bind.setString(task.lane)
            bind.setInt(task.priority)
            bind.setString(task.resource)
            bind.setString(task.preview)
            bind.setString(task.statusReason)
            payloadColumns.forEach { bind.setPayload(it, task.payload[it.name]) }
            bind.setString(task.type)
            bind.setString(key)
        }) { resultSet -> if (resultSet.next()) resultSet.readId() else null }
    }

    private fun ResultSet.readId(): ID = getObject(taskColumns.id, idType.javaType)
}
