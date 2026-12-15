package io.github.pendenzlib.javaapi

import java.sql.SQLException

/**
 * A failure of the database, thrown by the blocking methods of the Java
 * facade in place of the checked [SQLException] they do not declare
 * (ADR 0066). The [cause] is that exception itself, with its own type,
 * vendor code and chain of next exceptions; the message is its message,
 * which can quote values of the row the statement was about.
 */
public class PendenzSqlException internal constructor(
    override val cause: SQLException,
) : RuntimeException(cause.message, cause) {
    /** The SQL state of the [cause], named as in JDBC; null when it has none. */
    @get:JvmName("getSQLState")
    public val sqlState: String?
        get() = cause.sqlState
}
