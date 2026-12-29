package io.github.pendenzlib.connection

import io.github.pendenzlib.RefusedWriteDetector
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.sql.Statement
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Applies a [TransactionTimeLimit] to a connection and its transaction (ADR 0084): the server ends what takes
 * longer, and the driver gives up a second later when no answer has come. A limit of the connection or the
 * session that is shorter stays.
 */
internal class ConnectionTimeLimiter {
    private val log = LoggerFactory.getLogger(ConnectionTimeLimiter::class.java)
    private val isMissingSupportLogged = AtomicBoolean()

    /**
     * Limits how long the driver waits for an answer on [connection]. Returns the value to put back with
     * [restoreNetworkTimeout], or null when nothing was changed. A driver without such a limit is named in
     * the log once; the limits of the server hold without it.
     */
    fun applyNetworkTimeout(
        connection: Connection,
        limit: TransactionTimeLimit,
    ): Int? =
        try {
            val previous = connection.networkTimeout
            val wantedTimeoutMillis = (resolveLimitMillis(limit) + NETWORK_MARGIN_MILLIS).toInt()
            if (previous in 1..wantedTimeoutMillis) {
                null
            } else {
                connection.setNetworkTimeout(CALLING_THREAD, wantedTimeoutMillis)
                previous
            }
        } catch (exception: SQLFeatureNotSupportedException) {
            if (isMissingSupportLogged.compareAndSet(false, true)) {
                log.warn(
                    "the JDBC driver has no network timeout: a worker waits without a limit on a connection " +
                        "that has gone silent, unless the driver is given a timeout of its own (ADR 0084)",
                    exception,
                )
            }
            null
        }

    /** Puts [previous] back. A connection the driver has closed refuses it and is not used again. */
    fun restoreNetworkTimeout(
        connection: Connection,
        previous: Int,
    ) {
        try {
            connection.setNetworkTimeout(CALLING_THREAD, previous)
        } catch (exception: SQLException) {
            log.debug("could not restore the network timeout", exception)
        }
    }

    /**
     * Starts the transaction of [connection] with [openingSql] and sets the limits of the server for it. One
     * round trip reads the values of the session and sets the limits; a second one follows only where a value of
     * the session is shorter, to put it back in effect.
     *
     * None of the statements is a query: one would fix the isolation level, and a provider that wraps the
     * library's may still set another one (ADR 0080).
     *
     * Returns the time of [System.nanoTime] before which no wait for a lock in the transaction can have reached
     * its limit, for [markLockWaitAtLimit].
     */
    fun startLimitedTransaction(
        connection: Connection,
        openingSql: String,
        limit: TransactionTimeLimit,
    ): Long {
        val millis = resolveLimitMillis(limit)
        val wantedConfig = TransactionTimeoutConfig(millis, millis, resolveLockTimeoutMillis(millis))
        return connection.createStatement().use { statement ->
            val shown = "SHOW statement_timeout; SHOW idle_in_transaction_session_timeout; SHOW lock_timeout"
            val own =
                readShowResults(
                    statement,
                    "$openingSql; $shown; ${wantedConfig.toSql()}",
                ).map(::parseTimeoutMillis)
            check(own.size == SHOWN_SETTING_COUNT) { "expected the values of three settings, got ${own.size}" }
            val statementMillis = minOf(own[0] ?: millis, millis)
            val lockMillis = resolveLockTimeoutMillis(statementMillis)
            val effective =
                TransactionTimeoutConfig(
                    statementMillis,
                    minOf(own[1] ?: millis, millis),
                    minOf(own[2] ?: lockMillis, lockMillis),
                )
            if (effective != wantedConfig) statement.execute(effective.toSql())
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effective.lockMillis)
        }
    }

    /**
     * Marks [failure] as a wait for a lock that reached its limit, if it is one of a lock not available and the
     * transaction has lasted until [lockWaitEndsAt]. An earlier one is an answer without a wait.
     */
    fun markLockWaitAtLimit(
        failure: Throwable,
        lockWaitEndsAt: Long,
    ) {
        if (System.nanoTime() - lockWaitEndsAt >= 0) RefusedWriteDetector.markLockWait(failure)
    }

    /** Runs the statements of [sql] and returns the single value of each that returned a row. */
    private fun readShowResults(
        statement: Statement,
        sql: String,
    ): List<String> =
        buildList {
            var hasRows = statement.execute(sql)
            while (hasRows || statement.updateCount != -1) {
                if (hasRows) statement.resultSet.use { rows -> if (rows.next()) add(rows.getString(1)) }
                hasRows = statement.moreResults
            }
        }

    /** A time as the server shows it, such as `500ms`, `20s` or `1min`; null for zero, which means no limit. */
    private fun parseTimeoutMillis(shown: String): Long? {
        val match = checkNotNull(SHOWN_TIME.matchEntire(shown)) { "the server shows a timeout as '$shown'" }
        val factor = MILLIS_PER_UNIT.getValue(match.groupValues[2])
        return (match.groupValues[1].toLong() * factor).takeIf { it > 0 }
    }

    /**
     * Half of [statementMillis]. The time of a wait for a lock counts from its begin, that of the statement from
     * the begin of the statement: so a wait ends with an SQL state of its own also when the statement has worked,
     * or waited for another lock, for up to the other half.
     */
    private fun resolveLockTimeoutMillis(statementMillis: Long): Long =
        (statementMillis / LOCK_WAIT_DIVISOR).coerceAtLeast(1)

    /**
     * The duration of [limit], from 1 ms to [LONGEST]: within what the settings of the server and of the driver
     * hold, an `integer` of milliseconds.
     */
    private fun resolveLimitMillis(limit: TransactionTimeLimit): Long =
        if (limit.duration.compareTo(LONGEST) >= 0) LONGEST.toMillis() else limit.duration.toMillis().coerceAtLeast(1)

    /**
     * The three limits of the server for one transaction, in milliseconds, each longer than zero: for the server,
     * zero would be no limit.
     *
     * @property statementMillis how long one statement may run, `statement_timeout`.
     * @property idleMillis how long the transaction may wait for its next statement,
     *   `idle_in_transaction_session_timeout`.
     * @property lockMillis how long a statement may wait for a lock, `lock_timeout`.
     */
    private data class TransactionTimeoutConfig(
        val statementMillis: Long,
        val idleMillis: Long,
        val lockMillis: Long,
    ) {
        fun toSql(): String =
            "SET LOCAL statement_timeout = $statementMillis; " +
                "SET LOCAL idle_in_transaction_session_timeout = $idleMillis; " +
                "SET LOCAL lock_timeout = $lockMillis"
    }

    private companion object {
        const val SHOWN_SETTING_COUNT = 3

        /** The part of the statement's limit that a wait for a lock may take: half. */
        const val LOCK_WAIT_DIVISOR = 2L
        val SHOWN_TIME = Regex("""(\d+)(ms|s|min|h|d)?""")
        val MILLIS_PER_UNIT =
            mapOf("" to 1L, "ms" to 1L, "s" to 1_000L, "min" to 60_000L, "h" to 3_600_000L, "d" to 86_400_000L)

        /** How much longer the driver waits than the server, whose answer names the cause. */
        const val NETWORK_MARGIN_MILLIS = 1000L

        val LONGEST: Duration = Duration.ofMillis(Int.MAX_VALUE - NETWORK_MARGIN_MILLIS)

        /** The driver needs a thread only to close a connection; the waiting one does it. */
        val CALLING_THREAD = Executor { it.run() }
    }
}
