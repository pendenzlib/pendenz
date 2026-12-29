package io.github.pendenzlib.worker

import ch.qos.logback.classic.Level
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.StoreClaimRequest
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.LogRecorder
import io.github.pendenzlib.testing.awaitStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** The check of the isolation level at the start of a worker (ADR 0080), on a store that names a level. */
class IsolationLevelCheckTest {
    @Serializable
    data class Invoice(
        val number: String,
    )

    /** The in-memory store with an isolation level: [answer] gives it; reads of the level and claims are recorded. */
    private class WithIsolationLevel(
        private val inner: InMemoryTaskStore<Long>,
    ) : TaskStore<Long> by inner {
        @Volatile
        var answer: () -> Int? = { null }
        val calls = CopyOnWriteArrayList<String>()

        override fun readIsolationLevel(transaction: StoreTransaction): Int? {
            calls += READ_LEVEL
            return answer()
        }

        override fun readDueGroups(
            transaction: StoreTransaction,
            taskTypes: Collection<String>,
            request: StoreClaimRequest,
        ): List<ClaimGroup> {
            calls += CLAIM
            return inner.readDueGroups(transaction, taskTypes, request)
        }
    }

    @JvmField
    @RegisterExtension
    val log = LogRecorder()

    private val store = WithIsolationLevel(InMemoryTaskStore(IdType.BIGINT))
    private val closeInvoiceType = TaskType.withJsonPayload<Invoice>("close-invoice", retryPolicy = NoRetryPolicy)
    private val pendenz =
        Pendenz.create {
            store(store)
            register(closeInvoiceType) { _, _ -> }
        }

    /** Runs one task on a worker, which is stopped when the task has succeeded. */
    private suspend fun runOnWorker() {
        val id = pendenz.enqueue(closeInvoiceType, Invoice("2026-0117"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val worker = pendenz.startWorker(scope, WorkerOptions(pollInterval = Duration.ofMillis(20)))
        try {
            awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
        } finally {
            worker.cancelAndJoin()
        }
    }

    @Test
    fun `worker - started - reads the level once, before its first claim`() =
        runBlocking<Unit> {
            store.answer = { Connection.TRANSACTION_READ_COMMITTED }

            runOnWorker()

            // Assert
            assertThat(store.calls.first()).isEqualTo(READ_LEVEL)
            assertThat(store.calls).containsOnlyOnce(READ_LEVEL).contains(CLAIM)
        }

    @ParameterizedTest
    @ValueSource(ints = [Connection.TRANSACTION_REPEATABLE_READ, Connection.TRANSACTION_SERIALIZABLE])
    fun `worker - transactions above READ COMMITTED - runs the task to SUCCEEDED`(level: Int) =
        runBlocking<Unit> {
            store.answer = { level }

            runOnWorker()

            assertThat(store.calls).containsOnlyOnce(READ_LEVEL)
        }

    @ParameterizedTest
    @CsvSource(
        "${Connection.TRANSACTION_REPEATABLE_READ}, REPEATABLE READ",
        "${Connection.TRANSACTION_SERIALIZABLE}, SERIALIZABLE",
    )
    fun `worker - transactions above READ COMMITTED - one warning that names the level`(
        level: Int,
        name: String,
    ) = runBlocking<Unit> {
        store.answer = { level }

        runOnWorker()

        // Assert
        val warning = log.getEntries("the queue is written for READ COMMITTED").single()
        assertThat(warning.level).isEqualTo(Level.WARN)
        assertThat(warning.formattedMessage).contains("run at $name,")
    }

    @Test
    fun `worker - transactions at READ COMMITTED - no warning`() =
        runBlocking<Unit> {
            store.answer = { Connection.TRANSACTION_READ_COMMITTED }

            runOnWorker()

            assertThat(log.getEntries("the queue is written for READ COMMITTED")).isEmpty()
        }

    @Test
    fun `worker - store that names no level - runs the task to SUCCEEDED`() =
        runBlocking<Unit> {
            store.answer = { null }

            runOnWorker()

            assertThat(store.calls).containsOnlyOnce(READ_LEVEL)
        }

    @Test
    fun `worker - the database refuses the read of the level - runs the task to SUCCEEDED`() =
        runBlocking<Unit> {
            store.answer = { throw SQLException("the connection was closed", "08006") }

            runOnWorker()

            assertThat(store.calls).containsOnlyOnce(READ_LEVEL)
        }

    @Test
    fun `worker - the read of the level times out in the store - runs the task to SUCCEEDED`() =
        runBlocking<Unit> {
            // Arrange: a CancellationException that is not the worker's stop, as a withTimeout of a store throws
            store.answer = { throw CancellationException("the lookup of a connection timed out") }

            runOnWorker()

            assertThat(store.calls).containsOnlyOnce(READ_LEVEL)
        }

    @Test
    fun `runPending and runMaintenance - store that names a level - do not read it`() =
        runBlocking<Unit> {
            // Arrange
            store.answer = { Connection.TRANSACTION_REPEATABLE_READ }
            pendenz.enqueue(closeInvoiceType, Invoice("2026-0117"))

            // Act
            val ran = pendenz.runPending()
            pendenz.runMaintenance()

            // Assert
            assertThat(ran).isOne()
            assertThat(store.calls).doesNotContain(READ_LEVEL)
        }

    private companion object {
        const val READ_LEVEL = "readIsolationLevel"
        const val CLAIM = "readDueGroups"
    }
}
