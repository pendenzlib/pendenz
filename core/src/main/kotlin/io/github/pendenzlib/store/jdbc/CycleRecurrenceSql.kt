package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.store.CycleRecurrenceStore

/**
 * The statements behind [CycleRecurrenceStore], with `?` placeholders in
 * the order listed per statement. The interval binds as whole milliseconds
 * or null.
 *
 * [readRecurrences] and [lockEnabledRecurrence] return the type, enabled, cron, zone and anchor columns, the interval
 * in milliseconds as [INTERVAL_MILLIS_ALIAS] and the months of the interval, years counted as twelve, as
 * [INTERVAL_MONTHS_ALIAS].
 *
 * @property setRecurrence binds type, enabled, the interval, cron, zone, anchor; inserts, or updates every one
 *   of them, so that a rule without an anchor clears the anchor of the row (ADR 0069).
 * @property seedRecurrence binds the same; inserts unless the type has a row.
 * @property removeRecurrence binds type.
 * @property readRecurrences binds nothing; returns every row, by type.
 * @property readTypesWithoutOpenCycle binds the types as a string array, then the prefix of the creator; returns
 *   the type column of those whose row is switched on and that have no cycle of their type, with the prefix and the
 *   type as creator, that has not ended, by type.
 * @property lockEnabledRecurrence binds type; locks the row until the transaction ends if it is switched on, skipping a
 *   row another transaction holds, and returns it. It writes the row without a change, so that under `REPEATABLE READ`
 *   a transaction fails that began to read before another one planned a cycle for the type (ADR 0059).
 */
public class CycleRecurrenceSql(
    public val setRecurrence: String,
    public val seedRecurrence: String,
    public val removeRecurrence: String,
    public val readRecurrences: String,
    public val readTypesWithoutOpenCycle: String,
    public val lockEnabledRecurrence: String,
) {
    public companion object {
        /** The column alias the interval is returned under, in milliseconds. */
        public const val INTERVAL_MILLIS_ALIAS: String = "interval_millis"

        /** The column alias the months of the interval are returned under. */
        public const val INTERVAL_MONTHS_ALIAS: String = "interval_months"
    }
}
