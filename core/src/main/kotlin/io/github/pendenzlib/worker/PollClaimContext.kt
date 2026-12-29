package io.github.pendenzlib.worker

import io.github.pendenzlib.claim.ClaimContext
import io.github.pendenzlib.resource.ResourceLimit
import io.github.pendenzlib.resource.ResourceRate
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.LikePatternUtils.createLikeRegex
import io.github.pendenzlib.store.LikePatternUtils.escapeTrailingBackslash
import io.github.pendenzlib.store.LikePatternUtils.findLiteralText
import io.github.pendenzlib.store.ResourceExclusion
import io.github.pendenzlib.store.StoreClaimRequest
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import java.time.Instant

/**
 * The [ClaimContext] of one poll: claims for the worker under its lock deadline
 * and, with resource limits or rates, skips full resources and counts what
 * it claims, so the next call of the same poll sees it (ADR 0029, ADR
 * 0040). With limits or rates, it claims one task per statement, because a
 * statement cannot respect a limit for the rows it takes itself. Resources
 * an active block names are left out whatever their limit (ADR 0035).
 *
 * @param taskStore runs the claim statements of the poll.
 * @param transaction the transaction of the poll; the claims are visible to others once it commits.
 * @param taskTypes the types that may be claimed: those of the worker that are not paused (ADR 0087).
 * @param workerId written to each claimed row as the owner of its lock.
 * @param now the time the poll read once; a task is due when its run time is not after it.
 * @param lockedUntil when the locks of the claimed tasks expire, unless a heartbeat extends them.
 * @param resourceState the limits, rates and blocks read for this poll, with what it has claimed so far.
 */
internal class PollClaimContext<ID : Any>(
    private val taskStore: TaskStore<ID>,
    private val transaction: StoreTransaction,
    private val taskTypes: Set<String>,
    private val workerId: String,
    private val now: Instant,
    private val lockedUntil: Instant,
    private val resourceState: PollResourceState,
) : ClaimContext<ID> {
    override fun readDueGroups(): List<ClaimGroup> =
        taskStore.readDueGroups(transaction, taskTypes, createClaimRequest())

    override fun claimFromGroup(
        group: ClaimGroup,
        limit: Int,
    ): List<ClaimedTask<ID>> =
        if (group.taskType in taskTypes) {
            claimCounted(limit) { n -> taskStore.claimFromGroup(transaction, group, n, createClaimRequest()) }
        } else {
            // A strategy may ask for a group it remembers from an earlier poll
            emptyList()
        }

    override fun claimOldest(limit: Int): List<ClaimedTask<ID>> =
        claimCounted(limit) { n -> taskStore.claim(transaction, taskTypes, n, createClaimRequest()) }

    private fun createClaimRequest() = StoreClaimRequest(workerId, now, lockedUntil, resourceState.createExclusion())

    private fun claimCounted(
        limit: Int,
        claim: (Int) -> List<ClaimedTask<ID>>,
    ): List<ClaimedTask<ID>> {
        if (limit <= 0) return emptyList()
        if (!resourceState.isCounting) return claim(limit)
        val claimedTasks = ArrayList<ClaimedTask<ID>>(limit)
        while (claimedTasks.size < limit) {
            val nextTasks = claim(1)
            if (nextTasks.isEmpty()) break
            nextTasks.forEach { task -> task.resource?.let(resourceState::addClaim) }
            claimedTasks += nextTasks
        }
        return claimedTasks
    }
}

/**
 * What one poll knows about resources: the limits with their running
 * tasks, when limits are enabled, the rates with their starts, when rates
 * are enabled, and the names of the active blocks (ADR 0029, ADR 0035,
 * ADR 0040).
 *
 * @param limitTracker counts running tasks against the limits; null when limits are not enabled.
 * @param blockedNames the names of the active blocks, exact ones and `LIKE` patterns; empty when blocks are not
 *   enabled.
 * @param rateTracker counts starts against the rates; null when rates are not enabled.
 */
