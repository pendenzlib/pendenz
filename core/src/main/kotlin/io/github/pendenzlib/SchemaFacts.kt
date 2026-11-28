package io.github.pendenzlib

import java.time.Instant

/**
 * What a queue knows of the values it will write into its tables, for the
 * check of their columns (ADR 0051).
 *
 * @property workerId what the queue writes into the lock column.
 * @property typeNames the registered task types.
 * @property scheduleCreators the creator of every schedule's occurrences, `schedule:` and its name.
 * @property fixedResources the resource names fixed on registered task types.
 * @property describesErrorsByDefault false when the application writes the error text itself (ADR 0043).
 */
internal class SchemaFacts(
    val workerId: String,
    val typeNames: Set<String>,
    val scheduleCreators: List<String>,
    val fixedResources: List<String>,
    val describesErrorsByDefault: Boolean,
) {
    /** The longest idempotency key of a schedule's occurrence: the creator, `@` and the fire time. */
    val longestScheduleKey: Int? = scheduleCreators.maxOfOrNull { it.length + 1 + LONGEST_INSTANT }

    /**
     * How long the default text of an expired lock is when the worker that
     * held it has an id as long as this queue's. An estimate: the text names
     * the other worker.
     */
    val expiredLockText: Int = LockExpiredException(workerId, SAMPLE).toString().length

    companion object {
        /** `Instant.toString()` with nanoseconds, for a year of four digits. */
        const val LONGEST_INSTANT = 30

        private val SAMPLE: Instant = Instant.parse("2026-12-31T23:59:59.123456789Z")

        /** What ADR 0049 writes for an expired lock when the table refuses the text. */
        val EXPIRED_LOCK_CLASS_NAME: String = LockExpiredException::class.java.name
    }
}
