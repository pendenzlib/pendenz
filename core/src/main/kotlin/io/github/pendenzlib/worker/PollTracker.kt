package io.github.pendenzlib.worker

import io.github.pendenzlib.WorkerState
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Keeps since when a poll of one worker is open and when the last one succeeded (ADR 0079). The first counts as
 * started with this object, so what a worker does before it is covered.
 *
 * The poll loop alone writes; any thread reads, and sees both values of one moment.
 *
 * @param clock gives the time of the last success, which is shown; how long a poll is open is measured without it.
 */
internal class PollTracker(
    private val clock: Clock,
) {
    /**
     * What is known of the polls at one moment; replaced as a whole.
     *
     * @property openSince [System.nanoTime] at the start of the first poll since the last success, or, until the first
     *   success, at the creation of the tracker, also between polls that failed; null when none is open: after a
     *   success until the next poll begins, and once the worker was told to stop.
     * @property lastSucceededAt when the last poll that succeeded ended; null before the first.
     */
    private class WorkerPollState(
        val openSince: Long?,
        val lastSucceededAt: Instant?,
    )

    @Volatile
    private var pollState = WorkerPollState(openSince = System.nanoTime(), lastSucceededAt = null)

    /** A poll begins; after one that failed, the time goes on from that one's start. */
    fun recordStart() {
        val before = pollState
        if (before.openSince == null) pollState = WorkerPollState(System.nanoTime(), before.lastSucceededAt)
    }

    fun recordSuccess() {
        pollState = WorkerPollState(openSince = null, lastSucceededAt = clock.instant())
    }

    /** The worker was told to stop and polls no more: a series of failed polls ends without a success. */
    fun recordStop() {
        pollState = WorkerPollState(openSince = null, lastSucceededAt = pollState.lastSucceededAt)
    }

    /**
     * What `getWorkerStates` reports of the worker whose polls this tracker records: the given values of the
     * worker, with when its last poll succeeded and for how long none has since.
     */
    fun createWorkerState(
        workerId: String,
        startedAt: Instant,
        pollInterval: Duration,
    ): WorkerState {
        val current = pollState
        val open = current.openSince?.let { Duration.ofNanos(System.nanoTime() - it) } ?: Duration.ZERO
        return WorkerState(workerId, startedAt, pollInterval, current.lastSucceededAt, open)
    }
}
