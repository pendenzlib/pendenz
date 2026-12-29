package io.github.pendenzlib.javaapi

import io.github.pendenzlib.TaskContext

/**
 * Code written in Java that encloses every blocking handler run, on the
 * handler's own thread: a thread-local value it sets, such as an MDC
 * entry or a security context, is visible to the handler. Registered with
 * [PendenzJava.Builder.interceptor]; the first registered is the
 * outermost. It encloses the handlers registered through the facade, and
 * those the Spring starter registers with `TaskRegistration.ofBlocking`; a
 * Kotlin [io.github.pendenzlib.listener.TaskInterceptor], registered on the same
 * builder, encloses every handler and the blocking interceptors.
 * See ADR 0036.
 *
 * The rules of [io.github.pendenzlib.listener.TaskInterceptor] apply: what it
 * throws counts as the handler's exception, and it must call
 * [BlockingTaskInterceptorChain.proceed] exactly once, or the attempt fails with an
 * [IllegalStateException].
 */
public fun interface BlockingTaskInterceptor<ID : Any> {
    /**
     * Encloses one run of a handler. What the function throws counts as the handler's exception.
     *
     * @param context the running task, as the handler gets it.
     * @param chain runs what this interceptor encloses.
     */
    @Throws(Exception::class)
    public fun intercept(
        context: TaskContext<ID>,
        chain: BlockingTaskInterceptorChain,
    )
}

/** Runs the next interceptor, or the handler when this is the innermost. */
public fun interface BlockingTaskInterceptorChain {
    @Throws(Exception::class)
    public fun proceed()
}

/**
 * Runs one blocking handler through the interceptors, outermost first, and checks that each interceptor calls proceed
 * exactly once.
 *
 * @param interceptors the interceptors of the queue, the outermost first; without one the handler is called directly.
 * @param taskContext the running task, which every interceptor gets.
 * @param handlerCall calls the handler; its result is the result of the run.
 */
internal class BlockingTaskInterceptorRunner<ID : Any, R>(
    private val interceptors: List<BlockingTaskInterceptor<ID>>,
    private val taskContext: TaskContext<ID>,
    private val handlerCall: () -> R,
) {
    private var completedCall: CompletedCallResult<R>? = null
    private var thrown: Throwable? = null

    fun run(): R {
        if (interceptors.isEmpty()) return handlerCall()
        callInterceptor(0)
        completedCall?.let { return it.value }
        // An interceptor caught what the handler threw and returned: the run still failed
        thrown?.let { throw it }
        error("the handler of task ${taskContext.id} produced nothing")
    }

    private fun callInterceptor(index: Int) {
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
    private fun runHandler() {
        try {
            completedCall = CompletedCallResult(handlerCall())
        } catch (exception: Throwable) {
            thrown = exception
            throw exception
        }
    }

    private fun formatInterceptorName(interceptor: BlockingTaskInterceptor<ID>): String =
        "interceptor ${interceptor::class.java.name}"
}
