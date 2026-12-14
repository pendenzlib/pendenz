package io.github.pendenzlib

import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.connection.DataSourceConnectionProvider
import io.github.pendenzlib.cycle.CycleBeingStarted
import io.github.pendenzlib.cycle.CycleEvent
import io.github.pendenzlib.cycle.CycleLane
import io.github.pendenzlib.cycle.CyclePass
import io.github.pendenzlib.cycle.CyclePlan
import io.github.pendenzlib.cycle.CyclePlanner
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.cycle.CycleResource
import io.github.pendenzlib.cycle.CycleSource
import io.github.pendenzlib.cycle.CycleStart
import io.github.pendenzlib.cycle.CycleStarter
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleStatusTransitions
import io.github.pendenzlib.cycle.CycleTasks
import io.github.pendenzlib.cycle.PredecessorEnd
import io.github.pendenzlib.cycle.RecurrenceMark
import io.github.pendenzlib.cycle.RegisteredCycleSource
import io.github.pendenzlib.listener.Action
import io.github.pendenzlib.listener.CallerDefaults
import io.github.pendenzlib.listener.ErrorDescription
import io.github.pendenzlib.listener.Listeners
import io.github.pendenzlib.listener.OperatorMove
import io.github.pendenzlib.listener.TaskInterceptor
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.resource.ResourceBlock
import io.github.pendenzlib.resource.ResourceLimit
import io.github.pendenzlib.resource.ResourceRate
import io.github.pendenzlib.resource.TaskResource
import io.github.pendenzlib.schedule.Occurrences
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schedule.ScheduleMark
import io.github.pendenzlib.schedule.ScheduleState
import io.github.pendenzlib.schedule.ScheduledTask
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.ExecutionTimeoutTable
import io.github.pendenzlib.schema.QueueTables
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.schema.payloadColumnsOf
import io.github.pendenzlib.store.CycleRecurrenceStore
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.ExecutionTimeoutStore
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.OperatorMoves
import io.github.pendenzlib.store.ResourceBlockStore
import io.github.pendenzlib.store.ResourceLimitStore
import io.github.pendenzlib.store.ResourceRateStore
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.jdbc.JdbcTaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.worker.ClockComparison
import io.github.pendenzlib.worker.Maintenance
import io.github.pendenzlib.worker.Worker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * The queue. Built once per task table with [Pendenz.create], then used to
 * enqueue tasks and to run workers.
 *
 * Everything replaceable is a method of the builder with a default: the
 * store, the connection provider, the clock, the worker id.
 *
 * @param ID the id type of the table, see [io.github.pendenzlib.schema.IdType].
 */
