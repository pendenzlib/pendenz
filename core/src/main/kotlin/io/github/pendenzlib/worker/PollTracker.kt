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
 */
internal class PollTracker(
    private val clock: Clock,
) {
    private class Polls(
        /** [System.nanoTime] at the start of the first poll since the last success; null when none is open. */
        val openSince: Long?,
        val lastSucceededAt: Instant?,
    )

    @Volatile
    private var polls = Polls(openSince = System.nanoTime(), lastSucceededAt = null)

    /** A poll begins; after one that failed, the time goes on from that one's start. */
    fun recordStart() {
        val before = polls
        if (before.openSince == null) polls = Polls(System.nanoTime(), before.lastSucceededAt)
    }

    fun recordSuccess() {
        polls = Polls(openSince = null, lastSucceededAt = clock.instant())
    }

    /** The worker was told to stop and polls no more: a series of failed polls ends without a success. */
    fun recordStop() {
        polls = Polls(openSince = null, lastSucceededAt = polls.lastSucceededAt)
    }

    /** The state of a worker with this tracker. */
    fun createState(
        workerId: String,
        startedAt: Instant,
        pollInterval: Duration,
    ): WorkerState {
        val current = polls
        val open = current.openSince?.let { Duration.ofNanos(System.nanoTime() - it) } ?: Duration.ZERO
        return WorkerState(workerId, startedAt, pollInterval, current.lastSucceededAt, open)
    }
}
