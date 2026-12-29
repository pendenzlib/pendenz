package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.store.PauseStore

/**
 * The statements behind [PauseStore], with `?` placeholders in the order listed per statement.
 *
 * @property pause binds type, reason, pausedBy or null, pausedAt; inserts, or leaves an existing row of the type
 *   as it is and counts no row.
 * @property resume binds type; deletes its row.
 * @property readPauses binds nothing; returns the type, reason, pausedBy and pausedAt columns, by type.
 * @property readPausedTypes binds nothing; returns the type column of every row.
 */
public class PauseSql(
    public val pause: String,
    public val resume: String,
    public val readPauses: String,
    public val readPausedTypes: String,
)
