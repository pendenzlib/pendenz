package io.github.pendenzlib.testing

import java.sql.Connection
import javax.sql.DataSource

/**
 * Gives the same connection of [inner] for every call and keeps it open until this is closed, for a test that runs
 * thousands of transactions one after the other. Two transactions at a time would share it, so nothing concurrent.
 */
class SharedConnectionDataSource(
    private val inner: DataSource,
) : DataSource by inner,
    AutoCloseable {
    private val sharedConnection = inner.connection

    override fun getConnection(): Connection =
        object : Connection by sharedConnection {
            override fun close() = Unit
        }

    override fun close() = sharedConnection.close()
}
