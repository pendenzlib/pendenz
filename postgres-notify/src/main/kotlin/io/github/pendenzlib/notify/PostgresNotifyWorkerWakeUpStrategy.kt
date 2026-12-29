package io.github.pendenzlib.notify

import io.github.pendenzlib.WorkerWakeUpStrategy
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.TaskTable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.postgresql.PGConnection
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/**
 * A [WorkerWakeUpStrategy] that listens for the trigger of
 * `PostgresDdlGenerator.createNotifyTrigger` and wakes workers the moment a task of a
 * type they handle becomes pending. See ADR 0014.
 *
 * One dedicated connection is held open on a thread of its own, with
 * `LISTEN` on the channel. Every `livenessInterval` without traffic the
 * thread asks the server whether the connection still answers, because a
 * connection cut off without a reset, by a failover or a NAT timeout,
 * would otherwise wait for notifications forever. When the connection
 * drops or stops answering, the thread reconnects with backoff; until
 * then [await] simply waits for its timeout, which is polling. After a
 * reconnect every waiter is woken once, so workers poll for what was
 * announced meanwhile. Give it a plain driver data source, not a pool
 * that evicts idle connections.
 *
 * Several workers may share one instance. A notification that arrives
 * between a worker's poll and its next [await] is not remembered; the
 * worker catches that task at its next poll interval.
 *
 * @param dataSource opens the one connection that listens, and a new one after a loss.
 * @property channel the channel the trigger of the task table announces on.
 * @param livenessInterval how long the connection may be silent before the server is asked whether it still answers.
 */
