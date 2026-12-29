package io.github.pendenzlib.worker

import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.toContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/**
 * Gives back the tasks a worker claimed in the poll during which it was cancelled; nobody would run them.
 *
 * @param workerId names the worker in the log, and is the owner of the locks that are cleared on tasks cancelled since
 *   the claim.
 * @param taskStore the store the tasks were claimed from.
 * @param taskListener hears `onReleased` for every task given back, after the commit.
 */
internal class ClaimReleaseWriter<ID : Any>(
    private val workerId: String,
    private val taskStore: TaskStore<ID>,
    private val taskListener: TaskListener<ID>,
) {
    private val log = LoggerFactory.getLogger(ClaimReleaseWriter::class.java)
    private val lockWaitRetryRunner = LockWaitRetryRunner(workerId)

    /**
     * Releases [claimedTasks] in one transaction, repeated while a lock is in its way. Any other failure is logged,
     * and the locks of the tasks expire: thrown, it would end the scope of the application (ADR 0084).
     */
    @Suppress("TooGenericExceptionCaught") // whatever the store throws, the worker ends as a stopped one
    suspend fun release(claimedTasks: List<ClaimedTask<ID>>) {
        if (claimedTasks.isEmpty()) return
        log.info("worker {} stopping, giving back {} task(s) it had just claimed", workerId, claimedTasks.size)
        withContext(NonCancellable) {
            try {
                val releasedTasks =
                    lockWaitRetryRunner.runWithRetries("give back ${claimedTasks.size} claimed task(s)") {
                        releaseInOneTransaction(claimedTasks)
                    }
                releasedTasks.forEach { taskListener.onReleased(it.toContext()) }
            } catch (exception: Exception) {
                log.error("worker {} could not give back {} claimed task(s)", workerId, claimedTasks.size, exception)
            }
        }
    }

    /**
     * Returns the tasks that were released. One that was cancelled since the claim keeps the lock of the claim
     * (ADR 0031) and has no handler and no heartbeat that would give it up, so the lock is cleared here; a row
     * in any other state is left alone.
     */
    private suspend fun releaseInOneTransaction(claimedTasks: List<ClaimedTask<ID>>): List<ClaimedTask<ID>> =
        taskStore.runInTransaction { transaction ->
            val (released, changed) = claimedTasks.partition { taskStore.releaseClaim(transaction, it.id, it.version) }
            changed.forEach { taskStore.unlockCancelled(transaction, it.id, workerId) }
            released
        }
}
