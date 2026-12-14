package io.github.pendenzlib.javaapi

import kotlinx.coroutines.Job

/**
 * A running worker. [close] stops it the graceful way (ADR 0005): no new
 * claims, running handlers get the shutdown timeout, then the call returns.
 */
public class WorkerHandle internal constructor(
    private val job: Job,
) : AutoCloseable {
    /** Whether the worker is still polling. */
    public val isRunning: Boolean
        get() = job.isActive

    /**
     * Stops the worker and waits until it has stopped. Same as [close]. On a thread that is interrupted the
     * worker is told to stop and the call throws without waiting for it.
     */
    public fun stop() {
        // Cancelled before the wait, so that the worker stops also when the wait is cut off by an interrupt.
        job.cancel()
        blocking { job.join() }
    }

    override fun close(): Unit = stop()
}
