package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleSuccessorRule
import io.github.pendenzlib.cycle.RegisteredCycleSource
import io.github.pendenzlib.listener.LastErrorFormatter
import io.github.pendenzlib.listener.TaskInterceptor
import io.github.pendenzlib.listener.TaskInterceptorRunner
import io.github.pendenzlib.schedule.RegisteredSchedule
import io.github.pendenzlib.store.ClaimedTask
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

/** What is registered: task types and their handlers, looked up by type name, and the schedules. */
internal class TaskRegistry<ID : Any>(
    private val entries: Map<String, Registration<ID, *>>,
    /** The schedules, each of a registered type (ADR 0033). */
    val schedules: List<RegisteredSchedule<*>> = emptyList(),
    /** What encloses every handler run, outermost first (ADR 0036). */
    private val interceptors: List<TaskInterceptor<ID>> = emptyList(),
    /** What turns the exception of a failed attempt into `last_error` (ADR 0043). */
    private val lastErrorFormatter: LastErrorFormatter = LastErrorFormatter.DEFAULT,
    /** The sources of planned cycles by the name of their task type (ADR 0057). */
    val cycleSources: Map<String, RegisteredCycleSource<ID, *>> = emptyMap(),
    /** The rules by which a cycle follows another, by the name of the predecessor's task type (ADR 0067). */
    val cycleSuccessors: Map<String, List<CycleSuccessorRule>> = emptyMap(),
) {
    private val log = LoggerFactory.getLogger(TaskRegistry::class.java)
    val typeNames: Set<String> = entries.keys

    /** False when the application writes the text of `last_error` itself (ADR 0043). */
    val describesErrorsByDefault: Boolean = lastErrorFormatter === LastErrorFormatter.DEFAULT
    val types: List<TaskType<*>> = entries.values.map { it.type }
    val batchSizes: Map<String, Int> = entries.mapValues { it.value.type.claimBatchSize }

    /** How long one run of [type]'s handler may take: the type's own timeout, or [default] (ADR 0039). */
    fun executionTimeout(
        type: String,
        default: Duration,
    ): Duration = registration(type).type.executionTimeout ?: default

    /** How long a refused write of [type]'s outcome is repeated: the type's own value, or [default] (ADR 0048). */
    fun refusedWriteRetry(
        type: String,
        default: Duration,
    ): Duration = registration(type).type.refusedWriteRetry ?: default

    /**
     * Refuses [options] whose lock timeout a type's own `refusedWriteRetry`
     * does not fit: half the lock timeout bounds every repeated write (ADR 0048).
     */
    fun requireFits(options: WorkerOptions) {
        val longest = options.lockTimeout.dividedBy(2)
        types.forEach { type ->
            val retry = type.refusedWriteRetry
            require(retry == null || retry <= longest) {
                "refusedWriteRetry of task type '${type.name}' is $retry, more than half the worker's lockTimeout " +
                    "of ${options.lockTimeout}"
            }
        }
    }

    /**
     * Asks the type's retry policy about [task]'s failed attempt, with a
     * context that collects nothing. A policy that throws gives up: the
     * exception is logged and the answer is `null` (ADR 0038).
     */
    @Suppress("TooGenericExceptionCaught") // whatever the policy throws, the task must still get an outcome
    fun nextAttemptAt(
        task: ClaimedTask<ID>,
        failedAt: Instant,
        cause: Throwable,
    ): Instant? =
        try {
            registration(task.type).type.retryPolicy.nextAttemptAt(FailedAttempt(task.context(), failedAt, cause))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.error("retry policy of task type '{}' threw for task {}, giving up", task.type, task.id, e)
            null
        }

    /**
     * The text to store for [error], which ended an attempt of the task in
     * [context]. A description that throws is logged, and the class name
     * stands in: the message is what it may have been meant to keep out.
     */
    @Suppress("TooGenericExceptionCaught") // whatever the description throws, the attempt must still be recorded
    fun describe(
        context: TaskContext<ID>,
        error: Throwable,
    ): String =
        try {
            lastErrorFormatter.format(context, error)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.error("last error formatter threw for task {}, storing the class name only", context.id, e)
            error.javaClass.name
        }

    /** Decodes the payload and runs the handler, both inside the interceptors. */
    suspend fun run(
        task: ClaimedTask<ID>,
        context: TaskContext<ID>,
    ): Produced {
        val registration = registration(task.type)
        if (interceptors.isEmpty()) return registration.run(task, context)
        return TaskInterceptorRunner(interceptors, context) { registration.run(task, context) }.run()
    }

    /**
     * Refuses a type that is not registered, and another instance under a
     * registered name: only the registered one carries the hold rule,
     * payload mapping and version the queue was built with (ADR 0018).
     */
    fun isRegistered(type: TaskType<*>): Boolean = entries[type.name]?.type === type

    fun requireRegistered(type: TaskType<*>) {
        val registered =
            requireNotNull(entries[type.name]?.type) {
                "task type '${type.name}' is not registered; register it on the builder with register()"
            }
        require(registered === type) {
            "task type '${type.name}' is registered as another instance; use the registered one"
        }
    }

    private fun registration(type: String): Registration<ID, *> =
        entries[type] ?: error("no handler registered for task type '$type'")

    /** A task type with the code that runs it: a plain handler, or one that produces a validated result. */
    class Registration<ID : Any, P : Any> private constructor(
        val type: TaskType<P>,
        private val run: suspend (TaskContext<ID>, P) -> Produced,
    ) {
        constructor(type: TaskType<P>, handler: TaskHandler<ID, P>) : this(
            type,
            { context, payload ->
                handler.handle(context, payload)
                Produced(null, Verdict.Accept)
            },
        )

        constructor(
            type: TaskType<P>,
            result: TaskResult<P, *>,
            handler: ResultHandler<ID, P, *>,
        ) : this(type, producing(result, handler))

        suspend fun run(
            task: ClaimedTask<ID>,
            context: TaskContext<ID>,
        ): Produced = run(context, type.decode(task.payload, task.payloadVersion))

        private companion object {
            fun <ID : Any, P : Any, R : Any> producing(
                result: TaskResult<P, R>,
                handler: ResultHandler<ID, P, *>,
            ): suspend (TaskContext<ID>, P) -> Produced =
                { context, payload ->
                    @Suppress("UNCHECKED_CAST") // registered together, so the handler's R is the result's R
                    val produced = handler.handle(context, payload) as R
                    Produced(result.codec.encode(produced), result.validator.validate(payload, produced))
                }
        }
    }
}
