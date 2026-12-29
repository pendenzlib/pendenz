package io.github.pendenzlib.javaapi

import io.github.pendenzlib.javaapi.BlockingCallUtils.runBlockingUnchecked
import io.github.pendenzlib.resource.ResourceBlock
import io.github.pendenzlib.resource.ResourceLimit
import io.github.pendenzlib.resource.ResourceRate
import io.github.pendenzlib.resource.ResourceService
import java.time.Duration
import java.time.Instant

/**
 * The operations on the resources of a queue for Java callers: [ResourceService] with blocking methods. Read from
 * [PendenzJava.resources].
 *
 * @param resources the operations of the core, which every method calls.
 */
public class ResourcesJava internal constructor(
    private val resources: ResourceService,
) {
    /** Sets how many tasks of a resource, or of a `LIKE` pattern, may run at once. See [ResourceService.setLimit]. */
    public fun setLimit(
        name: String,
        maxRunning: Int,
    ): Unit = runBlockingUnchecked { resources.setLimit(name, maxRunning) }

    /** Removes the limit for [name]. See [ResourceService.removeLimit]. */
    public fun removeLimit(name: String): Boolean = runBlockingUnchecked { resources.removeLimit(name) }

    /** Every resource limit. See [ResourceService.readLimits]. */
    public fun readLimits(): List<ResourceLimit> = runBlockingUnchecked { resources.readLimits() }

    /**
     * Sets how many tasks of a resource, or of a `LIKE` pattern, may be claimed within any window of length
     * [period]. See [ResourceService.setRate].
     */
    public fun setRate(
        name: String,
        maxStarts: Int,
        period: Duration,
    ): Unit = runBlockingUnchecked { resources.setRate(name, maxStarts, period) }

    /** Removes the rate for [name]. See [ResourceService.removeRate]. */
    public fun removeRate(name: String): Boolean = runBlockingUnchecked { resources.removeRate(name) }

    /** Every resource rate. See [ResourceService.readRates]. */
    public fun readRates(): List<ResourceRate> = runBlockingUnchecked { resources.readRates() }

    /** Blocks a resource, or a `LIKE` pattern, until [blockedUntil]. See [ResourceService.block]. */
    public fun block(
        name: String,
        blockedUntil: Instant,
        reason: String,
    ): Unit = runBlockingUnchecked { resources.block(name, blockedUntil, reason) }

    /** Lifts the block of [name]. See [ResourceService.unblock]. */
    public fun unblock(name: String): Boolean = runBlockingUnchecked { resources.unblock(name) }

    /** Every resource block. See [ResourceService.readBlocks]. */
    public fun readBlocks(): List<ResourceBlock> = runBlockingUnchecked { resources.readBlocks() }
}
