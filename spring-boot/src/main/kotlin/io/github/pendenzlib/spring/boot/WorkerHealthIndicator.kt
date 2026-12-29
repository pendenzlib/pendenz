package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.WorkerState
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import java.time.Duration

/**
 * Reports a worker that ended by itself, or whose polls have not succeeded for [pollTolerance] and one poll interval,
 * as `DOWN` (ADR 0079). It asks the queue object and sends no statement. Tasks that failed or wait do not count.
 *
 * The queue is looked up when the health is read: a listener or handler of it may itself need the health endpoint,
 * which needs this bean.
 *
 * The details name no exception: its message can quote the values of a row, and the endpoint may have more readers
 * than the log.
 *
 * @param pendenz the queue, looked up when the health is read.
 * @param workerLifecycle tells whether the worker runs, ended by itself, which is `DOWN`, or was not started or
 *   stopped, which is `UNKNOWN`.
 * @param pollTolerance how long polls may fail, beyond one poll interval, before the worker is `DOWN`.
 */
internal class WorkerHealthIndicator(
    private val pendenz: ObjectProvider<Pendenz<*>>,
    private val workerLifecycle: ObjectProvider<PendenzWorkerLifecycle>,
    private val pollTolerance: Duration,
) : HealthIndicator {
    override fun health(): Health =
        when (workerLifecycle.getObject().status) {
            WorkerLifecycleStatus.NOT_STARTED -> Health.unknown().withDetail(REASON, "not started").build()
            WorkerLifecycleStatus.STOPPED -> Health.unknown().withDetail(REASON, "stopped").build()
            WorkerLifecycleStatus.ENDED -> Health.down().withDetail(REASON, "worker ended").build()
            WorkerLifecycleStatus.RUNNING -> createPollHealth(pendenz.getObject().getWorkerStates())
        }

    private fun createPollHealth(workers: List<WorkerState>): Health {
        val overdue = workers.filter { isOverdue(it) }
        val health = if (overdue.isEmpty()) Health.up() else Health.down().withDetail(REASON, "no successful poll")
        // None is listed in the moment between the start and the worker's first step
        overdue.ifEmpty { workers }.maxByOrNull { it.openPollDuration }?.let { worker ->
            health.withDetail("worker", worker.workerId)
            worker.lastPollSucceededAt?.let { health.withDetail("lastPollSucceededAt", it.toString()) }
            health.withDetail("openPollDuration", worker.openPollDuration.toString())
        }
        return health.build()
    }

    /** After a poll that failed the next follows one interval later, so the interval is not part of the tolerance. */
    private fun isOverdue(worker: WorkerState): Boolean =
        worker.openPollDuration.minus(worker.pollInterval) > pollTolerance

    private companion object {
        const val REASON = "reason"
    }
}
