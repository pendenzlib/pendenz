package io.github.pendenzlib.cycle

import io.github.pendenzlib.schedule.Schedule
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * The rule by which the cycles of a task type recur (ADR 0059, ADR 0069):
 * so long after the end of the last one, at an anchor and every interval
 * after it, or at the fire times of a cron expression. A queue with
 * `enableRecurringCycles()` keeps one planned cycle ahead for every rule
 * that is switched on.
 */
public sealed interface CycleRecurrence {
    /**
     * The next cycle starts [interval] after the end of the last one.
     *
     * @property interval the time between an end and the next start, in whole milliseconds.
     */
    public class AfterEnd internal constructor(
        interval: Duration,
    ) : CycleRecurrence {
        public val interval: Duration = interval.truncateToMillis()

        init {
            require(this.interval.toMillis() >= 1) { "interval must be at least 1 ms, was $interval" }
        }

        override fun equals(other: Any?): Boolean = other is AfterEnd && other.interval == interval

        override fun hashCode(): Int = interval.hashCode()

        override fun toString(): String = "CycleRecurrence.afterEnd($interval)"
    }

    /**
     * Cycles start at [anchor] and every [interval] after it, whatever the length of a run (ADR 0069). No
     * cycle starts before the anchor. The interval has a fixed length: a day is 24 hours, in no zone.
     *
     * @property interval the distance between two starts, in whole milliseconds.
     * @property anchor the first start, in whole microseconds.
     */
    public class AtInterval internal constructor(
        interval: Duration,
        anchor: Instant,
    ) : CycleRecurrence {
        public val interval: Duration = interval.truncateToMillis()
        public val anchor: Instant = anchor.truncatedTo(ChronoUnit.MICROS)

        private val grid: Schedule

        init {
            require(this.interval.toMillis() >= 1) { "interval must be at least 1 ms, was $interval" }
            grid = Schedule.every(this.interval, this.anchor)
        }

        /** The first start after [referenceTime]: the anchor while it lies ahead, a time on the grid from then on. */
        internal fun calculateNextStart(referenceTime: Instant): Instant =
            if (anchor.isAfter(referenceTime)) anchor else checkNotNull(grid.calculateNextFireTime(referenceTime))

        override fun equals(other: Any?): Boolean =
            other is AtInterval && other.interval == interval && other.anchor == anchor

        override fun hashCode(): Int = interval.hashCode() * 31 + anchor.hashCode()

        override fun toString(): String = "CycleRecurrence.atInterval($interval, $anchor)"
    }

    /**
     * Cycles start at the fire times of [expression], read in [zone]; the five fields of [Schedule.cron].
     *
     * @property expression minute, hour, day of month, month and day of week, separated by whitespace.
     * @property zone the time zone the expression is meant in.
     */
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
         * The next cycle starts [interval] after the end of the last one. The interval is cut to whole
         * milliseconds, which is what a row holds.
         *
         * @throws IllegalArgumentException when [interval] is shorter than a millisecond.
         */
        @JvmStatic
        public fun afterEnd(interval: Duration): CycleRecurrence = AfterEnd(interval)

