package io.github.pendenzlib.worker

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.WorkerWakeUpStrategy
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The log of a step that keeps failing (ADR 0065). The entries of the core's loggers are what the decision
 * changes, so these tests read them, through a list appender on the logger of the library.
 */
class RepeatedFailureLogTest {
    @Serializable
    data class Greeting(
        val name: String,
    )

    /** The in-memory store, whose transactions fail with an answer of a database while [failing] is set. */
    private class StoreThatCanFail(
        private val inner: InMemoryTaskStore<Long>,
    ) : TaskStore<Long> by inner {
        val failing = AtomicBoolean(true)
        val transactions = AtomicInteger()

        override suspend fun <T> runInTransaction(block: (StoreTransaction) -> T): T {
            transactions.incrementAndGet()
            if (failing.get()) throw SQLException("the database system is starting up", "57P03")
            return inner.runInTransaction(block)
        }
    }

    private val store = StoreThatCanFail(InMemoryTaskStore(IdType.BIGINT))
    private val greetType =
        TaskType.withJsonPayload<Greeting>(
            "greet",
            retention = Retention.delete(Duration.ofDays(7)),
        )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()
    private val appender = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger("io.github.pendenzlib") as Logger
    private val longerThanTheTest = Duration.ofHours(1)
    private val tenSeconds = Duration.ofSeconds(10)

    @BeforeEach
    fun readTheLog() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
            logger.detachAppender(appender)
        }

    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit = {}): Pendenz<Long> =
        Pendenz.create {
            store(store)
            register(greetType) { _, _ -> }
            configure()
        }

    /** A worker that polls every 10 ms and runs neither maintenance nor the pass for cycles, unless given. */
    private fun Pendenz<Long>.work(
        failureLogInterval: Duration,
        maintenanceInterval: Duration = Duration.ZERO,
        cycleInterval: Duration? = null,
        wakeUpStrategy: WorkerWakeUpStrategy = WorkerWakeUpStrategy.POLLING,
    ) {
        val options =
            WorkerOptions(
                pollInterval = Duration.ofMillis(10),
                maintenanceInterval = maintenanceInterval,
                cycleInterval = cycleInterval,
                failureLogInterval = failureLogInterval,
                wakeUpStrategy = wakeUpStrategy,
            )
        workers += startWorker(scope, options)
    }

    /** The entries so far whose text contains [text], in their order. */
    private fun entries(text: String): List<ILoggingEvent> =
        appender.list.toList().filter { it.formattedMessage.contains(text) }

    private fun awaitTransactions(atLeast: Int) {
        val before = store.transactions.get()
        await atMost tenSeconds untilAsserted
            { assertThat(store.transactions.get()).isGreaterThanOrEqualTo(before + atLeast) }
    }

    @Nested
    inner class Poll {
        @Test
        fun `poll - fails twenty times within the interval - one entry at ERROR with the exception`() {
            pendenz().work(failureLogInterval = longerThanTheTest)

            awaitTransactions(atLeast = 20)

            // Assert
            val logged = entries("could not poll")
            assertThat(logged).hasSize(1)
            assertThat(logged.single().level).isEqualTo(Level.ERROR)
            assertThat(logged.single().throwableProxy.className).isEqualTo(SQLException::class.java.name)
            assertThat(logged.single().formattedMessage).doesNotContain("were not logged")
        }

        @Test
        fun `poll - goes on failing past an interval of 200 ms - a second entry with the exception and the count`() {
            pendenz().work(failureLogInterval = Duration.ofMillis(200))

            // Assert
            await atMost tenSeconds untilAsserted
                { assertThat(entries("could not poll").size).isGreaterThanOrEqualTo(2) }
            val second = entries("could not poll")[1]
            assertThat(second.formattedMessage).containsPattern("; \\d+ more failure\\(s\\) since the entry before")
            assertThat(second.throwableProxy).isNotNull()
        }

        @Test
        fun `poll - the store answers again after failures were left out - one line at INFO with their number`() {
            // Arrange
            pendenz().work(failureLogInterval = longerThanTheTest)
            awaitTransactions(atLeast = 20)

            store.failing.set(false)

            // Assert
            await atMost tenSeconds untilAsserted { assertThat(entries("polls again")).hasSize(1) }
            awaitTransactions(atLeast = 5)
            val line = entries("polls again").single()
            assertThat(line.level).isEqualTo(Level.INFO)
            assertThat(
                line.formattedMessage,
            ).containsPattern("\\d+ failure\\(s\\) since the last entry were not logged")
            assertThat(entries("could not poll")).hasSize(1)
        }

        @Test
        fun `poll - interval of zero, fails twenty times - an entry for each`() {
            pendenz().work(failureLogInterval = Duration.ZERO)

            // Assert
            await atMost tenSeconds untilAsserted
                { assertThat(entries("could not poll").size).isGreaterThanOrEqualTo(20) }
        }

        @Test
        fun `wait for work - wake-up strategy throws at every wait - one entry within the interval`() {
            // Arrange
            store.failing.set(false)
            val waits = AtomicInteger()
            val broken =
                WorkerWakeUpStrategy { _, _ ->
                    waits.incrementAndGet()
                    error("the listener connection is closed")
                }

            pendenz().work(failureLogInterval = longerThanTheTest, wakeUpStrategy = broken)

            // Assert
            await atMost tenSeconds untilAsserted { assertThat(waits.get()).isGreaterThanOrEqualTo(10) }
            assertThat(entries("could not wait for work")).hasSize(1)
        }
    }

    @Nested
    inner class MaintenanceAndCycles {
        @Test
        fun `maintenance - two parts fail at every sweep within the interval - one entry for each part`() {
            pendenz().work(failureLogInterval = longerThanTheTest, maintenanceInterval = Duration.ofMillis(20))

            awaitTransactions(atLeast = 40)

            // Assert
            assertThat(entries("maintenance failed at retention of type greet")).hasSize(1)
            assertThat(entries("maintenance failed at clearing expired locks of cancelled tasks")).hasSize(1)
        }

        @Test
        fun `runMaintenance - called twice against a part that fails - two entries`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                repeat(2) { pendenz.runMaintenance() }

                assertThat(entries("maintenance failed at retention of type greet")).hasSize(2)
            }

        @Test
        fun `pass for cycles - source throws at every pass, then answers - one entry, then the line at INFO`() =
            runBlocking<Unit> {
                // Arrange
                store.failing.set(false)
                val asked = AtomicInteger()
                val sourceFails = AtomicBoolean(true)
                val pendenz =
                    pendenz {
                        cycleSource(greetType) { _ ->
                            asked.incrementAndGet()
                            check(!sourceFails.get()) { "no connection to the ledger" }
                            CycleTaskDefinition.of(listOf(Greeting("Ada")))
                        }
                    }
                pendenz.cycles.plan(greetType)

                // Act
                pendenz.work(failureLogInterval = longerThanTheTest, cycleInterval = Duration.ofMillis(20))
                await atMost tenSeconds untilAsserted { assertThat(asked.get()).isGreaterThanOrEqualTo(10) }
                val whileItFailed = entries("planned cycle(s) could not be started").size
                sourceFails.set(false)

                // Assert
                await atMost tenSeconds untilAsserted {
                    assertThat(entries("no start of a planned cycle failed in this pass")).hasSize(1)
                }
                assertThat(whileItFailed).isEqualTo(1)
            }
    }
}
