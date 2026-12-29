package io.github.pendenzlib.worker

import io.github.pendenzlib.RefusedWriteDetector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory

/**
 * Runs a write of a worker again for as long as it ends because it waited for a lock up to the limit of the
 * transaction. The wait says nothing about the write, and giving up would lose the outcome of a run or the
 * return of a task (ADR 0084).
 *
 * @param workerId names the worker in the log.
 */
internal class LockWaitRetryRunner(
    private val workerId: String,
) {
    private val log = LoggerFactory.getLogger(LockWaitRetryRunner::class.java)

    /**
     * Returns what [write] returns, and throws what it throws for any other reason than a wait for a lock.
     * [description] completes "could not" in the log. [onWaited] hears after each wait how many nanoseconds
     * it and the pause behind it took.
     */
    @Suppress("TooGenericExceptionCaught") // a store may wrap the answer of the database in an exception of its own
    suspend fun <T> runWithRetries(
        description: String,
        onWaited: (waitedNanos: Long) -> Unit = {},
        write: suspend () -> T,
    ): T {
        var pause = FIRST_PAUSE_MILLIS
        while (true) {
            val startedAt = System.nanoTime()
            try {
                return write()
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                if (!RefusedWriteDetector.isLockWaitError(exception)) throw exception
                log.warn("worker {} could not {}, again in {} ms", workerId, description, pause, exception)
            }
            delay(pause)
            pause = (pause * 2).coerceAtMost(MAX_PAUSE_MILLIS)
            onWaited(System.nanoTime() - startedAt)
        }
    }

    companion object {
        /** The pause after the first try; each further one is twice as long, up to [MAX_PAUSE_MILLIS]. */
        const val FIRST_PAUSE_MILLIS = 100L
        const val MAX_PAUSE_MILLIS = 5_000L
    }
}
