package io.github.pendenzlib.javaapi

import io.github.pendenzlib.Backlog
import io.github.pendenzlib.EnqueueOptions
import io.github.pendenzlib.EnqueueRequest
import io.github.pendenzlib.ExecutionTimeoutSetting
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskRecord
import io.github.pendenzlib.TaskResultConfig
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.WorkerState
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleSource
import io.github.pendenzlib.javaapi.BlockingCallUtils.runBlockingUnchecked
import io.github.pendenzlib.javaapi.BlockingCallUtils.runJdbcCall
import io.github.pendenzlib.javaapi.BlockingCallUtils.stopAndJoin
import io.github.pendenzlib.listener.CallerContextProvider
import io.github.pendenzlib.listener.LastErrorFormatter
import io.github.pendenzlib.listener.TaskInterceptor
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schedule.ScheduleState
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.ExecutionTimeoutTable
import io.github.pendenzlib.schema.PauseTable
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.TaskStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.future.future
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import javax.sql.DataSource

/**
 * The queue for Java callers: the same [Pendenz] underneath, with blocking
 * methods and `CompletableFuture` instead of suspend functions, and
 * handlers that are plain blocking methods.
 *
 * Build one with [PendenzJava.builder], or put it in front of a queue
 * built elsewhere with [PendenzJava.wrap]. Close it to stop every worker it
 * started.
 *
 * No undeclared checked exception leaves a method of this class, of
 * [CyclesJava], [ResourcesJava] or [WorkerHandle] (ADR 0066). A blocking
 * method throws a failure of the database as [PendenzSqlException], whose
 * cause is the `SQLException`, and any other checked exception as
 * `UndeclaredThrowableException`; a thread that was interrupted while
 * it waited is interrupted again when the method throws. The methods
 * that take the caller's `Connection` declare `SQLException` and throw
 * it as it is. The futures of the `*Async` methods fail with the
 * exception as the core threw it.
 *
 * @param pendenz the queue of the core, which every method calls; [close] stops the workers started through this
 *   object.
 */
