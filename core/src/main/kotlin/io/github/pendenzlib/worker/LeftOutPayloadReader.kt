package io.github.pendenzlib.worker

import io.github.pendenzlib.CancellationUtils.rethrowWhenStopped
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.TaskStore
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory

/**
 * Reads the payload that a claim left out because of its size, once the claim is committed, so that a payload
 * that does not fit into the memory is a failed attempt and does not roll the claim back (ADR 0085).
 *
 * @param workerId names the worker in the log.
 * @param taskStore reads the payload columns of the claimed row.
 * @param workerOptions gives the lock timeout, half of which bounds the repeats of the read.
 */
internal class LeftOutPayloadReader<ID : Any>(
    private val workerId: String,
    private val taskStore: TaskStore<ID>,
    private val workerOptions: WorkerOptions,
) {
    private val log = LoggerFactory.getLogger(LeftOutPayloadReader::class.java)
    private val lockWaitRetryRunner = LockWaitRetryRunner(workerId)

    /**
     * The payload of [task], or null when its row has moved on. A read that fails is repeated for up to half the
     * lock timeout, one that waited for a lock until the lock is released, as the write of an outcome is. What
     * failed for lack of memory is thrown at once, because each try fills the memory again.
     */
    @Suppress("TooGenericExceptionCaught") // whatever the store throws, the task is claimed and the attempt counted
    suspend fun read(task: ClaimedTask<ID>): Map<String, Any?>? {
        var giveUpAt = System.nanoTime() + workerOptions.lockTimeout.toNanos() / 2
        var pause = LockWaitRetryRunner.FIRST_PAUSE_MILLIS
        while (true) {
            try {
                return lockWaitRetryRunner.runWithRetries(
                    "read the payload of task ${task.id}",
                    onWaited = { giveUpAt += it },
                ) {
                    // Not in a read transaction: a provider may send those to a replica that has not seen the claim
                    taskStore.runInTransaction { taskStore.readPayload(it, task.id, task.version) }
                }
            } catch (exception: Exception) {
                rethrowWhenStopped(exception)
                val outOfTime = System.nanoTime() + pause * NANOS_PER_MILLI > giveUpAt
                if (outOfTime || isCausedByOutOfMemory(exception)) throw exception
                log.warn(
                    "worker {} could not read the payload of task {}, again in {} ms",
                    workerId,
                    task.id,
                    pause,
                    exception,
                )
            }
            delay(pause)
            pause = (pause * 2).coerceAtMost(LockWaitRetryRunner.MAX_PAUSE_MILLIS)
        }
    }

    /** The driver catches the error while it fetches a row and throws an exception with it as the cause. */
    private fun isCausedByOutOfMemory(exception: Exception): Boolean =
        generateSequence<Throwable>(exception) { it.cause }.take(MAX_CHAIN_LENGTH).any { it is OutOfMemoryError }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        const val MAX_CHAIN_LENGTH = 20
    }
}
