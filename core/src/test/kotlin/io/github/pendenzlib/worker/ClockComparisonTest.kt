package io.github.pendenzlib.worker

import ch.qos.logback.classic.Level
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.LogRecorder
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.awaitStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The comparison of a queue's clock with the time of its database
 * (ADR 0058), on the in-memory store wrapped in a store that answers
 * with a time the test sets, as a database would.
 */
class ClockComparisonTest {
    @Serializable
    data class Invoice(
        val number: String,
    )

    /** The in-memory store with a database's time: [answer] gives it, and every call and transaction is recorded. */
    private class WithDatabaseTime(
        private val inner: InMemoryTaskStore<Long>,
    ) : TaskStore<Long> by inner {
        @Volatile
        var answer: () -> Instant? = { null }
        val calls = CopyOnWriteArrayList<String>()

        override fun readDatabaseTime(transaction: StoreTransaction): Instant? {
            calls += ASKED_FOR_TIME
            return answer()
        }

        /** How long a transaction waits for its connection: the clock moves by it before the block runs. */
        @Volatile
        var connectionWait: Duration = Duration.ZERO
        lateinit var clock: MutableClock

        override suspend fun <T> runInTransaction(block: (StoreTransaction) -> T): T {
            calls += WRITE_PATH
            clock.advance(connectionWait)
            return inner.runInTransaction(block)
        }

        override suspend fun <T> runInReadTransaction(block: (StoreTransaction) -> T): T {
            calls += READ_PATH
            clock.advance(connectionWait)
            return inner.runInReadTransaction(block)
        }

        fun timesAsked(): Int = calls.count { it == ASKED_FOR_TIME }
    }

    @JvmField
    @RegisterExtension
    val log = LogRecorder()

    private val clock = MutableClock()
    private val store = WithDatabaseTime(InMemoryTaskStore(IdType.BIGINT)).also { it.clock = clock }
    private val closeInvoiceType = TaskType.withJsonPayload<Invoice>("close-invoice", retryPolicy = NoRetryPolicy)
    private val pendenz =
        Pendenz.create {
            store(store)
            clock(clock)
            register(closeInvoiceType) { _, _ -> }
        }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    @Nested
    inner class ClockDifference {
        @Test
        fun `measureClockDifference - clock 30 s ahead of the database - 30 s`() =
            runBlocking<Unit> {
                store.answer = { clock.now.minusSeconds(30) }

                val difference = pendenz.measureClockDifference()

                assertThat(difference).isEqualTo(Duration.ofSeconds(30))
            }

        @Test
        fun `measureClockDifference - clock 30 s behind the database - minus 30 s`() =
            runBlocking<Unit> {
                store.answer = { clock.now.plusSeconds(30) }

                val difference = pendenz.measureClockDifference()

                assertThat(difference).isEqualTo(Duration.ofSeconds(-30))
            }

        @Test
        fun `measureClockDifference - database answers after 2 s with a time in between - zero`() =
            runBlocking<Unit> {
                // Arrange: the clock moves by two seconds while the database answers
                store.answer = {
                    val asked = clock.now
                    clock.advance(Duration.ofSeconds(2))
                    asked.plusSeconds(1)
                }

                val difference = pendenz.measureClockDifference()

                assertThat(difference).isEqualTo(Duration.ZERO)
            }

        @Test
        fun `measureClockDifference - database answers after 2 s with a time 5 s before the first reading - 5 s`() =
            runBlocking<Unit> {
                // Arrange: the two seconds the answer took are not part of the difference
                store.answer = {
                    val asked = clock.now
                    clock.advance(Duration.ofSeconds(2))
                    asked.minusSeconds(5)
                }

                val difference = pendenz.measureClockDifference()

                assertThat(difference).isEqualTo(Duration.ofSeconds(5))
            }

        @Test
        fun `measureClockDifference - clock 10 s ahead, the connection takes 11 s to arrive - 10 s`() =
            runBlocking<Unit> {
                // Arrange: the wait for the connection is longer than the difference and must not hide it
                store.connectionWait = Duration.ofSeconds(11)
                store.answer = { clock.now.minusSeconds(10) }

                val difference = pendenz.measureClockDifference()

                assertThat(difference).isEqualTo(Duration.ofSeconds(10))
            }

        @Test
        fun `measureClockDifference - store with a read path - asks the database in a read transaction`() =
            runBlocking<Unit> {
                store.answer = { clock.now }

                pendenz.measureClockDifference()

                assertThat(store.calls).containsExactly(READ_PATH, ASKED_FOR_TIME)
            }

        @Test
        fun `measureClockDifference - clock 500 ns past the microsecond the database returns - zero`() =
            runBlocking<Unit> {
                // Arrange
                val microsecond = Instant.parse("2026-12-12T09:00:00.123456Z")
                clock.now = microsecond.plusNanos(500)
                store.answer = { microsecond }

                val difference = pendenz.measureClockDifference()

                assertThat(difference).isEqualTo(Duration.ZERO)
            }

        @Test
        fun `measureClockDifference - clock one microsecond ahead of the database - one microsecond`() =
            runBlocking<Unit> {
                // Arrange
                val microsecond = Instant.parse("2026-12-12T09:00:00.123456Z")
                clock.now = microsecond.plusNanos(1_000)
                store.answer = { microsecond }

                val difference = pendenz.measureClockDifference()

                assertThat(difference).isEqualTo(Duration.ofNanos(1_000))
            }

        @Test
        fun `measureClockDifference - in-memory store, which has no database - null`() =
            runBlocking<Unit> {
                val inMemory =
                    Pendenz.create {
                        inMemory()
                        register(closeInvoiceType) { _, _ -> }
                    }

                val difference = inMemory.measureClockDifference()

                assertThat(difference).isNull()
            }
    }

