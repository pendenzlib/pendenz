package io.github.pendenzlib.cycle

import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.listener.QueueOperation
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.NewCycle
import io.github.pendenzlib.store.StoreTransaction
import java.time.Clock
import java.time.Instant

/**
 * The new plan of a planned cycle: the whole of it, as `Cycles.replan` takes it, and who changes it.
 *
 * @property id the planned cycle.
 * @property startsAt the time before which the cycle does not start; null removes the condition.
 * @property predecessorId the cycle it waits for; null removes the condition.
 * @property awaitedPredecessorEnd how that cycle has to have ended, FINISHED where the caller left it out; null without
 *   a predecessor.
 * @property actor who changes the plan, for the event; null when nobody is named.
 */
internal class CycleReplanRequest<ID : Any>(
    val id: ID,
    val startsAt: Instant?,
    val predecessorId: ID?,
    val awaitedPredecessorEnd: AwaitedPredecessorEnd?,
    val actor: String?,
)

/**
 * Plans cycles and changes their plans (ADR 0057): the checks of
 * `Cycles.plan` and `Cycles.replan` and their writes, inside
 * the transaction of the caller. The caller reports the returned event
 * as `onCycleMoved` (ADR 0032).
 *
 * @param taskRegistry refuses a cycle of a type this queue does not know or has no source for.
 * @param clock gives the creation time of a planned cycle.
 * @param requireCycleStore returns the store of the cycles; throws when cycles are not enabled.
 */
internal class CyclePlanner<ID : Any>(
    private val taskRegistry: TaskRegistry<ID>,
    private val clock: Clock,
    private val requireCycleStore: () -> CycleStore<ID>,
) {
    /** The row of a planned cycle, checked as far as that needs no read. */
    @Suppress("LongParameterList") // one parameter per aspect of a plan, by design
    fun createPlannedCycle(
        type: TaskType<*>,
        startsAt: Instant?,
        predecessorId: ID?,
        awaitedPredecessorEnd: AwaitedPredecessorEnd?,
        description: String?,
        createdBy: String?,
        id: ID?,
        paused: Boolean,
    ): NewCycle<ID> {
        taskRegistry.requireRegistered(type)
        require(type.name in taskRegistry.cycleSources) {
            "task type '${type.name}' has no cycle source on this queue; register one with cycleSource()"
        }
        ReservedCreatorCheck.requireNotReserved(createdBy)
        return NewCycle(
            id = id,
            taskType = type.name,
            description = description,
            createdAt = clock.instant(),
            createdBy = createdBy,
            status = CycleStatus.PLANNED,
            startsAt = startsAt,
            predecessorId = predecessorId,
            awaitedPredecessorEnd = resolveAwaitedPredecessorEnd(predecessorId, awaitedPredecessorEnd),
            startedAt = null,
            paused = paused,
        )
    }

    /** Inserts [plan] after the checks that read its predecessor. */
    fun insert(
        transaction: StoreTransaction,
        plan: NewCycle<ID>,
    ): CycleEvent<ID> {
        requirePredecessor(transaction, plan.predecessorId, plan.awaitedPredecessorEnd)
        val id = requireCycleStore().insertCycle(transaction, plan)
        return CycleEvent(id, plan.taskType, QueueOperation.PLAN_CYCLE, null, CycleStatus.PLANNED, plan.createdBy, 0, 0)
    }

    /** The change of a plan, checked as far as that needs no read. */
    fun createReplanRequest(
        id: ID,
        startsAt: Instant?,
        predecessorId: ID?,
        awaitedPredecessorEnd: AwaitedPredecessorEnd?,
        actor: String?,
    ): CycleReplanRequest<ID> =
        CycleReplanRequest(
            id,
            startsAt,
            predecessorId,
            resolveAwaitedPredecessorEnd(predecessorId, awaitedPredecessorEnd),
            actor,
        )

    /**
     * Writes [change] if its cycle is still PLANNED; null, with nothing
     * changed, for a cycle that is not or does not exist.
     */
    fun replan(
        transaction: StoreTransaction,
        change: CycleReplanRequest<ID>,
    ): CycleEvent<ID>? {
        val id = change.id
        val cycle =
            requireCycleStore().findCycle(transaction, id)?.takeIf { it.status == CycleStatus.PLANNED } ?: return null
        require(change.predecessorId != id) { "cycle $id cannot start after itself" }
        requirePredecessor(transaction, change.predecessorId, change.awaitedPredecessorEnd)?.let {
            requireNotWaitingFor(transaction, it, id)
        }
        val isChanged =
            requireCycleStore().replanCycle(
                transaction,
                id,
                change.startsAt,
                change.predecessorId,
                change.awaitedPredecessorEnd,
            )
        if (!isChanged) return null
        val plannedStatus = CycleStatus.PLANNED
        return CycleEvent(
            id,
            cycle.taskType,
            QueueOperation.REPLAN_CYCLE,
            plannedStatus,
            plannedStatus,
            change.actor,
            0,
            0,
        )
    }

    /** What is stored as the end asked of a predecessor: FINISHED unless given, nothing without a predecessor. */
    private fun resolveAwaitedPredecessorEnd(
        predecessorId: ID?,
        awaitedPredecessorEnd: AwaitedPredecessorEnd?,
    ): AwaitedPredecessorEnd? {
        require(predecessorId != null || awaitedPredecessorEnd == null) {
            "awaitedPredecessorEnd says how the cycle named by predecessorId has to have ended; " +
                "there is no predecessorId"
        }
        return if (predecessorId == null) null else awaitedPredecessorEnd ?: AwaitedPredecessorEnd.FINISHED
    }

    /**
     * Refuses a predecessor that does not exist, and a cancelled one that is asked to be FINISHED. The row
     * is locked against a delete until the plan is committed: retention spares a cycle that a planned cycle
     * names only once it can see that cycle.
     */
    private fun requirePredecessor(
        transaction: StoreTransaction,
        predecessorId: ID?,
        awaitedPredecessorEnd: AwaitedPredecessorEnd?,
    ): CycleRecord<ID>? {
        if (predecessorId == null) return null
        val predecessor =
            requireNotNull(requireCycleStore().lockPredecessor(transaction, predecessorId)) {
                "there is no cycle $predecessorId to start after"
            }
        require(predecessor.status != CycleStatus.CANCELLED || awaitedPredecessorEnd == AwaitedPredecessorEnd.ANY) {
            "cycle $predecessorId is CANCELLED and will not be FINISHED; " +
                "ask for AwaitedPredecessorEnd.ANY to start after it"
        }
        return predecessor
    }

    /**
     * Follows `predecessor_id` from [predecessor] through the planned cycles
     * and refuses a chain that arrives at the cycle [id]: the two would
     * wait for each other. A chain that ends, or runs in a circle without
     * [id], is none of this call's business.
     */
    private fun requireNotWaitingFor(
        transaction: StoreTransaction,
        predecessor: CycleRecord<ID>,
        id: ID,
    ) {
        val seen = HashSet<ID>()
        var current: CycleRecord<ID>? = predecessor
        while (current != null && current.status == CycleStatus.PLANNED && seen.add(current.id)) {
            val nextPredecessorId = current.predecessorId ?: return
            require(
                nextPredecessorId != id,
            ) { "cycle ${predecessor.id} waits for cycle $id; the two would wait for each other" }
            current = requireCycleStore().findCycle(transaction, nextPredecessorId)
        }
    }
}
