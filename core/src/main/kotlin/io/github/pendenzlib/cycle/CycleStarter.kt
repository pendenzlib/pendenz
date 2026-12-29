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
 *
 * @property taskType the type whose payloads the tasks have; it is registered on the queue.
 * @property tasks the tasks to insert, as a list of payloads or a query.
 * @property description a text for people, stored in the cycle row; null for none.
 * @property createdBy who or what starts the cycle, written to the cycle and its tasks; null when nobody is named.
 * @property priority the priority of every task; higher runs first.
 * @property id the id the caller chose; null lets the store generate one.
 * @property resource the resource of the tasks, that they have none, or that the task type chooses it.
 * @property correlationId the chain the tasks belong to; null for none.
 * @property parentId the task whose handler started the cycle; null for a start from outside a handler.
 */
@Suppress("LongParameterList") // one field per aspect of a cycle, by design
internal class CycleStartRequest<ID : Any, P : Any>(
    val taskType: TaskType<P>,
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
        require(!isUndecided || taskType.resource !is TaskResourceAssignment.FromPayload) {
            "task type '${taskType.name}' derives its resource from the payload, which a query cycle does not read; " +
                "give the query a resource expression, or start the cycle with CycleResource.none()"
        }
    }
}

/**
 * What a start wrote: the event of the cycle that started, and one event for every cycle a rule planned
 * behind it (ADR 0067).
 *
 * @property startEvent reported first, as `onCycleStarted`.
 * @property planEvents reported after it, as `onCycleMoved`; empty when no rule names the type as predecessor.
 */
internal class CycleStartResult<ID : Any>(
    val startEvent: CycleEvent<ID>,
    val planEvents: List<CycleEvent<ID>>,
) {
    /** Reports the start, then the plans, as the listener hears them once the start has committed. */
    fun report(listener: TaskListener<ID>) {
        listener.onCycleStarted(startEvent)
        planEvents.forEach { listener.onCycleMoved(it) }
    }
}

/**
 * Inserts a cycle row and the cycle's tasks in the caller's transaction
 * (ADR 0016), or the tasks of a planned cycle whose row the caller holds
 * (ADR 0057), and behind either the planned cycle of every rule of its
 * type in [successors] (ADR 0067). The caller has checked the type and
 * the creator, and reports what is returned after the commit (ADR 0032).
 *
 * @param taskStore inserts the tasks.
 * @param cycles inserts the cycle row, and its tasks when they come from a query.
 * @param successors the rules of the queue by the name of the predecessor's task type.
 */
internal class CycleStarter<ID : Any>(
    private val taskStore: TaskStore<ID>,
    private val cycles: CycleStore<ID>,
    private val successors: Map<String, List<CycleSuccessorRule>>,
) {
    fun <P : Any> start(
        transaction: StoreTransaction,
        start: CycleStartRequest<ID, P>,
        now: Instant,
    ): CycleStartResult<ID> {
        val type = start.taskType
        val row = NewCycle.started(start.id, type.name, start.description, now, start.createdBy)
        val cycleId = cycles.insertCycle(transaction, row)
        val (inserted, held) = insertTasks(transaction, start, CycleLaneCodec.encode(cycleId), now)
        // Last, so that a store without a rollback keeps no successor of a start that failed before
        val planEvents = planSuccessors(transaction, cycleId, type.name, now)
        val startEvent =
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
        return CycleStartResult(startEvent, planEvents)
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
        val planEvents = planSuccessors(transaction, cycle.id, cycle.taskType, now)
        beforeActive()
        check(
            cycles.startPlannedCycle(transaction, cycle.id, now),
        ) { "cycle ${cycle.id} is locked as PLANNED and is not" }
        val active = CycleStatus.ACTIVE
        val startEvent =
            CycleEvent(
                cycle.id,
                cycle.taskType,
                QueueOperation.START_CYCLE,
                CycleStatus.PLANNED,
                active,
                cycle.createdBy,
                inserted,
                held,
            )
        return CycleStartResult(startEvent, planEvents)
    }

    /**
     * Plans one cycle per rule of [taskType] behind the cycle [id], which this transaction has inserted or
     * holds: its row is not read and not locked again (ADR 0067).
     */
    private fun planSuccessors(
        transaction: StoreTransaction,
        id: ID,
        taskType: String,
        now: Instant,
    ): List<CycleEvent<ID>> {
        val creator = SuccessorCreatorUtils.formatCreator(taskType)
        return successors[taskType].orEmpty().map { rule ->
            val plan =
                NewCycle(
                    id = null,
                    taskType = rule.taskType,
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
            val plannedCycleId = cycles.insertCycle(transaction, plan)
            CycleEvent(
                plannedCycleId,
                rule.taskType,
                QueueOperation.PLAN_CYCLE,
                null,
                CycleStatus.PLANNED,
                creator,
                0,
                0,
            )
        }
    }

    /** Inserts the tasks of a cycle into [lane]; returns how many were inserted and how many of them are held. */
    private fun <P : Any> insertTasks(
        transaction: StoreTransaction,
        start: CycleStartRequest<ID, P>,
        lane: String,
        now: Instant,
    ): Pair<Int, Int> {
        val type = start.taskType
        return when (val tasks = start.tasks) {
            is CycleTaskDefinition.Query -> {
                val reason = type.holdOnEnqueueRule.evaluateChecked(start.createdBy, null)
                val taskTemplate =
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
                        taskTemplate,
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
                val newTasks = tasks.payloads.map { type.createNewTask(it, spec, now) }
                newTasks.forEach { taskStore.insert(transaction, it) }
                newTasks.size to newTasks.count { it.status == TaskStatus.ON_HOLD }
            }
        }
    }
}
