package io.github.pendenzlib.resource

import io.github.pendenzlib.store.LikePatternUtils.createExactLikePattern
import io.github.pendenzlib.store.ResourceBlockStore
import io.github.pendenzlib.store.ResourceLimitStore
import io.github.pendenzlib.store.ResourceRateStore
import io.github.pendenzlib.store.TaskStore
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * The operations on the resources of a queue: limits, rates and blocks (ADR 0017, ADR 0035, ADR 0040). Read
 * from [io.github.pendenzlib.Pendenz.resources]; an operation whose table is not enabled on the builder throws
 * an [IllegalStateException] when it is called (ADR 0063).
 *
 * @param taskStore the store with the tables of limits, rates and blocks, of which each may be missing.
 * @param clock stamps the blocks that are set.
 * @param onBlocked called with a block once it has committed; tells the listener of the queue.
 */
public class ResourceService internal constructor(
    private val taskStore: TaskStore<*>,
    private val clock: Clock,
    private val onBlocked: (name: String, blockedUntil: Instant, reason: String) -> Unit,
) {
    private val limitStore: ResourceLimitStore
        get() =
            checkNotNull(
                taskStore.resourceLimits,
            ) { "resource limits are not enabled; call enableResourceLimits() on the builder" }

    private val rateStore: ResourceRateStore
        get() =
            checkNotNull(
                taskStore.resourceRates,
            ) { "resource rates are not enabled; call enableResourceRates() on the builder" }

    private val blockStore: ResourceBlockStore
        get() =
            checkNotNull(
                taskStore.resourceBlocks,
            ) { "resource blocks are not enabled; call enableResourceBlocks() on the builder" }

    /**
     * Sets how many tasks of [name], an exact resource or a `LIKE` pattern, may run at once. A limit of 0
     * stops the resource: its tasks stay PENDING and running ones finish, until the limit is raised or
     * removed. Of several rows that match a resource the longest name wins, so a longer row with a limit
     * above 0 keeps its resources running beside a pattern at 0. Of names of equal length a limit of 0 wins,
     * then the first by name. See ADR 0017.
     *
     * @param maxRunning how many tasks of one resource may run at the same time; not negative.
     */
    public suspend fun setLimit(
        name: String,
        maxRunning: Int,
    ): Unit = taskStore.runInTransaction { limitStore.setLimit(it, ResourceLimit(name, maxRunning)) }

    /** Removes the limit for [name]; returns whether there was one. */
    public suspend fun removeLimit(name: String): Boolean =
        taskStore.runInTransaction { limitStore.removeLimit(it, name) }

    /** Every resource limit, by name. */
    public suspend fun readLimits(): List<ResourceLimit> = taskStore.runInReadTransaction { limitStore.readLimits(it) }

    /**
     * Sets how many tasks of [name], an exact resource or a `LIKE` pattern, may be claimed within any window of
     * length [period]. See ADR 0040.
     *
     * @param maxStarts how many tasks of one resource may be claimed within one window; at least 1.
     */
    public suspend fun setRate(
        name: String,
        maxStarts: Int,
        period: Duration,
    ) {
        val rate = ResourceRate(name, maxStarts, period)
        taskStore.runInTransaction { rateStore.setRate(it, rate) }
    }

    /** Removes the rate for [name]; returns whether there was one. */
    public suspend fun removeRate(name: String): Boolean = taskStore.runInTransaction { rateStore.removeRate(it, name) }

    /** Every resource rate, by name. */
    public suspend fun readRates(): List<ResourceRate> = taskStore.runInReadTransaction { rateStore.readRates(it) }

    /**
     * Blocks [name], an exact resource or a `LIKE` pattern, until [blockedUntil]:
     * no task of a matching resource is claimed before then, and running
     * ones go on. A block of the name that lasts longer stays. A time that
     * is not ahead blocks nothing and is not refused, because the clocks
     * of the caller and of the queue may differ (ADR 0058); the next
     * maintenance sweep deletes the row. The listener hears of the block
     * once it has committed (ADR 0032). See ADR 0035.
     *
     * [name] is written as given. In a name that comes from data and is meant exactly, the caller escapes
     * `%`, `_` and the backslash with a backslash.
     *
     * @param reason why, for whoever reads the table and for the listener.
     */
    public suspend fun block(
        name: String,
        blockedUntil: Instant,
        reason: String,
    ) {
        require(name.isNotBlank()) { "resource name must not be blank" }
        taskStore.runInTransaction { blockStore.block(it, name, blockedUntil, reason, clock.instant()) }
        taskStore.runAfterCommit { onBlocked(name, blockedUntil, reason) }
    }

    /**
     * Lifts the block of [name]; its tasks are claimed again from the next poll on. Returns whether there was
     * one. [name] is the name of the row, as [readBlocks] returns it, or the resource a handler reported:
     * `shop_1` also lifts the block of the row `shop\_1` (ADR 0077). The task whose handler reported the block
     * is freed with the others when it reported its own resource (ADR 0078); one that reported another resource
     * stays `SCHEDULED` until the time the handler gave. A task whose handler reports the resource on every run
     * blocks it again.
     *
     * A name with `%`, `_` or a backslash takes two transactions, one per row. When the second one fails, the
     * first row is gone and the call throws; it can be repeated. In a transaction of the caller that the
     * connection provider joins, both rows stay locked until its end, and a maintenance sweep that deletes the
     * same two expired rows at that moment can end in a deadlock, which PostgreSQL resolves by failing one side.
     */
    public suspend fun unblock(name: String): Boolean {
        val reportedName = createExactLikePattern(name)
        val isLifted = taskStore.runInTransaction { blockStore.unblock(it, name) }
        if (reportedName == name) return isLifted
        // Not in one transaction: the sweep locks the same two rows, possibly in the other order
        val liftedReported = taskStore.runInTransaction { blockStore.unblock(it, reportedName) }
        return isLifted || liftedReported
    }

    /** Every resource block, by name, including expired ones the maintenance sweep has not deleted yet. */
    public suspend fun readBlocks(): List<ResourceBlock> = taskStore.runInReadTransaction { blockStore.readBlocks(it) }
}
