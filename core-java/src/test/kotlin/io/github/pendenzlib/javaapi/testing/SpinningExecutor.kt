package io.github.pendenzlib.javaapi.testing

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor

/**
 * An executor with one thread that leaves the interrupt flag of that thread as a task left it. A
 * `ThreadPoolExecutor` clears the flag before every task, the scheduler of `Dispatchers.IO` only when a
 * thread parks; this one shows what the next task sees on a thread that went straight on. It polls its
 * queue without blocking, because a blocking wait would answer the flag itself.
 */
class SpinningExecutor :
    Executor,
    AutoCloseable {
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    @Volatile
    private var open = true

    private val thread =
        Thread {
            while (open) {
                tasks.poll()?.run() ?: Thread.onSpinWait()
            }
        }.apply {
            isDaemon = true
            start()
        }

    override fun execute(command: Runnable) {
        tasks += command
    }

    override fun close() {
        open = false
        thread.join()
    }
}
