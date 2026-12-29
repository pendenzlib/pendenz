package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.store.ExecutionTimeoutStore

/**
 * The statements behind [ExecutionTimeoutStore], with `?` placeholders in
 * the order listed per statement. The timeout binds as whole microseconds.
 *
 * @property setTimeout binds type, then the timeout; inserts or updates.
 * @property removeTimeout binds type.
 * @property readTimeouts binds nothing; returns the type column, the timeout in microseconds as [TIMEOUT_MICROS_ALIAS]
 *   and the months of the interval, years counted as twelve, as [TIMEOUT_MONTHS_ALIAS], by type. An interval too long
 *   for a `bigint` of microseconds is returned as an interval of [MAX_TIMEOUT_SECONDS], with its sign, so that no row
 *   makes the statement fail, and a timeout that is NULL as zero, which no worker uses.
 */
public class ExecutionTimeoutSql(
    public val setTimeout: String,
    public val removeTimeout: String,
    public val readTimeouts: String,
) {
    public companion object {
        /** The column alias the timeout is returned under, in microseconds. */
        public const val TIMEOUT_MICROS_ALIAS: String = "timeout_micros"

        /** The column alias the months of the interval are returned under. */
        public const val TIMEOUT_MONTHS_ALIAS: String = "timeout_months"

        /** The longest timeout a statement returns, in seconds: a hundred thousand years of 365 days. */
        public const val MAX_TIMEOUT_SECONDS: Long = 3_153_600_000_000L
    }
}
