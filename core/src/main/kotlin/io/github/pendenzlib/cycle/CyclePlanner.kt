package io.github.pendenzlib.cycle

import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.listener.QueueOperation
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.NewCycle
import io.github.pendenzlib.store.StoreTransaction
import java.time.Clock
import java.time.Instant

/** The new plan of a planned cycle: the whole of it, as `Cycles.replan` takes it, and who changes it. */
internal class CycleReplanRequest<ID : Any>(
    val id: ID,
    val startsAt: Instant?,
    val startsAfter: ID?,
    val startsAfterEnd: PredecessorEnd?,
    val actor: String?,
)

/**
 * Plans cycles and changes their plans (ADR 0057): the checks of
 * `Cycles.plan` and `Cycles.replan` and their writes, inside
 * the transaction of the caller. The caller reports the returned event
 * as `onCycleMoved` (ADR 0032).
 */
internal class CyclePlanner<ID : Any>(
    private val registry: TaskRegistry<ID>,
    private val clock: Clock,
    private val cycles: () -> CycleStore<ID>,
) {
    /** The row of a planned cycle, checked as far as that needs no read. */
    @Suppress("LongParameterList") // one parameter per aspect of a plan, by design
    fun plan(
        type: TaskType<*>,
        startsAt: Instant?,
        startsAfter: ID?,
        startsAfterEnd: PredecessorEnd?,
        description: String?,
        createdBy: String?,
        id: ID?,
        paused: Boolean,
    ): NewCycle<ID> {
        registry.requireRegistered(type)
        require(type.name in registry.cycleSources) {
            "task type '${type.name}' has no cycle source on this queue; register one with cycleSource()"
        }
        ReservedCreatorCheck.requireNone(createdBy)
        return NewCycle(
            id = id,
            type = type.name,
            description = description,
            createdAt = clock.instant(),
            createdBy = createdBy,
            status = CycleStatus.PLANNED,
            startsAt = startsAt,
            startsAfter = startsAfter,
            startsAfterEnd = resolveStartsAfterEnd(startsAfter, startsAfterEnd),
            startedAt = null,
            paused = paused,
        )
    }

    /** Inserts [plan] after the checks that read its predecessor. */
    fun insert(
        transaction: StoreTransaction,
        plan: NewCycle<ID>,
    ): CycleEvent<ID> {
        requirePredecessor(transaction, plan.startsAfter, plan.startsAfterEnd)
        val id = cycles().insertCycle(transaction, plan)
        return CycleEvent(id, plan.type, QueueOperation.PLAN_CYCLE, null, CycleStatus.PLANNED, plan.createdBy, 0, 0)
    }

    /** The change of a plan, checked as far as that needs no read. */
    fun change(
        id: ID,
        startsAt: Instant?,
        startsAfter: ID?,
        startsAfterEnd: PredecessorEnd?,
        actor: String?,
    ): CycleReplanRequest<ID> =
        CycleReplanRequest(id, startsAt, startsAfter, resolveStartsAfterEnd(startsAfter, startsAfterEnd), actor)

    /**
     * Writes [change] if its cycle is still PLANNED; null, with nothing
     * changed, for a cycle that is not or does not exist.
     */
    fun replan(
        transaction: StoreTransaction,
        change: CycleReplanRequest<ID>,
    ): CycleEvent<ID>? {
        val id = change.id
        val cycle = cycles().findCycle(transaction, id)?.takeIf { it.status == CycleStatus.PLANNED } ?: return null
        require(change.startsAfter != id) { "cycle $id cannot start after itself" }
        requirePredecessor(transaction, change.startsAfter, change.startsAfterEnd)?.let {
            requireNotWaitingFor(transaction, it, id)
        }
        val changed = cycles().replanCycle(transaction, id, change.startsAt, change.startsAfter, change.startsAfterEnd)
        if (!changed) return null
        val planned = CycleStatus.PLANNED
        return CycleEvent(id, cycle.type, QueueOperation.REPLAN_CYCLE, planned, planned, change.actor, 0, 0)
    }

    /** What is stored as the end asked of a predecessor: FINISHED unless given, nothing without a predecessor. */
    private fun resolveStartsAfterEnd(
        startsAfter: ID?,
        startsAfterEnd: PredecessorEnd?,
    ): PredecessorEnd? {
        require(startsAfter != null || startsAfterEnd == null) {
            "startsAfterEnd says how the cycle named by startsAfter has to have ended; there is no startsAfter"
        }
        return if (startsAfter == null) null else startsAfterEnd ?: PredecessorEnd.FINISHED
    }

    /**
     * Refuses a predecessor that does not exist, and a cancelled one that is asked to be FINISHED. The row
     * is locked against a delete until the plan is committed: retention spares a cycle that a planned cycle
     * names only once it can see that cycle.
     */
    private fun requirePredecessor(
        transaction: StoreTransaction,
        startsAfter: ID?,
        startsAfterEnd: PredecessorEnd?,
    ): CycleRecord<ID>? {
        if (startsAfter == null) return null
        val predecessor =
            requireNotNull(cycles().lockPredecessor(transaction, startsAfter)) {
                "there is no cycle $startsAfter to start after"
            }
        require(predecessor.status != CycleStatus.CANCELLED || startsAfterEnd == PredecessorEnd.ANY) {
            "cycle $startsAfter is CANCELLED and will not be FINISHED; ask for PredecessorEnd.ANY to start after it"
        }
        return predecessor
    }

    /**
     * Follows `starts_after` from [predecessor] through the planned cycles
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
            val next = current.startsAfter ?: return
            require(next != id) { "cycle ${predecessor.id} waits for cycle $id; the two would wait for each other" }
            current = cycles().findCycle(transaction, next)
        }
    }
}
