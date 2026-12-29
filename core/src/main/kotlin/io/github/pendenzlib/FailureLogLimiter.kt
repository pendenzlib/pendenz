package io.github.pendenzlib

import java.time.Duration

/**
 * Decides which failures of the steps a worker repeats are logged (ADR 0065): each step writes its entry
 * at most once per [interval], and the failures in between are counted, so that the next entry, or the line
 * of a run without a failure, can say how many were left out. Nothing about a failure is compared.
 *
 * The interval is elapsed time, as the pauses between the steps are, and not the queue's clock: a clock that
 * stands still would let the first failure through and no other. An interval of zero logs every failure and
 * keeps no state.
 *
 * One object per worker and component. The steps of a component run one after the other; the lock is for a
 * dispatcher that moves a coroutine between threads.
 *
 * @param interval how long a step writes no second entry after one; zero logs every failure.
 * @param nanoTime the elapsed time in nanoseconds; a test passes one it controls.
 */
internal class FailureLogLimiter(
    private val interval: Duration,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /**
     * @property loggedAtNanos when the step last wrote an entry, in the time of the limiter's `nanoTime`.
     * @property leftOutCount how many failures of the step came after that entry, were not logged and have not been
     *   reported by a success since.
     */
    private class StepLogState(
        var loggedAtNanos: Long,
        var leftOutCount: Long = 0,
    )

    private val stateByStep = HashMap<String, StepLogState>()

    /**
     * A failure of [step]. Returns how many failures were left out since the entry before when this one is
     * to be logged, and null when it is counted instead.
     */
    @Synchronized
    fun recordFailure(step: String): Long? {
        if (interval.isZero) return 0
        val now = nanoTime()
        val state = stateByStep[step]
        return when {
            state == null -> {
                stateByStep[step] = StepLogState(now)
                0
            }

            now - state.loggedAtNanos < interval.toNanos() -> {
                state.leftOutCount++
                null
            }

            else -> {
                state.leftOutCount.also {
                    state.loggedAtNanos = now
                    state.leftOutCount = 0
                }
            }
        }
    }

    /**
     * A run of [step] without a failure. Returns how many failures were left out since its last entry when
     * there were any, which is then worth a line, and null otherwise.
     */
    @Synchronized
    fun recordSuccess(step: String): Long? {
        val state = stateByStep[step] ?: return null
        return state.leftOutCount.takeIf { it > 0 }?.also { state.leftOutCount = 0 }
    }

    companion object {
        /** What the entry of a failure ends with: nothing, or the number of failures left out before it. */
        fun formatLeftOut(count: Long): String =
            if (count == 0L) "" else "; $count more failure(s) since the entry before were not logged"

        /** The end of the line a run without a failure writes. */
        const val RUNS_AGAIN: String = "{} failure(s) since the last entry were not logged"
    }
}
