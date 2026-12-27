package io.github.pendenzlib

import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.time.Duration
import java.time.Instant

/**
 * The status reason column on PostgreSQL (ADR 0056): beside the error of an attempt in the row, carried into
 * the archive, and what happens when the column of an application refuses a reason.
 */
class StatusReasonEndToEndTest {
    @Serializable
    data class Invoice(
        val number: String,
    )

    private val clock = MutableClock(Instant.parse("2026-11-04T09:00:00Z"))
    private lateinit var table: TaskTable<Long>

    @BeforeEach
    fun createTable() {
        table = db.createTable("reason")
    }

    @Nested
    inner class Resume {
        @Test
        fun `resume - held task that waited for its next attempt - the row keeps the error and loses the reason`() =
            runBlocking<Unit> {
                // Arrange
                val postType = TaskType.withJsonPayload<Invoice>("post-invoice", retryPolicy = retryAfterAMinute)
                val pendenz = pendenz { register(postType) { _, _ -> error("ledger unreachable") } }
                val id = pendenz.enqueue(postType, Invoice("R-1"))
                pendenz.runPending()
                pendenz.hold(id, "address unclear")
                val held = columns(id)

                // Act
                pendenz.resume(id, actor = "bob")

                // Assert
                assertThat(held.first).isEqualTo("address unclear")
                assertThat(held.second).contains("ledger unreachable")
                assertThat(columns(id).first).isNull()
                assertThat(columns(id).second).isEqualTo(held.second)
            }

        @Test
        fun `resume - row set ON_HOLD by SQL without a reason - read without one and resumed`() =
            runBlocking<Unit> {
                // Arrange
                val postType = TaskType.withJsonPayload<Invoice>("post-invoice")
                val pendenz = pendenz { register(postType) { _, _ -> } }
                val id = pendenz.enqueue(postType, Invoice("R-1"))
                db.sql("""UPDATE "${table.name}" SET status = 'ON_HOLD', version = version + 1 WHERE id = $id""")
                val held = pendenz.find(id)!!

                // Act
                val resumed = pendenz.resume(id, actor = "bob")

                // Assert
                assertThat(held.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(held.statusReason).isNull()
                assertThat(resumed).isTrue()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
            }
    }

    @Nested
    inner class Deferral {
        @Test
        fun `retry later - after a failed attempt - the row holds the handler's reason and the error of the attempt`() =
            runBlocking<Unit> {
                // Arrange
                val inAnHour = clock.now.plus(Duration.ofHours(1))
                val postType = TaskType.withJsonPayload<Invoice>("post-invoice", retryPolicy = retryAfterAMinute)
                val pendenz =
                    pendenz {
                        register(postType) { ctx, _ ->
                            if (ctx.attempt == 1) error("ledger unreachable")
                            throw RetryLaterException(inAnHour, "export not ready")
                        }
                    }
                val id = pendenz.enqueue(postType, Invoice("R-1"))
                pendenz.runPending()

                // Act
                clock.advance(Duration.ofMinutes(1))
                pendenz.runPending()

                // Assert
                assertThat(columns(id).first).isEqualTo("export not ready")
                assertThat(columns(id).second).contains("ledger unreachable")
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }
    }

    @Nested
    inner class Maintenance {
        @Test
        fun `runMaintenance - held task cancelled with a reason, archive table with the column - archived with it`() =
            runBlocking<Unit> {
                // Arrange
                val archive = "${table.name}_archive"
                db.sql("""CREATE TABLE "$archive" (LIKE "${table.name}" INCLUDING ALL EXCLUDING INDEXES)""")
                val refundType =
                    TaskType.withJsonPayload<Invoice>(
                        "refund-invoice",
                        holdOnEnqueueRule = HoldOnEnqueueRule.always("second pair of eyes"),
                        retention = Retention.archive(Duration.ofDays(1), archive),
                    )
                val pendenz = pendenz { register(refundType) { _, _ -> } }
                val id = pendenz.enqueue(refundType, Invoice("R-1")) { createdBy = "ada" }
                pendenz.cancel(id, reason = "duplicate claim")
                clock.advance(Duration.ofDays(2))

                // Act
                val archived = pendenz.runMaintenance()

                // Assert
                assertThat(archived).isEqualTo(1)
                assertThat(pendenz.find(id)).isNull()
                assertThat(db.string("""SELECT status_reason FROM "$archive" WHERE id = $id"""))
                    .isEqualTo("duplicate claim")
            }
    }

    @Nested
    inner class HandOver {
        @Test
        fun `hand over - reason longer than the column takes - a failed attempt with the refusal as its error`() =
            runBlocking<Unit> {
                // Arrange
                db.sql("""ALTER TABLE "${table.name}" ALTER COLUMN status_reason TYPE varchar(20)""")
                val checkType = TaskType.withJsonPayload<Invoice>("check-invoice", retryPolicy = NoRetryPolicy)
                val pendenz =
                    pendenz {
                        register(
                            checkType,
                        ) { _, _ -> throw HandOverException("total 120.00 does not match lines 112.00") }
                    }
                val id = pendenz.enqueue(checkType, Invoice("R-1"))

                // Act
                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.FAILED)
                assertThat(task.attempts).isEqualTo(1)
                assertThat(task.statusReason).isNull()
                assertThat(task.lastError).contains("could not be recorded")
            }

        @Test
        fun `hand over - reason as long as the column takes - ON_HOLD with the reason`() =
            runBlocking<Unit> {
                // Arrange
                db.sql("""ALTER TABLE "${table.name}" ALTER COLUMN status_reason TYPE varchar(20)""")
                val checkType = TaskType.withJsonPayload<Invoice>("check-invoice", retryPolicy = NoRetryPolicy)
                val pendenz =
                    pendenz { register(checkType) { _, _ -> throw HandOverException("total does not match") } }
                val id = pendenz.enqueue(checkType, Invoice("R-1"))

                // Act
                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(task.statusReason).isEqualTo("total does not match")
            }
    }

    /** The status reason and the error of the row, read with SQL. */
    private fun columns(id: Long): Pair<String?, String?> {
        val row = """FROM "${table.name}" WHERE id = $id"""
        return db.string("SELECT status_reason $row") to db.string("SELECT last_error $row")
    }

    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            clock(clock)
            configure()
        }

    companion object {
        private val retryAfterAMinute =
            ExponentialBackoffRetryPolicy(maxAttempts = 5, initialDelay = Duration.ofMinutes(1), jitter = 0.0)

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
