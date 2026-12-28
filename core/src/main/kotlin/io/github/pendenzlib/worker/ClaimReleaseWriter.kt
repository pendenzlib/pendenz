package io.github.pendenzlib.worker

import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.toContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/** Gives back the tasks a worker claimed in the poll during which it was cancelled; nobody would run them. */
internal class ClaimReleaseWriter<ID : Any>(
    private val workerId: String,
    private val store: TaskStore<ID>,
    private val listener: TaskListener<ID>,
) {
    private val log = LoggerFactory.getLogger(ClaimReleaseWriter::class.java)
    private val lockWaitRetryRunner = LockWaitRetryRunner(workerId)

    /**
     * Releases [claimed] in one transaction, repeated while a lock is in its way. Any other failure is logged,
     * and the locks of the tasks expire: thrown, it would end the scope of the application (ADR 0084).
     */
    @Suppress("TooGenericExceptionCaught") // whatever the store throws, the worker ends as a stopped one
    suspend fun release(claimed: List<ClaimedTask<ID>>) {
        if (claimed.isEmpty()) return
        log.info("worker {} stopping, giving back {} task(s) it had just claimed", workerId, claimed.size)
        withContext(NonCancellable) {
            try {
                val released =
                    lockWaitRetryRunner.runWithRetries("give back ${claimed.size} claimed task(s)") {
                        releaseInOneTransaction(claimed)
                    }
                released.forEach { listener.onReleased(it.toContext()) }
            } catch (exception: Exception) {
                log.error("worker {} could not give back {} claimed task(s)", workerId, claimed.size, exception)
            }
        }
    }

    /**
     * Returns the tasks that were released. One that was cancelled since the claim keeps the lock of the claim
     * (ADR 0031) and has no handler and no heartbeat that would give it up, so the lock is cleared here; a row
     * in any other state is left alone.
     */
    private suspend fun releaseInOneTransaction(claimed: List<ClaimedTask<ID>>): List<ClaimedTask<ID>> =
        store.runInTransaction { transaction ->
            val (released, changed) = claimed.partition { store.releaseClaim(transaction, it.id, it.version) }
            changed.forEach { store.unlockCancelled(transaction, it.id, workerId) }
            released
        }
}
