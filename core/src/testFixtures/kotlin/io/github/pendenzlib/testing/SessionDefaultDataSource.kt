package io.github.pendenzlib.testing

import java.sql.Connection
import javax.sql.DataSource

/**
 * Connections of [inner] whose sessions default to the isolation level
 * [level], a constant of [Connection], as a pool or a database can be
 * configured.
 */
class SessionDefaultDataSource(
    private val inner: DataSource,
    private val level: Int,
) : DataSource by inner {
    override fun getConnection(): Connection = inner.connection.also { it.transactionIsolation = level }
}
