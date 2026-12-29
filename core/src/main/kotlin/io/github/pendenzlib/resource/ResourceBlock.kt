package io.github.pendenzlib.resource

import java.time.Instant

/**
 * A row of the resource block table (ADR 0035): no task of a resource
 * matching [name] is claimed before [blockedUntil].
 *
 * @property name an exact resource name or a `LIKE` pattern such as `partner-api:%`. In a block a handler reported,
 *   `%`, `_` and a backslash are escaped: `shop\_1` covers only the resource `shop_1` (ADR 0077). Blank when a handler
 *   reported a blank resource, its task's or one it named.
 * @property blockedUntil when the block ends; a time that has passed blocks nothing.
 * @property reason why, as the handler or the operator gave it.
 * @property blockedAt when the block was last set or extended.
 */
public class ResourceBlock(
    public val name: String,
    public val blockedUntil: Instant,
    public val reason: String,
    public val blockedAt: Instant,
) {
    override fun equals(other: Any?): Boolean =
        other is ResourceBlock && other.name == name && other.blockedUntil == blockedUntil &&
            other.reason == reason && other.blockedAt == blockedAt

    override fun hashCode(): Int = (name.hashCode() * 31 + blockedUntil.hashCode()) * 31 + reason.hashCode()

    override fun toString(): String = "ResourceBlock($name until $blockedUntil: $reason)"
}
