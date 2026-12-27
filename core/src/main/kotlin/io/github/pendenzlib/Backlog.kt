package io.github.pendenzlib

import java.time.Instant

/**
 * What the table holds for one task type that is not finished yet, as
 * [Pendenz.readBacklog] reads it. Final rows are not counted: they grow without
 * bound, and retention removes them (ADR 0011).
 *
 * @property type the task type.
 * @property countByStatus how many tasks are in each status that is not finished; every such status is present,
 *   0 when none.
 * @property oldestDueAt the run time of the task that has waited longest for a worker: a `PENDING` task, or a
 *   `SCHEDULED` one whose run time has passed but that no poll has promoted yet. Null when
 *   nothing is due.
 */
public class Backlog(
    public val type: String,
    public val countByStatus: Map<TaskStatus, Long>,
    public val oldestDueAt: Instant?,
) {
    /** How many tasks of [type] are in [status]; 0 for a finished status. */
    public fun getCount(status: TaskStatus): Long = countByStatus[status] ?: 0

    override fun toString(): String = "Backlog(type=$type, countByStatus=$countByStatus, oldestDueAt=$oldestDueAt)"

    internal companion object {
        /** The statuses a backlog counts: every one that is not finished. */
        val COUNTED_STATUSES: List<TaskStatus> = TaskStatus.entries.filterNot { it.isFinished }

        /** The statuses of a task that waits for a worker once its run time has passed. */
        val WAITING_STATUSES: Set<TaskStatus> = setOf(TaskStatus.PENDING, TaskStatus.SCHEDULED)

        /** Builds one backlog per type from counts per type and status, sorted by type. */
        fun of(rows: List<BacklogCountRow>): List<Backlog> =
            rows.groupBy { it.type }.toSortedMap().map { (type, ofType) ->
                Backlog(
                    type = type,
                    countByStatus = COUNTED_STATUSES.associateWith { status -> ofType.countOf(status) },
                    oldestDueAt =
                        ofType
                            .filter { it.status in WAITING_STATUSES }
                            .mapNotNull { it.oldestDueAt }
                            .minOrNull(),
                )
            }

        private fun List<BacklogCountRow>.countOf(status: TaskStatus): Long =
            filter { it.status == status }.sumOf { it.count }
    }

    /** One `GROUP BY` row: the count of [type] in [status], and the earliest due run time among them. */
    internal class BacklogCountRow(
        val type: String,
        val status: TaskStatus,
        val count: Long,
        val oldestDueAt: Instant?,
    )
}
