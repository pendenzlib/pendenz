package io.github.pendenzlib.worker

import io.github.pendenzlib.ExponentialBackoffRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.RetryPolicy
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.connection.DataSourceConnectionProvider
import io.github.pendenzlib.listener.TaskInterceptor
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.jdbc.JdbcTaskStore
import io.github.pendenzlib.store.jdbc.jdbc
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.awaitStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** A payload the claim left out because of its size, which the worker reads before it runs the task (ADR 0085). */
class LeftOutPayloadEndToEndTest {
    @Serializable
    data class Letter(
        val body: String,
    )

    /** Hands every call on and runs [beforeRead], which gets the number of the read, before each read of a payload. */
    private class ReadObservingTaskStore(
        private val inner: TaskStore<Long>,
        private val beforeRead: (transaction: StoreTransaction, read: Int) -> Unit,
    ) : TaskStore<Long> by inner {
        val readCount = AtomicInteger()

        override fun readPayload(
            transaction: StoreTransaction,
            id: Long,
            expectedVersion: Long,
        ): Map<String, Any?>? {
            beforeRead(transaction, readCount.incrementAndGet())
            return inner.readPayload(transaction, id, expectedVersion)
        }
    }

    /**
     * Runs a transaction on the calling thread, without switching the dispatcher, and [afterRead] once a
     * transaction that called [markPayloadRead] is committed, with the coroutine that asked for it. The mark
     * belongs to the thread, so that the poll beside the read does not take it.
     */
    private class CallingThreadConnectionProvider(
        private val afterRead: (reader: Job) -> Unit,
    ) : ConnectionProvider {
        private val isPayloadRead = ThreadLocal.withInitial { false }

        fun markPayloadRead() = isPayloadRead.set(true)

        override suspend fun <T> runInTransaction(block: (Connection) -> T): T {
            val result =
                db.dataSource.connection.use { connection ->
                    connection.autoCommit = false
                    block(connection).also { connection.commit() }
                }
            if (isPayloadRead.get()) {
                isPayloadRead.remove()
                afterRead(currentCoroutineContext().job)
            }
            return result
        }
    }

    private val large = Letter("x".repeat(200_000))
    private val small = Letter("Dear Ada")
    private val policyCalls = AtomicInteger()
    private val oneRetryInAnHour = ExponentialBackoffRetryPolicy(initialDelay = Duration.ofHours(1), jitter = 0.0)
    private val countedPolicy =
        RetryPolicy { failure ->
            policyCalls.incrementAndGet()
            oneRetryInAnHour.calculateNextAttemptTime(failure)
        }
    private val sendLetterType = TaskType.withJsonPayload<Letter>("send-letter", retryPolicy = countedPolicy)
    private val handled = CopyOnWriteArrayList<Letter>()
    private lateinit var table: TaskTable<Long>
    private val options =
        WorkerOptions(pollInterval = Duration.ofMillis(20), heartbeatInterval = Duration.ofMillis(100))

    @BeforeEach
    fun createTable() {
        table = db.createTable("letter", sendLetterType)
    }

    private fun observe(
        connections: ConnectionProvider = DataSourceConnectionProvider(db.dataSource),
        beforeRead: (transaction: StoreTransaction, read: Int) -> Unit = { _, _ -> },
    ) = ReadObservingTaskStore(
        JdbcTaskStore(table, connections, listOf(PayloadColumn("payload", SqlType.JSONB))),
        beforeRead,
    )

    private fun queue(
        store: TaskStore<Long>,
        configure: Pendenz.Builder<Long>.() -> Unit = {},
    ): Pendenz<Long> =
        Pendenz.create {
            store(store).register(sendLetterType) { _, letter -> handled += letter }
            configure()
        }

