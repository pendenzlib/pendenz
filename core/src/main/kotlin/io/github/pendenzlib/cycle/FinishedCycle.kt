package io.github.pendenzlib.cycle

import io.github.pendenzlib.listener.TaskListener
import java.time.Instant

/**
 * A cycle that the pass for cycles has marked FINISHED, as [TaskListener.onCycleFinished] reports it once the
 * finish has committed (ADR 0068). A cancel is not reported with it; the listener hears that as
 * [TaskListener.onCycleMoved].
 *
 * @property taskType the name of the cycle's task type.
 * @property finishedAt the time the pass gave the store for the finish; the row holds it in the precision of
 *   its column.
 * @property failedTaskCount how many tasks of the cycle were FAILED when it was marked. An operator who completes a
 *   failed task and retention, which removes failed tasks by type and age, lower the number: a cycle that ran
 *   longer than the retention of its tasks reports fewer failed tasks than it had.
 * @constructor The store builds the value for the cycles it finished. The constructor is public for a store
 *   of an application and for the test of a listener.
 */
public class FinishedCycle<ID : Any>(
    public val id: ID,
    public val taskType: String,
    public val finishedAt: Instant,
    public val failedTaskCount: Int,
) {
    override fun toString(): String =
        "FinishedCycle(id=$id, taskType=$taskType, finishedAt=$finishedAt, failedTaskCount=$failedTaskCount)"
}
