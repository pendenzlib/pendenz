package io.github.pendenzlib.javaapi

import io.github.pendenzlib.javaapi.BlockingCallUtils.stopAndJoin
import kotlinx.coroutines.Job

/**
 * A running worker. [close] stops it the graceful way (ADR 0005): no new
 * claims, running handlers get the shutdown timeout, then the call returns.
 *
 * @param workerJob the job of the worker's coroutine; it ends once the worker has stopped.
 */
public class WorkerHandle internal constructor(
    private val workerJob: Job,
) : AutoCloseable {
    /** Set before the worker is told to stop, so that its end is known to be wanted. */
    @Volatile
    internal var isStopRequested: Boolean = false
        private set

    /** Whether the worker is still polling. */
    public val isRunning: Boolean
        get() = workerJob.isActive

    /**
     * Stops the worker and waits until it has stopped. Same as [close]. On a thread that is interrupted the
     * worker is told to stop and the call throws without waiting for it.
     */
    public fun stop() {
        isStopRequested = true
        stopAndJoin(workerJob)
    }

    override fun close(): Unit = stop()
}
