package io.github.pendenzlib.cycle

import io.github.pendenzlib.NewTaskDefinition
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.createNewTask
import io.github.pendenzlib.evaluateChecked
import io.github.pendenzlib.listener.QueueOperation
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.NewCycle
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import java.time.Instant

/**
 * A cycle about to be started: what `Cycles.start` takes, or what a
 * handler collected on its context (ADR 0047). [parentId] is the task whose
 * handler started the cycle, null for a start from outside a handler.
 */
@Suppress("LongParameterList") // one field per aspect of a cycle, by design
internal class CycleStartRequest<ID : Any, P : Any>(
    val type: TaskType<P>,
    val tasks: CycleTaskDefinition<P>,
    val description: String?,
    val createdBy: String?,
    val priority: Int,
    val id: ID?,
    val resource: CycleResource,
    val correlationId: String?,
    val parentId: ID? = null,
) {
    init {
        CycleTaskDefinition.requireAtMostOneResource(tasks, resource)
        requireDecidedResource()
    }

    /** Refuses a query whose tasks would silently lose the resource the type derives from the payload (ADR 0074). */
    private fun requireDecidedResource() {
        val isUndecided =
            tasks is CycleTaskDefinition.Query && tasks.resource == null && resource == CycleResource.Default
        require(!isUndecided || type.resource !is TaskResourceAssignment.FromPayload) {
            "task type '${type.name}' derives its resource from the payload, which a query cycle does not read; " +
                "give the query a resource expression, or start the cycle with CycleResource.none()"
        }
    }
}

/**
 * What a start wrote: the event of the cycle that started, and one event for every cycle a rule planned
 * behind it (ADR 0067).
 */
internal class CycleStartResult<ID : Any>(
    val started: CycleEvent<ID>,
    val planned: List<CycleEvent<ID>>,
) {
    /** Reports the start, then the plans, as the listener hears them once the start has committed. */
    fun report(listener: TaskListener<ID>) {
        listener.onCycleStarted(started)
        planned.forEach { listener.onCycleMoved(it) }
    }
}

/**
 * Inserts a cycle row and the cycle's tasks in the caller's transaction
 * (ADR 0016), or the tasks of a planned cycle whose row the caller holds
 * (ADR 0057), and behind either the planned cycle of every rule of its
 * type in [successors] (ADR 0067). The caller has checked the type and
 * the creator, and reports what is returned after the commit (ADR 0032).
 */
