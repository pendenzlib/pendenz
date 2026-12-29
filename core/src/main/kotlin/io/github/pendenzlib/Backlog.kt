package io.github.pendenzlib

import java.time.Instant

/**
 * What the table holds for one task type that is not finished yet, as
 * [Pendenz.readBacklog] reads it. Final rows are not counted: they grow without
 * bound, and retention removes them (ADR 0011).
 *
 * @property taskType the name of the type whose tasks are counted.
 * @property countByStatus how many tasks are in each status that is not finished; every such status is present,
 *   0 when none.
 * @property oldestDueAt the run time of the task that has waited longest for a worker: a `PENDING` task, or a
 *   `SCHEDULED` one whose run time has passed but that no poll has promoted yet. Null when
 *   nothing is due.
 */
public class Backlog(
    public val taskType: String,
    public val countByStatus: Map<TaskStatus, Long>,
    public val oldestDueAt: Instant?,
) {
    /** How many tasks of [taskType] are in [status]; 0 for a finished status. */
    public fun getCount(status: TaskStatus): Long = countByStatus[status] ?: 0

    override fun toString(): String =
        "Backlog(taskType=$taskType, countByStatus=$countByStatus, oldestDueAt=$oldestDueAt)"

    internal companion object {
        /** The statuses a backlog counts: every one that is not finished. */
        val COUNTED_STATUSES: List<TaskStatus> = TaskStatus.entries.filterNot { it.isFinished }

        /** The statuses of a task that waits for a worker once its run time has passed. */
        val WAITING_STATUSES: Set<TaskStatus> = setOf(TaskStatus.PENDING, TaskStatus.SCHEDULED)

        /**
         * Builds one backlog per type from counts per type and status, sorted by type.
         *
         * @param rows the groups the store read, in any order; a type without a row gets no backlog.
         */
        fun of(rows: List<BacklogCountRow>): List<Backlog> =
            rows.groupBy { it.taskType }.toSortedMap().map { (type, ofType) ->
                Backlog(
                    taskType = type,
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

    /**
     * One `GROUP BY` row: the count of [taskType] in [status], and the earliest due run time among them.
     *
     * @property taskType the name of the type the group belongs to.
     * @property status the status the counted tasks have.
     * @property count how many tasks of the type are in the status.
     * @property oldestDueAt the earliest run time among them that has been reached; null when none is due.
     */
    internal class BacklogCountRow(
        val taskType: String,
        val status: TaskStatus,
        val count: Long,
        val oldestDueAt: Instant?,
    )
}