        /**
         * Cycles start at [anchor] and every [interval] after it. The next start does not move with the
         * length of a run; a run that is longer than the interval skips the times it runs over. No cycle
         * starts before the anchor, which is where this differs from [Schedule.every]. The interval is cut
         * to whole milliseconds and the anchor to whole microseconds, which is what a row holds.
         *
         * @throws IllegalArgumentException when [interval] is shorter than a millisecond.
         */
        @JvmStatic
        public fun atInterval(
            interval: Duration,
            anchor: Instant,
        ): CycleRecurrence = AtInterval(interval, anchor)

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
 * One row of the recurrence table as it stands (ADR 0059, ADR 0069). Operators write
 * the table with SQL, so a row can hold what no rule can be read from;
 * [toRecurrence] tells.
 *
 * @property taskType the name of the task type.
 * @property enabled whether the recurrence plans cycles.
 * @property interval the interval of the row, or null.
 * @property cron the cron expression of the row, or null.
 * @property zone the time zone of the row, or null.
 * @property isIntervalCalendarBased whether the interval of the row has months or years, whose length depends on a
 *   date; [interval] is then not what the row means.
 * @property anchor the anchor of the row, or null. Beside an [interval] it makes the rule "at the anchor and
 *   every interval after it" (ADR 0069); an [interval] without it is "so long after the end".
 */
public class CycleRecurrenceSetting
    @JvmOverloads
    constructor(
        public val taskType: String,
        public val enabled: Boolean,
        public val interval: Duration?,
        public val cron: String?,
        public val zone: String?,
        public val isIntervalCalendarBased: Boolean = false,
        public val anchor: Instant? = null,
    ) {
        /**
         * The rule of the row.
         *
         * @throws IllegalArgumentException when the row has both an interval and a cron expression or
         *   neither, an interval with months or years or shorter than a millisecond, an anchor beside a cron
         *   expression, a cron expression that [Schedule.cron] refuses or a zone that is none.
         */
        public fun toRecurrence(): CycleRecurrence {
            require(!isIntervalCalendarBased) {
                "the recurrence of '$taskType' has an interval with months or years, which has no fixed length; " +
                    "use a cron expression"
            }
            require((interval == null) != (cron == null)) {
                "the recurrence of '$taskType' needs either an interval or a cron expression, and not both"
            }
            require(anchor == null || interval != null) {
                "the recurrence of '$taskType' has an anchor beside a cron expression; an anchor belongs to an interval"
            }
            if (interval != null) {
                return anchor?.let { CycleRecurrence.atInterval(interval, it) } ?: CycleRecurrence.afterEnd(interval)
            }
            val zoneId =
                try {
                    zone?.let { ZoneId.of(it) } ?: ZoneOffset.UTC
                } catch (exception: DateTimeException) {
                    throw IllegalArgumentException(
                        "the recurrence of '$taskType' has the zone '$zone', which is none; " +
                            "write an id that java.time.ZoneId knows, such as 'Europe/Berlin'",
                        exception,
                    )
                }
            return CycleRecurrence.cron(checkNotNull(cron), zoneId)
        }

        override fun toString(): String =
            "CycleRecurrenceSetting(taskType=$taskType, enabled=$enabled, interval=$interval, anchor=$anchor, " +
                "cron=$cron, zone=$zone)"

        internal companion object {
            /**
             * The row for [recurrence], the rule by which the cycles of [taskType] recur; the pass plans by it while
             * [enabled].
             */
            fun of(
                taskType: String,
                recurrence: CycleRecurrence,
                enabled: Boolean,
            ): CycleRecurrenceSetting =
                when (recurrence) {
                    is CycleRecurrence.AfterEnd -> {
                        CycleRecurrenceSetting(taskType, enabled, recurrence.interval, null, null)
                    }

                    is CycleRecurrence.AtInterval -> {
                        CycleRecurrenceSetting(
                            taskType,
                            enabled,
                            recurrence.interval,
                            null,
                            null,
                            anchor = recurrence.anchor,
                        )
                    }

                    is CycleRecurrence.Cron -> {
                        CycleRecurrenceSetting(taskType, enabled, null, recurrence.expression, recurrence.zone.id)
                    }
                }
        }
    }

/** What a row of the recurrence table keeps of an interval: the column is read and written in milliseconds. */
private fun Duration.truncateToMillis(): Duration = Duration.ofMillis(toMillis())

/**
 * The `recurrence:` prefix that marks the cycles of a recurrence, and
 * their tasks, in `created_by`; nobody else may use it (ADR 0059).
 */
internal object RecurrenceCreatorUtils {
    const val CREATOR_PREFIX: String = "recurrence:"

    /** The creator of every cycle the recurrence of [taskType] plans; it finds them in the table. */
    fun formatCreator(taskType: String): String = CREATOR_PREFIX + taskType

    fun requireUnreservedPrefix(
        valueName: String,
        value: String?,
    ) {
        require(value?.startsWith(CREATOR_PREFIX) != true) {
            "$valueName '$value' starts with '$CREATOR_PREFIX', which the recurrences of cycles reserve"
        }
    }
}

/**
 * When the next cycle starts by this rule, at [now] (ADR 0059, ADR 0069). [lastCycle] is the cycle of the recurrence
 * that was created last and [lastEnd] the latest end of any of its cycles; both are null for the first
 * cycle. The two can come from different cycles: one that a restart made ACTIVE again ends after a
 * cycle that was planned behind it and called off.
 */
internal fun CycleRecurrence.calculateNextStart(
    lastCycle: CycleRecord<*>?,
    lastEnd: Instant?,
    now: Instant,
): Instant {
    // After the time the last cycle was planned for, so one that was called off is not planned again
    val referenceTime = lastCycle?.startsAt?.takeIf { it.isAfter(now) } ?: now
    return when (this) {
        is CycleRecurrence.AfterEnd -> {
            lastEnd?.plus(interval) ?: now
        }

        is CycleRecurrence.AtInterval -> {
            calculateNextStart(referenceTime)
        }

        is CycleRecurrence.Cron -> {
            checkNotNull(schedule.calculateNextFireTime(referenceTime)) {
                "the cron expression '$expression' has no fire time after $referenceTime"
            }
        }
    }
}
