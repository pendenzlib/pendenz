package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.store.ResourceBlockStore

/**
 * The statements behind [ResourceBlockStore], with `?` placeholders in the
 * order listed per statement. Instants are bound as `OffsetDateTime` in UTC.
 *
 * @property block binds name, blockedUntil, reason, blockedAt; inserts, or changes the row of the name unless the
 *   stored blockedUntil is later than the new one.
 * @property unblock binds name.
 * @property readBlocks binds nothing; returns the name, blockedUntil, reason and blockedAt columns, by name.
 * @property readActiveBlocks binds now; returns the name column of the blocks that last beyond it.
 * @property deleteExpired binds now; deletes the blocks that ended at or before it.
 */
public class ResourceBlockSql(
    public val block: String,
    public val unblock: String,
    public val readBlocks: String,
    public val readActiveBlocks: String,
    public val deleteExpired: String,
)
