package io.github.pendenzlib.schedule

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskRecord
import java.time.Instant

/**
 * Where a schedule stands, as [Pendenz.readSchedules] reads it from the table
 * (ADR 0034). Both records are ordinary occurrences: tasks of [taskType]
 * created by the schedule.
 *
 * @property name the schedule's name, as registered on the builder.
 * @property taskType the task type it enqueues.
 * @property latestOccurrence the newest occurrence, or null when there is none.
 * @property lastSucceededOccurrence the newest occurrence that ended `SUCCEEDED`, or null when none did or retention
 *   removed it.
 */
public class ScheduleState<ID : Any>(
    public val name: String,
    public val taskType: String,
    public val latestOccurrence: TaskRecord<ID>?,
    public val lastSucceededOccurrence: TaskRecord<ID>?,
) {
    /**
     * The run time of [latestOccurrence] while it is open: it will still run, or is on
     * hold. Null when no occurrence is open: before the first check,
     * when the series is broken and no check has repaired it yet, or when
     * the schedule has ended (ADR 0033). It lies in the past while the occurrence waits for a worker or behind
     * a block of its resource; when its handler reported that resource, it is the time of the report (ADR 0078).
     */
    public val nextRunTime: Instant?
        get() = latestOccurrence?.takeIf { it.status in ScheduleOccurrencePlanner.OPEN_STATUSES }?.runAt

    override fun toString(): String =
        "ScheduleState(name=$name, taskType=$taskType, nextRunTime=$nextRunTime, " +
            "lastSucceededOccurrence=${lastSucceededOccurrence?.finishedAt})"
}