    @Nested
    inner class WorkerComparison {
        @Test
        fun `worker - clock an hour ahead of the database, tolerance 6 s - runs the task to SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                store.answer = { clock.now.minus(Duration.ofHours(1)) }
                val id = pendenz.enqueue(closeInvoiceType, Invoice("2026-0117"))

                startWorker()

                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @ParameterizedTest
        @CsvSource("PT1H, ahead of", "PT-1H, behind")
        fun `worker - clock an hour off at every comparison - one warning with the hour and the direction`(
            difference: Duration,
            direction: String,
        ) = runBlocking<Unit> {
            store.answer = { clock.now.minus(difference) }

            startWorker(maintenanceInterval = Duration.ofMillis(20))

            // Assert
            await atMost Duration.ofSeconds(10) untilAsserted {
                assertThat(store.timesAsked()).isGreaterThanOrEqualTo(5)
            }
            val warning = log.getEntries("the clock of worker").single()
            assertThat(warning.level).isEqualTo(Level.WARN)
            assertThat(warning.formattedMessage).contains("is PT1H $direction the database's")
        }

        @Test
        fun `worker - clock an hour ahead, then right again - one line at INFO that says so`() =
            runBlocking<Unit> {
                // Arrange
                store.answer = { clock.now.minus(Duration.ofHours(1)) }
                startWorker(maintenanceInterval = Duration.ofMillis(20))
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(log.getEntries("ahead of the database's")).hasSize(1)
                }

                store.answer = { clock.now }

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(log.getEntries("of the database's again")).hasSize(1)
                }
                assertThat(log.getEntries("of the database's again").single().level).isEqualTo(Level.INFO)
            }

        @Test
        fun `worker - the database refuses the statement for its time - runs the task to SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                store.answer = { throw SQLException("permission denied for function clock_timestamp", "42501") }
                val id = pendenz.enqueue(closeInvoiceType, Invoice("2026-0117"))

                startWorker()

                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `worker - the store's lookup of the time times out at the start - runs the task to SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange: a CancellationException that is not the worker's stop, as a withTimeout of a store throws
                store.answer = { throw CancellationException("the lookup of a connection timed out") }
                val id = pendenz.enqueue(closeInvoiceType, Invoice("2026-0117"))

                startWorker()

                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `worker - the store's lookup of the time times out once at the sweep's pace - asks again`() =
            runBlocking<Unit> {
                // Arrange: the comparison of the start gets its answer, the second one times out
                val asked = AtomicInteger()
                store.answer = {
                    if (asked.incrementAndGet() == 2) throw CancellationException("the lookup timed out")
                    clock.now
                }

                startWorker(maintenanceInterval = Duration.ofMillis(20))

                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(store.timesAsked()).isGreaterThanOrEqualTo(4)
                }
            }

        @Test
        fun `worker - started - asks for the database's time first, in a transaction that may write`() =
            runBlocking<Unit> {
                // Arrange
                store.answer = { clock.now }
                val id = pendenz.enqueue(closeInvoiceType, Invoice("2026-0117"))
                store.calls.clear()

                startWorker()

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                assertThat(store.calls.take(2)).containsExactly(WRITE_PATH, ASKED_FOR_TIME)
            }

        @Test
        fun `worker - maintenance interval of 20 ms - asks for the database's time again`() =
            runBlocking<Unit> {
                store.answer = { clock.now }

                startWorker(maintenanceInterval = Duration.ofMillis(20))

                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(store.timesAsked()).isGreaterThanOrEqualTo(3)
                }
            }

        @Test
        fun `worker - maintenance interval of zero - asks for the database's time at its start only`() =
            runBlocking<Unit> {
                // Arrange
                store.answer = { clock.now }
                val id = pendenz.enqueue(closeInvoiceType, Invoice("2026-0117"))

                startWorker(maintenanceInterval = Duration.ZERO)

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                // A fixed delay, to show that no second comparison follows
                delay(200)
                assertThat(store.timesAsked()).isOne()
            }

        @Test
        fun `runMaintenance - store with a database's time - does not ask for it`() =
            runBlocking<Unit> {
                store.answer = { clock.now }

                pendenz.runMaintenance()

                assertThat(store.timesAsked()).isZero()
            }

        @Test
        fun `runPending - store with a database's time and a due task - runs it without asking for the time`() =
            runBlocking<Unit> {
                // Arrange
                store.answer = { clock.now }
                pendenz.enqueue(closeInvoiceType, Invoice("2026-0117"))

                val ran = pendenz.runPending()

                // Assert
                assertThat(ran).isOne()
                assertThat(store.timesAsked()).isZero()
            }
    }

    private fun startWorker(maintenanceInterval: Duration = Duration.ZERO): Job {
        val options =
            WorkerOptions(
                pollInterval = Duration.ofMillis(20),
                maintenanceInterval = maintenanceInterval,
            )
        return pendenz.startWorker(scope, options).also { workers += it }
    }

    private companion object {
        const val ASKED_FOR_TIME = "readDatabaseTime"
        const val WRITE_PATH = "runInTransaction"
        const val READ_PATH = "runInReadTransaction"
    }
}
