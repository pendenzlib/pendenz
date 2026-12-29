package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.store.ResourceExclusion
import io.github.pendenzlib.store.StoreTransaction
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * The unit of work of the JDBC stores: a connection the caller or the provider owns.
 *
 * @property connection the connection every statement of the transaction runs on.
 */
internal class JdbcStoreTransaction(
    val connection: Connection,
) : StoreTransaction

/** The connection behind a handle, which must be this store's own. */
internal val StoreTransaction.jdbc: Connection
    get() =
        (this as? JdbcStoreTransaction)?.connection
            ?: throw IllegalArgumentException("transaction ${this::class.simpleName} is not from this store")

/**
 * Binds parameters in order, so SQL text and binding read the same way.
 *
 * @param stmt the statement whose parameters are bound, from the first to the last.
 */
internal class SqlParameterBinder(
    private val stmt: PreparedStatement,
) {
    private var lastParameterIndex = 0

    fun setString(value: String?) = stmt.setString(++lastParameterIndex, value)

    fun setLong(value: Long?) =
        if (value ==
            null
        ) {
            stmt.setNull(++lastParameterIndex, Types.BIGINT)
        } else {
            stmt.setLong(++lastParameterIndex, value)
        }

    fun setBoolean(value: Boolean) = stmt.setBoolean(++lastParameterIndex, value)

    /** Task ids of any supported [io.github.pendenzlib.schema.IdType]; the driver maps the Java type. */
    fun setId(value: Any) = stmt.setObject(++lastParameterIndex, value)

    /** An optional task id, for example a parent. */
    fun setIdOrNull(value: Any?) = if (value == null) stmt.setNull(++lastParameterIndex, Types.NULL) else setId(value)

    fun setInt(value: Int) = stmt.setInt(++lastParameterIndex, value)

    fun setInstant(value: Instant?) {
        if (value == null) {
            stmt.setNull(++lastParameterIndex, Types.TIMESTAMP_WITH_TIMEZONE)
        } else {
            stmt.setObject(++lastParameterIndex, OffsetDateTime.ofInstant(value, ZoneOffset.UTC))
        }
    }

    /** A payload value, converted from its API type to what the driver takes for the column's type. */
    fun setPayload(
        column: PayloadColumn,
        value: Any?,
    ) {
        if (value == null) {
            stmt.setNull(++lastParameterIndex, Types.NULL)
            return
        }
        require(column.sqlType.javaType.isInstance(value)) {
            "payload column '${column.name}' takes ${column.sqlType.javaType.simpleName}, " +
                "got ${value::class.simpleName}"
        }
        when (column.sqlType) {
            SqlType.TIMESTAMPTZ -> {
                stmt.setObject(
                    ++lastParameterIndex,
                    OffsetDateTime.ofInstant(value as Instant, ZoneOffset.UTC),
                )
            }

            else -> {
                stmt.setObject(++lastParameterIndex, value)
            }
        }
    }

    fun setStringArray(
        connection: Connection,
        values: Collection<String>,
    ) = stmt.setArray(++lastParameterIndex, connection.createArrayOf("varchar", values.toTypedArray()))

    /** Task ids as an array of the id type's SQL type, for `= ANY (?)` and `<> ALL (?)`. */
    fun setIdArray(
        connection: Connection,
        sqlType: String,
        values: Collection<Any>,
    ) = stmt.setArray(++lastParameterIndex, connection.createArrayOf(sqlType, values.toTypedArray()))
}

/** The four arrays of the resource filter, for a statement that carries the condition (ADR 0029, ADR 0035). */
internal fun SqlParameterBinder.setResourceExclusion(
    connection: Connection,
    exclusion: ResourceExclusion,
) {
    setStringArray(connection, exclusion.fullResources)
    setStringArray(connection, exclusion.pausedPatterns)
    setStringArray(connection, exclusion.otherPatterns)
    setStringArray(connection, exclusion.blockedPatterns)
}

internal inline fun <T> Connection.runQuery(
    sql: String,
    bind: (SqlParameterBinder) -> Unit,
    read: (ResultSet) -> T,
): T =
    prepareStatement(sql).use { stmt ->
        bind(SqlParameterBinder(stmt))
        stmt.executeQuery().use(read)
    }

internal inline fun Connection.update(
    sql: String,
    bind: (SqlParameterBinder) -> Unit,
): Int =
    prepareStatement(sql).use { stmt ->
        bind(SqlParameterBinder(stmt))
        stmt.executeUpdate()
    }

internal fun ResultSet.getInstant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

/** Reads the payload columns into values of their API types; absent columns are left out. */
internal fun ResultSet.readPayload(columns: List<PayloadColumn>): Map<String, Any?> =
    buildMap {
        columns.forEach { column ->
            val value: Any? =
                when (column.sqlType) {
                    SqlType.TIMESTAMPTZ -> getInstant(column.name)

                    // The driver refuses getObject(String) for jsonb; getString serves text and JSON alike.
                    SqlType.TEXT, SqlType.JSONB -> getString(column.name)

                    else -> getObject(column.name, column.sqlType.javaType)
                }
            if (value != null) put(column.name, value)
        }
    }
