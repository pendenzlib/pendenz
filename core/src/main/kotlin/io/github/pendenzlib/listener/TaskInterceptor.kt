package io.github.pendenzlib.listener

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.RetryLaterException
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.ValidatedTaskResult

/**
 * Code that encloses every handler run: a logging context, a span, an
 * identity for the duration of the run, or a translation of exceptions
 * into decisions such as [RetryLaterException]. Registered with
 * [Pendenz.Builder.interceptor]; the first registered is the outermost.
 * See ADR 0036.
 *
 * An interceptor runs inside the execution timeout, around the payload
 * decoding and the handler, and before the outcome is written. A payload
 * of more than 100,000 bytes is read from the table before it runs; it does
 * not see a failure of that read (ADR 0085). What it
 * throws counts as if the handler had thrown it. It sees the task's
 * context, neither payload nor result, and cannot skip the handler:
 * [intercept] must call `proceed` exactly once, or the attempt fails with
 * an [IllegalStateException]. Swallowing what `proceed` throws does not
 * turn a failed run into a success; the handler's exception is recorded.
 *
 * Maintenance and schedule checks run no handler and pass through no
 * interceptor.
 */
public fun interface TaskInterceptor<ID : Any> {
    /**
     * Runs around one handler run. [proceed] runs the next interceptor, or
     * the handler when this is the innermost; call it with `withContext` to
     * change the coroutine context the handler runs in.
     *
     * @param context the task and its attempt, the same object the handler receives.
     */
    public suspend fun intercept(
        context: TaskContext<ID>,
        proceed: suspend () -> Unit,
    )
}

/**
 * Runs one handler through the interceptors, outermost first, and checks each calls `proceed` once.
 *
 * @param interceptors the interceptors of the queue, the outermost first; not empty.
 * @param taskContext handed to every interceptor; the handler gets the same one.
 * @param handlerCall runs the handler, once the innermost interceptor has called `proceed`.
 */
internal class TaskInterceptorRunner<ID : Any>(
    private val interceptors: List<TaskInterceptor<ID>>,
    private val taskContext: TaskContext<ID>,
    private val handlerCall: suspend () -> ValidatedTaskResult,
) {
    private var validatedResult: ValidatedTaskResult? = null
    private var handlerException: Throwable? = null

    suspend fun run(): ValidatedTaskResult {
        callInterceptor(0)
        validatedResult?.let { return it }
        // An interceptor caught what the handler threw and returned: the run still failed
        handlerException?.let { throw it }
        error("the handler of task ${taskContext.id} produced nothing")
    }

    private suspend fun callInterceptor(index: Int) {
        if (index == interceptors.size) {
            runHandler()
            return
        }
        val interceptor = interceptors[index]
        var calls = 0
        interceptor.intercept(taskContext) {
            calls++
            check(
                calls == 1,
            ) { "${formatInterceptorName(interceptor)} called proceed more than once for task ${taskContext.id}" }
            callInterceptor(index + 1)
        }
        // Also when the interceptor caught the exception of a second call
        check(calls == 1) {
            val what = if (calls == 0) "returned without calling proceed" else "called proceed more than once"
            "${formatInterceptorName(interceptor)} $what for task ${taskContext.id}"
        }
    }

    @Suppress("TooGenericExceptionCaught") // kept to be rethrown should an interceptor swallow it
    private suspend fun runHandler() {
        try {
            validatedResult = handlerCall()
        } catch (e: Throwable) {
            handlerException = e
            throw e
        }
    }

    private fun formatInterceptorName(interceptor: TaskInterceptor<ID>): String =
        "interceptor ${interceptor::class.java.name}"
}
