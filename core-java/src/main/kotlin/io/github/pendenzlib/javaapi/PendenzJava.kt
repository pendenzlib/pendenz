package io.github.pendenzlib.javaapi

import io.github.pendenzlib.Backlog
import io.github.pendenzlib.EnqueueRequest
import io.github.pendenzlib.ExecutionTimeoutSetting
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskRecord
import io.github.pendenzlib.TaskResult
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.cycle.CycleSource
import io.github.pendenzlib.cycle.CycleTasks
import io.github.pendenzlib.cycle.PredecessorEnd
import io.github.pendenzlib.listener.CallerDefaults
import io.github.pendenzlib.listener.ErrorDescription
import io.github.pendenzlib.listener.TaskInterceptor
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.resource.ResourceBlock
import io.github.pendenzlib.resource.ResourceLimit
import io.github.pendenzlib.resource.ResourceRate
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schedule.ScheduleState
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.ExecutionTimeoutTable
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.TaskStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.future.future
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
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
 */
@Suppress("TooManyFunctions") // one blocking method per queue operation, the queue dictates the count
public class PendenzJava<ID : Any> private constructor(
    private val pendenz: Pendenz<ID>,
) : AutoCloseable {
    /** The workers' scope; closing the facade cancels it and so stops them. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The scope of `*Async` calls; closing does not cancel it, a call that started finishes. */
    private val calls = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var closed = false

    private fun checkOpen() = check(!closed) { "this PendenzJava is closed" }

    /**
     * Enqueues through the connection provider and blocks until the task is
     * stored: inside the caller's transaction when the provider joins one,
     * as `SpringConnectionProvider` does within `@Transactional`, otherwise
     * in a transaction of its own.
     */
    @JvmOverloads
    public fun <P : Any> enqueue(
        type: TaskType<P>,
        payload: P,
        options: EnqueueOptions<ID> = EnqueueOptions.defaults(),
    ): ID =
        runBlocking {
            pendenz.enqueue(
                type,
                payload,
                options.runAt,
                options.id,
                options.idempotencyKey,
                options.createdBy,
                options.lane,
                options.priority,
                options.resource,
                options.correlationId,
            )
        }

    /** Enqueues inside the caller's transaction; the caller commits. */
    @JvmOverloads
    public fun <P : Any> enqueue(
        connection: Connection,
        type: TaskType<P>,
        payload: P,
        options: EnqueueOptions<ID> = EnqueueOptions.defaults(),
    ): ID =
        pendenz.enqueue(
            connection,
            type,
            payload,
            options.runAt,
            options.id,
            options.idempotencyKey,
            options.createdBy,
            options.lane,
            options.priority,
            options.resource,
            options.correlationId,
        )

    /**
     * Enqueues [requests] in one transaction and blocks until they are
     * stored, joining the caller's transaction as [enqueue] does. The ids
     * come back in the order of the requests. See ADR 0046.
     *
     * @param createdBy who or what enqueues the whole list; the caller defaults' actor when null.
     */
    @JvmOverloads
    public fun enqueueAll(
        requests: List<EnqueueRequest<*>>,
        createdBy: String? = null,
    ): List<ID> = runBlocking { pendenz.enqueueAll(requests, createdBy) }

    /** Enqueues [requests] inside the caller's transaction; the caller commits. */
    @JvmOverloads
    public fun enqueueAll(
        connection: Connection,
        requests: List<EnqueueRequest<*>>,
        createdBy: String? = null,
    ): List<ID> = pendenz.enqueueAll(connection, requests, createdBy)

    /**
     * Enqueues without blocking the caller. The write runs on another thread,
     * so it never joins the caller's transaction, a Spring one included.
     * The caller defaults are read on the calling thread first, and what
     * they throw is thrown here (ADR 0036).
     */
    @JvmOverloads
    public fun <P : Any> enqueueAsync(
        type: TaskType<P>,
        payload: P,
        options: EnqueueOptions<ID> = EnqueueOptions.defaults(),
    ): CompletableFuture<ID> {
        checkOpen()
        val createdBy = options.createdBy ?: pendenz.callerDefaults.actor()
        val correlationId = options.correlationId ?: pendenz.callerDefaults.correlationId()
        return calls.future {
            pendenz.enqueue(
                type,
                payload,
                options.runAt,
                options.id,
                options.idempotencyKey,
                createdBy,
                options.lane,
                options.priority,
                options.resource,
                correlationId,
            )
        }
    }

    /** Reads a task back, empty when there is none. */
    public fun find(id: ID): Optional<TaskRecord<ID>> = Optional.ofNullable(runBlocking { pendenz.find(id) })

    public fun findAsync(id: ID): CompletableFuture<Optional<TaskRecord<ID>>> {
        checkOpen()
        return calls.future { Optional.ofNullable(pendenz.find(id)) }
    }

    /** The tasks matching [query], newest first. See [Pendenz.tasks]. */
    @JvmOverloads
    public fun tasks(query: TaskQuery = TaskQuery()): List<TaskRecord<ID>> = runBlocking { pendenz.tasks(query) }

    /** What waits in the table, per task type. See [Pendenz.backlog]. */
    public fun backlog(): List<Backlog> = runBlocking { pendenz.backlog() }

    /** Where every schedule of this queue stands. See [Pendenz.schedules]. */
    public fun schedules(): List<ScheduleState<ID>> = runBlocking { pendenz.schedules() }

    /** The Kotlin queue behind this facade, for modules such as `pendenz-mcp` that build on it. */
    public fun asKotlin(): Pendenz<ID> = pendenz

    /** Starts a cycle and blocks until its row and tasks are stored. See [Pendenz.startCycle]. */
    @JvmOverloads
    public fun <P : Any> startCycle(
        type: TaskType<P>,
        tasks: CycleTasks<P>,
        options: CycleOptions<ID> = CycleOptions.defaults(),
    ): ID =
        runBlocking {
            with(
                options,
            ) { pendenz.startCycle(type, tasks, description, createdBy, priority, id, resource, correlationId) }
        }

    /** Starts a cycle inside the caller's transaction; the caller commits. */
    @JvmOverloads
    public fun <P : Any> startCycle(
        connection: Connection,
        type: TaskType<P>,
        tasks: CycleTasks<P>,
        options: CycleOptions<ID> = CycleOptions.defaults(),
    ): ID =
        with(options) {
            pendenz.startCycle(connection, type, tasks, description, createdBy, priority, id, resource, correlationId)
        }

    /**
     * Plans a cycle and blocks until its row is stored; the pass for cycles of a worker starts it. See
     * [Pendenz.planCycle].
     */
    @JvmOverloads
    public fun planCycle(
        type: TaskType<*>,
        options: PlanOptions<ID> = PlanOptions.defaults(),
    ): ID =
        runBlocking {
            with(options) { pendenz.planCycle(type, startsAt, startsAfter, startsAfterEnd, description, createdBy, id) }
        }

    /** Plans a cycle inside the caller's transaction; the caller commits. */
    @JvmOverloads
    public fun planCycle(
        connection: Connection,
        type: TaskType<*>,
        options: PlanOptions<ID> = PlanOptions.defaults(),
    ): ID =
        with(options) {
            pendenz.planCycle(connection, type, startsAt, startsAfter, startsAfterEnd, description, createdBy, id)
        }

    /**
     * Changes the plan of a cycle that is PLANNED. The call gives the whole plan: a condition passed as
     * `null` is removed, and with all three `null` the next pass starts the cycle. Returns false for a
     * cycle that is not PLANNED any more. See [Pendenz.replanCycle].
     */
    public fun replanCycle(
        id: ID,
        startsAt: Instant?,
        startsAfter: ID?,
        startsAfterEnd: PredecessorEnd?,
    ): Boolean = runBlocking { pendenz.replanCycle(id, startsAt, startsAfter, startsAfterEnd) }

    /** Changes the plan of a cycle inside the caller's transaction; the caller commits. */
    public fun replanCycle(
        connection: Connection,
        id: ID,
        startsAt: Instant?,
        startsAfter: ID?,
        startsAfterEnd: PredecessorEnd?,
    ): Boolean = pendenz.replanCycle(connection, id, startsAt, startsAfter, startsAfterEnd)

    public fun findCycle(id: ID): Optional<CycleRecord<ID>> = Optional.ofNullable(runBlocking { pendenz.findCycle(id) })

    /** How many tasks of the cycle are in each status. */
    public fun cycleProgress(id: ID): Map<TaskStatus, Int> = runBlocking { pendenz.cycleProgress(id) }

    @JvmOverloads
    public fun pauseCycle(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlocking { pendenz.pauseCycle(id, actor) }

    @JvmOverloads
    public fun resumeCycle(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlocking { pendenz.resumeCycle(id, actor) }

    @JvmOverloads
    public fun cancelCycle(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlocking { pendenz.cancelCycle(id, actor) }

    /** Resumes a task that is on hold and records who did. See [Pendenz.resume]. */
    public fun resume(
        id: ID,
        actor: String,
    ): Boolean = runBlocking { pendenz.resume(id, actor) }

    /** Resumes every task of an active cycle that is held with exactly [reason]. See [Pendenz.resumeHeld]. */
    public fun resumeHeld(
        id: ID,
        reason: String,
        actor: String,
    ): Int = runBlocking { pendenz.resumeHeld(id, reason, actor) }

    @JvmOverloads
    public fun restart(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlocking { pendenz.restart(id, actor) }

    @JvmOverloads
    public fun complete(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlocking { pendenz.complete(id, actor) }

    /** Holds a task that waits to run, with the reason. See [Pendenz.hold]. */
    @JvmOverloads
    public fun hold(
        id: ID,
        reason: String,
        actor: String? = null,
    ): Boolean = runBlocking { pendenz.hold(id, reason, actor) }

    /**
     * Cancels a task that is not finished; a [reason] is written to its status reason column. See
     * [Pendenz.cancel].
     */
    @JvmOverloads
    public fun cancel(
        id: ID,
        reason: String? = null,
        actor: String? = null,
    ): Boolean = runBlocking { pendenz.cancel(id, reason, actor) }

    /** Sets how many tasks of a resource, or of a `LIKE` pattern, may run at once. See [Pendenz.setResourceLimit]. */
    public fun setResourceLimit(
        name: String,
        maxRunning: Int,
    ): Unit = runBlocking { pendenz.setResourceLimit(name, maxRunning) }

    public fun removeResourceLimit(name: String): Boolean = runBlocking { pendenz.removeResourceLimit(name) }

    public fun resourceLimits(): List<ResourceLimit> = runBlocking { pendenz.resourceLimits() }

    /**
     * Sets how many tasks of a resource, or of a `LIKE` pattern, may be claimed within any window of length
     * [per]. See [Pendenz.setResourceRate].
     */
    public fun setResourceRate(
        name: String,
        maxStarts: Int,
        per: Duration,
    ): Unit = runBlocking { pendenz.setResourceRate(name, maxStarts, per) }

    /** Removes the rate for [name]. See [Pendenz.removeResourceRate]. */
    public fun removeResourceRate(name: String): Boolean = runBlocking { pendenz.removeResourceRate(name) }

    /** Every resource rate. See [Pendenz.resourceRates]. */
    public fun resourceRates(): List<ResourceRate> = runBlocking { pendenz.resourceRates() }

    /**
     * Writes the rule by which the cycles of [type] recur, switched on unless [enabled] is false. See
     * [Pendenz.setCycleRecurrence] and ADR 0059.
     */
    @JvmOverloads
    public fun setCycleRecurrence(
        type: TaskType<*>,
        recurrence: CycleRecurrence,
        enabled: Boolean = true,
    ): Unit = runBlocking { pendenz.setCycleRecurrence(type, recurrence, enabled) }

    /**
     * Sets how long one run of a handler of [type] may take, in place of the timeouts in code; it holds for
     * tasks claimed after the call. See [Pendenz.setExecutionTimeout] and ADR 0060.
     */
    public fun setExecutionTimeout(
        type: TaskType<*>,
        timeout: Duration,
    ): Unit = runBlocking { pendenz.setExecutionTimeout(type, timeout) }

    /** Removes the timeout of the task type named [type] from the table. See [Pendenz.removeExecutionTimeout]. */
    public fun removeExecutionTimeout(type: String): Boolean = runBlocking { pendenz.removeExecutionTimeout(type) }

    /** Every row of the timeout table as it stands, by type. See [Pendenz.executionTimeouts]. */
    public fun executionTimeouts(): List<ExecutionTimeoutSetting> = runBlocking { pendenz.executionTimeouts() }

    /** Removes the recurrence of the task type named [type]. See [Pendenz.removeCycleRecurrence]. */
    public fun removeCycleRecurrence(type: String): Boolean = runBlocking { pendenz.removeCycleRecurrence(type) }

    /** Every recurrence as its row stands. See [Pendenz.cycleRecurrences]. */
    public fun cycleRecurrences(): List<CycleRecurrenceSetting> = runBlocking { pendenz.cycleRecurrences() }

    /** Blocks a resource, or a `LIKE` pattern, until [until]. See [Pendenz.blockResource]. */
    public fun blockResource(
        name: String,
        until: Instant,
        reason: String,
    ): Unit = runBlocking { pendenz.blockResource(name, until, reason) }

    /** Lifts the block of [name]. See [Pendenz.unblockResource]. */
    public fun unblockResource(name: String): Boolean = runBlocking { pendenz.unblockResource(name) }

    /** Every resource block. See [Pendenz.resourceBlocks]. */
    public fun resourceBlocks(): List<ResourceBlock> = runBlocking { pendenz.resourceBlocks() }

    /**
     * Runs every due task and returns how many ran, blocking the calling
     * thread until they have; Java handlers run on their dispatcher, the IO
     * pool by default. See [Pendenz.runPending].
     */
    @JvmOverloads
    public fun runPending(options: WorkerOptions = WorkerOptions()): Int = runBlocking { pendenz.runPending(options) }

    /** Applies retention once and returns how many rows went. See [Pendenz.runMaintenance]. */
    @JvmOverloads
    public fun runMaintenance(options: WorkerOptions = WorkerOptions()): Int =
        runBlocking { pendenz.runMaintenance(options) }

    /**
     * How far the clock of this queue is from the time of its database: positive when the clock is ahead,
     * negative when it is behind, empty when the store gives no time, as the in-memory store does. See
     * [Pendenz.clockDifference] and ADR 0058.
     */
    public fun clockDifference(): Optional<Duration> = Optional.ofNullable(runBlocking { pendenz.clockDifference() })

    /** Starts a worker on this queue's own threads. Close the handle, or this queue, to stop it. */
    @JvmOverloads
    public fun startWorker(options: WorkerOptions = WorkerOptions()): WorkerHandle {
        checkOpen()
        return WorkerHandle(pendenz.startWorker(scope, options))
    }

    /**
     * Stops every worker started here, waiting for the graceful shutdown of
     * each. `*Async` calls already under way finish; new ones and new
     * workers are refused with [IllegalStateException].
     */
    override fun close() {
        closed = true
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
    }

    /** Collects what a [PendenzJava] needs; obtain one through [PendenzJava.builder]. */
    public class Builder<ID : Any> internal constructor(
        private val inner: Pendenz.Builder<ID>,
    ) {
        private var handlerDispatcher: CoroutineDispatcher = Dispatchers.IO

        /** Registrations wait for [build], so the dispatcher and the interceptors apply however late they are set. */
        private val registrations = mutableListOf<(CoroutineDispatcher, List<BlockingTaskInterceptor<ID>>) -> Unit>()
        private val interceptors = mutableListOf<BlockingTaskInterceptor<ID>>()

        public fun dataSource(dataSource: DataSource): Builder<ID> = apply { inner.dataSource(dataSource) }

        /** Use connections from an existing transaction manager, such as Spring's through `pendenz-spring`. */
        public fun connectionProvider(provider: ConnectionProvider): Builder<ID> =
            apply { inner.connectionProvider(provider) }

        /** Use connections from a transaction manager written in Java. */
        public fun connectionProvider(provider: BlockingConnectionProvider): Builder<ID> =
            apply { inner.connectionProvider(provider.asConnectionProvider()) }

        public fun store(store: TaskStore<ID>): Builder<ID> = apply { inner.store(store) }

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

        public fun clock(clock: Clock): Builder<ID> = apply { inner.clock(clock) }

        public fun workerId(workerId: String): Builder<ID> = apply { inner.workerId(workerId) }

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

        /** Fill actor and correlation id where a call leaves them out; see [CallerDefaults]. */
        public fun callerDefaults(defaults: CallerDefaults): Builder<ID> = apply { inner.callerDefaults(defaults) }

        /** Describe the exception of a failed attempt for `last_error`; see [ErrorDescription] and ADR 0043. */
        public fun errorDescription(description: ErrorDescription): Builder<ID> =
            apply { inner.errorDescription(description) }

        /** Where blocking handlers run, also those registered before; the IO pool of the coroutines by default. */
        public fun handlerExecutor(executor: Executor): Builder<ID> =
            apply { handlerDispatcher = executor.asCoroutineDispatcher() }

        /** Registers a task type with a blocking handler. */
        public fun <P : Any> register(
            type: TaskType<P>,
            handler: JavaTaskHandler<ID, P>,
        ): Builder<ID> =
            apply {
                registrations += { dispatcher, interceptors ->
                    inner.register(type, handler.asTaskHandler(dispatcher, interceptors))
                }
            }

        /** Registers a task type with a blocking handler that produces a result, stored and validated per [result]. */
        public fun <P : Any, R : Any> register(
            type: TaskType<P>,
            result: TaskResult<P, R>,
            handler: JavaResultHandler<ID, P, R>,
        ): Builder<ID> =
            apply {
                registrations += { dispatcher, interceptors ->
                    inner.register(type, result, handler.asResultHandler(dispatcher, interceptors))
                }
            }

        /** Enqueues [payload] as a task of [type] at every fire time of [schedule]; see `Pendenz.Builder.schedule`. */
        public fun <P : Any> schedule(
            name: String,
            type: TaskType<P>,
            payload: P,
            schedule: Schedule,
        ): Builder<ID> = apply { inner.schedule(name, type, payload, schedule) }

        /**
         * Takes the tasks of every planned cycle of [type] from [source], asked when the cycle starts:
         * `cycleSource(SEND_INVOICE, cycle -> CyclePlan.of(CycleTasks.query(UNSENT)))`. See
         * `Pendenz.Builder.cycleSource`.
         */
        public fun <P : Any> cycleSource(
            type: TaskType<P>,
            source: CycleSource<ID, P>,
        ): Builder<ID> = apply { inner.cycleSource(type, source) }

        public fun build(): PendenzJava<ID> {
            val interceptors = interceptors.toList()
            registrations.forEach { it(handlerDispatcher, interceptors) }
            registrations.clear()
            return PendenzJava(inner.build())
        }
    }

    public companion object {
        /** A builder for the default table with `bigint` ids. */
        @JvmStatic
        public fun builder(): Builder<Long> = builder(TaskTable())

        /** A builder for [table], whose id type becomes the queue's. */
        @JvmStatic
        public fun <ID : Any> builder(table: TaskTable<ID>): Builder<ID> = Builder(Pendenz.builder(table))

        /**
         * The facade in front of [pendenz], a queue built with the Kotlin
         * builder or by a framework. Both then work on the same queue;
         * closing the facade stops only the workers started through it.
         */
        @JvmStatic
        public fun <ID : Any> wrap(pendenz: Pendenz<ID>): PendenzJava<ID> = PendenzJava(pendenz)
    }
}
