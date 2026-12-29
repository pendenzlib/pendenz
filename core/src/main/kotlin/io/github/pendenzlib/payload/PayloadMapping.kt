package io.github.pendenzlib.payload

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * How a task type's payload is stored: which columns it occupies and how a
 * payload becomes column values and back. JSON in one `jsonb` column is
 * the default, see [JsonPayloadMapping]; [ColumnPayloadMapping] spreads fields over
 * typed columns so that SQL can read and write them. See ADR 0013.
 *
 * Values are keyed by column name and typed per [SqlType]: `Long` for
 * `BIGINT`, `Int` for `INTEGER`, `String` for `TEXT` and `JSONB`,
 * `Boolean`, `BigDecimal`, `Instant` for `TIMESTAMPTZ`, `LocalDate`,
 * `UUID`. A missing or null value is an absent field.
 */
public interface PayloadMapping<P : Any> {
    /** The columns this payload occupies, with their types. */
    public val columns: List<PayloadColumn>

    /** The column values of [payload]; keys must be among [columns]. */
    public fun toColumnValues(payload: P): Map<String, Any?>

    /** The payload read from column values. */
    public fun toPayload(row: PayloadRow): P
}

/** A payload column: its name in the table and its SQL type. */
public class PayloadColumn(
    public val name: String,
    public val sqlType: SqlType,
) {
    init {
        require(name.isNotBlank()) { "payload column name must not be blank" }
    }

    override fun equals(other: Any?): Boolean = other is PayloadColumn && other.name == name && other.sqlType == sqlType

    override fun hashCode(): Int = 31 * name.hashCode() + sqlType.hashCode()

    override fun toString(): String = "$name $sqlType"
}

/**
 * The SQL types a payload column may have, and the Java type each one
 * takes in [PayloadMapping.toColumnValues] and gives in [PayloadRow].
 */
public enum class SqlType(
    /** The type as the DDL generator prints it. */
    public val ddl: String,
    /** The class a value of this type has on the Java side. */
    public val javaType: Class<*>,
) {
    BIGINT("bigint", Long::class.javaObjectType),
    INTEGER("integer", Int::class.javaObjectType),
    TEXT("text", String::class.java),
    BOOLEAN("boolean", Boolean::class.javaObjectType),
    NUMERIC("numeric", BigDecimal::class.java),
    TIMESTAMPTZ("timestamptz", Instant::class.java),
    DATE("date", LocalDate::class.java),
    UUID("uuid", java.util.UUID::class.java),

    /** JSON text; the value is the document as a `String`. */
    JSONB("jsonb", String::class.java),
}

/**
 * Column values as read back, with typed accessors. The `get...` methods
 * throw when the column is absent, the `...OrNull` ones return null.
 */
@Suppress("TooManyFunctions") // one pair per SqlType, by design
public class PayloadRow(
    private val values: Map<String, Any?>,
) {
    /** Every present value by column name. */
    public fun toMap(): Map<String, Any?> = values.filterValues { it != null }

    public fun getLong(column: String): Long = getRequiredValue(column)

    public fun getLongOrNull(column: String): Long? = findValue(column)

    public fun getInt(column: String): Int = getRequiredValue(column)

    public fun getIntOrNull(column: String): Int? = findValue(column)

    public fun getString(column: String): String = getRequiredValue(column)

    public fun getStringOrNull(column: String): String? = findValue(column)

    public fun getBoolean(column: String): Boolean = getRequiredValue(column)

    public fun getBooleanOrNull(column: String): Boolean? = findValue(column)

    public fun getDecimal(column: String): BigDecimal = getRequiredValue(column)

    public fun getDecimalOrNull(column: String): BigDecimal? = findValue(column)

    public fun getInstant(column: String): Instant = getRequiredValue(column)

    public fun getInstantOrNull(column: String): Instant? = findValue(column)

    public fun getDate(column: String): LocalDate = getRequiredValue(column)

    public fun getDateOrNull(column: String): LocalDate? = findValue(column)

    public fun getUuid(column: String): UUID = getRequiredValue(column)

    public fun getUuidOrNull(column: String): UUID? = findValue(column)

    /** The JSON document of a `JSONB` column as text. */
    public fun getJson(column: String): String = getRequiredValue(column)

    public fun getJsonOrNull(column: String): String? = findValue(column)

    private inline fun <reified T : Any> getRequiredValue(column: String): T =
        findValue<T>(column) ?: throw NoSuchElementException("payload column '$column' is absent")

    private inline fun <reified T : Any> findValue(column: String): T? {
        val value = values[column] ?: return null
        return value as? T
            ?: throw ClassCastException(
                "payload column '$column' holds ${value::class.simpleName}, not ${T::class.simpleName}",
            )
    }

    override fun toString(): String = "PayloadRow(${toMap()})"
}

/**
 * The default mapping: the whole payload as one JSON document in a
 * `jsonb` column, encoded by a [PayloadCodec].
 */
public class JsonPayloadMapping<P : Any>
    @JvmOverloads
    constructor(
        private val payloadCodec: PayloadCodec<P>,
        public val column: String = DEFAULT_COLUMN,
    ) : PayloadMapping<P> {
        override val columns: List<PayloadColumn> = listOf(PayloadColumn(column, SqlType.JSONB))

        override fun toColumnValues(payload: P): Map<String, Any?> = mapOf(column to payloadCodec.encode(payload))

        override fun toPayload(row: PayloadRow): P = payloadCodec.decode(row.getJson(column))

        public companion object {
            public const val DEFAULT_COLUMN: String = "payload"
        }
    }

/**
 * A payload spread over typed columns, so that SQL can read, write and
 * join them. [convertToColumnValues] and [convertToPayload] are written by hand: no reflection.
 */
public class ColumnPayloadMapping<P : Any>(
    override val columns: List<PayloadColumn>,
    private val convertToColumnValues: (P) -> Map<String, Any?>,
    private val convertToPayload: (PayloadRow) -> P,
) : PayloadMapping<P> {
    init {
        require(columns.isNotEmpty()) { "a columns payload needs at least one column" }
        val names = columns.map { it.name }
        require(names.toSet().size == names.size) { "payload column names must be distinct, got $names" }
    }

    override fun toColumnValues(payload: P): Map<String, Any?> = convertToColumnValues.invoke(payload)

    override fun toPayload(row: PayloadRow): P = convertToPayload.invoke(row)
}
