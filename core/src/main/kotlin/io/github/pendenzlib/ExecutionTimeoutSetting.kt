package io.github.pendenzlib

import io.github.pendenzlib.store.jdbc.ExecutionTimeoutSql
import java.time.Duration

/**
 * One row of the execution timeout table as it stands (ADR 0060).
 * Operators write the table with SQL, so a row can hold what a worker
 * cannot use; [isUsable] tells.
 *
 * @property taskType the name of the task type.
 * @property timeout how long one run of a handler of the type may take.
 * @property isCalendarBased whether the interval of the row has months or years, whose length depends on a date;
 *   [timeout] is then not what the row means.
 */
public class ExecutionTimeoutSetting
    @JvmOverloads
    constructor(
        public val taskType: String,
        public val timeout: Duration,
        public val isCalendarBased: Boolean = false,
    ) {
        /**
         * Whether a worker runs tasks of the type under [timeout]: it is at least one millisecond and has a
         * fixed length. Otherwise the worker skips the row and the timeout from code applies.
         */
        public val isUsable: Boolean
            get() = !isCalendarBased && timeout >= MIN_TIMEOUT

        override fun toString(): String =
            "ExecutionTimeoutSetting(taskType=$taskType, timeout=$timeout, isCalendarBased=$isCalendarBased)"

        internal companion object {
            /** The bound of ADR 0039: `withTimeout` counts in whole milliseconds. */
            val MIN_TIMEOUT: Duration = Duration.ofMillis(1)

            /**
             * What `setExecutionTimeout` takes at most and what a longer row is read as: a hundred thousand
             * years of 365 days, which fits a `bigint` of microseconds.
             */
            val MAX_TIMEOUT: Duration = Duration.ofSeconds(ExecutionTimeoutSql.MAX_TIMEOUT_SECONDS)
        }
    }
