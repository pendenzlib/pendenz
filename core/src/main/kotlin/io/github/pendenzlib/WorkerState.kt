package io.github.pendenzlib

import java.time.Duration
import java.time.Instant

/**
 * What a running worker says about its polls, as [Pendenz.getWorkerStates] returns it (ADR 0079).
 *
 * A poll is open from its start until a poll succeeds: one that does not return, and every one of a series that
 * fails. The start of the worker counts as the start of its first poll. A worker that waits for work, or that runs as
 * many handlers as its `parallelism` allows, has no open poll, however long that lasts. Neither has one that was
 * stopped and waits for its running handlers.
 *
 * @property workerId the id of the queue's workers; two workers of one queue have the same.
 * @property startedAt when the worker was started, by the queue's clock.
 * @property pollInterval the [WorkerOptions.pollInterval] of the worker: the longest time from a poll that failed or
 *   found nothing to the next.
 * @property lastPollSucceededAt the end of the last successful poll, by the queue's clock; null before the first.
 * @property openPollDuration for how long a poll has been open, as elapsed time and not by the queue's clock; zero
 *   when none is.
 */
public class WorkerState(
    public val workerId: String,
    public val startedAt: Instant,
    public val pollInterval: Duration,
    public val lastPollSucceededAt: Instant?,
    public val openPollDuration: Duration,
) {
    override fun toString(): String =
        "WorkerState(workerId=$workerId, startedAt=$startedAt, pollInterval=$pollInterval, " +
            "lastPollSucceededAt=$lastPollSucceededAt, openPollDuration=$openPollDuration)"
}
