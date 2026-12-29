package io.github.pendenzlib

import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.connection.DataSourceConnectionProvider
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.cycle.CyclePass
import io.github.pendenzlib.cycle.CyclePlan
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.cycle.CycleService
import io.github.pendenzlib.cycle.CycleSource
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleSuccessorRuleCheck
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.cycle.DeclaredCycleSuccessorRule
import io.github.pendenzlib.cycle.RegisteredCycleSource
import io.github.pendenzlib.cycle.ReservedCreatorCheck
import io.github.pendenzlib.cycle.SuccessorCreatorUtils
import io.github.pendenzlib.listener.CallerContextProvider
import io.github.pendenzlib.listener.CompositeTaskListener
import io.github.pendenzlib.listener.LastErrorFormatter
import io.github.pendenzlib.listener.OperatorMove
import io.github.pendenzlib.listener.QueueOperation
import io.github.pendenzlib.listener.TaskInterceptor
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.resource.ResourceService
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schedule.RegisteredSchedule
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schedule.ScheduleCreatorUtils
import io.github.pendenzlib.schedule.ScheduleOccurrencePlanner
import io.github.pendenzlib.schedule.ScheduleState
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.ExecutionTimeoutTable
import io.github.pendenzlib.schema.PauseTable
import io.github.pendenzlib.schema.QueueSchema
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.schema.resolvePayloadColumns
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.ExecutionTimeoutStore
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.OperatorMoveUtils
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.jdbc.JdbcTaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.worker.DatabaseClockReader
import io.github.pendenzlib.worker.MaintenancePass
import io.github.pendenzlib.worker.RuntimeSettingInsertRunner
import io.github.pendenzlib.worker.Worker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource

/**
 * The queue. Built once per task table with [Pendenz.create], then used to
 * enqueue tasks and to run workers.
 *
 * Everything replaceable is a method of the builder with a default: the
 * store, the connection provider, the clock, the worker id.
 *
 * ```kotlin
 * val pendenz = Pendenz.create {
 *     dataSource(dataSource)
 *     register(sendInvoiceType) { _, invoice -> mail.send(invoice) }
 * }
 * val worker = pendenz.startWorker(applicationScope) // worker.cancel() stops it
 * pendenz.enqueue(sendInvoiceType, SendInvoice(42, "Globex"))
 * ```
 *
 * @param ID the id type of the table, see [io.github.pendenzlib.schema.IdType].
 * @param taskStore where the queue keeps its tasks.
 * @param taskRegistry the registered types with their handlers, schedules and cycle sources.
 * @param clock the queue's time, by which a task is due and a lock expires.
 * @param workerId the name this process locks tasks under.
 * @param taskListener hears of the events of the queue; the listeners of the builder in one.
 * @property callerContextProvider where calls that leave out actor or correlation id find them (ADR 0036);
 *   [CallerContextProvider.NONE] unless the builder set one. Public for facades that hand a call to another thread and
 *   so read the defaults first.
 * @property queueSchema the tables this queue reads and writes, with the optional ones it turned on (ADR 0037); null
 *   for `inMemory()` and for a `store(...)` of the application, which bring their own.
 * @param declaredRecurrences the recurrences of the builder, inserted where the table has no row for the type.
 */