internal class PollResourceState(
    private val limitTracker: ResourceLimitTracker?,
    blockedNames: List<String>,
    private val rateTracker: ResourceRateTracker? = null,
) {
    /** Whether claims are counted one by one, so that a limit or rate holds within the poll. */
    val isCounting: Boolean = limitTracker != null || rateTracker != null

    /** The resource values of the claimed tasks that count against a rate, one entry per start. */
    val resourcesPerStart: List<String>
        get() = rateTracker?.resourcesPerStart.orEmpty()

    /** Counts a claimed task of [resource] against its limit and its rate. */
    fun addClaim(resource: String) {
        limitTracker?.addClaim(resource)
        rateTracker?.addClaim(resource)
    }

    private val exactlyBlockedNames: Set<String>
    private val blockedPatterns: List<String>

    init {
        // A name a handler reported is escaped in its row; it is compared as the exact name it stands for (ADR 0077)
        val exactNames = blockedNames.associateWith { findLiteralText(it) }
        exactlyBlockedNames = exactNames.values.filterNotNull().toSet()
        blockedPatterns = exactNames.filterValues { it == null }.keys.map { escapeTrailingBackslash(it) }
    }

    fun createExclusion(): ResourceExclusion {
        val limits = limitTracker?.createExclusion() ?: ResourceExclusion.NONE
        val exhaustedResources = rateTracker?.getExhaustedResources().orEmpty()
        if (exactlyBlockedNames.isEmpty() && blockedPatterns.isEmpty() && exhaustedResources.isEmpty()) return limits
        return ResourceExclusion(
            limits.fullResources + exhaustedResources + exactlyBlockedNames,
            limits.pausedPatterns,
            limits.otherPatterns,
            blockedPatterns,
        )
    }
}

/**
 * Running tasks per resource against the limit rows, read once per poll
 * under the claim lock; the longest matching pattern wins (ADR 0017).
 *
 * @param running how many tasks hold a slot per resource value, the running ones and the cancelled ones whose lock is
 *   still held, read under the claim lock; a value without one is absent.
 * @param limits every row of the limit table.
 */
internal class ResourceLimitTracker(
    running: Map<String, Int>,
    limits: List<ResourceLimit>,
) {
    // As the statements of the claim need them: PostgreSQL refuses a pattern that ends in a single backslash
    private val limits = limits.map { ResourceLimit(escapeTrailingBackslash(it.name), it.maxRunning) }
    private val running = running.toMutableMap()
    private val patterns = this.limits.associate { it.name to createLikeRegex(it.name) }
    private val fullResources = running.keys.filterTo(HashSet()) { isAtLimit(it) }

    fun addClaim(resource: String) {
        running.merge(resource, 1, Int::plus)
        if (isAtLimit(resource)) fullResources += resource
    }

    fun createExclusion(): ResourceExclusion {
        val (paused, other) = limits.partition { it.maxRunning == 0 }
        return ResourceExclusion(fullResources.toSet(), paused.map { it.name }, other.map { it.name })
    }

    private fun isAtLimit(resource: String): Boolean {
        val limit = limits.filter { patterns.getValue(it.name).matches(resource) }.maxByOrNull { it.name.length }
        return limit != null && (running[resource] ?: 0) >= limit.maxRunning
    }
}

/**
 * Starts per resource value inside the window of their rate, read once
 * per poll under the claim lock, and the starts this poll adds; the
 * longest matching name wins, ties by name, as for limits (ADR 0040).
 *
 * @param startCounts how many tasks started inside the window per resource value; a value without a start is absent.
 * @param rates every row of the rate table, in the order of the names.
 */
internal class ResourceRateTracker(
    startCounts: Map<String, Int>,
    rates: List<ResourceRate>,
) {
    // Read as the store counts them, a single backslash at the end doubled
    private val rates = rates.map { ResourceRate(escapeTrailingBackslash(it.name), it.maxStarts, it.period) }
    private val startCountByResource = startCounts.toMutableMap()
    private val patterns = this.rates.associate { it.name to createLikeRegex(it.name) }
    private val exhaustedResources = startCountByResource.keys.filterTo(HashSet()) { isExhausted(it) }
    private val addedStarts = ArrayList<String>()

    /** The values of the starts this poll made, one entry per start, for the start table. */
    val resourcesPerStart: List<String>
        get() = addedStarts

    fun addClaim(resource: String) {
        if (findRate(resource) == null) return
        addedStarts += resource
        startCountByResource.merge(resource, 1, Int::plus)
        if (isExhausted(resource)) exhaustedResources += resource
    }

    /** The resource values that used their rate. */
    fun getExhaustedResources(): Set<String> = exhaustedResources.toSet()

    private fun isExhausted(resource: String): Boolean {
        val rate = findRate(resource) ?: return false
        return (startCountByResource[resource] ?: 0) >= rate.maxStarts
    }

    private fun findRate(resource: String): ResourceRate? =
        rates.filter { patterns.getValue(it.name).matches(resource) }.maxByOrNull { it.name.length }
}
