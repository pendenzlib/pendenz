// One class for Java, JavaHandlerUtils.asTaskHandler and JavaHandlerUtils.asResultHandler, not one per file
@file:JvmName("JavaHandlerUtils")
@file:JvmMultifileClass

package io.github.pendenzlib.javaapi

import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runInterruptible
import java.lang.reflect.UndeclaredThrowableException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

/**
 * A handler written in Java: a plain blocking method, no coroutines. It
 * runs on the executor given to [PendenzJava.Builder.handlerExecutor],
 * `Dispatchers.IO` by default, so blocking inside it is expected. When the
 * task is cancelled, the thread is interrupted; code that honours
 * interruption stops early, code that does not runs to its end, and what
 * it returns is still recorded.
 *
 * Return normally for success, throw for failure.
 */
public fun interface JavaTaskHandler<ID : Any, P : Any> {
    /**
     * Runs one attempt of a task. An exception makes the attempt a failed one, unless it or one of its causes is a
     * [io.github.pendenzlib.HandlerDecisionException], which defers the task or hands it to an operator. A deferral to
     * a time that is not after now is a failed attempt as well.
     *
     * @param context the running task: its id, its attempt, and what the handler may enqueue or report through it.
     * @param payload the decoded payload of the task.
     */
    @Throws(Exception::class)
    public fun handle(
        context: TaskContext<ID>,
        payload: P,
    )
}

/**
 * This handler as a [TaskHandler] that runs it on [dispatcher], for code
 * that registers Java handlers on a [io.github.pendenzlib.Pendenz.Builder]
 * directly, such as the Spring Boot starter.
 */
@JvmOverloads
public fun <ID : Any, P : Any> JavaTaskHandler<ID, P>.asTaskHandler(
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
): TaskHandler<ID, P> = asTaskHandler(dispatcher, emptyList())

/**
 * Like [asTaskHandler], with [interceptors] around the handler on its thread, outermost first (ADR 0036).
 *
 * @param dispatcher where the handler and the interceptors run, a dispatcher whose threads may block.
 */
public fun <ID : Any, P : Any> JavaTaskHandler<ID, P>.asTaskHandler(
    dispatcher: CoroutineDispatcher,
    interceptors: List<BlockingTaskInterceptor<ID>>,
): TaskHandler<ID, P> =
    TaskHandler { context, payload ->
        runBlockingHandler(dispatcher) {
            BlockingTaskInterceptorRunner(interceptors, context) { handle(context, payload) }.run()
        }
    }

/** This handler as a [TaskHandler] that runs it on [executor], for Java callers with an executor of their own. */
public fun <ID : Any, P : Any> JavaTaskHandler<ID, P>.asTaskHandler(executor: Executor): TaskHandler<ID, P> =
    asTaskHandler(executor.asCoroutineDispatcher())

/**
 * Runs [block] on [dispatcher] with the thread interrupted on cancellation.
 * A block that ignores the interruption and completes anyway has done its
 * work; its value is returned instead of the cancellation, so the outcome
 * is recorded rather than thrown away (ADR 0005). An interrupt that a call of
 * the blocking facade inside the block has wrapped counts as the interrupt.
 */
internal suspend fun <T> runBlockingHandler(
    dispatcher: CoroutineDispatcher,
    block: () -> T,
): T {
    val completedCall = AtomicReference<CompletedCallResult<T>?>(null)
    try {
        return runInterruptible(
            dispatcher,
        ) { runUnwrappingInterrupt(block).also { completedCall.set(CompletedCallResult(it)) } }
    } catch (exception: CancellationException) {
        return completedCall.get()?.value ?: throw exception
    }
}

/**
 * Runs [block], which may call the blocking facade: an interrupt that met such a call arrives wrapped in an
 * [UndeclaredThrowableException] (ADR 0066) and is thrown here as the [InterruptedException] itself, so that
 * the cancellation of the handler is seen as one, a timeout as a timeout. The facade has set the interrupt
 * flag again; it is cleared here, as it is wherever an [InterruptedException] is thrown. `runInterruptible`
 * clears it only for an interrupt of its own, so after one from elsewhere the thread would go back to its
 * pool interrupted and fail the next handler at its first wait.
 */
private fun <T> runUnwrappingInterrupt(block: () -> T): T =
    try {
        block()
    } catch (exception: UndeclaredThrowableException) {
        val interrupt = exception.cause as? InterruptedException ?: throw exception
        Thread.interrupted()
        throw interrupt
    }

/**
 * Holds a value so that a completed block returning `Unit` is told apart from one that never completed.
 *
 * @property value what the block returned, which may be null.
 */
internal class CompletedCallResult<T>(
    val value: T,
)
