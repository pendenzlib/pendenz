package io.github.pendenzlib.cycle

import io.github.pendenzlib.ListenerEventBuffer
import io.github.pendenzlib.QueueOperationRunner
import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.listener.CallerContextProvider
import io.github.pendenzlib.listener.QueueOperation
import io.github.pendenzlib.store.CycleRecurrenceStore
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.NewCycle
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import java.sql.Connection
import java.time.Clock
import java.time.Instant

/**
 * The operations on the cycles of a queue: starting, planning, reading, pausing, resuming and cancelling
 * them, and the rules by which they recur (ADR 0016, ADR 0057, ADR 0059). Read from
 * [io.github.pendenzlib.Pendenz.cycles]; an operation throws an [IllegalStateException] when it is called on
 * a queue without `enableCycles()`, or without `enableRecurringCycles()` for a recurrence (ADR 0063).
 *
 * @param taskStore the store with the cycle table; without one every operation throws.
 * @param taskRegistry refuses a type this queue does not know, and holds the rules for successors.
 * @param clock gives the time an operation is stamped with.
 * @param operationRunner runs the operations that report events, in a transaction of their own or the caller's; reads
 *   and the setting of recurrences do not use it.
 */
@Suppress("TooManyFunctions") // one function per operation on a cycle
public class CycleService<ID : Any> internal constructor(
    private val taskStore: TaskStore<ID>,
    private val taskRegistry: TaskRegistry<ID>,
    private val clock: Clock,
    private val operationRunner: QueueOperationRunner<ID>,
) {
    private val cycleStore: CycleStore<ID>
        get() = checkNotNull(taskStore.cycles) { "cycles are not enabled; call enableCycles() on the builder" }

    /** Plans cycles and changes plans (ADR 0057); reads the cycle store when it is used, not before. */
    private val cyclePlanner = CyclePlanner(taskRegistry, clock) { cycleStore }

    /**
     * Starts a cycle: inserts the cycle row and its tasks in one transaction
     * of its own. The tasks come from a query or a list, see [CycleTaskDefinition];
     * they share the cycle's id as their lane, and the priority and the
     * resource of [options]. See ADR 0016 and ADR 0017.
     *
     * For every rule of `cycleAfter` whose predecessor is [type], the same
     * transaction inserts a planned cycle of the rule's type behind this
     * one; the listener hears of each plan after the start (ADR 0067).
     *
     * @param tasks the tasks to insert, as a list of payloads or a query.
     * @param options the optional attributes of the cycle; see [CycleOptions].
     * @return the cycle's id.
     * @throws IllegalArgumentException for a type that is not registered, and for a query without a resource
     *   expression when [type] derives its resource from the payload and [options] leave it to the type; see
     *   [CycleTaskDefinition.query] and ADR 0074.
     */
    public suspend fun <P : Any> start(
        type: TaskType<P>,
        tasks: CycleTaskDefinition<P>,
        options: CycleOptions<ID> = CycleOptions(),
    ): ID {
        val start = createStartRequest(type, tasks, options)
        return operationRunner.runWithEvents { transaction, events -> startInTransaction(transaction, events, start) }
    }

    /**
     * Starts a cycle with the attributes [configure] sets on the builder of [CycleOptions].
     *
     * @param type the type of the cycle's tasks, registered on this queue as this instance.
     * @param tasks the tasks to insert, as a list of payloads or a query.
     */
    @JvmSynthetic
    public suspend inline fun <P : Any> start(
        type: TaskType<P>,
        tasks: CycleTaskDefinition<P>,
        configure: CycleOptions.Builder<ID>.() -> Unit,
    ): ID = start(type, tasks, CycleOptions<ID>().toBuilder().apply(configure).build())

    /**
     * Starts a cycle inside the caller's transaction; the query runs there
     * too. The listener hears of it when this returns, before the caller's
     * commit (ADR 0032).
     *
     * @param connection the caller's connection, in a transaction the caller commits or rolls back.
     * @param type the type of the cycle's tasks, registered on this queue as this instance.
     * @param tasks the tasks to insert, as a list of payloads or a query.
     * @param options the optional attributes of the cycle, see [CycleOptions]; none by default.
     * @throws IllegalArgumentException as for the overload without a connection, before anything is written.
     */
    public fun <P : Any> start(
        connection: Connection,
        type: TaskType<P>,
        tasks: CycleTaskDefinition<P>,
        options: CycleOptions<ID> = CycleOptions(),
    ): ID {
        val start = createStartRequest(type, tasks, options)
        return operationRunner.runWithEventsOnConnection(
            connection,
        ) { transaction, events -> startInTransaction(transaction, events, start) }
    }

    /**
     * Starts a cycle inside the caller's transaction, with the attributes [configure] sets on the builder of
     * [CycleOptions].
     *
     * @param connection the caller's connection, in a transaction the caller commits or rolls back.
     * @param type the type of the cycle's tasks, registered on this queue as this instance.
     * @param tasks the tasks to insert, as a list of payloads or a query.
     */
    @JvmSynthetic
    public inline fun <P : Any> start(
        connection: Connection,
        type: TaskType<P>,
        tasks: CycleTaskDefinition<P>,
        configure: CycleOptions.Builder<ID>.() -> Unit,
    ): ID = start(connection, type, tasks, CycleOptions<ID>().toBuilder().apply(configure).build())

    /** The cycle start of the overloads, with the caller's identity read on the caller's thread. */
    private fun <P : Any> createStartRequest(
        type: TaskType<P>,
        tasks: CycleTaskDefinition<P>,
        options: CycleOptions<ID>,
    ): CycleStartRequest<ID, P> {
        taskRegistry.requireRegistered(type)
        val start =
            CycleStartRequest(
                type,
                tasks,
                options.description,
                operationRunner.resolveActor(options.createdBy),
                options.priority,
                options.id,
                options.resource,
                operationRunner.resolveCorrelationId(options.correlationId),
            )
        ReservedCreatorCheck.requireNotReserved(start.createdBy)
        return start
    }

    private fun startInTransaction(
        transaction: StoreTransaction,
        events: ListenerEventBuffer<ID>,
        start: CycleStartRequest<ID, *>,
    ): ID {
        val startResult =
            CycleStarter(
                taskStore,
                cycleStore,
                taskRegistry.cycleSuccessors,
            ).start(transaction, start, clock.instant())
        events.add { startResult.report(it) }
        return startResult.startEvent.id
    }

    /**
     * Plans a cycle (ADR 0057): inserts a cycle row as `PLANNED`, without
     * tasks, in a transaction of its own. The pass for cycles of a worker
     * starts it once [PlanOptions.startsAt] has come and the cycle
     * [PlanOptions.predecessorId] has ended, with the tasks of the source
     * registered for [type] with
     * [io.github.pendenzlib.Pendenz.Builder.cycleSource]. Without either
     * condition it starts with the next pass.
     *
     * The predecessor may be planned, running or finished, and several
     * cycles may name the same one. The tasks get the creator of the plan
     * as theirs.
     *
     * @param options the optional attributes of the plan; see [PlanOptions].
     * @return the cycle's id.
     * @throws IllegalArgumentException for a type that is not registered or has no cycle source on this queue,
     *   a predecessor that names no cycle or names a cancelled one while [AwaitedPredecessorEnd.FINISHED] is asked
     *   for, and a [PlanOptions.awaitedPredecessorEnd] without a [PlanOptions.predecessorId].
     */
    public suspend fun plan(
        type: TaskType<*>,
        options: PlanOptions<ID> = PlanOptions(),
    ): ID {
        val plan = createPlannedCycle(type, options)
        return operationRunner.runWithEvents {
            transaction,
            events,
            ->
            cyclePlanner.insert(transaction, plan).also { events.addCycleMoved(it) }.id
        }
    }

    /**
     * Plans a cycle with the attributes [configure] sets on the builder of [PlanOptions].
     *
     * @param type the type of the cycle's tasks, registered on this queue and with a cycle source.
     */
    @JvmSynthetic
    public suspend inline fun plan(
        type: TaskType<*>,
        configure: PlanOptions.Builder<ID>.() -> Unit,
    ): ID = plan(type, PlanOptions<ID>().toBuilder().apply(configure).build())

    /**
     * Plans a cycle inside the caller's transaction. The listener hears of
     * it when this returns, before the caller's commit (ADR 0032).
     *
     * @param connection the caller's connection, in a transaction the caller commits or rolls back.
     * @param type the type of the cycle's tasks, registered on this queue and with a cycle source.
     * @param options when the cycle starts and what it waits for, see [PlanOptions]; with none it is due at once.
     */
    public fun plan(
        connection: Connection,
        type: TaskType<*>,
        options: PlanOptions<ID> = PlanOptions(),
    ): ID {
        val plan = createPlannedCycle(type, options)
        return operationRunner.runWithEventsOnConnection(connection) { transaction, events ->
            cyclePlanner
                .insert(transaction, plan)
                .also {
                    events.addCycleMoved(it)
                }.id
        }
    }

    /**
     * Plans a cycle inside the caller's transaction, with the attributes [configure] sets on the builder of
     * [PlanOptions].
     *
     * @param connection the caller's connection, in a transaction the caller commits or rolls back.
     * @param type the type of the cycle's tasks, registered on this queue and with a cycle source.
     */
    @JvmSynthetic
    public inline fun plan(
        connection: Connection,
        type: TaskType<*>,
        configure: PlanOptions.Builder<ID>.() -> Unit,
    ): ID = plan(connection, type, PlanOptions<ID>().toBuilder().apply(configure).build())

    /** The plan of the overloads, checked, with the caller's identity read on the caller's thread. */
    private fun createPlannedCycle(
        type: TaskType<*>,
        options: PlanOptions<ID>,
    ): NewCycle<ID> {
        CycleStartReentryGuard.requireNotStarting(taskStore, options.predecessorId, "cycles.plan behind it")
        return cyclePlanner.createPlannedCycle(
            type,
            options.startsAt,
            options.predecessorId,
            options.awaitedPredecessorEnd,
            options.description,
            operationRunner.resolveActor(options.createdBy),
            options.id,
            options.paused,
        )
    }

    /**
     * Changes the plan of a cycle that is `PLANNED` (ADR 0057), in a
     * transaction of its own. The call gives the whole plan: a condition
     * that is left out is removed, and a call without any makes the cycle
     * due at once, so that the next pass starts it. A cycle that is paused
     * keeps its mark and waits for [resume] (ADR 0064).
     *
     * Returns false and changes nothing for a cycle that is not `PLANNED`
     * any more or does not exist. The listener hears [QueueOperation.REPLAN_CYCLE]
     * with [CallerContextProvider.resolveActor] as the actor.
     *
     * @param id the planned cycle.
     * @param startsAt the time before which the cycle does not start; null, the default, for no such condition.
     * @param awaitedPredecessorEnd how the predecessor has to have ended; null, the default, stands for
     *   [AwaitedPredecessorEnd.FINISHED] when there is one.
     * @throws IllegalArgumentException for what [plan] refuses about a predecessor, and for a
     *   [predecessorId] that is the cycle itself or a cycle that waits for it.
     */
    public suspend fun replan(
        id: ID,
        startsAt: Instant? = null,
        predecessorId: ID? = null,
        awaitedPredecessorEnd: AwaitedPredecessorEnd? = null,
    ): Boolean {
        CycleStartReentryGuard.requireNotStarting(taskStore, id, "cycles.replan")
        CycleStartReentryGuard.requireNotStarting(taskStore, predecessorId, "cycles.replan of a cycle behind it")
        val change =
            cyclePlanner.createReplanRequest(
                id,
                startsAt,
                predecessorId,
                awaitedPredecessorEnd,
                operationRunner.callerContextProvider.resolveActor(),
            )
        return operationRunner.runWithEvents { transaction, events ->
            cyclePlanner.replan(transaction, change)?.also { events.addCycleMoved(it) } !=
                null
        }
    }

    /**
     * Changes the plan of a cycle inside the caller's transaction. The
     * listener hears of it when this returns, before the caller's commit
     * (ADR 0032).
     *
     * @param connection the caller's connection, in a transaction the caller commits or rolls back.
     * @param id the planned cycle.
     * @param startsAt the time before which the cycle does not start; null, the default, for no such condition.
     * @param predecessorId the cycle it waits for; null, the default, for no such condition.
     * @param awaitedPredecessorEnd how the predecessor has to have ended; null, the default, stands for
     *   [AwaitedPredecessorEnd.FINISHED] when there is one.
     */
    public fun replan(
        connection: Connection,
        id: ID,
        startsAt: Instant? = null,
        predecessorId: ID? = null,
        awaitedPredecessorEnd: AwaitedPredecessorEnd? = null,
    ): Boolean {
        CycleStartReentryGuard.requireNotStarting(taskStore, id, "cycles.replan")
        CycleStartReentryGuard.requireNotStarting(taskStore, predecessorId, "cycles.replan of a cycle behind it")
        val change =
            cyclePlanner.createReplanRequest(
                id,
                startsAt,
                predecessorId,
                awaitedPredecessorEnd,
                operationRunner.callerContextProvider.resolveActor(),
            )
        return operationRunner.runWithEventsOnConnection(connection) { transaction, events ->
            cyclePlanner.replan(transaction, change)?.also { events.addCycleMoved(it) } !=
                null
        }
    }

    private val recurrenceStore: CycleRecurrenceStore
        get() =
            checkNotNull(
                taskStore.cycleRecurrences,
            ) { "recurring cycles are not enabled; call enableRecurringCycles() on the builder" }

    /**
     * Writes the rule by which the cycles of [type] recur, replacing the one the type has (ADR 0059,
     * ADR 0069). While the recurrence is [enabled], the pass for cycles keeps one planned cycle ahead for it,
     * created by `recurrence:` and the name of the type; switched off, it plans nothing further. A cycle
     * that is planned already stays as it is: a changed rule holds for the cycle after it.
     *
     * The first cycle of a recurrence that counts from an end is due at once, also beside a cycle of the
     * type that was started by hand and still runs: such a cycle is not counted, and the two overlap. The
     * source is asked once, at the start, and its rows are inserted without a look at tasks that exist.
     *
     * The core checks no permission and records no actor for this call (ADR 0052).
     *
     * @param recurrence when the next cycle starts, see [CycleRecurrence].
     * @throws IllegalArgumentException when [type] is not registered or has no cycle source on this queue.
     */
    public suspend fun setRecurrence(
        type: TaskType<*>,
        recurrence: CycleRecurrence,
        enabled: Boolean = true,
    ) {
        requireCycleSource(type)
        val setting = CycleRecurrenceSetting.of(type.name, recurrence, enabled)
        taskStore.runInTransaction { recurrenceStore.setRecurrence(it, setting) }
    }

    /**
     * Removes the recurrence of the task type named [taskType], also that of a type this queue does not know;
     * returns whether there was one. A cycle that is planned already stays (ADR 0059).
     */
    public suspend fun removeRecurrence(taskType: String): Boolean =
        taskStore.runInTransaction { recurrenceStore.removeRecurrence(it, taskType) }

    /** Every recurrence as its row stands, by type, also rows that no rule can be read from (ADR 0059). */
    public suspend fun readRecurrences(): List<CycleRecurrenceSetting> =
        taskStore.runInReadTransaction { recurrenceStore.readRecurrences(it) }

    private fun requireCycleSource(type: TaskType<*>) {
        taskRegistry.requireRegistered(type)
        require(type.name in taskRegistry.cycleSources) {
            "task type '${type.name}' has no cycle source on this queue; register one with cycleSource()"
        }
    }

    /**
     * Reads a cycle back.
     *
     * @param id the cycle to read; the result is null when there is none with this id.
     */
    public suspend fun find(id: ID): CycleRecord<ID>? = taskStore.runInReadTransaction { cycleStore.findCycle(it, id) }

    /**
     * The cycles matching [query], newest first by creation, for screens and tests; without a query the newest
     * [CycleQuery.DEFAULT_LIMIT] (ADR 0075). Reads the rows of the cycles alone; [readProgress] counts the
     * tasks of one.
     *
     * The newest cycle of a type is not always its latest run: a cycle that is planned counts by the time it
     * was planned, and a recurrence keeps one planned ahead. For the latest run of a recurrence that was not
     * cancelled, ask with its type, its creator ([CycleQuery.createdBy]), the statuses [CycleStatus.ACTIVE],
     * [CycleStatus.PAUSED] and [CycleStatus.FINISHED] and a limit of 1. Among cycles that were planned and
     * started by hand in any order, the one created last need not be the one started last: compare
     * [CycleRecord.startedAt].
     */
    public suspend fun read(query: CycleQuery = CycleQuery()): List<CycleRecord<ID>> =
        taskStore.runInReadTransaction { cycleStore.searchCycles(it, query) }

    /**
     * How many tasks of the cycle are in each status; statuses without tasks are absent.
     *
     * @param id the cycle whose tasks are counted; the result is empty when there is none with this id.
     */
    public suspend fun readProgress(id: ID): Map<TaskStatus, Int> =
        taskStore.runInReadTransaction { cycleStore.countTasksByStatus(it, CycleLaneCodec.encode(id)) }

    /**
     * Pauses a cycle. An ACTIVE cycle becomes PAUSED: its waiting tasks are
     * ON_HOLD with the reason [CycleStore.PAUSED_REASON], running ones
     * finish, and tasks that are held already keep their reason. A PLANNED
     * cycle stays PLANNED and is marked ([CycleRecord.paused]): the pass
     * does not start it until [resume], whatever its conditions (ADR 0064).
     *
     * Returns false when nothing changed: the cycle is paused already, has
     * ended or does not exist. A pause that meets the start of a planned
     * cycle waits for it, as long as the cycle's source takes, and then
     * pauses the started cycle; the listener's event says which it was by
     * the status before.
     *
     * @param id the cycle to pause.
     * @param actor who pauses the cycle, for the event; null, the default, asks the caller context.
     * @throws IllegalStateException when called from the cycle source of this cycle while it is started.
     */
    public suspend fun pause(
        id: ID,
        actor: String? = null,
    ): Boolean {
        CycleStartReentryGuard.requireNotStarting(taskStore, id, "cycles.pause")
        return setPausedMark(id, actor, QueueOperation.PAUSE_CYCLE, paused = true) ||
            moveCycle(id, actor, QueueOperation.PAUSE_CYCLE, CycleStatus.PAUSED) { transaction, now ->
                cycleStore.holdLane(transaction, CycleLaneCodec.encode(id), CycleStore.PAUSED_REASON, now)
            }
    }

    /**
     * Resumes a cycle. A PAUSED cycle becomes ACTIVE: the tasks the pause
     * held are PENDING again, or SCHEDULED when their run time lies ahead;
     * tasks held for another reason stay held. A PLANNED cycle that is
     * paused loses the mark and is due when its conditions hold, at the
     * next pass at the earliest (ADR 0064). Returns false when nothing
     * changed: the cycle is not paused or does not exist.
     *
     * @param id the paused cycle.
     * @param actor who resumes the cycle, for the event; null, the default, asks the caller context.
     */
    public suspend fun resume(
        id: ID,
        actor: String? = null,
    ): Boolean =
        setPausedMark(id, actor, QueueOperation.RESUME_CYCLE, paused = false) ||
            moveCycle(
                id,
                actor,
                QueueOperation.RESUME_CYCLE,
                CycleStatus.ACTIVE,
                setOf(CycleStatus.PAUSED),
            ) { transaction, now ->
                cycleStore.resumeLaneAfterPause(transaction, CycleLaneCodec.encode(id), CycleStore.PAUSED_REASON, now)
            }

    /**
     * Cancels an ACTIVE or PAUSED cycle and every task of it that is not finished, or calls a PLANNED cycle
     * off, which has no tasks (ADR 0057). Returns false otherwise, also for an id that does not exist.
     *
     * The cycle is CANCELLED at once, and so are the rows of its running tasks. Their handlers go on until the
     * next heartbeat cancels them, or until they return when they do not react to the cancellation (see
     * [io.github.pendenzlib.Pendenz.cancel]). A cycle planned behind this one with [AwaitedPredecessorEnd.ANY] waits
     * until they have returned (ADR 0061); one whose handler never returns keeps it PLANNED until its worker
     * is stopped or [replan] takes the predecessor out of the plan.
     *
     * A cycle a rule of `cycleAfter` planned behind this one is not cancelled by this call. The next pass for
     * cycles of a queue with a rule calls it off, unless the rule says [AwaitedPredecessorEnd.ANY] or the successor
     * is paused (ADR 0067).
     *
     * @param id the cycle to cancel.
     * @param actor who cancels the cycle, for the event; null, the default, asks the caller context.
     */
    public suspend fun cancel(
        id: ID,
        actor: String? = null,
    ): Boolean {
        CycleStartReentryGuard.requireNotStarting(taskStore, id, "cycles.cancel")
        return moveCycle(id, actor, QueueOperation.CANCEL_CYCLE, CycleStatus.CANCELLED) { transaction, now ->
            cycleStore.cancelLane(transaction, CycleLaneCodec.encode(id), now)
        }
    }

    /**
     * Resumes every task of an ACTIVE cycle that is held with exactly
     * [reason], of whatever type, in one statement, records [actor] and
     * returns how many; a cycle in another status gets 0. Tasks held for
     * another reason stay held (ADR 0054).
     *
     * @param id the active cycle.
     */
    public suspend fun resumeHeldTasks(
        id: ID,
        reason: String,
        actor: String,
    ): Int =
        operationRunner.runWithEvents { transaction, events ->
            val cycle = cycleStore.findCycle(transaction, id) ?: return@runWithEvents 0
            if (cycle.status != CycleStatus.ACTIVE) return@runWithEvents 0
            val resumedTaskCount =
                taskStore.resumeLane(
                    transaction,
                    CycleLaneCodec.encode(id),
                    reason,
                    actor,
                    clock.instant(),
                )
            if (resumedTaskCount > 0) {
                val event =
                    CycleEvent(
                        id,
                        cycle.taskType,
                        QueueOperation.RESUME_HELD,
                        cycle.status,
                        cycle.status,
                        actor,
                        resumedTaskCount,
                        0,
                    )
                events.add { it.onCycleMoved(event) }
            }
            resumedTaskCount
        }

    /**
     * Writes the mark of a planned cycle and reports it once committed (ADR 0064). False, with nothing
     * reported, for a cycle that is not PLANNED or has the mark as asked. The statement is the first of the
     * two a pause or a resume runs: a cycle goes from planned to started and never back, so the move of the
     * status that follows a false meets every cycle this one missed.
     */
    private suspend fun setPausedMark(
        id: ID,
        actor: String?,
        operation: QueueOperation,
        paused: Boolean,
    ): Boolean {
        val who = operationRunner.resolveActor(actor)
        return operationRunner.runWithEvents { transaction, events ->
            if (!cycleStore.updatePausedMark(transaction, id, paused)) return@runWithEvents false
            val type = cycleStore.findCycle(transaction, id)?.taskType ?: return@runWithEvents true
            val plannedStatus = CycleStatus.PLANNED
            val event = CycleEvent(id, type, operation, plannedStatus, plannedStatus, who, 0, 0)
            events.add { it.onCycleMoved(event) }
            true
        }
    }

    /**
     * Moves a cycle to [toStatus] from [fromStatuses], by default any state the transitions allow it from (ADR 0031),
     * moves its tasks with [moveTasks], which returns how many, and reports both once committed (ADR 0032).
     */
    @Suppress("LongParameterList") // one parameter per aspect of the move
    private suspend fun moveCycle(
        id: ID,
        actor: String?,
        operation: QueueOperation,
        toStatus: CycleStatus,
        fromStatuses: Set<CycleStatus> = CycleStatusTransitionUtils.getSourcesOf(toStatus),
        moveTasks: (StoreTransaction, Instant) -> Int,
    ): Boolean {
        val who = operationRunner.resolveActor(actor)
        return operationRunner.runWithEvents { transaction, events ->
            val cycle = cycleStore.findCycle(transaction, id) ?: return@runWithEvents false
            val now = clock.instant()
            val previousStatus =
                cycleStore.updateCycleStatus(transaction, id, fromStatuses, toStatus, now)
                    ?: return@runWithEvents false
            val event =
                CycleEvent(id, cycle.taskType, operation, previousStatus, toStatus, who, moveTasks(transaction, now), 0)
            events.add { it.onCycleMoved(event) }
            true
        }
    }
}
