package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.store.ResourceRateStore

/**
 * The statements behind [ResourceRateStore], with `?` placeholders in the
 * order listed per statement. Instants are bound as `OffsetDateTime` in UTC,
 * windows as whole milliseconds.
 *
 * @property setRate binds name, maxStarts, period in milliseconds; inserts or updates.
 * @property seedRate binds name, maxStarts, period in milliseconds; inserts unless the name exists.
 * @property removeRate binds name.
 * @property readRates binds nothing; returns the name and maxStarts columns and the window in milliseconds as
 *   [PERIOD_MILLIS_ALIAS], by name.
 * @property countStartsPerResource binds now twice; returns the resource column of the start table and, as
 *   [STARTS_COUNT_ALIAS], the starts after now minus the window of the longest matching rate name, one row per
 *   resource value with such starts.
 * @property recordStarts binds the resources as a string array and now; inserts one start per array element.
 * @property deleteStartsBefore binds an instant; deletes the starts at or before it.
 */
public class ResourceRateSql(
    public val setRate: String,
    public val seedRate: String,
    public val removeRate: String,
    public val readRates: String,
    public val countStartsPerResource: String,
    public val recordStarts: String,
    public val deleteStartsBefore: String,
) {
    public companion object {
        /** The column alias [ResourceRateSql.readRates] returns the window under, in milliseconds. */
        public const val PERIOD_MILLIS_ALIAS: String = "period_millis"

        /** The column alias [ResourceRateSql.countStartsPerResource] returns the count under. */
        public const val STARTS_COUNT_ALIAS: String = "starts_count"
    }
}
