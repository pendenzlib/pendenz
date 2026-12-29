package io.github.pendenzlib.schema

/**
 * One thing [PostgresSchemaCheck] found in the schema of a queue: a table
 * or column that is missing, or a column that does not take a value the
 * queue writes (ADR 0051).
 *
 * @property severity whether the queue fails because of the finding or works in spite of it.
 * @property tableName the table as the queue names it.
 * @property column the column, or null when the finding is about the table.
 * @property message what is missing or would not fit, for a log or a startup failure.
 */
public class SchemaFinding internal constructor(
    public val severity: Severity,
    public val tableName: String,
    public val column: String?,
    public val message: String,
) {
    /** How much a finding weighs. */
    public enum class Severity {
        /** A value the queue will write does not fit, or a table or column is missing. */
        ERROR,

        /**
         * A value the queue may write does not fit and the queue goes on
         * without it, or a column has a type under which the queue works only
         * as long as every session has the same time zone.
         */
        WARNING,
    }

    override fun toString(): String = "$severity: $message"
}
