package io.github.pendenzlib.worker

import io.github.pendenzlib.PauseState
import org.slf4j.LoggerFactory

/**
 * Says in the log what a worker leaves alone because of a pause (ADR 0087): one line at INFO when that differs from
 * its last poll. Called by the coroutine that polls.
 *
 * @param workerId names the worker in the log.
 */
internal class PauseLogWriter(
    private val workerId: String,
) {
    private val log = LoggerFactory.getLogger(PauseLogWriter::class.java)
    private var lastState = PauseState.NONE

    fun writeWhenChanged(state: PauseState) {
        if (state == lastState) return
        lastState = state
        when {
            state.isQueuePaused && state.pausedTypes.isEmpty() -> {
                log.info("worker {} claims no tasks: the queue is paused", workerId)
            }

            state.isQueuePaused -> {
                log.info(
                    "worker {} claims no tasks: the queue is paused, and the types {} have a pause of their own",
                    workerId,
                    state.pausedTypes.sorted(),
                )
            }

            state.pausedTypes.isEmpty() -> {
                log.info("worker {} claims again: none of its types is paused", workerId)
            }

            else -> {
                log.info("worker {} claims no tasks of the paused types {}", workerId, state.pausedTypes.sorted())
            }
        }
    }
}
