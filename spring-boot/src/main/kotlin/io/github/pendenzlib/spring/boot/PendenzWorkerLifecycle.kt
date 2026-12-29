package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.WorkerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Runs one worker from the context's start until its stop, in a
 * coroutine scope of its own on `Dispatchers.Default`. See ADR 0023.
 *
 * It stops in [PendenzAutoConfiguration.WORKER_PHASE], before the web
 * server's graceful shutdown, and
 * asynchronously: the worker lets running handlers finish within its
 * shutdown timeout and releases what is left, then Spring is called back.
 *
 * @param pendenz the queue the worker belongs to.
 * @param workerOptions how the worker polls and stops; its transaction time limit also holds for the background jobs.
 * @param backgroundJobs started after the worker in its scope, and cancelled when the lifecycle stops; they go on when
 *   the worker ends by itself.
 */
internal class PendenzWorkerLifecycle(
    private val pendenz: Pendenz<*>,
    private val workerOptions: WorkerOptions,
    private val backgroundJobs: List<WorkerBackgroundJob>,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(PendenzWorkerLifecycle::class.java)

    /**
     * One start of the worker, with everything that is read about it, so that a restart replaces all of it at once.
     *
     * @property scope the scope of the worker and the background jobs; cancelling it ends all of them.
     * @property workerJob the job of the worker, which tells whether it still runs.
     */
    private class StartedWorker(
        val scope: CoroutineScope,
        val workerJob: Job,
    ) {
        /** Set before the scope is cancelled. */
        @Volatile
        var isStopped = false
    }

    /** The worker started last; null before the first start. */
    @Volatile
    private var startedWorker: StartedWorker? = null

    val status: WorkerLifecycleStatus
        get() {
            val current = startedWorker ?: return WorkerLifecycleStatus.NOT_STARTED
            // Read before the mark: a worker that a stop ended has the mark by then, so it does not count as one that
            // ended by itself
            val hasEnded = current.workerJob.isCompleted
            return when {
                current.isStopped -> WorkerLifecycleStatus.STOPPED
                hasEnded -> WorkerLifecycleStatus.ENDED
                else -> WorkerLifecycleStatus.RUNNING
            }
        }

    override fun start() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("pendenz-worker"))
        val job = pendenz.startWorker(scope + createExceptionHandler(scope), workerOptions)
        // A stop waits for the jobs as well, so a silent connection must not hold them (ADR 0084)
        val jobScope = scope + (workerOptions.transactionTimeLimit ?: EmptyCoroutineContext)
        backgroundJobs.forEach { it.start(jobScope) }
        val newWorker = StartedWorker(scope, job)
        startedWorker = newWorker
        job.invokeOnCompletion { exception ->
            if (!newWorker.isStopped || exception !is CancellationException) {
                log.error("the worker has ended by itself and is not started again", exception)
            }
        }
    }

    /**
     * Logs what fails in a coroutine that code of the application started inside the worker. The exception that ends
     * the worker, a direct child of [scope], is logged on completion.
     */
    private fun createExceptionHandler(scope: CoroutineScope): CoroutineExceptionHandler =
        CoroutineExceptionHandler { context, exception ->
            if (context.job !in scope.coroutineContext.job.children) {
                log.error("a coroutine started inside the worker ended by an uncaught exception", exception)
            }
        }

    override fun stop(callback: Runnable) {
        val job = markStopped() ?: return callback.run()
        job.invokeOnCompletion { callback.run() }
        job.cancel()
    }

    override fun stop() {
        val job = markStopped() ?: return
        runBlocking { job.cancelAndJoin() }
    }

    /** Returns the job of the scope to cancel, or null when no worker is started. */
    private fun markStopped(): Job? {
        val stopping = startedWorker?.takeUnless { it.isStopped } ?: return null
        stopping.isStopped = true
        return stopping.scope.coroutineContext.job
    }

    /** From the start to the stop, also when the worker has ended by itself: see [status]. */
    override fun isRunning(): Boolean = startedWorker?.isStopped == false

    override fun getPhase(): Int = PendenzAutoConfiguration.WORKER_PHASE
}

/**
 * Something that runs in the worker's scope and ends with it, such as the backlog refresh of ADR 0022. The scope
 * carries the time limit of the worker's transactions.
 */
internal fun interface WorkerBackgroundJob {
    fun start(scope: CoroutineScope)
}
