package io.github.pendenzlib.examples.catalog

import java.sql.PreparedStatement
import java.sql.ResultSet
import javax.sql.DataSource

/** The one form in which the example reads with plain JDBC. */
internal object JdbcUtils {
    /** Runs [sql] on a connection of its own, binds it with [bind] and hands the result set to [read]. */
    fun <T> DataSource.runQuery(
        sql: String,
        bind: (PreparedStatement) -> Unit = {},
        read: (ResultSet) -> T,
    ): T =
        connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                bind(statement)
                statement.executeQuery().use(read)
            }
        }
}
