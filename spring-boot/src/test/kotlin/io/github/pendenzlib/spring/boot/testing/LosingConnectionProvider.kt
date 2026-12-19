package io.github.pendenzlib.spring.boot.testing

import io.github.pendenzlib.connection.ConnectionProvider
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A connection provider that passes every call to [delegate] until [lose] is called. From then on a
 * transaction of the queue throws the [SQLException] of a lost connection before a statement reaches the
 * database, so a transaction of the caller that is open stays usable and can still commit.
 */
class LosingConnectionProvider(
    private val delegate: ConnectionProvider,
) : ConnectionProvider by delegate {
    private val lost = AtomicBoolean()

    fun lose() {
        lost.set(true)
    }

    override suspend fun <T> runInTransaction(block: (Connection) -> T): T {
        throwIfLost()
        return delegate.runInTransaction(block)
    }

    override suspend fun <T> runInReadTransaction(block: (Connection) -> T): T {
        throwIfLost()
        return delegate.runInReadTransaction(block)
    }

    private fun throwIfLost() {
        if (lost.get()) throw SQLException("the connection to the database was lost", "08006")
    }
}