@Suppress("TooManyFunctions") // one blocking method per queue operation, the queue dictates the count
public class PendenzJava<ID : Any> private constructor(
    private val pendenz: Pendenz<ID>,
) : AutoCloseable {
    /** The workers' scope; closing the facade cancels it and so stops them. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Logs what fails in a coroutine that code of the application started inside a worker. The exception that ends
     * a worker, a direct child of [scope], is left to [startWorker], which logs it on completion.
     */
    private val uncaughtExceptionHandler =
        CoroutineExceptionHandler { context, exception ->
            if (context.job !in scope.coroutineContext.job.children) {
                log.error("a coroutine started inside a worker ended by an uncaught exception", exception)
            }
        }

    /** The scope of `*Async` calls; closing does not cancel it, a call that started finishes. */
    private val callScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var isClosed = false

    private fun checkOpen() = check(!isClosed) { "this PendenzJava is closed" }

    /**
     * Enqueues through the connection provider and blocks until the task is
     * stored: inside the caller's transaction when the provider joins one,
     * as `SpringConnectionProvider` does within `@Transactional`, otherwise
     * in a transaction of its own.
     *
     * See [Pendenz.enqueue].
     */
    @JvmOverloads
    public fun <P : Any> enqueue(
        type: TaskType<P>,
        payload: P,
        options: EnqueueOptions<ID> = EnqueueOptions(),
    ): ID = runBlockingUnchecked { pendenz.enqueue(type, payload, options) }

    /** Enqueues inside the caller's transaction; the caller commits. See [Pendenz.enqueue]. */
    @JvmOverloads
    @Throws(SQLException::class)
    public fun <P : Any> enqueue(
        connection: Connection,
        type: TaskType<P>,
        payload: P,
        options: EnqueueOptions<ID> = EnqueueOptions(),
    ): ID = runJdbcCall { pendenz.enqueue(connection, type, payload, options) }

    /**
     * Enqueues [requests] in one transaction and blocks until they are
     * stored, joining the caller's transaction as [enqueue] does. The ids
     * come back in the order of the requests. See ADR 0046.
     *
     * @param createdBy who or what enqueues the list, for every request whose options name no creator; the
     *   actor of the caller context provider when null.
     */
    @JvmOverloads
    public fun enqueueAll(
        requests: List<EnqueueRequest<ID, *>>,
        createdBy: String? = null,
    ): List<ID> = runBlockingUnchecked { pendenz.enqueueAll(requests, createdBy) }

    /** Enqueues [requests] inside the caller's transaction; the caller commits. See [Pendenz.enqueueAll]. */
    @JvmOverloads
    @Throws(SQLException::class)
    public fun enqueueAll(
        connection: Connection,
        requests: List<EnqueueRequest<ID, *>>,
        createdBy: String? = null,
    ): List<ID> = runJdbcCall { pendenz.enqueueAll(connection, requests, createdBy) }

    /**
     * Enqueues without blocking the caller. The write runs on another thread,
     * so it never joins the caller's transaction, a Spring one included.
     * The caller context provider is asked on the calling thread only, and
     * what it throws is thrown here (ADR 0036).
     *
     * See [Pendenz.enqueue].
     */
    @JvmOverloads
    public fun <P : Any> enqueueAsync(
        type: TaskType<P>,
        payload: P,
        options: EnqueueOptions<ID> = EnqueueOptions(),
    ): CompletableFuture<ID> {
        checkOpen()
        val optionsWithCreator =
            options
                .toBuilder()
                .createdBy(options.createdBy ?: pendenz.callerContextProvider.resolveActor())
                .correlationId(options.correlationId ?: pendenz.callerContextProvider.resolveCorrelationId())
                .build()
        // Without a provider: a null answered here stays null instead of being asked for again on another thread
        return callScope.future { pendenz.enqueue(type, payload, optionsWithCreator, CallerContextProvider.NONE) }
    }

    /** Reads a task back, empty when there is none. See [Pendenz.find]. */
    public fun find(id: ID): Optional<TaskRecord<ID>> = Optional.ofNullable(runBlockingUnchecked { pendenz.find(id) })

    /** Reads a task back without blocking the caller, empty when there is none. See [Pendenz.find]. */
    public fun findAsync(id: ID): CompletableFuture<Optional<TaskRecord<ID>>> {
        checkOpen()
        return callScope.future { Optional.ofNullable(pendenz.find(id)) }
    }

    /** The tasks matching [query], newest first. See [Pendenz.readTasks]. */
    @JvmOverloads
    public fun readTasks(query: TaskQuery = TaskQuery()): List<TaskRecord<ID>> =
        runBlockingUnchecked { pendenz.readTasks(query) }

    /** What waits in the table, per task type. See [Pendenz.readBacklog]. */
    public fun readBacklog(): List<Backlog> = runBlockingUnchecked { pendenz.readBacklog() }

    /** Where every schedule of this queue stands. See [Pendenz.readSchedules]. */
    public fun readSchedules(): List<ScheduleState<ID>> = runBlockingUnchecked { pendenz.readSchedules() }

    /** The Kotlin queue behind this facade, for modules such as `pendenz-mcp` that build on it. */
    public fun asKotlin(): Pendenz<ID> = pendenz

    /** Resumes a task that is on hold and records who did. See [Pendenz.resume]. */
    public fun resume(
        id: ID,
        actor: String,
    ): Boolean = runBlockingUnchecked { pendenz.resume(id, actor) }

    /** Restarts a finished task, to run now; returns whether it changed. See [Pendenz.restart]. */
    @JvmOverloads
    public fun restart(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlockingUnchecked { pendenz.restart(id, actor) }

    /**
     * Marks a failed or held task as SUCCEEDED without running it; returns whether it changed. See
     * [Pendenz.complete].
     */
    @JvmOverloads
    public fun complete(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlockingUnchecked { pendenz.complete(id, actor) }

    /** Holds a task that waits to run, with the reason. See [Pendenz.hold]. */
    @JvmOverloads
    public fun hold(
        id: ID,
        reason: String,
        actor: String? = null,
    ): Boolean = runBlockingUnchecked { pendenz.hold(id, reason, actor) }

    /**
     * Cancels a task that is not finished; a [reason] is written to its status reason column. See
     * [Pendenz.cancel].
     */
    @JvmOverloads
    public fun cancel(
        id: ID,
        reason: String? = null,
        actor: String? = null,
    ): Boolean = runBlockingUnchecked { pendenz.cancel(id, reason, actor) }

    /** The operations on cycles and on the rules by which they recur. See [Pendenz.cycles]. */
    public fun cycles(): CyclesJava<ID> = CyclesJava(pendenz.cycles)

    /** The operations on resources: limits, rates and blocks. See [Pendenz.resources]. */
    public fun resources(): ResourcesJava = ResourcesJava(pendenz.resources)

    /** The pauses of the whole queue and of its task types. See [Pendenz.pauses]. */
    public fun pauses(): PausesJava = PausesJava(pendenz.pauses)

    /**
     * Sets how long one run of a handler of [type] may take, in place of the timeouts in code; it holds for
     * tasks claimed after the call. See [Pendenz.setExecutionTimeout] and ADR 0060.
     */
    public fun setExecutionTimeout(
        type: TaskType<*>,
        timeout: Duration,
    ): Unit = runBlockingUnchecked { pendenz.setExecutionTimeout(type, timeout) }

    /** Removes the timeout of the task type named [taskType] from the table. See [Pendenz.removeExecutionTimeout]. */
    public fun removeExecutionTimeout(taskType: String): Boolean =
        runBlockingUnchecked { pendenz.removeExecutionTimeout(taskType) }

    /** Every row of the timeout table as it stands, by type. See [Pendenz.readExecutionTimeouts]. */
    public fun readExecutionTimeouts(): List<ExecutionTimeoutSetting> =
        runBlockingUnchecked {
            pendenz.readExecutionTimeouts()
        }

    /**
     * Runs every due task and returns how many ran, blocking the calling
     * thread until they have; Java handlers run on their dispatcher, the IO
     * pool by default. Throws and runs no task when the limits, rates or recurrences declared in code cannot be
     * inserted. See [Pendenz.runPending].
     *
     * @throws IllegalArgumentException when the options do not fit the registered task types
     */
    @JvmOverloads
    public fun runPending(options: WorkerOptions = WorkerOptions()): Int =
        runBlockingUnchecked { pendenz.runPending(options) }

    /**
     * Runs the schedule check, the retention rules and the pass for cycles once; returns how many rows the
     * retention deleted or archived. See [Pendenz.runMaintenance].
     */
    @JvmOverloads
    public fun runMaintenance(options: WorkerOptions = WorkerOptions()): Int =
        runBlockingUnchecked { pendenz.runMaintenance(options) }

    /**
     * How far the clock of this queue is from the time of its database: positive when the clock is ahead,
     * negative when it is behind, empty when the store gives no time, as the in-memory store does. See
     * [Pendenz.measureClockDifference] and ADR 0058.
     */
    public fun measureClockDifference(): Optional<Duration> =
        Optional.ofNullable(runBlockingUnchecked { pendenz.measureClockDifference() })

    /**
     * What each running worker says about its polls, for a health check: a worker whose `openPollDuration` keeps
     * growing claims no task. Empty when no worker runs here. No statement is sent. See [Pendenz.getWorkerStates].
     */
    public fun getWorkerStates(): List<WorkerState> = pendenz.getWorkerStates()

    /**
     * Starts a worker on this queue's own threads. Close the handle, or this queue, to stop it. The worker outlives
     * failures of the database, also at its start; one that ends by an [Error] is logged at `ERROR` and is not started
     * again. See [Pendenz.startWorker].
     *
     * @throws IllegalArgumentException when the options do not fit the registered task types
     * @throws IllegalStateException when this queue is closed
     */
    @JvmOverloads
    public fun startWorker(options: WorkerOptions = WorkerOptions()): WorkerHandle {
        checkOpen()
        val job = pendenz.startWorker(scope + uncaughtExceptionHandler, options)
        val handle = WorkerHandle(job)
        job.invokeOnCompletion { exception ->
            val isStopped = isClosed || handle.isStopRequested
            if (!isStopped || exception !is CancellationException) {
                log.error("a worker of this PendenzJava has ended by itself and is not started again", exception)
            }
        }
        return handle
    }

    /**
     * Stops every worker started here, waiting for the graceful shutdown of
     * each. `*Async` calls already under way finish; new ones and new
     * workers are refused with [IllegalStateException]. On a thread that
     * is interrupted the workers are told to stop and the call throws
     * without waiting for them.
     */
    override fun close() {
        isClosed = true
        stopAndJoin(scope.coroutineContext.job)
    }

    /**
     * Collects what a [PendenzJava] needs; obtain one through [PendenzJava.builder].
     *
     * @param inner the builder of the core, which takes every setting except the handler executor, the blocking
     *   interceptors and the handlers; those are kept here until [build].
     */
    public class Builder<ID : Any> internal constructor(
        private val inner: Pendenz.Builder<ID>,
    ) {
        private var handlerDispatcher: CoroutineDispatcher = Dispatchers.IO

        /** Registrations wait for [build], so the dispatcher and the interceptors apply however late they are set. */
        private val registrations = mutableListOf<(CoroutineDispatcher, List<BlockingTaskInterceptor<ID>>) -> Unit>()
        private val interceptors = mutableListOf<BlockingTaskInterceptor<ID>>()

        /** Use this data source, one connection and transaction per operation. See [Pendenz.Builder.dataSource]. */
        public fun dataSource(dataSource: DataSource): Builder<ID> = apply { inner.dataSource(dataSource) }

        /**
         * Use connections from an existing transaction manager, such as Spring's through `pendenz-spring`.
         *
         * @param provider opens the transactions of the queue, or joins the one of the caller.
         */
        public fun connectionProvider(provider: ConnectionProvider): Builder<ID> =
            apply { inner.connectionProvider(provider) }

        /**
         * Use connections from a transaction manager written in Java.
         *
         * @param provider opens the transactions of the queue, or joins the one of the caller.
         */
        public fun connectionProvider(provider: BlockingConnectionProvider): Builder<ID> =
            apply { inner.connectionProvider(provider.asConnectionProvider()) }

        /** Replace the storage implementation entirely; no data source is needed then. See [Pendenz.Builder.store]. */
        public fun store(store: TaskStore<ID>): Builder<ID> = apply { inner.store(store) }

        /** Keep tasks in memory instead of a database, for tests. See [Pendenz.Builder.inMemory]. */
        public fun inMemory(): Builder<ID> = apply { inner.inMemory() }

        /** Enable cycles in [cycleTable]. */
        public fun enableCycles(cycleTable: CycleTable<ID>): Builder<ID> = apply { inner.enableCycles(cycleTable) }

        /** Enable cycles in the default cycle table. */
        public fun enableCycles(): Builder<ID> = apply { inner.enableCycles() }

        /** Enable concurrency limits per resource in [limitTable]. */
        public fun enableResourceLimits(limitTable: ResourceLimitTable): Builder<ID> =
            apply { inner.enableResourceLimits(limitTable) }

        /** Enable concurrency limits per resource in the default table. */
        public fun enableResourceLimits(): Builder<ID> = apply { inner.enableResourceLimits() }

        /** Enable resource blocks in [blockTable] (ADR 0035). */
        public fun enableResourceBlocks(blockTable: ResourceBlockTable): Builder<ID> =
            apply { inner.enableResourceBlocks(blockTable) }

        /** Enable resource blocks in the default table (ADR 0035). */
        public fun enableResourceBlocks(): Builder<ID> = apply { inner.enableResourceBlocks() }

        /** Enable rate limits per resource in [rateTable], with the starts in [startTable] (ADR 0040). */
        public fun enableResourceRates(
            rateTable: ResourceRateTable,
            startTable: ResourceStartTable,
        ): Builder<ID> = apply { inner.enableResourceRates(rateTable, startTable) }

        /** Enable rate limits per resource in the default tables (ADR 0040); needs [enableResourceLimits]. */
        public fun enableResourceRates(): Builder<ID> = apply { inner.enableResourceRates() }

        /** Enable execution timeouts per task type as data, kept in [timeoutTable] (ADR 0060). */
        public fun enableExecutionTimeouts(timeoutTable: ExecutionTimeoutTable): Builder<ID> =
            apply { inner.enableExecutionTimeouts(timeoutTable) }

        /** Enable execution timeouts per task type as data, kept in the default table (ADR 0060). */
        public fun enableExecutionTimeouts(): Builder<ID> = apply { inner.enableExecutionTimeouts() }

        /** Enable pauses of the queue and of task types, kept in [pauseTable] (ADR 0087). */
        public fun enablePauses(pauseTable: PauseTable): Builder<ID> = apply { inner.enablePauses(pauseTable) }

        /** Enable pauses of the queue and of task types, kept in the default table (ADR 0087). */
        public fun enablePauses(): Builder<ID> = apply { inner.enablePauses() }

        /** Enable recurring cycles with their rules in [recurrenceTable] (ADR 0059); needs [enableCycles]. */
        public fun enableRecurringCycles(recurrenceTable: CycleRecurrenceTable): Builder<ID> =
            apply { inner.enableRecurringCycles(recurrenceTable) }

        /** Enable recurring cycles with their rules in the default table (ADR 0059); needs [enableCycles]. */
        public fun enableRecurringCycles(): Builder<ID> = apply { inner.enableRecurringCycles() }

        /**
         * Declares the rule by which the cycles of [type] recur; it is inserted only where the table has no
         * row for the type. See [Pendenz.Builder.cycleRecurrence].
         */
        @JvmOverloads
        public fun cycleRecurrence(
            type: TaskType<*>,
            recurrence: CycleRecurrence,
            enabled: Boolean = true,
        ): Builder<ID> = apply { inner.cycleRecurrence(type, recurrence, enabled) }

        /** Use this clock instead of the system clock in UTC, for example in tests. See [Pendenz.Builder.clock]. */
        public fun clock(clock: Clock): Builder<ID> = apply { inner.clock(clock) }

        /**
         * Name under which this process locks tasks; host and a random suffix by default. See
         * [Pendenz.Builder.workerId].
         */
        public fun workerId(workerId: String): Builder<ID> = apply { inner.workerId(workerId) }

        /** Add a hook for metrics or logs; may be called several times. See [Pendenz.Builder.listener]. */
        public fun listener(listener: TaskListener<ID>): Builder<ID> = apply { inner.listener(listener) }

        /**
         * Enclose every blocking handler registered here in [interceptor], on
         * the handler's thread; the first registered is the outermost. See
         * [BlockingTaskInterceptor].
         */
        public fun interceptor(interceptor: BlockingTaskInterceptor<ID>): Builder<ID> =
            apply { interceptors += interceptor }

        /**
         * Enclose every handler run in [interceptor], a [TaskInterceptor]
         * written in Kotlin, such as one a library ships. It runs on the
         * worker's coroutine, outside the blocking interceptors, and is the
         * way a coroutine context element reaches the handler's thread.
         */
        public fun interceptor(interceptor: TaskInterceptor<ID>): Builder<ID> = apply { inner.interceptor(interceptor) }

        /**
         * Fill actor and correlation id where a call leaves them out; see [CallerContextProvider].
         *
         * @param callerContextProvider asked on the thread of the call; [CallerContextProvider.NONE] by default.
         */
        public fun callerContextProvider(callerContextProvider: CallerContextProvider): Builder<ID> =
            apply { inner.callerContextProvider(callerContextProvider) }

        /**
         * Describe the exception of a failed attempt for `last_error`; see [LastErrorFormatter] and ADR 0043.
         *
         * @param lastErrorFormatter gets the exception and returns the text that is stored.
         */
        public fun lastErrorFormatter(lastErrorFormatter: LastErrorFormatter): Builder<ID> =
            apply { inner.lastErrorFormatter(lastErrorFormatter) }

        /**
         * Where blocking handlers run, also those registered before; the IO pool of the coroutines by default.
         *
         * @param executor runs one handler per thread, so it needs as many threads as the workers run tasks at once.
         */
        public fun handlerExecutor(executor: Executor): Builder<ID> =
            apply { handlerDispatcher = executor.asCoroutineDispatcher() }

        /**
         * Registers a task type with a blocking handler.
         *
         * @param type the task type; each is registered once.
         * @param handler runs every task of the type, several at once on different threads.
         */
        public fun <P : Any> register(
            type: TaskType<P>,
            handler: JavaTaskHandler<ID, P>,
        ): Builder<ID> =
            apply {
                registrations += { dispatcher, interceptors ->
                    inner.register(type, handler.asTaskHandler(dispatcher, interceptors))
                }
            }

        /**
         * Registers a task type with a blocking handler that produces a result, stored and validated per
         * [resultConfig].
         *
         * @param type the task type; each is registered once.
         * @param handler runs every task of the type, several at once on different threads, and returns the result.
         */
        public fun <P : Any, R : Any> register(
            type: TaskType<P>,
            resultConfig: TaskResultConfig<P, R>,
            handler: JavaResultHandler<ID, P, R>,
        ): Builder<ID> =
            apply {
                registrations += { dispatcher, interceptors ->
                    inner.register(type, resultConfig, handler.asResultHandler(dispatcher, interceptors))
                }
            }

        /**
         * Enqueues [payload] as a task of [type] at every fire time of [schedule]; see `Pendenz.Builder.schedule`.
         *
         * @param name identifies the schedule among those of the task table; two queues that give the same name and a
         *   [type] of the same name share one occurrence.
         */
        public fun <P : Any> schedule(
            name: String,
            type: TaskType<P>,
            payload: P,
            schedule: Schedule,
        ): Builder<ID> = apply { inner.schedule(name, type, payload, schedule) }

        /**
         * Takes the tasks of every planned cycle of [type] from [source], asked when the cycle starts:
         * `cycleSource(SEND_INVOICE_TYPE, cycle -> CyclePlan.of(CycleTaskDefinition.query(UNSENT)))`. See
         * `Pendenz.Builder.cycleSource`.
         */
        public fun <P : Any> cycleSource(
            type: TaskType<P>,
            source: CycleSource<ID, P>,
        ): Builder<ID> = apply { inner.cycleSource(type, source) }

        /**
         * After every cycle of [predecessor], plan a cycle of [type] behind it, in the transaction of the start (ADR
         * 0067): `cycleAfter(SCAN_TYPE, TRENDS_TYPE)`. Without [awaitedPredecessorEnd] the successor is called off
         * behind a cancelled predecessor; with `AwaitedPredecessorEnd.ANY` it starts then as well. See
         * `Pendenz.Builder.cycleAfter`.
         */
        @JvmOverloads
        public fun cycleAfter(
            predecessor: TaskType<*>,
            type: TaskType<*>,
            awaitedPredecessorEnd: AwaitedPredecessorEnd = AwaitedPredecessorEnd.FINISHED,
        ): Builder<ID> = apply { inner.cycleAfter(predecessor, type, awaitedPredecessorEnd) }

        public fun build(): PendenzJava<ID> {
            val interceptors = interceptors.toList()
            registrations.forEach { it(handlerDispatcher, interceptors) }
            registrations.clear()
            return PendenzJava(inner.build())
        }
    }

    public companion object {
        private val log = LoggerFactory.getLogger(PendenzJava::class.java)

        /** A builder for the default table with `bigint` ids. */
        @JvmStatic
        public fun builder(): Builder<Long> = builder(TaskTable())

        /** A builder for [taskTable], whose id type becomes the queue's. */
        @JvmStatic
        public fun <ID : Any> builder(taskTable: TaskTable<ID>): Builder<ID> = Builder(Pendenz.builder(taskTable))

        /**
         * The facade in front of [pendenz], a queue built with the Kotlin
         * builder or by a framework. Both then work on the same queue;
         * closing the facade stops only the workers started through it.
         */
        @JvmStatic
        public fun <ID : Any> wrap(pendenz: Pendenz<ID>): PendenzJava<ID> = PendenzJava(pendenz)
    }
}
