package io.github.pendenzlib

import java.time.Instant

/**
 * What a queue knows of the values it will write into its tables, for the
 * check of their columns (ADR 0051).
 *
 * @property workerId what the queue writes into the lock column.
 * @property typeNames the registered task types.
 * @property payloadColumns the payload columns of the registered task types.
 * @property scheduleCreators the creator of every schedule's occurrences, `schedule:` and its name.
 * @property maxScheduleKeyLength how long the longest idempotency key of a schedule's next occurrences is; null without
 *   a schedule.
 * @property fixedResourceNames the resource names fixed on registered task types; every task of such a type has one.
 * @property seededLimitNames the names of the limits the queue seeds when a worker starts, fixed names and patterns.
 * @property seededRateNames the names of the rates the queue seeds when a worker starts.
 * @property describesErrorsByDefault false when the application writes the error text itself (ADR 0043).
 * @property seededRecurrenceTypes the names of the task types whose recurrence the queue seeds.
 * @property recurringTypes the names of the task types with a cycle source, for which an operator may set a recurrence;
 *   empty on a queue without recurrences.
 * @property successorCreators the creator of the cycles each rule of `cycleAfter` plans, `successor:` and the
 *   type of the predecessor (ADR 0067).
 */
@Suppress("LongParameterList") // one parameter per kind of value the check compares
internal class SchemaCheckInput(
    val workerId: String,
    val typeNames: Set<String>,
    val payloadColumns: List<String>,
    val scheduleCreators: List<String>,
    val maxScheduleKeyLength: Int?,
    val fixedResourceNames: List<String>,
    val seededLimitNames: List<String>,
    val seededRateNames: List<String>,
    val describesErrorsByDefault: Boolean,
    val seededRecurrenceTypes: List<String> = emptyList(),
    val recurringTypes: List<String> = emptyList(),
    val successorCreators: List<String> = emptyList(),
) {
    /**
     * How long the default text of an expired lock is when the worker that
     * held it has an id as long as this queue's. An estimate: the text names
     * the other worker. Its deadline is read from a `timestamptz` column,
     * which keeps microseconds.
     */
    val expiredLockTextLength: Int = LockExpiredException(workerId, SAMPLE_TIMESTAMP).toString().length

    companion object {
        private val SAMPLE_TIMESTAMP: Instant = Instant.parse("2026-12-31T23:59:59.123456Z")

        /** What ADR 0049 writes for an expired lock when the table refuses the text. */
        val EXPIRED_LOCK_CLASS_NAME: String = LockExpiredException::class.java.name
    }
}