internal class CycleStarter<ID : Any>(
    private val store: TaskStore<ID>,
    private val cycles: CycleStore<ID>,
    private val successors: Map<String, List<CycleSuccessorRule>>,
) {
    fun <P : Any> start(
        transaction: StoreTransaction,
        start: CycleStartRequest<ID, P>,
        now: Instant,
    ): CycleStartResult<ID> {
        val type = start.type
        val row = NewCycle.started(start.id, type.name, start.description, now, start.createdBy)
        val cycleId = cycles.insertCycle(transaction, row)
        val (inserted, held) = insertTasks(transaction, start, CycleLaneCodec.encode(cycleId), now)
        // Last, so that a store without a rollback keeps no successor of a start that failed before
        val planned = planSuccessors(transaction, cycleId, type.name, now)
        val started =
            CycleEvent(
                cycleId,
                type.name,
                QueueOperation.START_CYCLE,
                null,
                CycleStatus.ACTIVE,
                start.createdBy,
                inserted,
                held,
            )
        return CycleStartResult(started, planned)
    }

    /**
     * Starts the planned cycle [cycle], whose row [transaction] holds and found due: inserts the tasks of [start],
     * then makes the cycle ACTIVE with [now] as its start. [beforeActive] runs between the two and may throw
     * to roll the start back.
     */
    fun <P : Any> startPlanned(
        transaction: StoreTransaction,
        cycle: CycleRecord<ID>,
        start: CycleStartRequest<ID, P>,
        now: Instant,
        beforeActive: () -> Unit,
    ): CycleStartResult<ID> {
        val (inserted, held) = insertTasks(transaction, start, CycleLaneCodec.encode(cycle.id), now)
        val planned = planSuccessors(transaction, cycle.id, cycle.type, now)
        beforeActive()
        check(
            cycles.startPlannedCycle(transaction, cycle.id, now),
        ) { "cycle ${cycle.id} is locked as PLANNED and is not" }
        val active = CycleStatus.ACTIVE
        val started =
            CycleEvent(
                cycle.id,
                cycle.type,
                QueueOperation.START_CYCLE,
                CycleStatus.PLANNED,
                active,
                cycle.createdBy,
                inserted,
                held,
            )
        return CycleStartResult(started, planned)
    }

    /**
     * Plans one cycle per rule of [type] behind the cycle [id], which this transaction has inserted or
     * holds: its row is not read and not locked again (ADR 0067).
     */
    private fun planSuccessors(
        transaction: StoreTransaction,
        id: ID,
        type: String,
        now: Instant,
    ): List<CycleEvent<ID>> {
        val creator = SuccessorCreatorUtils.formatCreator(type)
        return successors[type].orEmpty().map { rule ->
            val plan =
                NewCycle(
                    id = null,
                    type = rule.type,
                    description = null,
                    createdAt = now,
                    createdBy = creator,
                    status = CycleStatus.PLANNED,
                    startsAt = null,
                    predecessorId = id,
                    awaitedPredecessorEnd = rule.awaitedPredecessorEnd,
                    startedAt = null,
                    paused = false,
                )
            val planned = cycles.insertCycle(transaction, plan)
            CycleEvent(planned, rule.type, QueueOperation.PLAN_CYCLE, null, CycleStatus.PLANNED, creator, 0, 0)
        }
    }

    /** Inserts the tasks of a cycle into [lane]; returns how many were inserted and how many of them are held. */
    private fun <P : Any> insertTasks(
        transaction: StoreTransaction,
        start: CycleStartRequest<ID, P>,
        lane: String,
        now: Instant,
    ): Pair<Int, Int> {
        val type = start.type
        return when (val tasks = start.tasks) {
            is CycleTaskDefinition.Query -> {
                val reason = type.holdOnEnqueueRule.evaluateChecked(start.createdBy, null)
                val fixed =
                    NewTask(
                        id = null,
                        type = type.name,
                        payload = emptyMap(),
                        runAt = now,
                        status = if (reason != null) TaskStatus.ON_HOLD else TaskStatus.PENDING,
                        createdAt = now,
                        createdBy = start.createdBy,
                        payloadVersion = type.version,
                        lane = lane,
                        priority = start.priority,
                        resource =
                            when (val resource = start.resource) {
                                is CycleResource.Fixed -> resource.name
                                CycleResource.None -> null
                                CycleResource.Default -> (type.resource as? TaskResourceAssignment.Fixed)?.name
                            },
                        parentId = start.parentId,
                        correlationId = start.correlationId,
                        statusReason = reason,
                    )
                val count =
                    cycles.insertTasksFromQuery(
                        transaction,
                        tasks.sql,
                        type.payloadMapping.columns,
                        lane,
                        fixed,
                        tasks.resource,
                    )
                count to if (reason != null) count else 0
            }

            is CycleTaskDefinition.Payloads -> {
                val spec =
                    NewTaskDefinition(
                        createdBy = start.createdBy,
                        lane = lane,
                        priority = start.priority,
                        resource = (start.resource as? CycleResource.Fixed)?.name,
                        isWithoutResource = start.resource == CycleResource.None,
                        parentId = start.parentId,
                        correlationId = start.correlationId,
                    )
                val stored = tasks.payloads.map { type.createNewTask(it, spec, now) }
                stored.forEach { store.insert(transaction, it) }
                stored.size to stored.count { it.status == TaskStatus.ON_HOLD }
            }
        }
    }
}