@Suppress(
    "TooManyFunctions", // one method per thing the queue does: enqueue, find, run, cycles; the API dictates it
    "LongParameterList", // the constructor is private and filled only by the Builder
)
public class Pendenz<ID : Any> private constructor(
    private val taskStore: TaskStore<ID>,
    private val taskRegistry: TaskRegistry<ID>,
    private val clock: Clock,
    private val workerId: String,
    private val taskListener: TaskListener<ID>,
    public val callerContextProvider: CallerContextProvider,
    public val queueSchema: QueueSchema<ID>?,
    private val declaredRecurrences: List<CycleRecurrenceSetting>,
) {
    /**
     * Enqueues a task in its own transaction.
     *
     * @param type the task type, registered on this queue as this instance.
     * @param payload what the handler receives, stored as the type's payload mapping writes it.
     * @param options the optional attributes of the task: run time, id, idempotency key, creator, lane,
     *   priority, resource and correlation id; see [EnqueueOptions].
     * @return the task's id; the id of the existing task when the idempotency key is taken.
     * @throws IllegalArgumentException when [type] is not registered on this queue, or as another instance; when
     *   the lane starts with `cycle:`; and when the creator or the idempotency key starts with a prefix the
     *   queue reserves, such as `schedule:`.
     * @throws IllegalStateException when the [HoldOnEnqueueRule] of [type] returns a reason that cannot be used.
     */
    public suspend fun <P : Any> enqueue(
        type: TaskType<P>,
        payload: P,
        options: EnqueueOptions<ID> = EnqueueOptions(),
    ): ID = enqueue(type, payload, options, callerContextProvider)

    /**
     * Like [enqueue], with [callerContextProvider] in place of the queue's own. For code that hands the call to
     * another thread: it asks the provider of the queue on the caller's thread, puts the answers into [options] and
     * gives [CallerContextProvider.NONE] here, so that nobody is asked again on the other thread (ADR 0036).
     *
     * @param type the task type, registered on this queue as this instance.
     * @param payload what the handler receives, stored as the type's payload mapping writes it.
     * @param callerContextProvider names the creator and the correlation id where [options] leave them out.
     * @return the task's id; the id of the existing task when the idempotency key is taken.
     * @throws IllegalArgumentException in the cases of the other [enqueue].
     * @throws IllegalStateException when the [HoldOnEnqueueRule] of [type] returns a reason that cannot be used.
     */
    public suspend fun <P : Any> enqueue(
        type: TaskType<P>,
        payload: P,
        options: EnqueueOptions<ID>,
        callerContextProvider: CallerContextProvider,
    ): ID {
        val definition = createTaskDefinition(options, callerContextProvider)
        return runWithEvents { transaction, events -> insert(transaction, events, type, payload, definition) }
    }

    /**
     * Enqueues a task in its own transaction, with the attributes [configure] sets on the builder of
     * [EnqueueOptions]: `enqueue(type, payload) { runAt = tomorrow }` (ADR 0063).
     *
     * @param type the task type, registered on this queue as this instance.
     * @param payload what the handler receives, stored as the type's payload mapping writes it.
     */
    @JvmSynthetic
    public suspend inline fun <P : Any> enqueue(
        type: TaskType<P>,
        payload: P,
        configure: EnqueueOptions.Builder<ID>.() -> Unit,
    ): ID = enqueue(type, payload, EnqueueOptions<ID>().toBuilder().apply(configure).build())

    /**
     * Enqueues a task inside the caller's transaction. The task becomes
     * visible to workers when that transaction commits, and disappears with
     * it on rollback, together with whatever business change caused it.
     * The listener hears of it when this returns, before the caller's
     * commit (ADR 0032).
     *
     * @param connection the caller's connection, in a transaction the caller commits or rolls back.
     * @param payload what the handler receives, stored as the type's payload mapping writes it.
     * @param options the optional attributes of the task, see [EnqueueOptions]; none by default.
     * @return the task's id; the id of the existing task when the idempotency key is taken.
     * @throws IllegalArgumentException when [type] is not registered on this queue, or as another instance; when
     *   the lane starts with `cycle:`; and when the creator or the idempotency key starts with a prefix the
     *   queue reserves, such as `schedule:`.
     * @throws IllegalStateException when the [HoldOnEnqueueRule] of [type] returns a reason that cannot be used.
     */
    public fun <P : Any> enqueue(
        connection: Connection,
        type: TaskType<P>,
        payload: P,
        options: EnqueueOptions<ID> = EnqueueOptions(),
    ): ID {
        val definition = createTaskDefinition(options)
        return runWithEventsOnConnection(
            connection,
        ) { transaction, events -> insert(transaction, events, type, payload, definition) }
    }

    /**
     * Enqueues a task inside the caller's transaction, with the attributes [configure] sets on the builder of
     * [EnqueueOptions].
     *
     * @param connection the caller's connection, in a transaction the caller commits or rolls back.
     * @param type the task type, registered on this queue as this instance.
     * @param payload what the handler receives, stored as the type's payload mapping writes it.
     */
    @JvmSynthetic
    public inline fun <P : Any> enqueue(
        connection: Connection,
        type: TaskType<P>,
        payload: P,
        configure: EnqueueOptions.Builder<ID>.() -> Unit,
    ): ID = enqueue(connection, type, payload, EnqueueOptions<ID>().toBuilder().apply(configure).build())

    /** What [options] ask for, with the caller's identity where they leave it out; read on the caller's thread. */
    private fun createTaskDefinition(
        options: EnqueueOptions<ID>,
        callerContextProvider: CallerContextProvider = this.callerContextProvider,
    ): NewTaskDefinition<ID> =
        NewTaskDefinition(
            options.runAt,
            options.id,
            options.idempotencyKey,
            options.createdBy ?: callerContextProvider.resolveActor(),
            options.lane,
            options.priority,
            options.resource,
            null,
            options.correlationId ?: callerContextProvider.resolveCorrelationId(),
        )

    /**
     * Enqueues [requests] in one transaction of its own, with the result of
     * calling [enqueue] for each in order: a taken idempotency key yields
     * the existing task's id or replaces a waiting task, as the type says.
     * Every request is checked before the first row is written; when one
     * fails, nothing is stored. See ADR 0046.
     *
     * @param createdBy who or what enqueues the list, for every request whose options name no creator;
     *   [CallerContextProvider.resolveActor] when omitted.
     * @return the tasks' ids, in the order of [requests].
     * @throws IllegalArgumentException when [enqueue] would refuse one of the requests.
     * @throws IllegalStateException when the [HoldOnEnqueueRule] of a type returns a reason that cannot be used.
     */
    public suspend fun enqueueAll(
        requests: List<EnqueueRequest<ID, *>>,
        createdBy: String? = null,
    ): List<ID> {
        if (requests.isEmpty()) return emptyList()
        val actor = resolveActor(createdBy)
        val correlation = callerContextProvider.resolveCorrelationId()
        return runWithEvents { transaction, events -> insertAll(transaction, events, requests, actor, correlation) }
    }

    /**
     * Enqueues [requests] inside the caller's transaction, as the suspend
     * overload does in its own. Nothing is written when a request fails its
     * checks, so the caller's transaction holds the whole list or none of
     * it. The listener hears of the tasks when this returns (ADR 0032).
     *
     * @param connection the caller's connection, in a transaction the caller commits or rolls back.
     * @param createdBy the creator of the requests that name none; null, the default, asks the caller context.
     * @throws IllegalArgumentException when [enqueue] would refuse one of the requests.
     * @throws IllegalStateException when the [HoldOnEnqueueRule] of a type returns a reason that cannot be used.
     */
    public fun enqueueAll(
        connection: Connection,
        requests: List<EnqueueRequest<ID, *>>,
        createdBy: String? = null,
    ): List<ID> {
        if (requests.isEmpty()) return emptyList()
        val actor = resolveActor(createdBy)
        val correlation = callerContextProvider.resolveCorrelationId()
        return runWithEventsOnConnection(
            connection,
        ) { transaction, events -> insertAll(transaction, events, requests, actor, correlation) }
    }

    private fun insertAll(
        transaction: StoreTransaction,
        events: ListenerEventBuffer<ID>,
        requests: List<EnqueueRequest<ID, *>>,
        createdBy: String?,
        defaultCorrelation: String?,
    ): List<ID> {
        ReservedCreatorCheck.requireNotReserved(createdBy)
        val now = clock.instant()
        val tasks = requests.map { it.createNewTask(createdBy, defaultCorrelation, now) }
        val insertedTasks = taskStore.insertAll(transaction, tasks)
        tasks.zip(insertedTasks).forEach { (task, inserted) ->
            if (inserted.isNew) events.add { it.onEnqueued(inserted.id, task.type) }
            val reason = task.statusReason
            if ((inserted.isNew || inserted.isReplacement) && reason != null) {
                events.add { it.onHeld(inserted.id, task.type, reason) }
            }
        }
        return insertedTasks.map { it.id }
    }

    /**
     * The row for one request of [enqueueAll], checked as [insert] checks a single task. The creator is the
     * one of the request, else [createdBy], which is the one of the call or of the caller's defaults.
     */
    private fun <P : Any> EnqueueRequest<ID, P>.createNewTask(
        createdBy: String?,
        defaultCorrelation: String?,
        now: Instant,
    ): NewTask<ID> {
        requireRegistered(taskType)
        val lane = enqueueOptions.lane
        require(!CycleLaneCodec.isCycleLane(lane)) { "lane '$lane' belongs to a cycle; start a cycle instead" }
        ReservedCreatorCheck.requireNotReserved(enqueueOptions.createdBy)
        ScheduleCreatorUtils.requireUnreservedPrefix("idempotencyKey", enqueueOptions.idempotencyKey)
        val definition =
            NewTaskDefinition(
                enqueueOptions.runAt,
                enqueueOptions.id,
                enqueueOptions.idempotencyKey,
                enqueueOptions.createdBy ?: createdBy,
                lane,
                enqueueOptions.priority,
                enqueueOptions.resource,
                null,
                enqueueOptions.correlationId ?: defaultCorrelation,
            )
        return taskType.createNewTask(payload, definition, now)
    }

    @Suppress("LongParameterList") // the transaction, its events, and what enqueue takes
    private fun <P : Any> insert(
        transaction: StoreTransaction,
        events: ListenerEventBuffer<ID>,
        type: TaskType<P>,
        payload: P,
        definition: NewTaskDefinition<ID>,
    ): ID {
        requireRegistered(type)
        require(
            !CycleLaneCodec.isCycleLane(definition.lane),
        ) { "lane '${definition.lane}' belongs to a cycle; start a cycle instead" }
        ReservedCreatorCheck.requireNotReserved(definition.createdBy)
        ScheduleCreatorUtils.requireUnreservedPrefix("idempotencyKey", definition.idempotencyKey)
        val insertedTask = insertWithoutChecks(transaction, type, payload, definition)
        if (insertedTask.isNew) events.add { it.onEnqueued(insertedTask.id, type.name) }
        // A replacement inserts no row, but the rule of the type may hold the new payload (ADR 0044, ADR 0054)
        val reason = insertedTask.heldFor
        if ((insertedTask.isNew || insertedTask.isReplacement) && reason != null) {
            events.add { it.onHeld(insertedTask.id, type.name, reason) }
        }
        return insertedTask.id
    }

    /**
     * What [insertWithoutChecks] stored.
     *
     * @property id the id of the stored task; that of the existing one when the idempotency key was taken.
     * @property isNew whether a row was inserted; false when the key was taken, also when the row was replaced.
     * @property isReplacement whether the task that waited under the same idempotency key took the new values; it keeps
     *   its id.
     * @property heldFor the reason the rule of the type gave for the new values, null for none; it holds the stored
     *   task only when [isNew] or [isReplacement].
     */
    private class EnqueuedTaskResult<ID : Any>(
        val id: ID,
        val isNew: Boolean,
        val isReplacement: Boolean,
        val heldFor: String?,
    )

    /** Stores one task of a registered type. */
    private fun <P : Any> insertWithoutChecks(
        transaction: StoreTransaction,
        type: TaskType<P>,
        payload: P,
        definition: NewTaskDefinition<ID>,
    ): EnqueuedTaskResult<ID> {
        val task = type.createNewTask(payload, definition, clock.instant())
        val insertedTask = taskStore.insert(transaction, task)
        return EnqueuedTaskResult(insertedTask.id, insertedTask.isNew, insertedTask.isReplacement, task.statusReason)
    }

    /**
     * Resumes a held task: records [actor] and the time, clears the reason
     * of the hold, and lets the task run, now or at its run time when that
     * lies ahead. Returns false when the task is not ON_HOLD or does not exist. Nobody is
     * refused: who may resume, the creator included, is decided by the
     * application before it calls (ADR 0052, ADR 0054).
     *
     * @param id the held task.
     */
    public suspend fun resume(
        id: ID,
        actor: String,
    ): Boolean =
        runWithEvents { transaction, events ->
            val task = taskStore.find(transaction, id) ?: return@runWithEvents false
            val now = clock.instant()
            if (!taskStore.resume(transaction, id, actor, now)) return@runWithEvents false
            val to = OperatorMoveUtils.resolveResumeStatus(task.runAt, now)
            val move = OperatorMove(id, task.type, QueueOperation.RESUME, TaskStatus.ON_HOLD, to, actor, null)
            events.add { it.onOperatorMove(move) }
            true
        }

    /**
     * Restarts a finished task: PENDING, to run now even if its run time
     * lay ahead, attempts kept (ADR 0031). A succeeded task runs its
     * handler again; a task that was cancelled while it was held runs
     * without having been resumed (ADR 0053, ADR 0054). A held task is not
     * restarted but resumed.
     *
     * Returns false and changes nothing for a task in another status, for an
     * id that does not exist, for a cancelled task whose handler has not
     * returned, which still has its `lockedBy`, and for a task of a
     * cancelled cycle. A restart in a finished cycle makes the cycle ACTIVE
     * again, in the same transaction.
     *
     * @param id the finished task.
     * @param actor who restarts the task, for the events; null, the default, asks the caller context.
     */
    public suspend fun restart(
        id: ID,
        actor: String? = null,
    ): Boolean {
        val who = resolveActor(actor)
        return runWithEvents { transaction, events ->
            val task = taskStore.find(transaction, id) ?: return@runWithEvents false
            // The cycle row first, then the task: the order the cancel of a cycle takes its locks in
            val cycle =
                task.lane
                    ?.takeIf {
                        CycleLaneCodec.isCycleLane(
                            it,
                        )
                    }?.let { taskStore.cycles?.lockCycle(transaction, it) }
            if (cycle?.status == CycleStatus.CANCELLED) return@runWithEvents false
            val now = clock.instant()
            val previousStatus =
                taskStore.move(
                    transaction,
                    id,
                    TaskStatusTransitionUtils.restartableStatuses,
                    TaskStatus.PENDING,
                    null,
                    now,
                )
                    ?: return@runWithEvents false
            if (cycle?.status == CycleStatus.FINISHED) {
                cycleStore.updateCycleStatus(
                    transaction,
                    cycle.id,
                    setOf(CycleStatus.FINISHED),
                    CycleStatus.ACTIVE,
                    now,
                )
            }
            val move =
                OperatorMove(id, task.type, QueueOperation.RESTART, previousStatus, TaskStatus.PENDING, who, null)
            events.add { it.onOperatorMove(move) }
            true
        }
    }

    /**
     * Marks a failed or held task as SUCCEEDED without running it. Returns whether it changed: false for a
     * task in another status and for an id that does not exist.
     *
     * @param id the failed or held task.
     * @param actor who completes the task, for the events; null, the default, asks the caller context.
     */
    public suspend fun complete(
        id: ID,
        actor: String? = null,
    ): Boolean =
        runOperatorMove(
            id,
            actor,
            QueueOperation.COMPLETE,
            TaskStatusTransitionUtils.completableStatuses,
            TaskStatus.SUCCEEDED,
            null,
        )

    /**
     * Holds a task that waits to run: ON_HOLD with [reason] until an operator
     * resumes, completes or cancels it. Returns whether it changed: false
     * for a task in another status and for an id that does not exist; a
     * task that is held already keeps its reason (ADR 0054).
     *
     * @param id the task that waits to run.
     * @param actor who holds the task, for the events; null, the default, asks the caller context.
     * @throws IllegalArgumentException when [reason] is blank.
     */
    public suspend fun hold(
        id: ID,
        reason: String,
        actor: String? = null,
    ): Boolean {
        require(reason.isNotBlank()) { "the reason to hold a task must not be blank" }
        return runOperatorMove(
            id,
            actor,
            QueueOperation.HOLD,
            TaskStatusTransitionUtils.holdableStatuses,
            TaskStatus.ON_HOLD,
            reason,
        )
    }

    /**
     * Cancels a task in any status that is not finished, with [reason] in
     * the status reason column when one is given; without one the column keeps its
     * text. A running one is cancelled at its next heartbeat and holds its
     * resource slot until its handler has returned (ADR 0031). Returns false
     * for a task that is finished and for an id that does not exist.
     *
     * @param id the task to cancel.
     * @param actor who cancels the task, for the events; null, the default, asks the caller context.
     * @throws IllegalArgumentException when [reason] is blank.
     */
    public suspend fun cancel(
        id: ID,
        reason: String? = null,
        actor: String? = null,
    ): Boolean {
        require(reason == null || reason.isNotBlank()) { "the reason to cancel a task must not be blank" }
        return runOperatorMove(
            id,
            actor,
            QueueOperation.CANCEL,
            TaskStatusTransitionUtils.cancellableStatuses,
            TaskStatus.CANCELLED,
            reason,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun runOperatorMove(
        id: ID,
        actor: String?,
        operation: QueueOperation,
        fromStatuses: Set<TaskStatus>,
        toStatus: TaskStatus,
        reason: String?,
    ): Boolean {
        val who = resolveActor(actor)
        return runWithEvents { transaction, events ->
            val task = taskStore.find(transaction, id) ?: return@runWithEvents false
            val previousStatus =
                taskStore.move(transaction, id, fromStatuses, toStatus, reason, clock.instant())
                    ?: return@runWithEvents false
            val move = OperatorMove(id, task.type, operation, previousStatus, toStatus, who, reason)
            events.add { it.onOperatorMove(move) }
            true
        }
    }

    /**
     * Reads a task back, for operations and tests.
     *
     * @param id the task to read; the result is null when there is none with this id.
     */
    public suspend fun find(id: ID): TaskRecord<ID>? = taskStore.runInReadTransaction { taskStore.find(it, id) }

    /** The tasks matching [query], newest first, for screens, agents and tests. */
    public suspend fun readTasks(query: TaskQuery = TaskQuery()): List<TaskRecord<ID>> =
        taskStore.runInReadTransaction { taskStore.search(it, query) }

    /**
     * What waits in the table, one [Backlog] per task type with rows that
     * are not finished: counts per status and the oldest due run time. One
     * grouped query; meant for metrics and screens, not for every request.
     */
    public suspend fun readBacklog(): List<Backlog> =
        taskStore.runInReadTransaction { taskStore.readBacklog(it, clock.instant()) }

    /**
     * Where every schedule registered on this queue stands, in registration
     * order: its newest occurrence, its newest successful one, and when it
     * runs next. One read transaction; it never inserts an occurrence.
     * Schedules that only other instances know are not listed. See ADR 0034.
     */
    public suspend fun readSchedules(): List<ScheduleState<ID>> {
        if (taskRegistry.schedules.isEmpty()) return emptyList()
        val occurrences = ScheduleOccurrencePlanner(taskStore, taskRegistry.schedules)
        return taskStore.runInReadTransaction { transaction ->
            taskRegistry.schedules.map { occurrences.readState(transaction, it) }
        }
    }

    private val operationRunner = QueueOperationRunner(taskStore, taskListener, callerContextProvider)

    private suspend fun <T> runWithEvents(block: (StoreTransaction, ListenerEventBuffer<ID>) -> T): T =
        operationRunner.runWithEvents(block)

    private fun <T> runWithEventsOnConnection(
        connection: Connection,
        block: (StoreTransaction, ListenerEventBuffer<ID>) -> T,
    ): T = operationRunner.runWithEventsOnConnection(connection, block)

    private fun resolveActor(given: String?): String? = operationRunner.resolveActor(given)

    private fun resolveCorrelationId(given: String?): String? = operationRunner.resolveCorrelationId(given)

    /**
     * The operations on cycles and on the rules by which they recur (ADR 0063). An operation throws an
     * [IllegalStateException] when it is called on a queue without `enableCycles()`.
     */
    public val cycles: CycleService<ID> = CycleService(taskStore, taskRegistry, clock, operationRunner)

    private val cycleStore: CycleStore<ID>
        get() = checkNotNull(taskStore.cycles) { "cycles are not enabled; call enableCycles() on the builder" }

    /** The workers between the call of [runWorker] and its end. */
    private val runningWorkers = CopyOnWriteArrayList<Worker<ID>>()

    /** What this queue will write into its tables, for `PostgresSchemaCheck` (ADR 0051). */
    internal val schemaFacts: SchemaCheckInput
        get() =
            SchemaCheckInput(
                workerId = workerId,
                typeNames = taskRegistry.typeNames,
                payloadColumns = resolvePayloadColumns(taskRegistry.taskTypes).map { it.name },
                scheduleCreators = taskRegistry.schedules.map { it.creator },
                maxScheduleKeyLength =
                    taskRegistry.schedules
                        .mapNotNull {
                            it.calculateLongestIdempotencyKeyLength(
                                clock.instant(),
                            )
                        }.maxOrNull(),
                fixedResourceNames =
                    taskRegistry.taskTypes.mapNotNull {
                        (it.resource as? TaskResourceAssignment.Fixed)
                            ?.name
                    },
                seededLimitNames = taskRegistry.taskTypes.mapNotNull { it.resource.defaultLimit?.name },
                seededRateNames = taskRegistry.taskTypes.mapNotNull { it.resource.defaultRate?.name },
                describesErrorsByDefault = taskRegistry.describesErrorsByDefault,
                seededRecurrenceTypes = declaredRecurrences.map { it.taskType },
                successorCreators = taskRegistry.cycleSuccessors.keys.map { SuccessorCreatorUtils.formatCreator(it) },
                recurringTypes =
                    if (taskStore.cycleRecurrences ==
                        null
                    ) {
                        emptyList()
                    } else {
                        taskRegistry.cycleSources.keys.toList()
                    },
            )

    /**
     * The operations on resources: limits, rates and blocks (ADR 0063). An operation whose table is not
     * enabled on the builder throws an [IllegalStateException] when it is called.
     */
    public val resources: ResourceService =
        ResourceService(taskStore, clock) { name, until, reason -> taskListener.onResourceBlocked(name, until, reason) }

    /**
     * Pauses the whole queue or one task type, for the workers of every process (ADR 0087). An operation throws an
     * [IllegalStateException] when it is called on a queue without `enablePauses()`.
     */
    public val pauses: PauseService = PauseService(taskStore, taskRegistry, clock, operationRunner)

    private val timeouts: ExecutionTimeoutStore
        get() =
            checkNotNull(
                taskStore.executionTimeouts,
            ) { "execution timeouts are not enabled; call enableExecutionTimeouts() on the builder" }

    /**
     * Sets how long one run of a handler of [type] may take, in place of what the type and the worker say
     * in code, in both directions (ADR 0060). It holds for tasks that are claimed after the call; a run
     * that has started keeps its timeout.
     *
     * The core checks no permission and records no actor for this call (ADR 0052).
     *
     * @throws IllegalArgumentException when [type] is not registered, or [timeout] is below one millisecond
     *   or above a hundred thousand years of 365 days.
     */
    public suspend fun setExecutionTimeout(
        type: TaskType<*>,
        timeout: Duration,
    ) {
        taskRegistry.requireRegistered(type)
        require(timeout >= ExecutionTimeoutSetting.MIN_TIMEOUT) { "timeout must be at least 1 ms, was $timeout" }
        require(timeout <= ExecutionTimeoutSetting.MAX_TIMEOUT) {
            "timeout must be at most ${ExecutionTimeoutSetting.MAX_TIMEOUT}, was $timeout"
        }
        taskStore.runInTransaction { timeouts.setTimeout(it, type.name, timeout) }
    }

    /**
     * Removes the timeout of the task type named [taskType] from the table, also that of a type this queue
     * does not know; returns whether there was one. Tasks claimed after that run under the timeout from
     * code again (ADR 0060).
     */
    public suspend fun removeExecutionTimeout(taskType: String): Boolean =
        taskStore.runInTransaction { timeouts.removeTimeout(it, taskType) }

    /** Every row of the timeout table as it stands, by type, also rows a worker cannot use (ADR 0060). */
    public suspend fun readExecutionTimeouts(): List<ExecutionTimeoutSetting> =
        taskStore.runInReadTransaction { timeouts.readTimeouts(it) }

    /** Inserts what the task types and the builder declare where the tables have no row yet. */
    private val settingSeeder = RuntimeSettingSeeder(taskStore, taskRegistry, declaredRecurrences)

    /** Whether [type] is the very instance registered under its name; only that one may enqueue (ADR 0018). */
    public fun isRegistered(type: TaskType<*>): Boolean = taskRegistry.isRegistered(type)

    /**
     * How far the clock of this queue is from the time of its database, by two readings of the clock around
     * one answer of the database: positive when the clock is ahead, negative when it is behind, zero when
     * the answer lies between the two readings. Null when the store gives no time, as the in-memory store
     * does. The database is asked in a read transaction. A worker logs a warning beyond
     * [WorkerOptions.clockTolerance]; see ADR 0058.
     */
    public suspend fun measureClockDifference(): Duration? = DatabaseClockReader(taskStore, clock).measureDifference()

    /**
     * Runs a worker until the calling coroutine is cancelled. It is in [getWorkerStates] until this call returns
     * or throws.
     *
     * A failure of the database does not end the worker: the step that failed is logged and repeated. So is the insert
     * of the limits and rates declared in code, before which the worker claims no task (ADR 0086); it is tried again
     * after each [WorkerOptions.pollInterval], 500 ms by default. An [Error] ends the worker and is thrown here.
     * A stop waits for a transaction that is under way and for running handlers.
     *
     * @param options how the worker polls, runs and cleans up; see [WorkerOptions] for the defaults.
     * @throws IllegalArgumentException when the options do not fit the registered task types
     */
    public suspend fun runWorker(options: WorkerOptions = WorkerOptions()) {
        val worker = Worker(workerId, taskStore, taskRegistry, clock, options, taskListener)
        runningWorkers += worker
        try {
            val settingRunner = RuntimeSettingInsertRunner(workerId, settingSeeder, options)
            // A resource without a row is unlimited, so no task is claimed before (ADR 0086)
            settingRunner.insertLimitsAndRates()
            coroutineScope {
                // No claim reads them, so they do not hold the polls back
                launch { settingRunner.insertRecurrences() }
                worker.run()
            }
        } finally {
            runningWorkers -= worker
        }
    }

    /**
     * What each worker that runs in this queue object says about its polls, for a health check (ADR 0079): a
     * worker whose [WorkerState.openPollDuration] keeps growing claims no task. The list is empty when no worker
     * runs here, one that ended is not in it, and workers of other processes never are.
     *
     * No statement is sent, so the call answers also while the database does not.
     */
    public fun getWorkerStates(): List<WorkerState> = runningWorkers.map { it.state }

    /**
     * Runs every due task in the calling coroutine, one after the other, until
     * nothing is due, and returns how many ran. A task whose type is paused is
     * left alone (ADR 0087). Outcomes are recorded as a
     * worker would record them; a throwing handler does not throw here.
     *
     * Meant for tests, with [Builder.inMemory] and a controlled [Clock], and
     * for driving the queue from a scheduler of your own instead of a worker.
     *
     * The limits, rates and recurrences declared in code are inserted first. Unlike a worker, which repeats that, the
     * call throws what the store throws when it fails, a [java.sql.SQLException] with the JDBC store, and runs no
     * task.
     *
     * @param options the worker options that apply to the calls, such as the lock timeout; the poll interval is not
     *   used.
     * @throws IllegalArgumentException when the options do not fit the registered task types
     */
    public suspend fun runPending(options: WorkerOptions = WorkerOptions()): Int {
        settingSeeder.insertAll(options)
        return Worker(workerId, taskStore, taskRegistry, clock, options, taskListener).runPending()
    }

    /**
     * Gives every schedule its next occurrence where none is open, then
     * applies the retention rule of every registered task type once and
     * returns how many rows were deleted or archived. After that it runs
     * the pass for cycles once: cycles whose tasks are all finished are
     * marked FINISHED, the successors of rules that wait behind a
     * cancelled cycle are called off (ADR 0067), the next cycle of every
     * recurrence is planned (ADR 0059), and planned cycles that are due
     * and whose type is not paused (ADR 0087) are started. Workers
     * do the first on their own every [WorkerOptions.maintenanceInterval]
     * and the second every [WorkerOptions.cycleInterval], unless the
     * interval is zero; see ADR 0011, ADR 0029, ADR 0033 and ADR 0057.
     *
     * @param options the options that apply to the passes, such as the retention batch size; their intervals are not
     *   used.
     */
    public suspend fun runMaintenance(options: WorkerOptions = WorkerOptions()): Int {
        val removedTaskCount = MaintenancePass(taskStore, taskRegistry, clock, options, taskListener).run()
        settingSeeder.insertRecurrencesAndLogFailure(options)
        CyclePass(taskStore, taskRegistry, clock, options, taskListener).run()
        return removedTaskCount
    }

    /**
     * Starts a worker in [scope] and returns its job; cancel the job to stop. The worker outlives failures of the
     * database, also at its start; see [runWorker].
     *
     * @param options how the worker polls, runs and cleans up; see [WorkerOptions] for the defaults.
     * @throws IllegalArgumentException when the options do not fit the registered task types
     */
    public fun startWorker(
        scope: CoroutineScope,
        options: WorkerOptions = WorkerOptions(),
    ): Job {
        // Before the launch, so options that do not fit the task types fail the caller and not the coroutine
        taskRegistry.requireSufficientLockTimeout(options)
        return scope.launch { runWorker(options) }
    }

    private fun requireRegistered(type: TaskType<*>) = taskRegistry.requireRegistered(type)

    /**
     * Collects what a [Pendenz] needs. Obtain one through [Pendenz.create].
     *
     * @param taskTable the table of the tasks; its id type is that of the queue and of the cycles.
     */
    @Suppress("TooManyFunctions") // one method per thing that can be configured, by design
    public class Builder<ID : Any> internal constructor(
        private val taskTable: TaskTable<ID>,
    ) {
        private var connections: ConnectionProvider? = null
        private var taskStore: TaskStore<ID>? = null
        private var cycleTable: CycleTable<ID>? = null
        private var limitTable: ResourceLimitTable? = null
        private var blockTable: ResourceBlockTable? = null
        private var rateTable: ResourceRateTable? = null
        private var startTable: ResourceStartTable? = null
        private var recurrenceTable: CycleRecurrenceTable? = null
        private var timeoutTable: ExecutionTimeoutTable? = null
        private var pauseTable: PauseTable? = null
        private val recurrences = LinkedHashMap<String, Pair<TaskType<*>, CycleRecurrenceSetting>>()
        private var clock: Clock = Clock.systemUTC()
        private var workerId: String = createDefaultWorkerId()
        private val registrations = LinkedHashMap<String, TaskRegistry.HandlerRegistration<ID, *>>()
        private val schedules = LinkedHashMap<String, RegisteredSchedule<*>>()
        private val cycleSources = LinkedHashMap<String, RegisteredCycleSource<ID, *>>()
        private val successors = ArrayList<DeclaredCycleSuccessorRule>()
        private val listeners = ArrayList<TaskListener<ID>>()
        private val interceptors = ArrayList<TaskInterceptor<ID>>()
        private var callerContextProvider: CallerContextProvider? = null
        private var lastErrorFormatter: LastErrorFormatter? = null

        /**
         * Use this data source, one connection and transaction per operation.
         *
         * @param dataSource gives the connections; the queue sets auto-commit off for a transaction and closes the
         *   connection after it.
         */
        public fun dataSource(dataSource: DataSource): Builder<ID> =
            apply { connections = DataSourceConnectionProvider(dataSource) }

        /**
         * Use connections from an existing transaction manager.
         *
         * @param provider opens the transactions of the queue, or joins one that is active.
         */
        public fun connectionProvider(provider: ConnectionProvider): Builder<ID> = apply { connections = provider }

        /**
         * Replace the storage implementation entirely; no data source is needed then.
         *
         * @param store used in place of the JDBC store; [build] refuses the `enable...` options for tables beside it.
         */
        public fun store(store: TaskStore<ID>): Builder<ID> = apply { this.taskStore = store }

        /** Keep tasks in memory instead of a database, for tests. See [InMemoryTaskStore]. */
        public fun inMemory(): Builder<ID> = store(InMemoryTaskStore(taskTable.idType))

        /** Enable concurrency limits per resource, kept in [limitTable]; `pendenz_resource_limit` by default. */
        @JvmOverloads
        public fun enableResourceLimits(limitTable: ResourceLimitTable = ResourceLimitTable()): Builder<ID> =
            apply { this.limitTable = limitTable }

        /**
         * Enable rate limits per resource, kept in [rateTable], with every claim of a rate-limited task recorded
         * in [startTable]; `pendenz_resource_rate` and `pendenz_resource_start` by default. Needs
         * [enableResourceLimits], whose claim lock the rates use. See ADR 0040.
         */
        @JvmOverloads
        public fun enableResourceRates(
            rateTable: ResourceRateTable = ResourceRateTable(),
            startTable: ResourceStartTable = ResourceStartTable(),
        ): Builder<ID> =
            apply {
                this.rateTable = rateTable
                this.startTable = startTable
            }

        /**
         * Enable resource blocks, kept in [blockTable]; `pendenz_resource_block` by default. Handlers block
         * a resource by throwing [ResourceUnavailableException], operators with SQL or [ResourceService.block]. See
         * ADR 0035.
         */
        @JvmOverloads
        public fun enableResourceBlocks(blockTable: ResourceBlockTable = ResourceBlockTable()): Builder<ID> =
            apply { this.blockTable = blockTable }

        /** Enable cycles, kept in [cycleTable]; the default table is `pendenz_cycle` with the task table's id type. */
        @JvmOverloads
        public fun enableCycles(cycleTable: CycleTable<ID> = CycleTable(taskTable.idType)): Builder<ID> =
            apply { this.cycleTable = cycleTable }

        /**
         * Enable execution timeouts per task type that are data, kept in [timeoutTable];
         * `pendenz_execution_timeout` by default. A poll that claimed a task reads the table, and a row wins
         * over `TaskType.executionTimeout` and `WorkerOptions.executionTimeout`. See ADR 0060.
         */
        @JvmOverloads
        public fun enableExecutionTimeouts(timeoutTable: ExecutionTimeoutTable = ExecutionTimeoutTable()): Builder<ID> =
            apply { this.timeoutTable = timeoutTable }

        /**
         * Enable pauses of the whole queue or of a task type, kept in [pauseTable]; `pendenz_pause` by default.
         * Every poll reads the table, and so does every start of a planned cycle. A pause stops only the queues on
         * the task table that enable it. No task type may be named `*`, which stands for the whole queue. See
         * ADR 0087.
         */
        @JvmOverloads
        public fun enablePauses(pauseTable: PauseTable = PauseTable()): Builder<ID> =
            apply { this.pauseTable = pauseTable }

        /**
         * Enable recurring cycles, with one row per task type in [recurrenceTable]; `pendenz_cycle_recurrence`
         * by default. Needs [enableCycles]. The pass for cycles then keeps one planned cycle ahead for every
         * row that is switched on and whose type has a [cycleSource] on this queue. See ADR 0059.
         */
        @JvmOverloads
        public fun enableRecurringCycles(recurrenceTable: CycleRecurrenceTable = CycleRecurrenceTable()): Builder<ID> =
            apply { this.recurrenceTable = recurrenceTable }

        /**
         * Declares the rule by which the cycles of [type] recur. It is inserted only where the table has no
         * row for the type, when the first worker starts or at the first `runPending` or `runMaintenance`;
         * after that the table holds what applies, and a change by an operator survives a restart. Needs a
         * [cycleSource] for the type and, on the database store, [enableRecurringCycles]. See ADR 0059 and
         * ADR 0069.
         *
         * @param recurrence when the next cycle is planned, see [CycleRecurrence].
         * @param enabled false inserts the row switched off, so that no cycle is planned until an operator turns it on;
         *   true by default.
         */
        @JvmOverloads
        public fun cycleRecurrence(
            type: TaskType<*>,
            recurrence: CycleRecurrence,
            enabled: Boolean = true,
        ): Builder<ID> =
            apply {
                require(type.name !in recurrences) { "task type '${type.name}' already has a recurrence" }
                recurrences[type.name] = type to CycleRecurrenceSetting.of(type.name, recurrence, enabled)
            }

        /**
         * Use this clock, for tests or for a time source other than the system's.
         *
         * @param clock decides when a task is due and when a lock expires; workers of one table need clocks that agree.
         */
        public fun clock(clock: Clock): Builder<ID> = apply { this.clock = clock }

        /**
         * Name under which this process locks tasks; defaults to host and a random suffix.
         *
         * @param workerId written into the lock column of a claimed task; no two processes may share one.
         */
        public fun workerId(workerId: String): Builder<ID> = apply { this.workerId = workerId }

        /**
         * Add a hook for metrics or logs; may be called several times. See [TaskListener].
         *
         * @param listener called for every event of the queue, after the listeners added before it.
         */
        public fun listener(listener: TaskListener<ID>): Builder<ID> = apply { listeners += listener }

        /**
         * Enclose every handler run in [interceptor]; may be called several
         * times, the first registered is the outermost. See [TaskInterceptor].
         */
        public fun interceptor(interceptor: TaskInterceptor<ID>): Builder<ID> = apply { interceptors += interceptor }

        /**
         * Fill actor and correlation id from [callerContextProvider] where a call leaves
         * them out; at most once. See [CallerContextProvider].
         */
        public fun callerContextProvider(callerContextProvider: CallerContextProvider): Builder<ID> =
            apply {
                require(
                    this.callerContextProvider == null,
                ) { "a caller context provider is set twice; a queue takes one" }
                this.callerContextProvider = callerContextProvider
            }

        /**
         * Describe the exception that ended a failed attempt with [lastErrorFormatter], for `last_error`; at most
         * once. `Throwable.toString()` by default. See [LastErrorFormatter].
         */
        public fun lastErrorFormatter(lastErrorFormatter: LastErrorFormatter): Builder<ID> =
            apply {
                require(this.lastErrorFormatter == null) { "a last error formatter is set twice; a queue takes one" }
                this.lastErrorFormatter = lastErrorFormatter
            }

        /**
         * Register a task type with the handler that runs it.
         *
         * @param type the type to register; its name is unique within the queue.
         * @param handler runs every task of the type.
         */
        public fun <P : Any> register(
            type: TaskType<P>,
            handler: TaskHandler<ID, P>,
        ): Builder<ID> =
            apply {
                require(registrations.put(type.name, TaskRegistry.HandlerRegistration(type, handler)) == null) {
                    "task type '${type.name}' is registered twice"
                }
            }

        /**
         * Register a task type with a handler that produces a result, stored and validated as [resultConfig] says.
         *
         * @param type the type to register; its name is unique within the queue.
         * @param handler runs every task of the type and returns the result.
         */
        public fun <P : Any, R : Any> register(
            type: TaskType<P>,
            resultConfig: TaskResultConfig<P, R>,
            handler: ResultProducingTaskHandler<ID, P, R>,
        ): Builder<ID> =
            apply {
                require(
                    registrations.put(type.name, TaskRegistry.HandlerRegistration(type, resultConfig, handler)) == null,
                ) {
                    "task type '${type.name}' is registered twice"
                }
            }

        /**
         * Enqueue [payload] as a task of [type] at every fire time of [schedule],
         * one occurrence at a time: the next is inserted when the last one has
         * succeeded or failed for good, or by the next maintenance sweep when it was
         * cancelled. An occurrence that is ON_HOLD stops the series until it is
         * resumed, completed or cancelled. The occurrences are ordinary tasks created
         * by `schedule:` and [name]. See ADR 0033.
         *
         * @param name unique within the queue; 1 to 100 letters, digits, `.`, `_` or `-`.
         * @param type must be registered on this builder, before or after this call.
         */
        public fun <P : Any> schedule(
            name: String,
            type: TaskType<P>,
            payload: P,
            schedule: Schedule,
        ): Builder<ID> =
            apply {
                require(schedules.put(name, RegisteredSchedule(name, type, payload, schedule)) == null) {
                    "schedule '$name' is registered twice"
                }
            }

        /**
         * Take the tasks of every planned cycle of [type] from [source], asked when the cycle starts
         * (ADR 0057). One source per type; needs cycles, and [type] registered on this builder, before or
         * after this call. `cycles.start` needs no source. The successor type of a rule of [cycleAfter] needs
         * one: its cycles are planned.
         */
        public fun <P : Any> cycleSource(
            type: TaskType<P>,
            source: CycleSource<ID, P>,
        ): Builder<ID> =
            apply {
                require(cycleSources.put(type.name, RegisteredCycleSource(type, source)) == null) {
                    "task type '${type.name}' has two cycle sources; a type takes one"
                }
            }

        /**
         * A source that answers with the tasks alone, for a lambda: priority 0 and the resource the task
         * type chooses. For another priority or resource, such as [io.github.pendenzlib.cycle.CycleResource.none],
         * answer with a [CyclePlan] in the overload with a [CycleSource].
         *
         * @param type the type of the cycles the source is for, registered on this queue as this instance.
         * @param createTaskDefinition called when a planned cycle starts, with its row; returns the tasks to insert.
         */
        @JvmSynthetic
        public fun <P : Any> cycleSource(
            type: TaskType<P>,
            createTaskDefinition: (CycleRecord<ID>) -> CycleTaskDefinition<P>,
        ): Builder<ID> = cycleSource(type, CycleSource { CyclePlan(createTaskDefinition(it)) })

        /**
         * After every cycle of [predecessor], plan a cycle of [type] (ADR 0067). The transaction that starts
         * a cycle of [predecessor] inserts the cycle of [type] as `PLANNED` behind it, created by `successor:`
         * and the name of [predecessor]: for `cycles.start`, for a handler's `startCycle` and for the start
         * of a planned cycle by the pass. The pass starts the successor once its predecessor has ended as
         * [awaitedPredecessorEnd] asks, and with [AwaitedPredecessorEnd.FINISHED] it calls the successor off
         * behind a predecessor that was cancelled.
         *
         * A type may have several successors and follow several types; the rules must not form a circle.
         * Needs cycles, both types registered on this builder and a [cycleSource] for [type], before or after
         * this call. The rule is read from the queue that starts the cycle: an instance without it starts
         * cycles of [predecessor] that nothing follows.
         */
        @JvmOverloads
        public fun cycleAfter(
            predecessor: TaskType<*>,
            type: TaskType<*>,
            awaitedPredecessorEnd: AwaitedPredecessorEnd = AwaitedPredecessorEnd.FINISHED,
        ): Builder<ID> =
            apply {
                require(successors.none { it.predecessor.name == predecessor.name && it.taskType.name == type.name }) {
                    "a cycle of '${type.name}' follows every cycle of '${predecessor.name}' already; " +
                        "the rule is registered twice"
                }
                successors += DeclaredCycleSuccessorRule(predecessor, type, awaitedPredecessorEnd)
            }

        public fun build(): Pendenz<ID> {
            val types = registrations.values.map { it.taskType }
            requireSchedulesOfRegisteredTypes()
            requireDatabaseStoreForTables()
            requireNoTypeNamedAsWholeQueue()
            val effectiveStore =
                taskStore ?: JdbcTaskStore(
                    taskTable,
                    requireNotNull(connections) {
                        "a dataSource, connectionProvider or store is required; call dataSource(), " +
                            "connectionProvider(), store() or inMemory() on the builder"
                    },
                    resolvePayloadColumns(types),
                    cycleTable = cycleTable,
                    limitTable = limitTable,
                    blockTable = blockTable,
                    rateTable = rateTable,
                    startTable = startTable,
                    recurrenceTable = recurrenceTable,
                    timeoutTable = timeoutTable,
                    pauseTable = pauseTable,
                )
            val limitedTypeNames = types.filter { it.resource.defaultLimit != null }.map { it.name }
            require(limitedTypeNames.isEmpty() || effectiveStore.resourceLimits != null) {
                "task types $limitedTypeNames declare a resource limit, but resource limits are not enabled; " +
                    "call enableResourceLimits()"
            }
            val ratedTypeNames = types.filter { it.resource.defaultRate != null }.map { it.name }
            require(ratedTypeNames.isEmpty() || effectiveStore.resourceRates != null) {
                "task types $ratedTypeNames declare a resource rate, but resource rates are not enabled; " +
                    "call enableResourceRates()"
            }
            requireUsableCycleSources(effectiveStore)
            requireUsableRecurrences(effectiveStore)
            return Pendenz(
                taskStore = effectiveStore,
                taskRegistry = createRegistry(effectiveStore),
                clock = clock,
                workerId = workerId,
                taskListener = CompositeTaskListener(listeners.toList()),
                callerContextProvider = callerContextProvider ?: CallerContextProvider.NONE,
                queueSchema = if (taskStore == null) createSchema() else null,
                declaredRecurrences = recurrences.values.map { it.second },
            )
        }

        private fun createSchema(): QueueSchema<ID> =
            QueueSchema(
                taskTable,
                cycleTable,
                limitTable,
                blockTable,
                rateTable,
                startTable,
                recurrenceTable,
                timeoutTable,
                pauseTable,
            )

        /** The type column of the pause table cannot tell such a type from the whole queue (ADR 0087). */
        private fun requireNoTypeNamedAsWholeQueue() {
            require(pauseTable == null || PauseSetting.WHOLE_QUEUE !in registrations) {
                "a task type is named '${PauseSetting.WHOLE_QUEUE}', which stands for the whole queue in the pause " +
                    "table; give the type another name"
            }
        }

        /** The optional tables belong to the database store, and some of them need another. */
        private fun requireDatabaseStoreForTables() {
            val optional =
                listOf(cycleTable, limitTable, blockTable, rateTable, recurrenceTable, timeoutTable, pauseTable)
            require(taskStore == null || optional.all { it == null }) {
                "enableCycles(), enableResourceLimits(), enableResourceBlocks(), enableResourceRates(), " +
                    "enableRecurringCycles(), enableExecutionTimeouts() and enablePauses() configure the tables of " +
                    "the database store; with store() or inMemory() the store brings its own"
            }
            require(recurrenceTable == null || cycleTable != null) {
                "recurring cycles plan cycles; call enableCycles() as well"
            }
            require(rateTable == null || limitTable != null) {
                "resource rates use the claim lock of the resource limits; call enableResourceLimits() as well, " +
                    "its table may stay empty"
            }
        }

        /** A declared recurrence needs the cycle source of its type, and a store with recurrences (ADR 0059). */
        private fun requireUsableRecurrences(store: TaskStore<ID>) {
            recurrences.values.forEach { (type, _) ->
                require(cycleSources[type.name]?.taskType === type) {
                    "the recurrence of task type '${type.name}' needs a cycle source for that type; " +
                        "register one with cycleSource()"
                }
            }
            require(recurrences.isEmpty() || store.cycleRecurrences != null) {
                "task types ${recurrences.keys} have a recurrence, but recurring cycles are not enabled; " +
                    "call enableRecurringCycles()"
            }
        }

        /** A schedule enqueues its type, which has to be registered as the same instance (ADR 0018). */
        private fun requireSchedulesOfRegisteredTypes() {
            schedules.values.forEach {
                require(registrations[it.taskType.name]?.taskType === it.taskType) {
                    "schedule '${it.name}' enqueues task type '${it.taskType.name}', " +
                        "which is not registered as this instance; register the instance the schedule names"
                }
            }
        }

        /** A cycle source needs its type registered as the same instance, and a store with cycles (ADR 0057). */
        private fun requireUsableCycleSources(store: TaskStore<ID>) {
            cycleSources.values.forEach {
                require(registrations[it.taskType.name]?.taskType === it.taskType) {
                    "the cycle source of task type '${it.taskType.name}' needs that type registered as this " +
                        "instance; register the instance the source was given for"
                }
            }
            require(cycleSources.isEmpty() || store.cycles != null) {
                "task types ${cycleSources.keys} have a cycle source, but cycles are not enabled; call enableCycles()"
            }
        }

        private fun createRegistry(store: TaskStore<ID>): TaskRegistry<ID> =
            TaskRegistry(
                registrations.toMap(),
                schedules.values.toList(),
                interceptors.toList(),
                lastErrorFormatter ?: LastErrorFormatter.DEFAULT,
                cycleSources.toMap(),
                CycleSuccessorRuleCheck.checkRules(
                    successors,
                    isRegistered = { registrations[it.name]?.taskType === it },
                    hasSource = { cycleSources[it.name]?.taskType === it },
                    cyclesEnabled = store.cycles != null,
                ),
            )

        private fun createDefaultWorkerId(): String {
            val host = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("unknown-host")
            return "$host-${UUID.randomUUID().toString().take(RANDOM_SUFFIX_LENGTH)}"
        }
    }

    public companion object {
        /**
         * Builds a queue on the default table with `bigint` ids.
         *
         * @param configure sets up the queue on its [Builder].
         */
        @JvmStatic
        public fun create(configure: Builder<Long>.() -> Unit): Pendenz<Long> = create(TaskTable(), configure)

        /**
         * Builds a queue on [taskTable], whose id type becomes the queue's.
         *
         * @param configure sets up the queue on its [Builder].
         */
        @JvmStatic
        public fun <ID : Any> create(
            taskTable: TaskTable<ID>,
            configure: Builder<ID>.() -> Unit,
        ): Pendenz<ID> = builder(taskTable).apply(configure).build()

        /** A builder for [taskTable], for callers that cannot pass a Kotlin lambda. */
        @JvmStatic
        public fun <ID : Any> builder(taskTable: TaskTable<ID>): Builder<ID> = Builder(taskTable)
    }
}

/** How much of a random UUID a default worker id carries after the host name. */
private const val RANDOM_SUFFIX_LENGTH = 8
