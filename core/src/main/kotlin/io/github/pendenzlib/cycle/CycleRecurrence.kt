package io.github.pendenzlib.cycle

import io.github.pendenzlib.schedule.Schedule
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The rule by which the cycles of a task type recur (ADR 0059): so long
 * after the end of the last one, or at the fire times of a cron
 * expression. A queue with `enableRecurringCycles()` keeps one planned
 * cycle ahead for every rule that is switched on.
 */
public sealed interface CycleRecurrence {
    /** The next cycle starts [every] after the end of the last one. */
    public class AfterEnd internal constructor(
        public val every: Duration,
    ) : CycleRecurrence {
        init {
            require(every.toMillis() >= 1) { "every must be at least 1 ms, was $every" }
        }

        override fun equals(other: Any?): Boolean = other is AfterEnd && other.every == every

        override fun hashCode(): Int = every.hashCode()

        override fun toString(): String = "CycleRecurrence.afterEnd($every)"
    }

    /** Cycles start at the fire times of [expression], read in [zone]; the five fields of [Schedule.cron]. */
    public class Cron internal constructor(
        public val expression: String,
        public val zone: ZoneId,
    ) : CycleRecurrence {
        internal val schedule: Schedule = Schedule.cron(expression, zone)

        override fun equals(other: Any?): Boolean =
            other is Cron && other.expression == expression && other.zone == zone

        override fun hashCode(): Int = expression.hashCode() * 31 + zone.hashCode()

        override fun toString(): String = "CycleRecurrence.cron($expression, $zone)"
    }

    public companion object {
        /**
         * The next cycle starts [every] after the end of the last one.
         *
         * @throws IllegalArgumentException when [every] is shorter than a millisecond.
         */
        @JvmStatic
        public fun afterEnd(every: Duration): CycleRecurrence = AfterEnd(every)

        /**
         * Cycles start at the fire times of [expression] in [zone], UTC unless given.
         *
         * @throws IllegalArgumentException when [Schedule.cron] refuses the expression.
         */
        @JvmStatic
        @JvmOverloads
        public fun cron(
            expression: String,
            zone: ZoneId = ZoneOffset.UTC,
        ): CycleRecurrence = Cron(expression, zone)
    }
}

/**
 * One row of the recurrence table as it stands (ADR 0059). Operators write
 * the table with SQL, so a row can hold what no rule can be read from;
 * [recurrence] tells.
 *
 * @property type the name of the task type.
 * @property enabled whether the recurrence plans cycles.
 * @property every the interval of the row, or null.
 * @property cron the cron expression of the row, or null.
 * @property zone the time zone of the row, or null.
 * @property everyByCalendar whether the interval of the row has months or years, whose length depends on a
 *   date; [every] is then not what the row means.
 */
public class CycleRecurrenceSetting
    @JvmOverloads
    constructor(
        public val type: String,
        public val enabled: Boolean,
        public val every: Duration?,
        public val cron: String?,
        public val zone: String?,
        public val everyByCalendar: Boolean = false,
    ) {
        /**
         * The rule of the row.
         *
         * @throws IllegalArgumentException when the row has both an interval and a cron expression or
         *   neither, an interval with months or years or shorter than a millisecond, a cron expression that
         *   [Schedule.cron] refuses or a zone that is none.
         */
        public fun recurrence(): CycleRecurrence {
            require(!everyByCalendar) {
                "the recurrence of '$type' has an interval with months or years, which has no fixed length; " +
                    "use a cron expression"
            }
            require((every == null) != (cron == null)) {
                "the recurrence of '$type' needs either an interval or a cron expression, and not both"
            }
            if (every != null) return CycleRecurrence.afterEnd(every)
            val zoneId =
                try {
                    zone?.let { ZoneId.of(it) } ?: ZoneOffset.UTC
                } catch (e: DateTimeException) {
                    throw IllegalArgumentException(
                        "the recurrence of '$type' has the zone '$zone', which is none; " +
                            "write an id that java.time.ZoneId knows, such as 'Europe/Berlin'",
                        e,
                    )
                }
            return CycleRecurrence.cron(checkNotNull(cron), zoneId)
        }

        override fun toString(): String =
            "CycleRecurrenceSetting(type=$type, enabled=$enabled, every=$every, cron=$cron, zone=$zone)"

        internal companion object {
            fun of(
                type: String,
                recurrence: CycleRecurrence,
                enabled: Boolean,
            ): CycleRecurrenceSetting =
                when (recurrence) {
                    is CycleRecurrence.AfterEnd -> {
                        CycleRecurrenceSetting(type, enabled, recurrence.every, null, null)
                    }

                    is CycleRecurrence.Cron -> {
                        CycleRecurrenceSetting(type, enabled, null, recurrence.expression, recurrence.zone.id)
                    }
                }
        }
    }

/**
 * The `recurrence:` prefix that marks the cycles of a recurrence, and
 * their tasks, in `created_by`; nobody else may use it (ADR 0059).
 */
internal object RecurrenceMark {
    const val PREFIX: String = "recurrence:"

    /** The creator of every cycle the recurrence of [type] plans; it finds them in the table. */
    fun creator(type: String): String = PREFIX + type

    fun requireNotReserved(
        what: String,
        value: String?,
    ) {
        require(value?.startsWith(PREFIX) != true) {
            "$what '$value' starts with '$PREFIX', which the recurrences of cycles reserve"
        }
    }
}

/**
 * When the next cycle starts by this rule, at [now] (ADR 0059). [last] is the cycle of the recurrence
 * that was created last and [lastEnd] the latest end of any of its cycles; both are null for the first
 * cycle. The two can come from different cycles: one that a restart made ACTIVE again ends after a
 * cycle that was planned behind it and called off.
 */
internal fun CycleRecurrence.nextStart(
    last: CycleRecord<*>?,
    lastEnd: Instant?,
    now: Instant,
): Instant =
    when (this) {
        is CycleRecurrence.AfterEnd -> {
            lastEnd?.plus(every) ?: now
        }

        is CycleRecurrence.Cron -> {
            // After the fire time the last cycle was planned for, so one that was called off is not planned again
            val after = last?.startsAt?.takeIf { it.isAfter(now) } ?: now
            checkNotNull(schedule.next(after)) { "the cron expression '$expression' has no fire time after $after" }
        }
    }
