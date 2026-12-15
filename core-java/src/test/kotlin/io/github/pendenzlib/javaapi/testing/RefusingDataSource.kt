package io.github.pendenzlib.javaapi.testing

import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** A data source that gives no connection: every `getConnection` throws a [SQLException] with state 08001. */
class RefusingDataSource(
    private val delegate: DataSource,
) : DataSource by delegate {
    override fun getConnection(): Connection = throw SQLException("the connection attempt was refused", "08001")

    override fun getConnection(
        username: String?,
        password: String?,
    ): Connection = connection
}
