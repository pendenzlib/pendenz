package io.github.pendenzlib.worker

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.awaitStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The promotion of due tasks at the start of a poll (ADR 0050), on the
 * in-memory store. The store of the test throws for a promotion what a
 * database would: an answer with an SQL state, or nothing that came from
 * the database. A second queue on the same store plays an application
 * whose workers handle other task types.
 */
class PromotionTest {
    @Serializable
    data class Invoice(
        val number: String,
    )

    /** An in-memory store whose promotion throws when [failure] says so for the ids it is given. */
    private class Refusing(
        private val inner: InMemoryTaskStore<Long>,
    ) : TaskStore<Long> by inner {
        /** The rows that refuse: a promotion that includes one of them throws [refusal]. */
        val refusingRows: MutableSet<Long> = ConcurrentHashMap.newKeySet()

        /** What a promotion that includes a refusing row throws. */
        @Volatile
        var refusal: () -> Exception = { SQLException("duplicate key value", "23505") }

        /** Asked before every promotion; what it returns is thrown whatever the ids are. */
        @Volatile
        var failure: (Collection<Long>) -> Exception? = { null }

        /** The ids of every promotion that was tried, in order. */
        val promotions = CopyOnWriteArrayList<List<Long>>()

        /** When set, whatever a transaction throws is wrapped, as a store of an application may do. */
        @Volatile
        var wrapsFailures: Boolean = false

        /** When set, a promotion changes no row and says so, as a store of an application might. */
        @Volatile
        var promotesNothing: Boolean = false

        fun triedAlone(id: Long): Int = promotions.count { it == listOf(id) }

        @Suppress("TooGenericExceptionCaught") // a store that wraps does so for whatever its transaction throws
        override suspend fun <T> runInTransaction(block: (StoreTransaction) -> T): T =
            try {
                inner.runInTransaction(block)
            } catch (e: Exception) {
                throw if (wrapsFailures) IllegalStateException("transaction failed", e) else e
            }

        override fun promote(
            transaction: StoreTransaction,
            ids: Collection<Long>,
            now: Instant,
        ): Int {
            promotions += ids.toList()
            if (promotesNothing) {
                check(
                    promotions.size < ASKED_WITHOUT_END,
                ) { "the worker polled ${promotions.size} times without waiting" }
                return 0
            }
            failure(ids)?.let { throw it }
            if (ids.any { it in refusingRows }) throw refusal()
            return inner.promote(transaction, ids, now)
        }
    }

    private val clock = MutableClock()
    private val inner = InMemoryTaskStore(IdType.BIGINT)
    private val store = Refusing(inner)
    private val closeInvoiceType = TaskType.withJsonPayload<Invoice>("close-invoice", retryPolicy = NoRetryPolicy)
    private val archiveInvoiceType = TaskType.withJsonPayload<Invoice>("archive-invoice", retryPolicy = NoRetryPolicy)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    @Nested
    inner class Batches {
        @Test
        fun `runPending - five tasks became due and a batch size of 2 - runs all five`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                dueInvoices(5)

                val ran = pendenz.runPending(WorkerOptions(promotionBatchSize = 2))

                assertThat(ran).isEqualTo(5)
            }