@Suppress(
    "TooManyFunctions", // one method per thing the queue does: enqueue, find, run, cycles; the API dictates it
    "LongParameterList", // the constructor is private and filled only by the Builder
)
public class Pendenz<ID : Any> private constructor(
    private val store: TaskStore<ID>,
    private val registry: TaskRegistry<ID>,
    private val clock: Clock,
    private val workerId: String,
    private val listener: TaskListener<ID>,
    /**
     * Where calls that leave out actor or correlation id find them (ADR 0036);
     * [CallerDefaults.NONE] unless the builder set one. Public for facades
     * that hand a call to another thread and so read the defaults first.
     */
    public val callerDefaults: CallerDefaults,
    /**
     * The tables this queue reads and writes, with the optional ones it
     * turned on (ADR 0037); null for `inMemory()` and for a `store(...)` of
     * the application, which bring their own.
     */
    public val tables: QueueTables<ID>?,
    private val declaredRecurrences: List<CycleRecurrenceSetting>,
) {
    /**
     * Enqueues a task in its own transaction.
     *
     * @param runAt when the task is due; now when omitted.
     * @param id the id to store the task under; generated when omitted.
     * @param idempotencyKey a key unique per task type. A repeat enqueue with the same key inserts nothing
     *   and returns the existing task's id; see ADR 0009.
     * @param createdBy who or what enqueues: a user, a system, an agent. Stored for operators and handlers.
     *   [CallerDefaults.actor] when omitted.
     * @param lane the fairness group within the type, for example a tenant; single tasks leave it null.
     *   Lanes starting with `cycle:` belong to cycles and are refused.
     *   Lanes take turns at the workers, see ADR 0015.
     * @param priority higher runs first, strictly; 0 by default.
     * @param resource what the task runs against, for concurrency limits; the type's choice when omitted.
     *   See ADR 0017.
     * @param correlationId ties the task and its follow-ups together; see ADR 0019.
     *   [CallerDefaults.correlationId] when omitted.
     * @return the task's id.
     */
    @Suppress("LongParameterList") // one parameter per concept the caller may set, by design
    public suspend fun <P : Any> enqueue(
        type: TaskType<P>,
        payload: P,
        runAt: Instant? = null,
        id: ID? = null,
        idempotencyKey: String? = null,
        createdBy: String? = null,
        lane: String? = null,
        priority: Int = 0,
        resource: String? = null,
        correlationId: String? = null,
    ): ID {
        val spec =
            NewTaskSpec(
                runAt,
                id,
                idempotencyKey,
                actorOr(createdBy),
                lane,
                priority,
                resource,
                null,
                correlationOr(correlationId),
            )
        return reported { tx, events -> insert(tx, events, type, payload, spec) }
    }

    /**
     * Enqueues a task inside the caller's transaction. The task becomes
     * visible to workers when that transaction commits, and disappears with
     * it on rollback, together with whatever business change caused it.
     * The listener hears of it when this returns, before the caller's
     * commit (ADR 0032).
     */
    @Suppress("LongParameterList") // the connection plus what the suspend overload takes
    public fun <P : Any> enqueue(
        connection: Connection,
        type: TaskType<P>,
        payload: P,
        runAt: Instant? = null,
        id: ID? = null,
        idempotencyKey: String? = null,
        createdBy: String? = null,
        lane: String? = null,
        priority: Int = 0,
        resource: String? = null,
        correlationId: String? = null,
    ): ID {
        val spec =
            NewTaskSpec(
                runAt,
                id,
                idempotencyKey,
                actorOr(createdBy),
                lane,
                priority,
                resource,
                null,
                correlationOr(correlationId),
            )
        return reportedIn(connection) { tx, events -> insert(tx, events, type, payload, spec) }
    }

    /**
     * Enqueues [requests] in one transaction of its own, with the result of
     * calling [enqueue] for each in order: a taken idempotency key yields
     * the existing task's id or replaces a waiting task, as the type says.
     * Every request is checked before the first row is written; when one
     * fails, nothing is stored. See ADR 0046.
     *
     * @param createdBy who or what enqueues the whole list; [CallerDefaults.actor] when omitted.
     * @return the tasks' ids, in the order of [requests].
     */
    public suspend fun enqueueAll(
        requests: List<EnqueueRequest<*>>,
        createdBy: String? = null,
    ): List<ID> {
        if (requests.isEmpty()) return emptyList()
        val actor = actorOr(createdBy)
        val correlation = callerDefaults.correlationId()
        return reported { tx, events -> insertAll(tx, events, requests, actor, correlation) }
    }

    /**
     * Enqueues [requests] inside the caller's transaction, as the suspend
     * overload does in its own. Nothing is written when a request fails its
     * checks, so the caller's transaction holds the whole list or none of
     * it. The listener hears of the tasks when this returns (ADR 0032).
     */
    public fun enqueueAll(
        connection: Connection,
        requests: List<EnqueueRequest<*>>,
        createdBy: String? = null,
    ): List<ID> {
        if (requests.isEmpty()) return emptyList()
        val actor = actorOr(createdBy)
        val correlation = callerDefaults.correlationId()
        return reportedIn(connection) { tx, events -> insertAll(tx, events, requests, actor, correlation) }
    }

    private fun insertAll(
        tx: StoreTransaction,
        events: Events<ID>,
        requests: List<EnqueueRequest<*>>,
        createdBy: String?,
        defaultCorrelation: String?,
    ): List<ID> {
        ScheduleMark.requireNotReserved("createdBy", createdBy)
        RecurrenceMark.requireNotReserved("createdBy", createdBy)
        val now = clock.instant()
        val tasks = requests.map { it.newTask(createdBy, defaultCorrelation, now) }
        val stored = store.insertAll(tx, tasks)
        tasks.zip(stored).forEach { (task, inserted) ->
            if (inserted.isNew) events.add { it.onEnqueued(inserted.id, task.type) }
            val reason = task.statusReason
            if ((inserted.isNew || inserted.replaced) && reason != null) {
                events.add { it.onHeld(inserted.id, task.type, reason) }
            }
        }
        return stored.map { it.id }
    }

    /** The row for one request of [enqueueAll], checked as [insert] checks a single task. */
    private fun <P : Any> EnqueueRequest<P>.newTask(
        createdBy: String?,
        defaultCorrelation: String?,
        now: Instant,
    ): NewTask<ID> {
        requireRegistered(type)
        require(!CycleLane.isCycleLane(lane)) { "lane '$lane' belongs to a cycle; start a cycle instead" }
        ScheduleMark.requireNotReserved("idempotencyKey", idempotencyKey)
        val spec =
            NewTaskSpec<ID>(
                runAt,
                null,
                idempotencyKey,
                createdBy,
                lane,
                priority,
                resource,
                null,
                correlationId ?: defaultCorrelation,
            )
        return type.newTask(payload, spec, now)
    }

    @Suppress("LongParameterList") // the transaction, its events, and what enqueue takes
    private fun <P : Any> insert(
        tx: StoreTransaction,
        events: Events<ID>,
        type: TaskType<P>,
        payload: P,
        spec: NewTaskSpec<ID>,
    ): ID {
        requireRegistered(type)
        require(!CycleLane.isCycleLane(spec.lane)) { "lane '${spec.lane}' belongs to a cycle; start a cycle instead" }
        ScheduleMark.requireNotReserved("createdBy", spec.createdBy)
        RecurrenceMark.requireNotReserved("createdBy", spec.createdBy)
        ScheduleMark.requireNotReserved("idempotencyKey", spec.idempotencyKey)
        val stored = insertPermitted(tx, type, payload, spec)
        if (stored.isNew) events.add { it.onEnqueued(stored.id, type.name) }
        // A replacement inserts no row, but the rule of the type may hold the new payload (ADR 0044, ADR 0054)
        val reason = stored.heldFor
        if ((stored.isNew || stored.replaced) && reason != null) {
            events.add { it.onHeld(stored.id, type.name, reason) }
        }
        return stored.id
    }

    /** What [insertPermitted] stored. */
    private class Stored<ID : Any>(
        val id: ID,
        val isNew: Boolean,
        val replaced: Boolean,
        val heldFor: String?,
    )

    /** Stores one task of a registered type. */
    private fun <P : Any> insertPermitted(
        tx: StoreTransaction,
        type: TaskType<P>,
        payload: P,
        spec: NewTaskSpec<ID>,
    ): Stored<ID> {
        val task = type.newTask(payload, spec, clock.instant())
        val inserted = store.insert(tx, task)
        return Stored(inserted.id, inserted.isNew, inserted.replaced, task.statusReason)
    }

    /** The events of one operation, held until its transaction has committed (ADR 0032). */
    private class Events<ID : Any> {
        private val pending = ArrayList<(TaskListener<ID>) -> Unit>()

        fun add(event: (TaskListener<ID>) -> Unit) {
            pending += event
        }

        /** A cycle operation other than a start, reported as `onCycleMoved`. */
        fun moved(event: CycleEvent<ID>) = add { it.onCycleMoved(event) }

        fun deliver(listener: TaskListener<ID>) = pending.forEach { it(listener) }
    }

    /** Runs [block] in a transaction of the store and reports its events once that has committed. */
    private suspend fun <T> reported(block: (StoreTransaction, Events<ID>) -> T): T {
        val (result, events) = store.transaction { tx -> Events<ID>().let { block(tx, it) to it } }
        store.afterCommit { events.deliver(listener) }
        return result
    }

    /** Runs [block] in the caller's transaction and reports its events on return; the caller commits later. */
    private fun <T> reportedIn(
        connection: Connection,
        block: (StoreTransaction, Events<ID>) -> T,
    ): T {
        val events = Events<ID>()
        return block(store.adopt(connection), events).also { events.deliver(listener) }
    }

    /** [given], or the caller's identity from the defaults when it is null; read on the caller's thread. */
    private fun actorOr(given: String?): String? = given ?: callerDefaults.actor()

    private fun correlationOr(given: String?): String? = given ?: callerDefaults.correlationId()

    /**
     * Resumes a held task: records [actor] and the time, clears the reason
     * of the hold, and lets the task run, now or at its run time when that
     * lies ahead. Returns false when the task is not ON_HOLD or does not exist. Nobody is
     * refused: who may resume, the creator included, is decided by the
     * application before it calls (ADR 0052, ADR 0054).
     */
    public suspend fun resume(
        id: ID,
        actor: String,
    ): Boolean =
        reported { tx, events ->
            val task = store.find(tx, id) ?: return@reported false
            val now = clock.instant()
            if (!store.resume(tx, id, actor, now)) return@reported false
            val to = OperatorMoves.released(task.runAt, now)
            val move = OperatorMove(id, task.type, Action.RESUME, TaskStatus.ON_HOLD, to, actor, null)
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
     */
    public suspend fun restart(
        id: ID,
        actor: String? = null,
    ): Boolean {
        val who = actorOr(actor)
        return reported { tx, events ->
            val task = store.find(tx, id) ?: return@reported false
            // The cycle row first, then the task: the order the cancel of a cycle takes its locks in
            val cycle = task.lane?.takeIf { CycleLane.isCycleLane(it) }?.let { store.cycles?.lockCycle(tx, it) }
            if (cycle?.status == CycleStatus.CANCELLED) return@reported false
            val now = clock.instant()
            val left =
                store.move(tx, id, TaskStatusTransitions.restartable, TaskStatus.PENDING, null, now)
                    ?: return@reported false
            if (cycle?.status == CycleStatus.FINISHED) {
                cycles.updateCycleStatus(tx, cycle.id, setOf(CycleStatus.FINISHED), CycleStatus.ACTIVE, now)
            }
            val move = OperatorMove(id, task.type, Action.RESTART, left, TaskStatus.PENDING, who, null)
            events.add { it.onOperatorMove(move) }
            true
        }
    }

    /**
     * Marks a failed or held task as SUCCEEDED without running it. Returns whether it changed: false for a
     * task in another status and for an id that does not exist.
     */
    public suspend fun complete(
        id: ID,
        actor: String? = null,
    ): Boolean = operate(id, actor, Action.COMPLETE, TaskStatusTransitions.completable, TaskStatus.SUCCEEDED, null)

    /**
     * Holds a task that waits to run: ON_HOLD with [reason] until somebody
     * resumes, completes or cancels it. Returns whether it changed: false
     * for a task in another status and for an id that does not exist; a
     * task that is held already keeps its reason (ADR 0054).
     */
    public suspend fun hold(
        id: ID,
        reason: String,
        actor: String? = null,
    ): Boolean {
        require(reason.isNotBlank()) { "the reason to hold a task must not be blank" }
        return operate(id, actor, Action.HOLD, TaskStatusTransitions.holdable, TaskStatus.ON_HOLD, reason)
    }

    /**
     * Cancels a task in any status that is not finished, with [reason] in
     * the status reason column when one is given; without one the column keeps its
     * text, and a blank one is refused as [hold] refuses it. A running one
     * is cancelled at its next heartbeat and holds its resource slot until
     * its handler has returned (ADR 0031). Returns false for a task that is
     * finished and for an id that does not exist.
     */
    public suspend fun cancel(
        id: ID,
        reason: String? = null,
        actor: String? = null,
    ): Boolean {
        require(reason == null || reason.isNotBlank()) { "the reason to cancel a task must not be blank" }
        return operate(id, actor, Action.CANCEL, TaskStatusTransitions.cancellable, TaskStatus.CANCELLED, reason)
    }

    @Suppress("LongParameterList")
    private suspend fun operate(
        id: ID,
        actor: String?,
        action: Action,
        from: Set<TaskStatus>,
        to: TaskStatus,
        reason: String?,
    ): Boolean {
        val who = actorOr(actor)
        return reported { tx, events ->
            val task = store.find(tx, id) ?: return@reported false
            val left = store.move(tx, id, from, to, reason, clock.instant()) ?: return@reported false
            val move = OperatorMove(id, task.type, action, left, to, who, reason)
            events.add { it.onOperatorMove(move) }
            true
        }
    }

    /** Reads a task back, for operations and tests. */
    public suspend fun find(id: ID): TaskRecord<ID>? = store.readTransaction { store.find(it, id) }

    /** The tasks matching [query], newest first, for screens, agents and tests. */
    public suspend fun tasks(query: TaskQuery = TaskQuery()): List<TaskRecord<ID>> =
        store.readTransaction { store.search(it, query) }

    /**
     * What waits in the table, one [Backlog] per task type with rows that
     * are not finished: counts per status and the oldest due run time. One
     * grouped query; meant for metrics and screens, not for every request.
     */
    public suspend fun backlog(): List<Backlog> = store.readTransaction { store.backlog(it, clock.instant()) }

    /**
     * Where every schedule registered on this queue stands, in registration
     * order: its newest occurrence, its newest successful one, and when it
     * runs next. One read transaction; it never inserts an occurrence.
     * Schedules that only other instances know are not listed. See ADR 0034.
     */
    public suspend fun schedules(): List<ScheduleState<ID>> {
        if (registry.schedules.isEmpty()) return emptyList()
        val occurrences = Occurrences(store, registry.schedules)
        return store.readTransaction { tx -> registry.schedules.map { occurrences.state(tx, it) } }
    }

    private val cycles: CycleStore<ID>
        get() = checkNotNull(store.cycles) { "cycles are not enabled; call enableCycles() on the builder" }

    /** Plans cycles and changes plans (ADR 0057); reads the cycle store when it is used, not before. */
    private val planner = CyclePlanner(registry, clock) { cycles }

    /** What this queue will write into its tables, for `PostgresSchemaCheck` (ADR 0051). */
    internal val schemaFacts: SchemaFacts
        get() =
            SchemaFacts(
                workerId = workerId,
                typeNames = registry.typeNames,
                payloadColumns = payloadColumnsOf(registry.types).map { it.name },
                scheduleCreators = registry.schedules.map { it.creator },
                longestScheduleKey = registry.schedules.mapNotNull { it.longestKey(clock.instant()) }.maxOrNull(),
                fixedResources = registry.types.mapNotNull { (it.resource as? TaskResource.Fixed)?.name },
                seededLimits = registry.types.mapNotNull { it.resource.defaultLimit?.name },
                seededRates = registry.types.mapNotNull { it.resource.defaultRate?.name },
                describesErrorsByDefault = registry.describesErrorsByDefault,
                seededRecurrences = declaredRecurrences.map { it.type },
                recurringTypes =
                    if (store.cycleRecurrences ==
                        null
                    ) {
                        emptyList()
                    } else {
                        registry.cycleSources.keys.toList()
                    },
            )

    /**
     * Starts a cycle: inserts the cycle row and its tasks in one transaction
     * of its own. The tasks come from a query or a list, see [CycleTasks];
     * they share the cycle's id as their lane, [priority] and [resource].
     * See ADR 0016 and ADR 0017.
     *
     * @return the cycle's id.
     */
    @Suppress("LongParameterList") // one parameter per aspect of a cycle, by design
    public suspend fun <P : Any> startCycle(
        type: TaskType<P>,
        tasks: CycleTasks<P>,
        description: String? = null,
        createdBy: String? = null,
        priority: Int = 0,
        id: ID? = null,
        resource: CycleResource = CycleResource.Default,
        correlationId: String? = null,
    ): ID {
        val start = cycleStart(type, tasks, description, createdBy, priority, id, resource, correlationId)
        return reported { tx, events -> startCycle(tx, events, start) }
    }

    /**
     * Starts a cycle inside the caller's transaction; the query runs there
     * too. The listener hears of it when this returns, before the caller's
     * commit (ADR 0032).
     */
    @Suppress("LongParameterList")
    public fun <P : Any> startCycle(
        connection: Connection,
        type: TaskType<P>,
        tasks: CycleTasks<P>,
        description: String? = null,
        createdBy: String? = null,
        priority: Int = 0,
        id: ID? = null,
        resource: CycleResource = CycleResource.Default,
        correlationId: String? = null,
    ): ID {
        val start = cycleStart(type, tasks, description, createdBy, priority, id, resource, correlationId)
        return reportedIn(connection) { tx, events -> startCycle(tx, events, start) }
    }

    /** The cycle start of the two overloads, with the caller's identity read on the caller's thread. */
    @Suppress("LongParameterList")
    private fun <P : Any> cycleStart(
        type: TaskType<P>,
        tasks: CycleTasks<P>,
        description: String?,
        createdBy: String?,
        priority: Int,
        id: ID?,
        resource: CycleResource,
        correlationId: String?,
    ): CycleStart<ID, P> {
        requireRegistered(type)
        val start =
            CycleStart(
                type,
                tasks,
                description,
                actorOr(createdBy),
                priority,
                id,
                resource,
                correlationOr(correlationId),
            )
        ScheduleMark.requireNotReserved("createdBy", start.createdBy)
        RecurrenceMark.requireNotReserved("createdBy", start.createdBy)
        return start
    }

    private fun startCycle(
        tx: StoreTransaction,
        events: Events<ID>,
        start: CycleStart<ID, *>,
    ): ID {
        val started = CycleStarter(store, cycles).start(tx, start, clock.instant())
        events.add { it.onCycleStarted(started) }
        return started.id
    }

    /**
     * Plans a cycle (ADR 0057): inserts a cycle row as `PLANNED`, without
     * tasks, in a transaction of its own. The pass for cycles of a worker
     * starts it once [startsAt] has come and the cycle [startsAfter] has
     * ended, with the tasks of the source registered for [type] with
     * [Builder.cycleSource]. Without either condition it starts with the
     * next pass.
     *
     * @param startsAt the time before which the cycle does not start.
     * @param startsAfter the cycle that has to have ended first. It may be planned, running or finished, and
     *   several cycles may name the same one.
     * @param startsAfterEnd how that cycle has to have ended; [PredecessorEnd.FINISHED] when omitted. Only
     *   with a [startsAfter].
     * @param createdBy who or what plans; [CallerDefaults.actor] when omitted. The tasks get it as their creator.
     * @param id the id to store the cycle under; generated when omitted.
     * @return the cycle's id.
     * @throws IllegalArgumentException for a type that is not registered or has no cycle source on this queue,
     *   a [startsAfter] that names no cycle or names a cancelled one while [PredecessorEnd.FINISHED] is asked
     *   for, and a [startsAfterEnd] without a [startsAfter].
     */
    @Suppress("LongParameterList") // one parameter per aspect of a plan, by design
    public suspend fun planCycle(
        type: TaskType<*>,
        startsAt: Instant? = null,
        startsAfter: ID? = null,
        startsAfterEnd: PredecessorEnd? = null,
        description: String? = null,
        createdBy: String? = null,
        id: ID? = null,
    ): ID {
        CycleBeingStarted.requireNot(store, startsAfter, "planCycle behind it")
        val plan = planner.plan(type, startsAt, startsAfter, startsAfterEnd, description, actorOr(createdBy), id)
        return reported { tx, events -> planner.insert(tx, plan).also { events.moved(it) }.id }
    }

    /**
     * Plans a cycle inside the caller's transaction. The listener hears of
     * it when this returns, before the caller's commit (ADR 0032).
     */
    @Suppress("LongParameterList")
    public fun planCycle(
        connection: Connection,
        type: TaskType<*>,
        startsAt: Instant? = null,
        startsAfter: ID? = null,
        startsAfterEnd: PredecessorEnd? = null,
        description: String? = null,
        createdBy: String? = null,
        id: ID? = null,
    ): ID {
        CycleBeingStarted.requireNot(store, startsAfter, "planCycle behind it")
        val plan = planner.plan(type, startsAt, startsAfter, startsAfterEnd, description, actorOr(createdBy), id)
        return reportedIn(connection) { tx, events -> planner.insert(tx, plan).also { events.moved(it) }.id }
    }

    /**
     * Changes the plan of a cycle that is `PLANNED` (ADR 0057), in a
     * transaction of its own. The call gives the whole plan: a condition
     * that is left out is removed, and a call without any makes the cycle
     * due at once, so that the next pass starts it.
     *
     * Returns false and changes nothing for a cycle that is not `PLANNED`
     * any more or does not exist. The listener hears [Action.REPLAN_CYCLE]
     * with [CallerDefaults.actor] as the actor.
     *
     * @throws IllegalArgumentException for what [planCycle] refuses about a predecessor, and for a
     *   [startsAfter] that is the cycle itself or a cycle that waits for it.
     */
    public suspend fun replanCycle(
        id: ID,
        startsAt: Instant? = null,
        startsAfter: ID? = null,
        startsAfterEnd: PredecessorEnd? = null,
    ): Boolean {
        CycleBeingStarted.requireNot(store, id, "replanCycle")
        CycleBeingStarted.requireNot(store, startsAfter, "replanCycle of a cycle behind it")
        val change = planner.change(id, startsAt, startsAfter, startsAfterEnd, callerDefaults.actor())
        return reported { tx, events -> planner.replan(tx, change)?.also { events.moved(it) } != null }
    }

    /**
     * Changes the plan of a cycle inside the caller's transaction. The
     * listener hears of it when this returns, before the caller's commit
     * (ADR 0032).
     */
    public fun replanCycle(
        connection: Connection,
        id: ID,
        startsAt: Instant? = null,
        startsAfter: ID? = null,
        startsAfterEnd: PredecessorEnd? = null,
    ): Boolean {
        CycleBeingStarted.requireNot(store, id, "replanCycle")
        CycleBeingStarted.requireNot(store, startsAfter, "replanCycle of a cycle behind it")
        val change = planner.change(id, startsAt, startsAfter, startsAfterEnd, callerDefaults.actor())
        return reportedIn(connection) { tx, events -> planner.replan(tx, change)?.also { events.moved(it) } != null }
    }

    private val limits: ResourceLimitStore
        get() =
            checkNotNull(
                store.resourceLimits,
            ) { "resource limits are not enabled; call enableResourceLimits() on the builder" }

    /**
     * Sets how many tasks of [name], an exact resource or a `LIKE` pattern, may run at once. A limit of 0
     * stops the resource: its tasks stay PENDING and running ones finish, until the limit is raised or
     * removed. Of several rows that match a resource the longest name wins, so a longer row with a limit
     * above 0 keeps its resources running beside a pattern at 0. See ADR 0017.
     */
    public suspend fun setResourceLimit(
        name: String,
        maxRunning: Int,
    ): Unit = store.transaction { limits.setLimit(it, ResourceLimit(name, maxRunning)) }

    /** Removes the limit for [name]; returns whether there was one. */
    public suspend fun removeResourceLimit(name: String): Boolean = store.transaction { limits.removeLimit(it, name) }

    /** Every resource limit, by name. */
    public suspend fun resourceLimits(): List<ResourceLimit> = store.readTransaction { limits.limits(it) }

    private val rates: ResourceRateStore
        get() =
            checkNotNull(
                store.resourceRates,
            ) { "resource rates are not enabled; call enableResourceRates() on the builder" }

    /**
     * Sets how many tasks of [name], an exact resource or a `LIKE` pattern, may be claimed within any window of
     * length [per]. See ADR 0040.
     */
    public suspend fun setResourceRate(
        name: String,
        maxStarts: Int,
        per: Duration,
    ) {
        val rate = ResourceRate(name, maxStarts, per)
        store.transaction { rates.setRate(it, rate) }
    }

    /** Removes the rate for [name]; returns whether there was one. */
    public suspend fun removeResourceRate(name: String): Boolean = store.transaction { rates.removeRate(it, name) }

    /** Every resource rate, by name. */
    public suspend fun resourceRates(): List<ResourceRate> = store.readTransaction { rates.rates(it) }

    private val timeouts: ExecutionTimeoutStore
        get() =
            checkNotNull(
                store.executionTimeouts,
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
        registry.requireRegistered(type)
        require(timeout >= ExecutionTimeoutSetting.MINIMUM) { "timeout must be at least 1 ms, was $timeout" }
        require(timeout <= ExecutionTimeoutSetting.MAXIMUM) {
            "timeout must be at most ${ExecutionTimeoutSetting.MAXIMUM}, was $timeout"
        }
        store.transaction { timeouts.setTimeout(it, type.name, timeout) }
    }

    /**
     * Removes the timeout of the task type named [type] from the table, also that of a type this queue
     * does not know; returns whether there was one. Tasks claimed after that run under the timeout from
     * code again (ADR 0060).
     */
    public suspend fun removeExecutionTimeout(type: String): Boolean =
        store.transaction { timeouts.removeTimeout(it, type) }

    /** Every row of the timeout table as it stands, by type, also rows a worker cannot use (ADR 0060). */
    public suspend fun executionTimeouts(): List<ExecutionTimeoutSetting> =
        store.readTransaction { timeouts.timeouts(it) }

    private val recurrences: CycleRecurrenceStore
        get() =
            checkNotNull(
                store.cycleRecurrences,
            ) { "recurring cycles are not enabled; call enableRecurringCycles() on the builder" }

    /**
     * Writes the rule by which the cycles of [type] recur, replacing the one the type has (ADR 0059). While
     * the recurrence is [enabled], the pass for cycles keeps one planned cycle ahead for it, created by
     * `recurrence:` and the name of the type; switched off, it plans nothing further. A cycle that is
     * planned already stays as it is: a changed rule holds for the cycle after it.
     *
     * The first cycle of a recurrence that counts from an end is due at once, also beside a cycle of the
     * type that was started by hand and still runs: such a cycle is not counted, and the two overlap. The
     * source is asked once, at the start, and its rows are inserted without a look at tasks that exist.
     *
     * The core checks no permission and records no actor for this call (ADR 0052).
     *
     * @throws IllegalArgumentException when [type] is not registered or has no cycle source on this queue.
     */
    public suspend fun setCycleRecurrence(
        type: TaskType<*>,
        recurrence: CycleRecurrence,
        enabled: Boolean = true,
    ) {
        requireCycleSource(type)
        val setting = CycleRecurrenceSetting.of(type.name, recurrence, enabled)
        store.transaction { recurrences.setRecurrence(it, setting) }
    }

    /**
     * Removes the recurrence of the task type named [type], also that of a type this queue does not know;
     * returns whether there was one. A cycle that is planned already stays (ADR 0059).
     */
    public suspend fun removeCycleRecurrence(type: String): Boolean =
        store.transaction { recurrences.removeRecurrence(it, type) }

    /** Every recurrence as its row stands, by type, also rows that no rule can be read from (ADR 0059). */
    public suspend fun cycleRecurrences(): List<CycleRecurrenceSetting> =
        store.readTransaction { recurrences.recurrences(it) }

    private fun requireCycleSource(type: TaskType<*>) {
        registry.requireRegistered(type)
        require(type.name in registry.cycleSources) {
            "task type '${type.name}' has no cycle source on this queue; register one with cycleSource()"
        }
    }

    private val blocks: ResourceBlockStore
        get() =
            checkNotNull(
                store.resourceBlocks,
            ) { "resource blocks are not enabled; call enableResourceBlocks() on the builder" }

    /**
     * Blocks [name], an exact resource or a `LIKE` pattern, until [until]:
     * no task of a matching resource is claimed before then, and running
     * ones go on. A block of the name that lasts longer stays. A time that
     * is not ahead blocks nothing and is not refused, because the clocks
     * of the caller and of the queue may differ (ADR 0058); the next
     * maintenance sweep deletes the row. See ADR 0035.
     */
    public suspend fun blockResource(
        name: String,
        until: Instant,
        reason: String,
    ) {
        require(name.isNotBlank()) { "resource name must not be blank" }
        reported { tx, events ->
            blocks.block(tx, name, until, reason, clock.instant())
            events.add { it.onResourceBlocked(name, until, reason) }
        }
    }

    /** Lifts the block of [name]; its tasks are claimed again from the next poll on. Returns whether there was one. */
    public suspend fun unblockResource(name: String): Boolean = store.transaction { blocks.unblock(it, name) }

    /** Every resource block, by name, including expired ones the maintenance sweep has not deleted yet. */
    public suspend fun resourceBlocks(): List<ResourceBlock> = store.readTransaction { blocks.blocks(it) }

    /** Inserts what the task types and the builder declare where the tables have no row yet. */
    private val seeds = Seeds(store, registry, declaredRecurrences)

    /** Whether [type] is the very instance registered under its name; only that one may enqueue (ADR 0018). */
    public fun isRegistered(type: TaskType<*>): Boolean = registry.isRegistered(type)

    /** Reads a cycle back. */
    public suspend fun findCycle(id: ID): CycleRecord<ID>? = store.readTransaction { cycles.findCycle(it, id) }

    /** How many tasks of the cycle are in each status; statuses without tasks are absent. */
    public suspend fun cycleProgress(id: ID): Map<TaskStatus, Int> =
        store.readTransaction { cycles.countLane(it, CycleLane.of(id)) }

    /**
     * Pauses an ACTIVE cycle: its waiting tasks are ON_HOLD with the reason
     * [CycleStore.PAUSED_REASON], running ones finish, and tasks that are
     * held already keep their reason. Returns false when the cycle is not
     * ACTIVE or does not exist.
     */
    public suspend fun pauseCycle(
        id: ID,
        actor: String? = null,
    ): Boolean =
        moveCycle(id, actor, Action.PAUSE_CYCLE, CycleStatus.PAUSED) { tx, now ->
            cycles.holdLane(tx, CycleLane.of(id), CycleStore.PAUSED_REASON, now)
        }

    /**
     * Resumes a PAUSED cycle: the tasks the pause held are PENDING again, or
     * SCHEDULED when their run time lies ahead; tasks held for another
     * reason stay held. Returns false when it is not PAUSED or does not exist.
     */
    public suspend fun resumeCycle(
        id: ID,
        actor: String? = null,
    ): Boolean =
        moveCycle(id, actor, Action.RESUME_CYCLE, CycleStatus.ACTIVE, setOf(CycleStatus.PAUSED)) { tx, now ->
            cycles.releaseLane(tx, CycleLane.of(id), CycleStore.PAUSED_REASON, now)
        }

    /**
     * Cancels an ACTIVE or PAUSED cycle and every task of it that is not finished, or calls a PLANNED cycle
     * off, which has no tasks (ADR 0057). Returns false otherwise, also for an id that does not exist.
     *
     * The cycle is CANCELLED at once, and so are the rows of its running tasks. Their handlers go on until the
     * next heartbeat cancels them, or until they return when they do not react to the cancellation (see
     * [cancel]). A cycle planned behind this one with [PredecessorEnd.ANY] waits until they have returned
     * (ADR 0061); one whose handler never returns keeps it PLANNED until its worker is stopped or
     * [replanCycle] takes the predecessor out of the plan.
     */
    public suspend fun cancelCycle(
        id: ID,
        actor: String? = null,
    ): Boolean {
        CycleBeingStarted.requireNot(store, id, "cancelCycle")
        return moveCycle(id, actor, Action.CANCEL_CYCLE, CycleStatus.CANCELLED) { tx, now ->
            cycles.cancelLane(tx, CycleLane.of(id), now)
        }
    }

    /**
     * Resumes every task of an ACTIVE cycle that is held with exactly
     * [reason], of whatever type, in one statement, records [actor] and
     * returns how many; a cycle in another status gets 0. Tasks held for
     * another reason stay held (ADR 0054).
     */
    public suspend fun resumeHeld(
        id: ID,
        reason: String,
        actor: String,
    ): Int =
        reported { tx, events ->
            val cycle = cycles.findCycle(tx, id) ?: return@reported 0
            if (cycle.status != CycleStatus.ACTIVE) return@reported 0
            val resumed = store.resumeLane(tx, CycleLane.of(id), reason, actor, clock.instant())
            if (resumed > 0) {
                val event =
                    CycleEvent(id, cycle.type, Action.RESUME_HELD, cycle.status, cycle.status, actor, resumed, 0)
                events.add { it.onCycleMoved(event) }
            }
            resumed
        }

    /**
     * Moves a cycle to [to] from [from], by default any state the transitions allow it from (ADR 0031),
     * moves its tasks with [tasks], which returns how many, and reports both once committed (ADR 0032).
     */
    @Suppress("LongParameterList") // one parameter per aspect of the move
    private suspend fun moveCycle(
        id: ID,
        actor: String?,
        action: Action,
        to: CycleStatus,
        from: Set<CycleStatus> = CycleStatusTransitions.sourcesOf(to),
        tasks: (StoreTransaction, Instant) -> Int,
    ): Boolean {
        val who = actorOr(actor)
        return reported { tx, events ->
            val cycle = cycles.findCycle(tx, id) ?: return@reported false
            val now = clock.instant()
            val left =
                cycles.updateCycleStatus(tx, id, from, to, now)
                    ?: return@reported false
            val event = CycleEvent(id, cycle.type, action, left, to, who, tasks(tx, now), 0)
            events.add { it.onCycleMoved(event) }
            true
        }
    }

    /**
     * How far the clock of this queue is from the time of its database, by two readings of the clock around
     * one answer of the database: positive when the clock is ahead, negative when it is behind, zero when
     * the answer lies between the two readings. Null when the store gives no time, as the in-memory store
     * does. The database is asked in a read transaction. A worker logs a warning beyond
     * [WorkerOptions.clockTolerance]; see ADR 0058.
     */
    public suspend fun clockDifference(): Duration? = ClockComparison(store, clock).difference()

    /** Runs a worker until the calling coroutine is cancelled. */
    public suspend fun runWorker(options: WorkerOptions = WorkerOptions()) {
        seeds.insertAll()
        Worker(workerId, store, registry, clock, options, listener).run()
    }

    /**
     * Runs every due task in the calling coroutine, one after the other, until
     * nothing is due, and returns how many ran. Outcomes are recorded as a
     * worker would record them; a throwing handler does not throw here.
     *
     * Meant for tests, with [Builder.inMemory] and a controlled [Clock], and
     * for driving the queue from a scheduler of your own instead of a worker.
     */
    public suspend fun runPending(options: WorkerOptions = WorkerOptions()): Int {
        seeds.insertAll()
        return Worker(workerId, store, registry, clock, options, listener).runPending()
    }

    /**
     * Gives every schedule its next occurrence where none is open, then
     * applies the retention rule of every registered task type once and
     * returns how many rows were deleted or archived. After that it runs
     * the pass for cycles once: cycles whose tasks are all finished are
     * marked FINISHED, the next cycle of every recurrence is planned
     * (ADR 0059), and planned cycles that are due are started. Workers
     * do the first on their own every [WorkerOptions.maintenanceInterval]
     * and the second every [WorkerOptions.cycleInterval], unless the
     * interval is zero; see ADR 0011, ADR 0029, ADR 0033 and ADR 0057.
     */
    public suspend fun runMaintenance(options: WorkerOptions = WorkerOptions()): Int {
        val removed = Maintenance(store, registry, clock, options, listener).run()
        seeds.insertRecurrencesOrLog()
        CyclePass(store, registry, clock, options, listener).run()
        return removed
    }

    /** Starts a worker in [scope] and returns its job; cancel the job to stop. */
    public fun startWorker(
        scope: CoroutineScope,
        options: WorkerOptions = WorkerOptions(),
    ): Job {
        // Before the launch, so options that do not fit the task types fail the caller and not the coroutine
        registry.requireFits(options)
        return scope.launch { runWorker(options) }
    }

    private fun requireRegistered(type: TaskType<*>) = registry.requireRegistered(type)

    /** Collects what a [Pendenz] needs. Obtain one through [Pendenz.create]. */
    @Suppress("TooManyFunctions") // one method per thing that can be configured, by design
    public class Builder<ID : Any> internal constructor(
        private val table: TaskTable<ID>,
    ) {
        private var connections: ConnectionProvider? = null
        private var store: TaskStore<ID>? = null
        private var cycleTable: CycleTable<ID>? = null
        private var limitTable: ResourceLimitTable? = null
        private var blockTable: ResourceBlockTable? = null
        private var rateTable: ResourceRateTable? = null
        private var startTable: ResourceStartTable? = null
        private var recurrenceTable: CycleRecurrenceTable? = null
        private var timeoutTable: ExecutionTimeoutTable? = null
        private val recurrences = LinkedHashMap<String, Pair<TaskType<*>, CycleRecurrenceSetting>>()
        private var clock: Clock = Clock.systemUTC()
        private var workerId: String = defaultWorkerId()
        private val registrations = LinkedHashMap<String, TaskRegistry.Registration<ID, *>>()
        private val schedules = LinkedHashMap<String, ScheduledTask<*>>()
        private val cycleSources = LinkedHashMap<String, RegisteredCycleSource<ID, *>>()
        private val listeners = ArrayList<TaskListener<ID>>()
        private val interceptors = ArrayList<TaskInterceptor<ID>>()
        private var callerDefaults: CallerDefaults? = null
        private var errorDescription: ErrorDescription? = null

        /** Use this data source, one connection and transaction per operation. */
        public fun dataSource(dataSource: DataSource): Builder<ID> =
            apply { connections = DataSourceConnectionProvider(dataSource) }

        /** Use connections from an existing transaction manager. */
        public fun connectionProvider(provider: ConnectionProvider): Builder<ID> = apply { connections = provider }

        /** Replace the storage implementation entirely; no data source is needed then. */
        public fun store(store: TaskStore<ID>): Builder<ID> = apply { this.store = store }

        /** Keep tasks in memory instead of a database, for tests. See [InMemoryTaskStore]. */
        public fun inMemory(): Builder<ID> = store(InMemoryTaskStore(table.idType))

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
         * a resource by throwing [ResourceUnavailableException], operators with SQL or [blockResource]. See
         * ADR 0035.
         */
        @JvmOverloads
        public fun enableResourceBlocks(blockTable: ResourceBlockTable = ResourceBlockTable()): Builder<ID> =
            apply { this.blockTable = blockTable }

        /** Enable cycles, kept in [cycleTable]; the default table is `pendenz_cycle` with the task table's id type. */
        @JvmOverloads
        public fun enableCycles(cycleTable: CycleTable<ID> = CycleTable(table.idType)): Builder<ID> =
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
         * [cycleSource] for the type and, on the database store, [enableRecurringCycles]. See ADR 0059.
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

        /** Use this clock, for tests or for a time source other than the system's. */
        public fun clock(clock: Clock): Builder<ID> = apply { this.clock = clock }

        /** Name under which this process locks tasks; defaults to host and a random suffix. */
        public fun workerId(workerId: String): Builder<ID> = apply { this.workerId = workerId }

        /** Add a hook for metrics or logs; may be called several times. See [TaskListener]. */
        public fun listener(listener: TaskListener<ID>): Builder<ID> = apply { listeners += listener }

        /**
         * Enclose every handler run in [interceptor]; may be called several
         * times, the first registered is the outermost. See [TaskInterceptor].
         */
        public fun interceptor(interceptor: TaskInterceptor<ID>): Builder<ID> = apply { interceptors += interceptor }

        /**
         * Fill actor and correlation id from [defaults] where a call leaves
         * them out; at most once. See [CallerDefaults].
         */
        public fun callerDefaults(defaults: CallerDefaults): Builder<ID> =
            apply {
                require(callerDefaults == null) { "caller defaults are set twice; a queue takes one" }
                callerDefaults = defaults
            }

        /**
         * Describe the exception that ended a failed attempt with [description], for `last_error`; at most
         * once. `Throwable.toString()` by default. See [ErrorDescription].
         */
        public fun errorDescription(description: ErrorDescription): Builder<ID> =
            apply {
                require(errorDescription == null) { "an error description is set twice; a queue takes one" }
                errorDescription = description
            }

        /** Register a task type with the handler that runs it. */
        public fun <P : Any> register(
            type: TaskType<P>,
            handler: TaskHandler<ID, P>,
        ): Builder<ID> =
            apply {
                require(registrations.put(type.name, TaskRegistry.Registration(type, handler)) == null) {
                    "task type '${type.name}' is registered twice"
                }
            }

        /** Register a task type with a handler that produces a result, stored and validated as [result] says. */
        public fun <P : Any, R : Any> register(
            type: TaskType<P>,
            result: TaskResult<P, R>,
            handler: ResultHandler<ID, P, R>,
        ): Builder<ID> =
            apply {
                require(registrations.put(type.name, TaskRegistry.Registration(type, result, handler)) == null) {
                    "task type '${type.name}' is registered twice"
                }
            }

        /**
         * Enqueue [payload] as a task of [type] at every fire time of [schedule],
         * one occurrence at a time: the next is inserted when the last one has an
         * outcome, or by the next check when it is cancelled or set aside. The
         * occurrences are ordinary tasks created by `schedule:` and [name]. See ADR 0033.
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
                require(schedules.put(name, ScheduledTask(name, type, payload, schedule)) == null) {
                    "schedule '$name' is registered twice"
                }
            }

        /**
         * Take the tasks of every planned cycle of [type] from [source], asked when the cycle starts
         * (ADR 0057). One source per type; needs cycles, and [type] registered on this builder, before or
         * after this call. `startCycle` needs no source.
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
         * type chooses. See the overload with a [CycleSource].
         */
        @JvmSynthetic
        public fun <P : Any> cycleSource(
            type: TaskType<P>,
            tasks: (CycleRecord<ID>) -> CycleTasks<P>,
        ): Builder<ID> = cycleSource(type, CycleSource { CyclePlan(tasks(it)) })

        public fun build(): Pendenz<ID> {
            val types = registrations.values.map { it.type }
            schedules.values.forEach {
                require(registrations[it.type.name]?.type === it.type) {
                    "schedule '${it.name}' enqueues task type '${it.type.name}', " +
                        "which is not registered as this instance"
                }
            }
            requireTablesThatFit()
            val store =
                store ?: JdbcTaskStore(
                    table,
                    requireNotNull(connections) { "a dataSource, connectionProvider or store is required" },
                    payloadColumnsOf(types),
                    cycleTable = cycleTable,
                    limitTable = limitTable,
                    blockTable = blockTable,
                    rateTable = rateTable,
                    startTable = startTable,
                    recurrenceTable = recurrenceTable,
                    timeoutTable = timeoutTable,
                )
            val limited = types.filter { it.resource.defaultLimit != null }.map { it.name }
            require(limited.isEmpty() || store.resourceLimits != null) {
                "task types $limited declare a resource limit, but resource limits are not enabled; " +
                    "call enableResourceLimits()"
            }
            val rated = types.filter { it.resource.defaultRate != null }.map { it.name }
            require(rated.isEmpty() || store.resourceRates != null) {
                "task types $rated declare a resource rate, but resource rates are not enabled; " +
                    "call enableResourceRates()"
            }
            requireUsableCycleSources(store)
            requireUsableRecurrences(store)
            return Pendenz(
                store = store,
                registry = registry(),
                clock = clock,
                workerId = workerId,
                listener = Listeners(listeners.toList()),
                callerDefaults = callerDefaults ?: CallerDefaults.NONE,
                tables =
                    if (this.store == null) {
                        QueueTables(
                            table,
                            cycleTable,
                            limitTable,
                            blockTable,
                            rateTable,
                            startTable,
                            recurrenceTable,
                            timeoutTable,
                        )
                    } else {
                        null
                    },
                declaredRecurrences = recurrences.values.map { it.second },
            )
        }

        /** The optional tables belong to the database store, and some of them need another. */
        private fun requireTablesThatFit() {
            val optional = listOf(cycleTable, limitTable, blockTable, rateTable, recurrenceTable, timeoutTable)
            require(store == null || optional.all { it == null }) {
                "enableCycles(), enableResourceLimits(), enableResourceBlocks(), enableResourceRates(), " +
                    "enableRecurringCycles() and enableExecutionTimeouts() configure the tables of the database " +
                    "store; with store() or inMemory() the store brings its own"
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
                require(cycleSources[type.name]?.type === type) {
                    "the recurrence of task type '${type.name}' needs a cycle source for that type; " +
                        "register one with cycleSource()"
                }
            }
            require(recurrences.isEmpty() || store.cycleRecurrences != null) {
                "task types ${recurrences.keys} have a recurrence, but recurring cycles are not enabled; " +
                    "call enableRecurringCycles()"
            }
        }

        /** A cycle source needs its type registered as the same instance, and a store with cycles (ADR 0057). */
        private fun requireUsableCycleSources(store: TaskStore<ID>) {
            cycleSources.values.forEach {
                require(registrations[it.type.name]?.type === it.type) {
                    "the cycle source of task type '${it.type.name}' needs that type registered as this instance"
                }
            }
            require(cycleSources.isEmpty() || store.cycles != null) {
                "task types ${cycleSources.keys} have a cycle source, but cycles are not enabled; call enableCycles()"
            }
        }

        private fun registry(): TaskRegistry<ID> =
            TaskRegistry(
                registrations.toMap(),
                schedules.values.toList(),
                interceptors.toList(),
                errorDescription ?: ErrorDescription.DEFAULT,
                cycleSources.toMap(),
            )

        private fun defaultWorkerId(): String {
            val host = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("unknown-host")
            return "$host-${UUID.randomUUID().toString().take(RANDOM_SUFFIX_LENGTH)}"
        }
    }

    public companion object {
        /** Builds a queue on the default table with `bigint` ids. */
        @JvmStatic
        public fun create(configure: Builder<Long>.() -> Unit): Pendenz<Long> = create(TaskTable(), configure)

        /** Builds a queue on [table], whose id type becomes the queue's. */
        @JvmStatic
        public fun <ID : Any> create(
            table: TaskTable<ID>,
            configure: Builder<ID>.() -> Unit,
        ): Pendenz<ID> = builder(table).apply(configure).build()

        /** A builder for [table], for callers that cannot pass a Kotlin lambda. */
        @JvmStatic
        public fun <ID : Any> builder(table: TaskTable<ID>): Builder<ID> = Builder(table)
    }
}

/** How much of a random UUID a default worker id carries after the host name. */
private const val RANDOM_SUFFIX_LENGTH = 8
