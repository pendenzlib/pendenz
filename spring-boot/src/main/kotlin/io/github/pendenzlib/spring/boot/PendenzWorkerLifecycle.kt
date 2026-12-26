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

/**
 * Runs one worker from the context's start until its stop, in a
 * coroutine scope of its own on `Dispatchers.Default`. See ADR 0023.
 *
 * It stops in [PendenzAutoConfiguration.WORKER_PHASE], before the web
 * server's graceful shutdown, and
 * asynchronously: the worker lets running handlers finish within its
 * shutdown timeout and releases what is left, then Spring is called back.
 */
internal class PendenzWorkerLifecycle(
    private val pendenz: Pendenz<*>,
    private val options: WorkerOptions,
    private val backgroundJobs: List<WorkerBackgroundJob>,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(PendenzWorkerLifecycle::class.java)

    @Volatile
    private var scope: CoroutineScope? = null

    /** The worker started last; null before the first start. */
    @Volatile
    private var worker: Job? = null

    val status: WorkerLifecycleStatus
        get() {
            // Read before the scope: a stop clears the scope first, so a worker it ended does not count as one
            // that ended by itself
            val hasEnded = worker?.isCompleted == true
            return when {
                scope == null -> {
                    if (worker ==
                        null
                    ) {
                        WorkerLifecycleStatus.NOT_STARTED
                    } else {
                        WorkerLifecycleStatus.STOPPED
                    }
                }

                hasEnded -> {
                    WorkerLifecycleStatus.ENDED
                }

                else -> {
                    WorkerLifecycleStatus.RUNNING
                }
            }
        }

    override fun start() {
        val started = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("pendenz-worker"))
        val job = pendenz.startWorker(started + LOGGED_ON_COMPLETION, options)
        backgroundJobs.forEach { it.start(started) }
        worker = job
        scope = started
        job.invokeOnCompletion { exception ->
            if (scope === started || exception !is CancellationException) {
                log.error("the worker has ended by itself and is not started again", exception)
            }
        }
    }

    override fun stop(callback: Runnable) {
        val stopping = scope ?: return callback.run()
        scope = null
        val job = stopping.coroutineContext.job
        job.invokeOnCompletion { callback.run() }
        job.cancel()
    }

    override fun stop() {
        val stopping = scope ?: return
        scope = null
        runBlocking { stopping.coroutineContext.job.cancelAndJoin() }
    }

    /** From the start to the stop, also when the worker has ended by itself: see [status]. */
    override fun isRunning(): Boolean = scope != null

    override fun getPhase(): Int = PendenzAutoConfiguration.WORKER_PHASE

    private companion object {
        /** Keeps the exception that ends the worker from the thread's handler; it is logged on completion. */
        val LOGGED_ON_COMPLETION = CoroutineExceptionHandler { _, _ -> }
    }
}

/** Something that runs in the worker's scope and ends with it, such as the backlog refresh of ADR 0022. */
internal fun interface WorkerBackgroundJob {
    fun start(scope: CoroutineScope)
}
