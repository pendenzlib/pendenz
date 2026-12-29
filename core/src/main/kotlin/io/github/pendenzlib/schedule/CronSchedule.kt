package io.github.pendenzlib.schedule

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.Month
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * A five-field cron expression, see [Schedule.cron]. Fire times are local
 * times in [zone]; [calculateNextFireTime] walks the days from its argument on and takes
 * the first matching minute whose instant lies after the argument.
 *
 * @param expression minute, hour, day of month, month and day of week, separated by whitespace.
 * @param zone the time zone the expression is meant in; a change of the clocks there moves the instants.
 */
internal class CronSchedule(
    private val expression: String,
    private val zone: ZoneId,
) : Schedule {
    private val fields: List<String> =
        expression.trim().split(WHITESPACE).also {
            require(it.size == FIELD_COUNT) {
                "cron expression '$expression' needs five fields: minute, hour, day of month, month, day of week"
            }
        }

    private val minutes = parseField(MINUTE)
    private val hours = parseField(HOUR)
    private val daysOfMonth = parseField(DAY_OF_MONTH)
    private val months = parseField(MONTH)

    // Sunday is 0 and 7; the lookup uses 0
    private val daysOfWeek = parseField(DAY_OF_WEEK).also { if (it[DAYS_PER_WEEK]) it[0] = true }

    /** Both day fields restricted: either matching is enough, as in Vixie cron. */
    private val matchesEitherDay = listOf(DAY_OF_MONTH, DAY_OF_WEEK).none { fields[it.position].startsWith('*') }

    init {
        require(canFire()) { "cron expression '$expression' names a day that does not exist" }
    }

    private fun parseField(field: CronFieldDefinition): BooleanArray =
        try {
            field.parse(fields[field.position])
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("cron expression '$expression': ${e.message}", e)
        }

    override fun calculateNextFireTime(referenceTime: Instant): Instant? {
        val start =
            referenceTime
                .atZone(zone)
                .toLocalDateTime()
                .truncatedTo(ChronoUnit.MINUTES)
                .plusMinutes(1)
        var date = start.toLocalDate()
        repeat(SEARCH_DAYS) {
            if (matches(date)) {
                val startTime = if (date == start.toLocalDate()) start.toLocalTime() else LocalTime.MIDNIGHT
                findFirstFireTimeOn(date, startTime, referenceTime)?.let { return it }
            }
            date = date.plusDays(1)
        }
        return null
    }

    /** The first matching minute on [date] from [startTime] on whose instant lies after [referenceTime]. */
    private fun findFirstFireTimeOn(
        date: LocalDate,
        startTime: LocalTime,
        referenceTime: Instant,
    ): Instant? {
        for (hour in (startTime.hour until HOURS_PER_DAY).filter { hours[it] }) {
            val firstMinute = if (hour == startTime.hour) startTime.minute else 0
            for (minute in (firstMinute until MINUTES_PER_HOUR).filter { minutes[it] }) {
                // A time in the autumn overlap resolves to its earlier instant, which may lie before after
                val instant = LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant()
                if (instant.isAfter(referenceTime)) return instant
            }
        }
        return null
    }

    private fun matches(date: LocalDate): Boolean {
        if (!months[date.monthValue]) return false
        val dayOfMonth = daysOfMonth[date.dayOfMonth]
        val dayOfWeek = daysOfWeek[date.dayOfWeek.value % DAYS_PER_WEEK]
        return if (matchesEitherDay) dayOfMonth || dayOfWeek else dayOfMonth && dayOfWeek
    }

    /** False when the day of month never occurs in the selected months, say 30 February. */
    private fun canFire(): Boolean =
        matchesEitherDay ||
            Month.entries.any { month ->
                months[month.value] && (1..month.maxLength()).any { day -> daysOfMonth[day] }
            }

    override fun toString(): String = "Schedule.cron(\"$expression\", $zone)"

    /**
     * The range and names of one field.
     *
     * @property name the name of the field in the message of a refusal, such as `month`.
     * @property position where the field stands in the expression, counted from 0.
     * @property min the smallest value the field takes.
     * @property max the largest value the field takes.
     * @property names the words that may stand for a value, in the order of the values; empty when only numbers are
     *   allowed.
     * @property firstNameValue the value of the first of [names]; the ones behind it count up.
     */
    private class CronFieldDefinition(
        val name: String,
        val position: Int,
        val min: Int,
        val max: Int,
        val names: List<String> = emptyList(),
        val firstNameValue: Int = 0,
    ) {
        /** Which values [text] selects, indexed by value; index 0 unused for fields starting at 1. */
        fun parse(text: String): BooleanArray {
            val selectedValues = BooleanArray(max + 1)
            text.split(',').forEach { item -> parseItem(item, selectedValues) }
            return selectedValues
        }

        private fun parseItem(
            item: String,
            selectedValues: BooleanArray,
        ) {
            val (range, stepText) = item.split('/', limit = 2).let { it[0] to it.getOrNull(1) }
            val step = stepText?.let { parseNumber(it, 1, Int.MAX_VALUE) } ?: 1
            val (first, last) =
                when {
                    range == "*" -> min to max
                    '-' in range -> range.split('-', limit = 2).let { parseValue(it[0]) to parseValue(it[1]) }
                    stepText != null -> parseValue(range) to max
                    else -> parseValue(range).let { it to it }
                }
            require(first <= last) { "$name: range '$range' runs backwards" }
            for (value in first..last step step) selectedValues[value] = true
        }

        private fun parseValue(text: String): Int {
            val index = names.indexOf(text.uppercase())
            return if (index >= 0) index + firstNameValue else parseNumber(text, min, max)
        }

        private fun parseNumber(
            text: String,
            low: Int,
            high: Int,
        ): Int {
            val value = requireNotNull(text.toIntOrNull()) { "$name: '$text' is not a number" }
            require(value in low..high) { "$name: $value is outside $low-$high" }
            return value
        }
    }

    companion object {
        private const val MINUTES_PER_HOUR = 60
        private const val HOURS_PER_DAY = 24
        private const val DAYS_PER_WEEK = 7
        private const val FIELD_COUNT = 5

        /** Nine years: a schedule for 29 February may wait eight, across a century that is not a leap year. */
        private const val SEARCH_DAYS = 9 * 366

        private val WHITESPACE = Regex("\\s+")

        private val MINUTE = CronFieldDefinition("minute", 0, 0, MINUTES_PER_HOUR - 1)
        private val HOUR = CronFieldDefinition("hour", 1, 0, HOURS_PER_DAY - 1)
        private val DAY_OF_MONTH = CronFieldDefinition("day of month", 2, 1, 31)
        private val MONTH =
            CronFieldDefinition("month", 3, 1, 12, Month.entries.map { it.name.take(3) }, firstNameValue = 1)
        private val DAY_OF_WEEK =
            CronFieldDefinition(
                "day of week",
                4,
                0,
                DAYS_PER_WEEK,
                listOf("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"),
            )
    }
}
