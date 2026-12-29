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

/**
 * What is registered: task types and their handlers, looked up by type name, and the schedules.
 *
 * @param registrationByTaskType the handler of each registered type, by the name of the type.
 * @property schedules the schedules, each of a registered type (ADR 0033); empty by default.
 * @param interceptors what encloses every handler run, outermost first (ADR 0036); empty by default.
 * @param lastErrorFormatter turns the exception of a failed attempt into `last_error` (ADR 0043).
 * @property cycleSources the sources of planned cycles, by the name of their task type (ADR 0057); empty by default.
 * @property cycleSuccessors the rules by which a cycle follows another, by the name of the predecessor's task type (ADR
 *   0067); empty by default.
 */
internal class TaskRegistry<ID : Any>(
    private val registrationByTaskType: Map<String, HandlerRegistration<ID, *>>,
    val schedules: List<RegisteredSchedule<*>> = emptyList(),
    private val interceptors: List<TaskInterceptor<ID>> = emptyList(),
    private val lastErrorFormatter: LastErrorFormatter = LastErrorFormatter.DEFAULT,
    val cycleSources: Map<String, RegisteredCycleSource<ID, *>> = emptyMap(),
    val cycleSuccessors: Map<String, List<CycleSuccessorRule>> = emptyMap(),
) {
    private val log = LoggerFactory.getLogger(TaskRegistry::class.java)
    val typeNames: Set<String> = registrationByTaskType.keys

    /** False when the application writes the text of `last_error` itself (ADR 0043). */
    val describesErrorsByDefault: Boolean = lastErrorFormatter === LastErrorFormatter.DEFAULT
    val taskTypes: List<TaskType<*>> = registrationByTaskType.values.map { it.taskType }
    val batchSizeByTaskType: Map<String, Int> = registrationByTaskType.mapValues { it.value.taskType.claimBatchSize }

    /** How long one run of [taskType]'s handler may take: the type's own timeout, or [default] (ADR 0039). */
    fun resolveExecutionTimeout(
        taskType: String,
        default: Duration,
    ): Duration = getRegistration(taskType).taskType.executionTimeout ?: default

    /** How long a refused write of [taskType]'s outcome is repeated: the type's own value, or [default] (ADR 0048). */
    fun resolveRefusedWriteRetryPeriod(
        taskType: String,
        default: Duration,
    ): Duration = getRegistration(taskType).taskType.refusedWriteRetryPeriod ?: default

    /**
     * Refuses [options] whose lock timeout a type's own `refusedWriteRetryPeriod`
     * does not fit: half the lock timeout bounds every repeated write (ADR 0048).
     */
    fun requireSufficientLockTimeout(options: WorkerOptions) {
        val maxRetryPeriod = options.lockTimeout.dividedBy(2)
        taskTypes.forEach { type ->
            val retry = type.refusedWriteRetryPeriod
            require(retry == null || retry <= maxRetryPeriod) {
                "refusedWriteRetryPeriod of task type '${type.name}' is $retry, " +
                    "more than half the worker's lockTimeout " +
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
    fun calculateNextAttemptTime(
        task: ClaimedTask<ID>,
        failedAt: Instant,
        cause: Throwable,
    ): Instant? =
        try {
            getRegistration(
                task.type,
            ).taskType.retryPolicy.calculateNextAttemptTime(FailedAttempt(task.toContext(), failedAt, cause))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Throwable) {
            log.error("retry policy of task type '{}' threw for task {}, giving up", task.type, task.id, exception)
            null
        }

    /**
     * The text to store for [error], which ended an attempt of the task in
     * [context]. A description that throws is logged, and the class name
     * stands in: the message is what it may have been meant to keep out.
     */
    @Suppress("TooGenericExceptionCaught") // whatever the description throws, the attempt must still be recorded
    fun formatLastError(
        context: TaskContext<ID>,
        error: Throwable,
    ): String =
        try {
            lastErrorFormatter.format(context, error)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Throwable) {
            log.error("last error formatter threw for task {}, storing the class name only", context.id, exception)
            error.javaClass.name
        }

    /** Decodes [payload], the column values of [task], and runs the handler, both inside the interceptors. */
    suspend fun run(
        task: ClaimedTask<ID>,
        payload: Map<String, Any?>,
        context: TaskContext<ID>,
    ): ValidatedTaskResult {
        val registration = getRegistration(task.type)
        if (interceptors.isEmpty()) return registration.run(task, payload, context)
        return TaskInterceptorRunner(interceptors, context) { registration.run(task, payload, context) }.run()
    }

    /**
     * Refuses a type that is not registered, and another instance under a
     * registered name: only the registered one carries the hold rule,
     * payload mapping and version the queue was built with (ADR 0018).
     */
    fun isRegistered(type: TaskType<*>): Boolean = registrationByTaskType[type.name]?.taskType === type

    fun requireRegistered(type: TaskType<*>) {
        val registeredType =
            requireNotNull(registrationByTaskType[type.name]?.taskType) {
                "task type '${type.name}' is not registered; register it on the builder with register()"
            }
        require(registeredType === type) {
            "task type '${type.name}' is registered as another instance; use the registered one"
        }
    }

    private fun getRegistration(taskType: String): HandlerRegistration<ID, *> =
        registrationByTaskType[taskType] ?: error("no handler registered for task type '$taskType'")

    /**
     * A task type with the code that runs it: a plain handler, or one that produces a validated result.
     *
     * @property taskType the registered instance; an enqueue with another one of the same name is refused.
     * @param run runs the handler with the decoded payload; a plain handler gives a result that is accepted and empty.
     */
    class HandlerRegistration<ID : Any, P : Any> private constructor(
        val taskType: TaskType<P>,
        private val run: suspend (TaskContext<ID>, P) -> ValidatedTaskResult,
    ) {
        constructor(taskType: TaskType<P>, handler: TaskHandler<ID, P>) : this(
            taskType,
            { context, payload ->
                handler.handle(context, payload)
                ValidatedTaskResult(null, TaskResultVerdict.Accept)
            },
        )

        constructor(
            taskType: TaskType<P>,
            resultConfig: TaskResultConfig<P, *>,
            handler: ResultProducingTaskHandler<ID, P, *>,
        ) : this(taskType, createResultRunner(resultConfig, handler))

        suspend fun run(
            task: ClaimedTask<ID>,
            payload: Map<String, Any?>,
            context: TaskContext<ID>,
        ): ValidatedTaskResult = run(context, taskType.decode(payload, task.payloadVersion))

        private companion object {
            fun <ID : Any, P : Any, R : Any> createResultRunner(
                resultConfig: TaskResultConfig<P, R>,
                handler: ResultProducingTaskHandler<ID, P, *>,
            ): suspend (TaskContext<ID>, P) -> ValidatedTaskResult =
                { context, payload ->
                    @Suppress("UNCHECKED_CAST") // registered together, so the handler's R is the result's R
                    val handlerResult = handler.handle(context, payload) as R
                    ValidatedTaskResult(
                        resultConfig.resultCodec.encode(handlerResult),
                        resultConfig.resultValidator.validate(payload, handlerResult),
                    )
                }
        }
    }
}