public class PostgresNotifyWorkerWakeUpStrategy private constructor(
    private val dataSource: DataSource,
    public val channel: String,
    private val livenessInterval: Duration,
) : WorkerWakeUpStrategy,
    AutoCloseable {
    private val log = LoggerFactory.getLogger(PostgresNotifyWorkerWakeUpStrategy::class.java)
    private val waiters = ConcurrentHashMap.newKeySet<WaitingWorker>()
    private val running = AtomicBoolean(true)

    /** Swapped atomically, so close() and a connect() in flight cannot both miss a connection. */
    private val connection = AtomicReference<Connection?>(null)
    private val thread = Thread(::listenUntilStopped, "pendenz-notify-$channel").apply { isDaemon = true }

    /**
     * @property taskTypes the names of the types the worker handles; an announcement of any other leaves it waiting,
     *   and one that names no type wakes it.
     * @property woken completed by the listening thread when a task of one of the types, or one without a type, is
     *   announced, and after a reconnect.
     */
    private class WaitingWorker(
        val taskTypes: Set<String>,
        val woken: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    override suspend fun await(
        taskTypes: Set<String>,
        atMost: Duration,
    ) {
        val waiter = WaitingWorker(taskTypes)
        waiters += waiter
        try {
            withTimeoutOrNull(atMost.toMillis()) { waiter.woken.await() }
        } finally {
            waiters -= waiter
        }
    }

    /** Stops listening and closes the connection. Workers fall back to polling. */
    override fun close() {
        running.set(false)
        closeConnection()
        thread.interrupt()
    }

    // The listening thread must survive every database failure and reconnect.
    @Suppress("TooGenericExceptionCaught")
    private fun listenUntilStopped() {
        var backoff = INITIAL_BACKOFF
        var reconnecting = false
        while (running.get()) {
            try {
                val pgConnection = connect() ?: return
                // What was announced while no connection listened is lost; one poll of every worker finds it
                if (reconnecting) wakeWaitingWorkers(null)
                reconnecting = true
                backoff = INITIAL_BACKOFF
                receiveUntilStopped(pgConnection)
            } catch (e: Exception) {
                if (!running.get()) return
                log.warn("listener on {} lost its connection, retrying in {}: {}", channel, backoff, e.toString())
                closeConnection()
                if (!sleepUnlessInterrupted(backoff)) return
                backoff = minOf(backoff.multipliedBy(2), MAX_BACKOFF)
            }
        }
    }

    private fun receiveUntilStopped(pgConnection: PGConnection) {
        var lastSign = System.nanoTime()
        while (running.get()) {
            val notifications = pgConnection.getNotifications(RECEIVE_TIMEOUT_MILLIS)
            if (!notifications.isNullOrEmpty()) {
                notifications.forEach { wakeWaitingWorkers(it.parameter) }
                lastSign = System.nanoTime()
            } else if (System.nanoTime() - lastSign >= livenessInterval.toNanos()) {
                checkConnection()
                lastSign = System.nanoTime()
            }
        }
    }

    /** Reading notifications never writes to the socket, so only a round trip shows a connection that went dead. */
    private fun checkConnection() {
        val current = connection.get() ?: return
        if (running.get() && !current.isValid(LIVENESS_TIMEOUT_SECONDS)) {
            throw SQLException("connection did not answer within $LIVENESS_TIMEOUT_SECONDS s")
        }
    }

    /** Opens the connection and listens; null when [close] came while the connection was being opened. */
    private fun connect(): PGConnection? {
        val current = dataSource.connection
        connection.set(current)
        if (!running.get()) {
            // close() may have swapped the field before this connection was in it; closing twice is harmless
            runCatching { current.close() }
            return null
        }
        // LISTEN takes effect at commit; a data source that hands out connections mid-transaction would never commit
        current.autoCommit = true
        current.createStatement().use { it.execute("LISTEN \"$channel\"") }
        log.info("listening on {}", channel)
        return current.unwrap(PGConnection::class.java)
    }

    /** Wakes every waiter that handles the announced type; an empty payload wakes everyone. */
    private fun wakeWaitingWorkers(taskType: String?) {
        waiters.forEach { waiter ->
            if (taskType.isNullOrEmpty() || taskType in waiter.taskTypes) waiter.woken.complete(Unit)
        }
    }

    private fun closeConnection() {
        runCatching { connection.getAndSet(null)?.close() }
    }

    private fun sleepUnlessInterrupted(duration: Duration): Boolean =
        try {
            Thread.sleep(duration.toMillis())
            true
        } catch (_: InterruptedException) {
            false
        }

    public companion object {
        private const val RECEIVE_TIMEOUT_MILLIS = 1_000
        private const val LIVENESS_TIMEOUT_SECONDS = 5
        private const val MAX_CHANNEL_BYTES = 63
        private val INITIAL_BACKOFF: Duration = Duration.ofSeconds(1)
        private val MAX_BACKOFF: Duration = Duration.ofSeconds(30)

        /** How long the connection may stay silent before the listener checks that it still answers. */
        @JvmField
        public val DEFAULT_LIVENESS_INTERVAL: Duration = Duration.ofSeconds(30)

        /**
         * Starts listening on [channel] and returns the running instance.
         *
         * @param dataSource opens the one connection that listens; a plain driver data source, not a pool that evicts
         *   idle connections.
         * @param livenessInterval how long the connection may be silent before the server is asked whether it still
         *   answers; longer than zero, 30 seconds by default.
         */
        @JvmStatic
        @JvmOverloads
        public fun start(
            dataSource: DataSource,
            channel: String,
            livenessInterval: Duration = DEFAULT_LIVENESS_INTERVAL,
        ): PostgresNotifyWorkerWakeUpStrategy {
            require(livenessInterval > Duration.ZERO) { "livenessInterval must be positive" }
            // Checked here, where the caller sees it; on the listening thread it would look like a lost connection
            require(channel.isNotBlank()) { "channel must not be blank" }
            require(!channel.contains('"')) { "channel must not contain a double quote: $channel" }
            require(channel.toByteArray(Charsets.UTF_8).size <= MAX_CHANNEL_BYTES) {
                "channel is longer than PostgreSQL's $MAX_CHANNEL_BYTES bytes and would be cut: $channel"
            }
            return PostgresNotifyWorkerWakeUpStrategy(dataSource, channel, livenessInterval).also { it.thread.start() }
        }

        /**
         * Starts listening on the channel the trigger of [taskTable] announces on.
         *
         * @param dataSource opens the one connection that listens; a plain driver data source, not a pool that evicts
         *   idle connections.
         * @param livenessInterval how long the connection may be silent before the server is asked whether it still
         *   answers; longer than zero, 30 seconds by default.
         */
        @JvmStatic
        @JvmOverloads
        public fun start(
            dataSource: DataSource,
            taskTable: TaskTable<*>,
            livenessInterval: Duration = DEFAULT_LIVENESS_INTERVAL,
        ): PostgresNotifyWorkerWakeUpStrategy =
            start(dataSource, PostgresDdlGenerator.resolveNotifyChannel(taskTable), livenessInterval)
    }
}
