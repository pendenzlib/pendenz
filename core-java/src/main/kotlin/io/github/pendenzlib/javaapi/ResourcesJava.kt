package io.github.pendenzlib.javaapi

import io.github.pendenzlib.resource.ResourceBlock
import io.github.pendenzlib.resource.ResourceLimit
import io.github.pendenzlib.resource.ResourceRate
import io.github.pendenzlib.resource.Resources
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant

/**
 * The operations on the resources of a queue for Java callers: [Resources] with blocking methods. Read from
 * [PendenzJava.resources].
 */
public class ResourcesJava internal constructor(
    private val resources: Resources,
) {
    /** Sets how many tasks of a resource, or of a `LIKE` pattern, may run at once. See [Resources.setLimit]. */
    public fun setLimit(
        name: String,
        maxRunning: Int,
    ): Unit = runBlocking { resources.setLimit(name, maxRunning) }

    /** Removes the limit for [name]. See [Resources.removeLimit]. */
    public fun removeLimit(name: String): Boolean = runBlocking { resources.removeLimit(name) }

    /** Every resource limit. See [Resources.limits]. */
    public fun limits(): List<ResourceLimit> = runBlocking { resources.limits() }

    /**
     * Sets how many tasks of a resource, or of a `LIKE` pattern, may be claimed within any window of length
     * [per]. See [Resources.setRate].
     */
    public fun setRate(
        name: String,
        maxStarts: Int,
        per: Duration,
    ): Unit = runBlocking { resources.setRate(name, maxStarts, per) }

    /** Removes the rate for [name]. See [Resources.removeRate]. */
    public fun removeRate(name: String): Boolean = runBlocking { resources.removeRate(name) }

    /** Every resource rate. See [Resources.rates]. */
    public fun rates(): List<ResourceRate> = runBlocking { resources.rates() }

    /** Blocks a resource, or a `LIKE` pattern, until [until]. See [Resources.block]. */
    public fun block(
        name: String,
        until: Instant,
        reason: String,
    ): Unit = runBlocking { resources.block(name, until, reason) }

    /** Lifts the block of [name]. See [Resources.unblock]. */
    public fun unblock(name: String): Boolean = runBlocking { resources.unblock(name) }

    /** Every resource block. See [Resources.blocks]. */
    public fun blocks(): List<ResourceBlock> = runBlocking { resources.blocks() }
}
