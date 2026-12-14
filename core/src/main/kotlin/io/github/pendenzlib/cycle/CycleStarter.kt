package io.github.pendenzlib.cycle

import io.github.pendenzlib.NewTaskSpec
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.checkedReason
import io.github.pendenzlib.listener.Action
import io.github.pendenzlib.newTask
import io.github.pendenzlib.resource.TaskResource
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.NewCycle
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.payload
import java.time.Instant

/**
 * A cycle about to be started: what `Pendenz.startCycle` takes, or what a
 * handler collected on its context (ADR 0047). [parentId] is the task whose
 * handler started the cycle, null for a start from outside a handler.
 */
@Suppress("LongParameterList") // one field per aspect of a cycle, by design
internal class CycleStart<ID : Any, P : Any>(
    val type: TaskType<P>,
    val tasks: CycleTasks<P>,
    val description: String?,
    val createdBy: String?,
    val priority: Int,
    val id: ID?,
    val resource: CycleResource,
    val correlationId: String?,
    val parentId: ID? = null,
) {
    init {
        CycleTasks.requireOneResource(tasks, resource)
    }
}

/**
 * Inserts a cycle row and the cycle's tasks in the caller's transaction
 * (ADR 0016), or the tasks of a planned cycle whose row the caller holds
 * (ADR 0057). The caller has checked the type and the creator, and
 * reports the returned event after the commit (ADR 0032).
 */
internal class CycleStarter<ID : Any>(
    private val store: TaskStore<ID>,
    private val cycles: CycleStore<ID>,
) {
    fun <P : Any> start(
        tx: StoreTransaction,
        start: CycleStart<ID, P>,
        now: Instant,
    ): CycleEvent<ID> {
        val type = start.type
        val row = NewCycle.started(start.id, type.name, start.description, now, start.createdBy)
        val cycleId = cycles.insertCycle(tx, row)
        val (inserted, held) = insertTasks(tx, start, CycleLane.of(cycleId), now)
        return CycleEvent(
            cycleId,
            type.name,
            Action.START_CYCLE,
            null,
            CycleStatus.ACTIVE,
            start.createdBy,
            inserted,
            held,
        )
    }

    /**
     * Starts the planned cycle [cycle], whose row [tx] holds and found due: inserts the tasks of [start],
     * then makes the cycle ACTIVE with [now] as its start. [beforeActive] runs between the two and may throw
     * to roll the start back.
     */
    fun <P : Any> startPlanned(
        tx: StoreTransaction,
        cycle: CycleRecord<ID>,
        start: CycleStart<ID, P>,
        now: Instant,
        beforeActive: () -> Unit,
    ): CycleEvent<ID> {
        val (inserted, held) = insertTasks(tx, start, CycleLane.of(cycle.id), now)
        beforeActive()
        check(cycles.startPlannedCycle(tx, cycle.id, now)) { "cycle ${cycle.id} is locked as PLANNED and is not" }
        return CycleEvent(
            cycle.id,
            cycle.type,
            Action.START_CYCLE,
            CycleStatus.PLANNED,
            CycleStatus.ACTIVE,
            cycle.createdBy,
            inserted,
            held,
        )
    }

    /** Inserts the tasks of a cycle into [lane]; returns how many were inserted and how many of them are held. */
    private fun <P : Any> insertTasks(
        tx: StoreTransaction,
        start: CycleStart<ID, P>,
        lane: String,
        now: Instant,
    ): Pair<Int, Int> {
        val type = start.type
        val own = (start.resource as? CycleResource.Fixed)?.name
        return when (val tasks = start.tasks) {
            is CycleTasks.Query -> {
                val reason = type.hold.checkedReason(start.createdBy, null)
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
                        resource = own ?: (type.resource as? TaskResource.Fixed)?.name,
                        parentId = start.parentId,
                        correlationId = start.correlationId,
                        statusReason = reason,
                    )
                val count =
                    cycles.insertTasksFromQuery(
                        tx,
                        tasks.sql,
                        type.payload.columns,
                        lane,
                        fixed,
                        tasks.resource,
                    )
                count to if (reason != null) count else 0
            }

            is CycleTasks.Payloads -> {
                val spec =
                    NewTaskSpec(
                        createdBy = start.createdBy,
                        lane = lane,
                        priority = start.priority,
                        resource = own,
                        parentId = start.parentId,
                        correlationId = start.correlationId,
                    )
                val stored = tasks.payloads.map { type.newTask(it, spec, now) }
                stored.forEach { store.insert(tx, it) }
                stored.size to stored.count { it.status == TaskStatus.ON_HOLD }
            }
        }
    }
}
