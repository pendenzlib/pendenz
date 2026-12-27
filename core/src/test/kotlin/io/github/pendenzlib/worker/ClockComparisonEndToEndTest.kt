package io.github.pendenzlib.worker

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.awaitStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.time.Clock
import java.time.Duration

/**
 * The comparison of a queue's clock with the time of PostgreSQL
 * (ADR 0058). The database runs on this machine, so its clock is the
 * system clock; a queue on a shifted clock plays a host whose clock is
 * off.
 */
class ClockComparisonEndToEndTest {
    @Serializable
    data class Invoice(
        val number: String,
    )

    private val closeInvoiceType = TaskType.withJsonPayload<Invoice>("close-invoice", retryPolicy = NoRetryPolicy)
    private lateinit var table: TaskTable<Long>
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @BeforeEach
    fun createTable() {
        table = db.createTable("clock", closeInvoiceType)
    }

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    @Test
    fun `measureClockDifference - queue on the system clock - less than a second either way`() =
        runBlocking<Unit> {
            // Arrange
            val pendenz = queueOn(Clock.systemUTC())

            // Act
            val difference = pendenz.measureClockDifference()

            // Assert
            assertThat(difference).isNotNull()
            assertThat(difference!!.abs()).isLessThan(Duration.ofSeconds(1))
        }

    @Test
    fun `measureClockDifference - queue on a clock one hour ahead - one hour, to within a second`() =
        runBlocking<Unit> {
            // Arrange
            val pendenz = queueOn(Clock.offset(Clock.systemUTC(), Duration.ofHours(1)))

            // Act
            val difference = pendenz.measureClockDifference()

            // Assert
            assertThat(difference).isBetween(Duration.ofSeconds(3599), Duration.ofSeconds(3601))
        }

    @Test
    fun `measureClockDifference - queue on a clock one hour behind - minus one hour, to within a second`() =
        runBlocking<Unit> {
            // Arrange
            val pendenz = queueOn(Clock.offset(Clock.systemUTC(), Duration.ofHours(-1)))

            // Act
            val difference = pendenz.measureClockDifference()

            // Assert
            assertThat(difference).isBetween(Duration.ofSeconds(-3601), Duration.ofSeconds(-3599))
        }

    @Test
    fun `worker - clock one hour ahead of PostgreSQL, tolerance 6 s - runs the task to SUCCEEDED`() =
        runBlocking<Unit> {
            // Arrange
            val pendenz = queueOn(Clock.offset(Clock.systemUTC(), Duration.ofHours(1)))
            val id = pendenz.enqueue(closeInvoiceType, Invoice("2026-0117"))

            // Act
            workers += pendenz.startWorker(scope, WorkerOptions(pollInterval = Duration.ofMillis(20)))

            // Assert
            awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
        }

    private fun queueOn(clock: Clock): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            clock(clock)
            register(closeInvoiceType) { _, _ -> }
        }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