        @Test
        fun `runPending - a full batch of another type's tasks is due longer - goes on and runs its own task`() =
            runBlocking<Unit> {
                // Arrange: the two tasks of the first batch are not the worker's, so its first poll claims nothing
                val archiving = archiving()
                val soon = clock.now.plusSeconds(10)
                repeat(3) { archiving.enqueue(archiveInvoiceType, Invoice("2025-000$it")) { runAt = soon } }
                val pendenz = closing()
                val own = pendenz.enqueue(closeInvoiceType, Invoice("2026-0117")) { runAt = clock.now.plusSeconds(60) }
                clock.advance(Duration.ofMinutes(2))

                val ran = pendenz.runPending(WorkerOptions(promotionBatchSize = 2))

                // Assert
                assertThat(ran).isOne()
                assertThat(pendenz.find(own)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `runPending - the store reads a full batch and promotes none of it - returns instead of polling on`() =
            runBlocking<Unit> {
                // Arrange: a store that moves nothing; the test fails with its exception if it is asked without end
                val pendenz = closing()
                dueInvoices(2)
                store.promotesNothing = true

                val ran = pendenz.runPending(WorkerOptions(promotionBatchSize = 2))

                assertThat(ran).isZero()
            }

        @Test
        fun `runPending - a task not due yet beside a due one - leaves it SCHEDULED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                pendenz.enqueue(closeInvoiceType, Invoice("2026-0118")) { runAt = clock.now.plusSeconds(60) }
                val later =
                    pendenz.enqueue(
                        closeInvoiceType,
                        Invoice("2026-0119"),
                    ) { runAt = clock.now.plusSeconds(600) }
                clock.advance(Duration.ofMinutes(2))

                val ran = pendenz.runPending()

                // Assert
                assertThat(ran).isOne()
                assertThat(pendenz.find(later)!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }
    }

    @Nested
    inner class Halves {
        @ParameterizedTest
        @ValueSource(strings = ["3", "0,7,8,15", "0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15"])
        fun `runPending - rows of a batch of 16 refuse their promotion - they stay SCHEDULED, the others run`(
            positions: String,
        ) = runBlocking<Unit> {
            // Arrange
            val pendenz = closing()
            val ids = dueInvoices(16)
            val refusing = positions.split(",").map { ids[it.toInt()] }
            store.refusingRows += refusing

            val ran = pendenz.runPending()

            // Assert
            assertThat(ran).describedAs("refusing rows at %s", positions).isEqualTo(16 - refusing.size)
            assertThat(pendenz.readTasks().filter { it.status == TaskStatus.SCHEDULED }.map { it.id })
                .describedAs("refusing rows at %s", positions)
                .containsExactlyInAnyOrderElementsOf(refusing)
        }

        @Test
        fun `runPending - one row of 16 refuses - the batch is tried in halves, the row alone once`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                val ids = dueInvoices(16)
                store.refusingRows += ids[5]

                pendenz.runPending()

                // Assert: the batch, then two halves on each of four levels down to the single row
                val withTheRow = store.promotions.filter { ids[5] in it }.map { it.size }
                assertThat(withTheRow).containsExactly(16, 8, 4, 2, 1)
                assertThat(store.promotions).hasSize(1 + 2 * 4)
            }

        @Test
        fun `runPending - two rows refuse - the longer due halves are tried first`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                val ids = dueInvoices(4)
                store.refusingRows += listOf(ids[0], ids[3])

                pendenz.runPending()

                // Assert
                val pass = store.promotions.drop(1).take(6)
                assertThat(pass).containsExactly(
                    listOf(ids[0], ids[1]),
                    listOf(ids[0]),
                    listOf(ids[1]),
                    listOf(ids[2], ids[3]),
                    listOf(ids[2]),
                    listOf(ids[3]),
                )
            }

        @Test
        fun `runPending - a batch of one row that refuses - set aside without a half`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                val id = dueInvoices(1).single()
                store.refusingRows += id

                val ran = pendenz.runPending()

                // Assert
                assertThat(ran).isZero()
                assertThat(store.triedAlone(id)).isEqualTo(2)
            }

        @Test
        fun `runPending - store wraps what its transaction throws - the refusing row is found all the same`() =
            runBlocking<Unit> {
                // Arrange
                store.wrapsFailures = true
                val pendenz = closing()
                val ids = dueInvoices(8)
                store.refusingRows += ids[2]

                val ran = pendenz.runPending()

                assertThat(ran).isEqualTo(7)
            }
    }

    @Nested
    inner class SetAside {
        @Test
        fun `set aside - lock timeout not passed - the worker does not promote the row again`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                val ids = dueInvoices(4)
                store.refusingRows += ids[1]

                // Act
                startWorker(pendenz)

                // Assert
                awaitStatus(pendenz, ids[3], TaskStatus.SUCCEEDED)
                // Shows that no further poll promotes the row: at 20 ms per poll, fifteen polls pass meanwhile
                delay(300)
                assertThat(store.triedAlone(ids[1])).isOne()
                assertThat(pendenz.find(ids[1])!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `set aside - one lock timeout passed, the row still refuses - set aside a second time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                val ids = dueInvoices(4)
                store.refusingRows += ids[1]
                startWorker(pendenz)
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(store.triedAlone(ids[1])).isOne() }

                // Act
                clock.advance(LOCK_TIMEOUT)

                // Assert: the row is a batch of its own now, so the poll and its pass each try it alone
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(store.triedAlone(ids[1])).isEqualTo(3) }
                assertThat(pendenz.find(ids[1])!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `set aside - one lock timeout passed, the store takes the row now - it runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                val ids = dueInvoices(4)
                store.refusingRows += ids[1]
                startWorker(pendenz)
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(store.triedAlone(ids[1])).isOne() }
                store.refusingRows.clear()

                // Act
                clock.advance(LOCK_TIMEOUT)

                // Assert
                awaitStatus(pendenz, ids[1], TaskStatus.SUCCEEDED)
            }

        @Test
        fun `runPending - a second call - meets the refusing row again, a worker per call keeps nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                val ids = dueInvoices(4)
                store.refusingRows += ids[1]
                pendenz.runPending()

                pendenz.runPending()

                // Assert: once in the pass of the first call, then as a batch of its own and in the pass after it
                assertThat(store.triedAlone(ids[1])).isEqualTo(3)
            }
    }

    @Nested
    inner class TimeAside {
        @Test
        fun `runPending - the pass takes longer than the lock timeout - the row it set aside first stays set aside`() =
            runBlocking<Unit> {
                // Arrange: every promotion takes 15 seconds, so the pass ends more than a lock timeout after it began
                val pendenz = closing()
                val ids = dueInvoices(8)
                store.refusingRows += ids[0]
                store.failure = { _ ->
                    clock.advance(Duration.ofSeconds(15))
                    null
                }

                val ran = pendenz.runPending()

                // Assert: the poll after the pass leaves the row out, so it is tried alone only in the pass
                assertThat(ran).isEqualTo(7)
                assertThat(store.triedAlone(ids[0])).isOne()
            }

        @Test
        fun `runPending - two passes in a row, each longer than the lock timeout - rows of the first stay aside`() =
            runBlocking<Unit> {
                // Arrange: 150 refusing rows need two passes, and every promotion takes a second
                val pendenz = closing()
                val ids = dueInvoices(300)
                store.refusingRows += ids.filterIndexed { index, _ -> index % 2 == 0 }
                store.failure = { _ ->
                    clock.advance(Duration.ofSeconds(1))
                    null
                }

                val ran = pendenz.runPending()

                // Assert: no row of the first pass came back into a batch while the second ran
                assertThat(ran).isEqualTo(150)
                assertThat(store.promotions.count { it.size == 1 && it.single() in store.refusingRows }).isEqualTo(150)
            }
    }

    @Nested
    inner class Bounds {
        @Test
        fun `runPending - 100 rows refuse before 20 that do not - one pass sets them aside, the others run`() =
            runBlocking<Unit> {
                // Arrange: as many refusing rows as a pass sets aside, and none beyond them
                val pendenz = closing()
                val ids = dueInvoices(120)
                store.refusingRows += ids.take(100)

                val ran = pendenz.runPending()

                // Assert
                assertThat(ran).isEqualTo(20)
                assertThat(store.promotions.count { it.size == 1 && it.single() in store.refusingRows }).isEqualTo(100)
            }

        @Test
        fun `runPending - 101 rows refuse before 19 that do not - throws after a pass that promoted none`() {
            // Arrange: one refusing row more than a pass sets aside is left for the poll after it
            val pendenz = closing()
            val ids = runBlocking { dueInvoices(120) }
            store.refusingRows += ids.take(101)

            // Act
            val run = ThrowingCallable { runBlocking { pendenz.runPending() } }

            // Assert
            assertThatThrownBy(run).isInstanceOf(SQLException::class.java).hasMessage("duplicate key value")
            assertThat(store.triedAlone(ids[100])).isZero()
        }

        @Test
        fun `runPending - every one of 150 rows refuses - gives up after 100 rows and throws the refusal`() {
            // Arrange: a database that takes no write answers each of them with an SQL state
            val pendenz = closing()
            val ids = runBlocking { dueInvoices(150) }
            store.refusingRows += ids
            store.refusal = { SQLException("cannot execute UPDATE in a read-only transaction", "25006") }

            // Act
            val run = ThrowingCallable { runBlocking { pendenz.runPending() } }

            // Assert
            assertThatThrownBy(run).isInstanceOf(SQLException::class.java).hasMessageContaining("read-only")
            assertThat(store.promotions.count { it.size == 1 }).isEqualTo(100)
        }

        @Test
        fun `runPending - 99 rows refuse before 21 that do not - one pass sets them aside, the others run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                val ids = dueInvoices(120)
                store.refusingRows += ids.take(99)

                val ran = pendenz.runPending()

                assertThat(ran).isEqualTo(21)
            }

        @Test
        fun `runPending - every other one of 300 rows refuses - passes follow each other, the others run`() =
            runBlocking<Unit> {
                // Arrange: each pass promotes rows, so the next one follows although the poll failed again
                val pendenz = closing()
                val ids = dueInvoices(300)
                store.refusingRows += ids.filterIndexed { index, _ -> index % 2 == 0 }

                val ran = pendenz.runPending()

                // Assert
                assertThat(ran).isEqualTo(150)
                assertThat(store.promotions.count { it.size == 1 && it.single() in store.refusingRows }).isEqualTo(150)
            }

        @Test
        fun `worker - every other one of 300 rows refuses, poll interval of a minute - the others run`() =
            runBlocking<Unit> {
                // Arrange: two passes are needed; the second must not wait for the poll interval
                val pendenz = closing()
                val ids = dueInvoices(300)
                store.refusingRows += ids.filterIndexed { index, _ -> index % 2 == 0 }

                // Act
                startWorker(pendenz, pollInterval = Duration.ofMinutes(1))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    val succeeded =
                        runBlocking {
                            pendenz.readTasks(
                                TaskQuery(statuses = setOf(TaskStatus.SUCCEEDED), limit = 300),
                            )
                        }
                    assertThat(succeeded).hasSize(150)
                }
            }

        @Test
        fun `runPending - 1100 of 2200 rows refuse - throws at 1000 rows set aside, naming the bound`() {
            // Arrange
            val pendenz = closing()
            val ids = runBlocking { dueInvoices(2200) }
            store.refusingRows += ids.filterIndexed { index, _ -> index % 2 == 0 }

            // Act
            val run = ThrowingCallable { runBlocking { pendenz.runPending() } }

            // Assert
            assertThatThrownBy(run).hasMessageContaining("1000 rows").hasCauseInstanceOf(SQLException::class.java)
            assertThat(store.promotions.count { it.size == 1 && it.single() in store.refusingRows }).isEqualTo(1000)
        }

        @Test
        fun `runPending - every batch is refused and its rows are not - throws after ten passes in a row`() {
            // Arrange: a batch of two is refused as a whole, each of its rows is promoted alone
            val pendenz = closing()
            runBlocking { dueInvoices(30) }
            store.failure = { ids -> SQLException("deadlock detected", "40P01").takeIf { ids.size == 2 } }

            // Act
            val run = ThrowingCallable { runBlocking { pendenz.runPending(WorkerOptions(promotionBatchSize = 2)) } }

            // Assert
            assertThatThrownBy(run).isInstanceOf(SQLException::class.java).hasMessage("deadlock detected")
            val statuses =
                runBlocking {
                    pendenz.readTasks(
                        TaskQuery(limit = 100),
                    )
                }.groupingBy { it.status }.eachCount()
            assertThat(statuses).containsEntry(TaskStatus.PENDING, 20).containsEntry(TaskStatus.SCHEDULED, 10)
        }
    }

    @Nested
    inner class NoAnswer {
        @ParameterizedTest
        @ValueSource(strings = ["", "08006"])
        fun `runPending - promotion throws without an answer of the database - throws it, no row is set aside`(
            sqlState: String,
        ) {
            // Arrange: no SQL state at all, and the state of a broken connection
            val thrown: Exception =
                if (sqlState.isEmpty()) IllegalStateException("connection reset") else SQLException("gone", sqlState)
            val pendenz = closing()
            runBlocking { dueInvoices(4) }
            store.failure = { thrown }

            // Act
            val run = ThrowingCallable { runBlocking { pendenz.runPending() } }

            // Assert
            assertThatThrownBy(run).describedAs("SQL state '%s'", sqlState).isSameAs(thrown)
            assertThat(store.promotions).describedAs("SQL state '%s'", sqlState).hasSize(1)
        }

        @Test
        fun `worker - promotion throws without an answer, then no more - the tasks run, none was set aside`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = closing()
                val ids = dueInvoices(4)
                store.failure = { IllegalStateException("connection reset") }
                startWorker(pendenz)
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(store.promotions).hasSizeGreaterThan(2) }

                // Act
                store.failure = { null }

                // Assert: the clock stands still, so a row that had been set aside would not come back
                ids.forEach { awaitStatus(pendenz, it, TaskStatus.SUCCEEDED) }
            }

        @Test
        fun `worker - store stops answering once during the pass - the row set aside before stays set aside`() =
            runBlocking<Unit> {
                // Arrange: the half after the refusing row meets a broken connection, one time
                val pendenz = closing()
                val ids = dueInvoices(4)
                store.refusingRows += ids[0]
                val broken = AtomicInteger()
                store.failure = { tried ->
                    val afterTheRow = tried != listOf(ids[0]) && store.triedAlone(ids[0]) == 1
                    IllegalStateException("connection reset").takeIf { afterTheRow && broken.incrementAndGet() == 1 }
                }

                // Act
                startWorker(pendenz)

                // Assert
                awaitStatus(pendenz, ids[3], TaskStatus.SUCCEEDED)
                // Shows that the polls after the failed pass leave the row out: fifteen polls pass meanwhile
                delay(300)
                assertThat(store.triedAlone(ids[0])).isOne()
            }
    }

    @Nested
    inner class Stopping {
        @Test
        fun `worker stopped during the pass - a second row that refuses - is not tried`() =
            runBlocking<Unit> {
                // Arrange: the promotion of the first refusing row waits until the worker has been told to stop
                val pendenz = closing()
                val ids = dueInvoices(4)
                store.refusingRows += listOf(ids[0], ids[3])
                val inPass = CountDownLatch(1)
                val stopRequested = CountDownLatch(1)
                store.failure = { tried ->
                    if (tried == listOf(ids[0])) {
                        inPass.countDown()
                        stopRequested.await(10, TimeUnit.SECONDS)
                    }
                    null
                }
                val worker = startWorker(pendenz)
                assertThat(inPass.await(10, TimeUnit.SECONDS)).isTrue()

                // Act
                worker.cancel()
                stopRequested.countDown()
                worker.join()

                // Assert: the transaction in progress ended, no further half was tried
                assertThat(store.promotions.last()).containsExactly(ids[0])
                assertThat(store.triedAlone(ids[3])).isZero()
            }
    }

    /** Enqueues [count] invoices for later, a second apart, and moves the clock past all of them; returns the ids. */
    private suspend fun dueInvoices(count: Int): List<Long> {
        val pendenz = closing()
        val ids =
            (0 until count).map {
                pendenz.enqueue(closeInvoiceType, Invoice("2026-%04d".format(it))) {
                    runAt = clock.now.plusSeconds(60L + it)
                }
            }
        clock.advance(Duration.ofHours(1))
        return ids
    }

    private fun closing(): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(closeInvoiceType) { _, _ -> }
        }

    private fun archiving(): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(archiveInvoiceType) { _, _ -> }
        }

    private fun startWorker(
        pendenz: Pendenz<Long>,
        pollInterval: Duration = Duration.ofMillis(20),
    ): Job {
        val options =
            WorkerOptions(
                pollInterval = pollInterval,
                heartbeatInterval = Duration.ofSeconds(1),
                lockTimeout = LOCK_TIMEOUT,
                maintenanceInterval = Duration.ZERO,
            )
        return pendenz.startWorker(scope, options).also { workers += it }
    }

    private companion object {
        val LOCK_TIMEOUT: Duration = Duration.ofSeconds(60)

        /** Far more promotions than any test here needs; a store that is asked this often is asked without end. */
        const val ASKED_WITHOUT_END = 50
    }
}
