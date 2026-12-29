package io.github.pendenzlib.claim

import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.ClaimedTask

/**
 * Which due tasks a worker takes when it has free permits. See ADR 0015.
 *
 * The strategy decides the order and the worker does the claiming through
 * [ClaimContext], inside its poll transaction, which is why the strategy does
 * not suspend. Worker id, lock deadline and resource limits are the
 * worker's business, so no strategy can break a limit (ADR 0029).
 * `FairClaimStrategy` is the default; `FifoClaimStrategy` is arrival order.
 */
public interface ClaimStrategy {
    /**
     * Claims up to [ClaimRequest.limit] due tasks through [claimContext].
     *
     * @param request how many tasks may be claimed and of which types, with the batch size of each.
     */
    public fun <ID : Any> claim(
        claimContext: ClaimContext<ID>,
        request: ClaimRequest,
    ): List<ClaimedTask<ID>>
}

/**
 * What a [ClaimStrategy] can do in one poll. Every call claims for the
 * polling worker, under its lock deadline, and skips tasks whose resource
 * is at its limit, counting what earlier calls of the same poll claimed.
 */
public interface ClaimContext<ID : Any> {
    /** The `(priority, type, lane)` groups with due tasks the worker may take, highest priority first. */
    public fun readDueGroups(): List<ClaimGroup>

    /** Claims up to [limit] of the oldest due tasks of [group]. */
    public fun claimFromGroup(
        group: ClaimGroup,
        limit: Int,
    ): List<ClaimedTask<ID>>

    /** Claims up to [limit] of the oldest due tasks of [ClaimRequest.taskTypes], whatever their lane. */
    public fun claimOldest(limit: Int): List<ClaimedTask<ID>>
}

/**
 * What a worker asks a [ClaimStrategy] for.
 *
 * @property batchSizeByType the task types the worker handles and that are not paused, each with the batch size it
 *   allows per lane visit. With every type paused the strategy is not called.
 * @property limit how many tasks the worker can take in all: its free permits.
 */
public class ClaimRequest(
    public val batchSizeByType: Map<String, Int>,
    public val limit: Int,
) {
    /** The task types the worker handles and that are not paused. */
    public val taskTypes: Set<String> get() = batchSizeByType.keys

    /** The batch size of [taskType], 1 when unknown. */
    public fun getBatchSizeOf(taskType: String): Int = batchSizeByType[taskType] ?: 1
}

/**
 * The oldest due tasks first, whatever their lane: first come, first
 * served. A cycle of ten thousand tasks makes a single task enqueued a
 * second later wait behind all of them. Choose it only for an ordering
 * requirement that fairness would break; `priority` is still honoured.
 */
public object FifoClaimStrategy : ClaimStrategy {
    override fun <ID : Any> claim(
        claimContext: ClaimContext<ID>,
        request: ClaimRequest,
    ): List<ClaimedTask<ID>> = claimContext.claimOldest(request.limit)
}

/**
 * Priority as strict tiers, round-robin across lanes within a tier.
 *
 * Each poll asks which `(priority, type, lane)` groups have due work,
 * takes the highest priority present, visits its groups in turn starting
 * after the group visited last, and claims the oldest due tasks from each,
 * as many as the type's `claimBatchSize` allows, until the permits are
 * used up. A group that runs dry drops out of the round; when a whole
 * tier is dry, the next tier gets its turn. A poll ends after as many
 * visits that claimed nothing as it had free permits; the next poll
 * continues after the group visited last (ADR 0029).
 *
 * One instance keeps one cursor. Workers that share options share it,
 * which makes them fairer together.
 */
public class FairClaimStrategy : ClaimStrategy {
    @Volatile
    private var lastVisited: ClaimGroup? = null

    override fun <ID : Any> claim(
        claimContext: ClaimContext<ID>,
        request: ClaimRequest,
    ): List<ClaimedTask<ID>> {
        if (request.limit <= 0 || request.taskTypes.isEmpty()) return emptyList()
        val poll = PollState<ID>(request.limit)
        val tiers = claimContext.readDueGroups().groupBy { it.priority }.toSortedMap(reverseOrder())
        for (tier in tiers.values) {
            claimRoundRobin(claimContext, request, tier, poll)
            if (poll.isDone) break
        }
        return poll.claimedTasks
    }

    private fun <ID : Any> claimRoundRobin(
        claimContext: ClaimContext<ID>,
        request: ClaimRequest,
        groups: List<ClaimGroup>,
        poll: PollState<ID>,
    ) {
        val rotation = ArrayDeque(rotateAfterLastVisited(groups))
        while (!poll.isDone && rotation.isNotEmpty()) {
            val group = rotation.removeFirst()
            val batch = minOf(request.getBatchSizeOf(group.taskType), poll.freeCount)
            val taken = claimContext.claimFromGroup(group, batch)
            lastVisited = group
            if (taken.isEmpty()) {
                poll.emptyVisits++
            } else {
                poll.claimedTasks += taken
                rotation.addLast(group)
            }
        }
    }

    /**
     * What one poll has claimed, and how many of its visits claimed nothing; both end it.
     *
     * @param limit how many tasks the poll may claim at most.
     */
    private class PollState<ID : Any>(
        private val limit: Int,
    ) {
        val claimedTasks = ArrayList<ClaimedTask<ID>>(limit)
        var emptyVisits = 0
        val freeCount get() = limit - claimedTasks.size
        val isDone get() = claimedTasks.size >= limit || emptyVisits >= limit
    }

    /**
     * The groups in their given order, rotated so that the one after the
     * cursor comes first. When the cursor's group has run dry and is gone,
     * the rotation starts where it would have stood, so the next lane gets
     * its turn instead of the first.
     */
    private fun rotateAfterLastVisited(groups: List<ClaimGroup>): List<ClaimGroup> {
        val cursor = lastVisited ?: return groups
        val after = groups.indexOfFirst { GROUP_ORDER.compare(it, cursor) > 0 }
        if (after <= 0) return groups
        return groups.drop(after) + groups.take(after)
    }

    private companion object {
        /** The order of [ClaimContext.readDueGroups] within one tier: type, then lane with the singles last. */
        val GROUP_ORDER: Comparator<ClaimGroup> = compareBy<ClaimGroup> { it.taskType }.thenBy(nullsLast()) { it.lane }
    }
}