    private fun readLockedUntil(): String? = db.string("""SELECT locked_until FROM "${table.name}"""")

    @Nested
    inner class Read {
        @Test
        fun `worker - large payload - the handler gets it as it was enqueued`() =
            runBlocking<Unit> {
                // Arrange
                val store = observe()
                val pendenz = queue(store)
                val worker = pendenz.startWorker(CoroutineScope(SupervisorJob() + Dispatchers.Default), options)

                // Act
                val id = pendenz.enqueue(sendLetterType, large)

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                worker.cancelAndJoin()
                assertThat(handled).containsExactly(large)
                assertThat(store.readCount).hasValue(1)
            }

        @Test
        fun `runPending - a large and a small payload - both run, only the large one is read apart`() =
            runBlocking<Unit> {
                // Arrange
                val store = observe()
                val pendenz = queue(store)
                pendenz.enqueue(sendLetterType, large)
                pendenz.enqueue(sendLetterType, small)

                pendenz.runPending(options)

                // Assert
                assertThat(handled).containsExactly(large, small)
                assertThat(store.readCount).hasValue(1)
            }

        @Test
        fun `read - read transactions go to a database without the claim - SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val primary = DataSourceConnectionProvider(db.dataSource)
                val laggingReplica =
                    object : ConnectionProvider by primary {
                        override suspend fun <T> runInReadTransaction(block: (Connection) -> T): T =
                            primary.runInTransaction { connection ->
                                connection.createStatement().use {
                                    it.execute(
                                        """CREATE TEMP TABLE "${table.name}" (LIKE "${table.name}") ON COMMIT DROP""",
                                    )
                                }
                                block(connection)
                            }
                    }
                val store = observe(laggingReplica)
                val pendenz = queue(store)
                pendenz.enqueue(sendLetterType, large)

                pendenz.runPending(options)

                // Assert
                assertThat(readRow()).isEqualTo("SUCCEEDED 1")
                assertThat(store.readCount).hasValue(1)
            }

        @Test
        fun `read - longer than the execution timeout - SUCCEEDED, the deadline counts from the end of the read`() =
            runBlocking<Unit> {
                // Arrange
                val timeout = Duration.ofSeconds(1)
                val readEndedAt = AtomicReference<Instant>()
                val deadline = AtomicReference<Instant>()
                val store =
                    observe { transaction, _ ->
                        transaction.jdbc.createStatement().use { it.execute("SELECT pg_sleep(1.2)") }
                        readEndedAt.set(Instant.now())
                    }
                val pendenz =
                    Pendenz.create {
                        store(store).register(sendLetterType) { context, _ -> deadline.set(context.deadline) }
                    }
                pendenz.enqueue(sendLetterType, large)

                pendenz.runPending(options.toBuilder().executionTimeout(timeout).build())

                // Assert
                assertThat(readRow()).isEqualTo("SUCCEEDED 1")
                assertThat(deadline.get()).isAfterOrEqualTo(readEndedAt.get().plus(timeout))
            }

        @Test
        fun `read - lasts beyond a heartbeat - the lock is renewed before the handler runs`() =
            runBlocking<Unit> {
                // Arrange
                val store =
                    observe { _, _ ->
                        val claimedUntil = readLockedUntil()
                        await atMost Duration.ofSeconds(10) untilAsserted {
                            assertThat(readLockedUntil()).isNotEqualTo(claimedUntil)
                        }
                    }
                val pendenz = queue(store)
                pendenz.enqueue(sendLetterType, large)

                pendenz.runPending(options)

                // Assert
                assertThat(readRow()).isEqualTo("SUCCEEDED 1")
                assertThat(store.readCount).hasValue(1)
            }

        @Test
        fun `interceptor - payload read apart - begins after the read`() =
            runBlocking<Unit> {
                // Arrange
                val steps = CopyOnWriteArrayList<String>()
                val interceptor =
                    TaskInterceptor<Long> { _, proceed ->
                        steps += "interceptor"
                        proceed()
                    }
                val pendenz = queue(observe { _, _ -> steps += "read" }) { interceptor(interceptor) }
                pendenz.enqueue(sendLetterType, large)

                pendenz.runPending(options)

                assertThat(steps).containsExactly("read", "interceptor")
            }
    }

    @Nested
    inner class Failures {
        @ParameterizedTest(name = "wrapped by the driver: {0}")
        @ValueSource(booleans = [false, true])
        fun `read - payload does not fit into the memory - failed attempt after one read, the next task runs`(
            isWrapped: Boolean,
        ) = runBlocking<Unit> {
            // Arrange
            val error = OutOfMemoryError("Java heap space")
            val store = observe { _, _ -> throw if (isWrapped) SQLException("Ran out of memory", error) else error }
            val pendenz = queue(store)
            val largeId = pendenz.enqueue(sendLetterType, large)
            val smallId = pendenz.enqueue(sendLetterType, small)

            // Act
            pendenz.runPending(options)

            // Assert
            val failed = pendenz.find(largeId)!!
            assertThat(failed.status).isEqualTo(TaskStatus.SCHEDULED)
            assertThat(failed.attempts).isEqualTo(1)
            assertThat(failed.lastError).containsIgnoringCase("memory")
            assertThat(store.readCount).hasValue(1)
            assertThat(pendenz.find(smallId)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
        }

        @Test
        fun `read - pool gives no connection once - SUCCEEDED in the first attempt`() =
            runBlocking<Unit> {
                // Arrange
                val store = observe { _, read -> if (read == 1) throw noConnection() }
                val pendenz = queue(store)
                pendenz.enqueue(sendLetterType, large)

                pendenz.runPending(options)

                // Assert
                assertThat(readRow()).isEqualTo("SUCCEEDED 1")
                assertThat(store.readCount).hasValue(2)
            }

        @Test
        fun `read - cancelled once by the provider while the worker runs - SUCCEEDED in the first attempt`() =
            runBlocking<Unit> {
                // Arrange
                val store = observe { _, read -> if (read == 1) throw CancellationException("pool restarted") }
                val pendenz = queue(store)
                pendenz.enqueue(sendLetterType, large)

                pendenz.runPending(options)

                // Assert
                assertThat(readRow()).isEqualTo("SUCCEEDED 1")
                assertThat(store.readCount).hasValue(2)
            }

        @Test
        fun `read - fails for longer than half the lock timeout - one failed attempt, the handler does not run`() =
            runBlocking<Unit> {
                // Arrange
                val store = observe { _, _ -> throw noConnection() }
                val pendenz = queue(store)
                pendenz.enqueue(sendLetterType, large)

                pendenz.runPending(options.toBuilder().lockTimeout(Duration.ofSeconds(1)).build())

                // Assert
                assertThat(readRow()).isEqualTo("SCHEDULED 1")
                assertThat(store.readCount.get()).isGreaterThan(1)
                assertThat(handled).isEmpty()
            }

        @Test
        fun `read - table locked beyond the lock timeout - SUCCEEDED in the first attempt after its release`() =
            runBlocking<Unit> {
                // Arrange
                val lockTimeout = Duration.ofSeconds(1)
                val lockedAt = AtomicReference<Instant>()
                db.dataSource.connection.use { holder ->
                    holder.autoCommit = false
                    val store =
                        observe { _, read ->
                            if (read == 1) {
                                holder.createStatement().use {
                                    it.execute("""LOCK TABLE "${table.name}" IN ACCESS EXCLUSIVE MODE""")
                                }
                                lockedAt.set(Instant.now())
                            } else if (lockedAt.get().plus(lockTimeout).isBefore(Instant.now())) {
                                holder.rollback()
                            }
                        }
                    val pendenz = queue(store)
                    pendenz.enqueue(sendLetterType, large)

                    // Act
                    pendenz.runPending(
                        options
                            .toBuilder()
                            .lockTimeout(lockTimeout)
                            .transactionTimeout(Duration.ofMillis(100))
                            .build(),
                    )
                }

                // Assert
                assertThat(readRow()).isEqualTo("SUCCEEDED 1")
                assertThat(lockedAt.get()).isNotNull()
            }

        @Test
        fun `read - task cancelled since the claim - CANCELLED without a lock, neither handler nor policy is called`() =
            runBlocking<Unit> {
                // Arrange
                val dropped = CopyOnWriteArrayList<Long>()
                val operator = queue(observe())
                val id = operator.enqueue(sendLetterType, large)
                val store = observe { _, _ -> runBlocking { operator.cancel(id) } }
                val droppedListener =
                    object : TaskListener<Long> {
                        override fun onOutcomeDropped(task: TaskContext<Long>) {
                            dropped += task.id
                        }
                    }

                // Act
                queue(store) { listener(droppedListener) }.runPending(options)

                // Assert
                assertThat(readRow()).isEqualTo("CANCELLED 1")
                assertThat(readLockedUntil()).isNull()
                assertThat(dropped).containsExactly(id)
                assertThat(handled).isEmpty()
                assertThat(policyCalls).hasValue(0)
            }

        @Test
        fun `read - task cancelled at its end, provider on the calling thread - CANCELLED, the handler does not run`() =
            runBlocking<Unit> {
                // Arrange
                val operator = queue(observe())
                val id = operator.enqueue(sendLetterType, large)
                val connections =
                    CallingThreadConnectionProvider { reader ->
                        runBlocking { operator.cancel(id) }
                        awaitCancellation(reader)
                    }
                val store = observe(connections) { _, _ -> connections.markPayloadRead() }

                // Act
                queue(store).runPending(options.toBuilder().transactionTimeout(Duration.ZERO).build())

                // Assert
                assertThat(readRow()).isEqualTo("CANCELLED 1")
                assertThat(store.readCount).hasValue(1)
                assertThat(handled).isEmpty()
            }

        @Test
        fun `stop - at the end of a read, provider on the calling thread - PENDING again, the handler does not run`() =
            runBlocking<Unit> {
                // Arrange
                val worker = AtomicReference<Job>()
                val connections =
                    CallingThreadConnectionProvider { reader ->
                        worker.get().cancel()
                        awaitCancellation(reader)
                    }
                val store = observe(connections) { _, _ -> connections.markPayloadRead() }
                val pendenz = queue(store)
                worker.set(
                    pendenz.startWorker(
                        CoroutineScope(SupervisorJob() + Dispatchers.Default),
                        options
                            .toBuilder()
                            .shutdownTimeout(Duration.ZERO)
                            .transactionTimeout(Duration.ZERO)
                            .build(),
                    ),
                )

                // Act
                pendenz.enqueue(sendLetterType, large)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(worker.get().isCompleted).isTrue() }
                assertThat(readRow()).isEqualTo("PENDING 1")
                assertThat(store.readCount).hasValue(1)
                assertThat(handled).isEmpty()
            }

        @Test
        fun `stop - while a read is repeated - PENDING again with the attempt counted`() =
            runBlocking<Unit> {
                // Arrange
                val store = observe { _, _ -> throw noConnection() }
                val pendenz = queue(store)
                pendenz.enqueue(sendLetterType, large)
                val worker =
                    pendenz.startWorker(
                        CoroutineScope(SupervisorJob() + Dispatchers.Default),
                        options.toBuilder().shutdownTimeout(Duration.ofMillis(50)).build(),
                    )
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(store.readCount.get()).isPositive() }

                worker.cancelAndJoin()

                assertThat(readRow()).isEqualTo("PENDING 1")
            }
    }

    private fun awaitCancellation(reader: Job) {
        await atMost Duration.ofSeconds(10) untilAsserted { assertThat(reader.isCancelled).isTrue() }
    }

    private fun noConnection() = SQLTransientConnectionException("Connection is not available, request timed out")

    /** Status and attempts of the only task. */
    private fun readRow(): String? = db.string("""SELECT status || ' ' || attempts FROM "${table.name}"""")

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
