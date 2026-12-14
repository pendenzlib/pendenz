package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.store.CycleRecurrenceStore

/**
 * The statements behind [CycleRecurrenceStore], with `?` placeholders in
 * the order listed per statement. The interval binds as whole milliseconds
 * or null.
 *
 * The statements that return rows return the type, enabled, cron and zone
 * columns, the interval in milliseconds as [EVERY_MILLIS] and the months
 * of the interval, years counted as twelve, as [EVERY_MONTHS].
 *
 * @property setRecurrence binds type, enabled, the interval, cron, zone; inserts or updates.
 * @property seedRecurrence binds the same; inserts unless the type has a row.
 * @property removeRecurrence binds type.
 * @property recurrences binds nothing; returns every row, by type.
 * @property typesToPlanFor binds the types as a string array, then the prefix of the creator; returns the type
 *   column of those whose row is switched on and that have no cycle of their type, with the prefix and the
 *   type as creator, that has not ended, by type.
 * @property lockEnabled binds type; locks the row until the transaction ends if it is switched on, skipping a
 *   row another transaction holds, and returns it.
 */
public class CycleRecurrenceSql(
    public val setRecurrence: String,
    public val seedRecurrence: String,
    public val removeRecurrence: String,
    public val recurrences: String,
    public val typesToPlanFor: String,
    public val lockEnabled: String,
) {
    public companion object {
        /** The column alias the interval is returned under, in milliseconds. */
        public const val EVERY_MILLIS: String = "every_millis"

        /** The column alias the months of the interval are returned under. */
        public const val EVERY_MONTHS: String = "every_months"
    }
}
