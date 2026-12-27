package io.github.pendenzlib

import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** Deferrals, hand-overs and resource blocks against PostgreSQL (ADR 0035), driven by runPending on a set clock. */
class HandlerDecisionEndToEndTest {
    @Serializable
    data class Sync(
        val customer: String,
    )

    private val syncType = TaskType.withJsonPayload<Sync>("sync-customer", retryPolicy = NoRetryPolicy)
    private val clock = MutableClock(Instant.parse("2026-11-04T09:00:00Z"))
    private val inAnHour = Instant.parse("2026-11-04T10:00:00Z")
    private val ran = CopyOnWriteArrayList<String>()
    private lateinit var table: TaskTable<Long>
    private lateinit var blockTable: ResourceBlockTable

    @BeforeEach
    fun createTables() {
        table = db.createTable("decision")
        blockTable = ResourceBlockTable(db.uniqueName("block"))
        db.sql(PostgresDdlGenerator.createResourceBlockTable(blockTable))
    }

    @Nested
    inner class Outcomes {
        @Test
        fun `retry later - on PostgreSQL - SCHEDULED at that time, the attempt taken back`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> throw RetryLaterException(inAnHour, "export not ready") }
                val id = pendenz.enqueue(syncType, Sync("acme"))

                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.runAt).isEqualTo(inAnHour)
                assertThat(task.attempts).isZero()
                assertThat(task.lockedBy).isNull()
                assertThat(task.statusReason).isEqualTo("export not ready")
            }

        @Test
        fun `retry later - run time reached - promoted and run to SUCCEEDED with one attempt`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { _, _ ->
                        if (clock.now.isBefore(inAnHour)) throw RetryLaterException(inAnHour, "export not ready")
                    }
                val id = pendenz.enqueue(syncType, Sync("acme"))
                pendenz.runPending()
                clock.now = inAnHour

                // Act
                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(task.attempts).isEqualTo(1)
            }

        @Test
        fun `failed attempt - retry's run time reached - promoted and run to SUCCEEDED on the second attempt`() =
            runBlocking<Unit> {
                // Arrange
                val aMinute =
                    ExponentialBackoffRetryPolicy(maxAttempts = 2, initialDelay = Duration.ofMinutes(1), jitter = 0.0)
                val flaky = syncType.toBuilder().retryPolicy(aMinute).build()
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        clock(clock)
                        register(flaky) { context, _ -> if (context.attempt == 1) error("partner API down") }
                    }
                val id = pendenz.enqueue(flaky, Sync("acme"))
                pendenz.runPending()
                clock.now = pendenz.find(id)!!.runAt

                // Act
                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(task.attempts).isEqualTo(2)
            }

        @Test
        fun `hand over - on PostgreSQL - ON_HOLD with the reason and no finish time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> throw HandOverException("lines do not add up") }
                val id = pendenz.enqueue(syncType, Sync("acme"))

                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(task.statusReason).isEqualTo("lines do not add up")
                assertThat(task.finishedAt).isNull()
            }
    }

    @Nested
    inner class Blocks {
        @Test
        fun `resource unavailable - other task of the resource - not claimed before blocked_until, then runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = quotaUntil(inAnHour)
                pendenz.enqueue(syncType, Sync("acme")) { resource = "partner-api" }
                pendenz.enqueue(syncType, Sync("globex")) { resource = "partner-api" }
                pendenz.runPending()
                assertThat(ran).containsExactly("acme")
                clock.now = inAnHour

                pendenz.runPending()

                // Assert
                assertThat(ran).containsExactlyInAnyOrder("acme", "acme", "globex")
                assertThat(db.count("SELECT count(*) FROM ${table.name} WHERE status = 'SUCCEEDED'")).isEqualTo(2)
            }

        @Test
        fun `block - pattern row inserted by an operator with SQL - every matching resource waits`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, s -> ran += s.customer }
                db.sql(
                    "INSERT INTO ${blockTable.name} (name, blocked_until, reason) " +
                        "VALUES ('customer:%', '$inAnHour', 'maintenance window')",
                )
                pendenz.enqueue(syncType, Sync("acme")) { resource = "customer:acme" }
                pendenz.enqueue(syncType, Sync("globex")) { resource = "customer:globex" }
                pendenz.enqueue(syncType, Sync("ledger")) { resource = "ledger" }

                pendenz.runPending()

                assertThat(ran).containsExactly("ledger")
            }

        @Test
        fun `block - later report, then an earlier one - blocked_until keeps the later time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                pendenz.resources.block("partner-api", Instant.parse("2026-11-04T12:00:00Z"), "daily quota")

                pendenz.resources.block("partner-api", inAnHour, "hourly quota")

                // Assert
                val block = pendenz.resources.readBlocks().single()
                assertThat(block.blockedUntil).isEqualTo(Instant.parse("2026-11-04T12:00:00Z"))
                assertThat(block.reason).isEqualTo("daily quota")
            }

        @Test
        fun `block - earlier report, then a later one - blocked_until moves to the later time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                pendenz.resources.block("partner-api", inAnHour, "hourly quota")

                pendenz.resources.block("partner-api", Instant.parse("2026-11-04T12:00:00Z"), "daily quota")

                assertThat(
                    pendenz.resources
                        .readBlocks()
                        .single()
                        .blockedUntil,
                ).isEqualTo(Instant.parse("2026-11-04T12:00:00Z"))
            }

        @Test
        fun `block - operator deletes the row with SQL - the resource's task runs at the next poll`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, s -> ran += s.customer }
                pendenz.resources.block("partner-api", inAnHour, "quota used up")
                pendenz.enqueue(syncType, Sync("acme")) { resource = "partner-api" }
                pendenz.runPending()
                db.sql("DELETE FROM ${blockTable.name} WHERE name = 'partner-api'")

                pendenz.runPending()

                assertThat(ran).containsExactly("acme")
            }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "DELETE FROM %s WHERE name = 'partner-api'",
                "UPDATE %s SET blocked_until = '2026-11-04T08:59:00Z' WHERE name = 'partner-api'",
            ],
        )
        fun `block - operator ends it early with SQL - the task that reported it runs at the next poll`(sql: String) =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { _, s ->
                        ran += s.customer
                        if (ran.size == 1) throw ResourceUnavailableException(inAnHour, "quota used up")
                    }
                val id = pendenz.enqueue(syncType, Sync("acme")) { resource = "partner-api" }
                pendenz.runPending()
                db.sql(sql.format(blockTable.name))

                pendenz.runPending()

                // Assert
                assertThat(ran).containsExactly("acme", "acme")
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `unblock - another transaction deletes both rows in the other order - both end, no deadlock`() =
            runBlocking<Unit> {
                // Arrange: the other transaction holds the handler's row, as a sweep does that has reached it first
                val pendenz = pendenz { _, _ -> }
                pendenz.resources.block("shop_1", inAnHour, "maintenance window")
                pendenz.resources.block("shop\\_1", inAnHour, "quota used up")
                db.dataSource.connection.use { other ->
                    other.autoCommit = false
                    other.deleteBlock("shop\\_1")

                    // Act
                    val lifted = async(Dispatchers.IO) { pendenz.resources.unblock("shop_1") }
                    await atMost Duration.ofSeconds(10) untilAsserted {
                        assertThat(db.count(WAITING_DELETES.format(blockTable.name))).isOne()
                    }
                    other.deleteBlock("shop_1")
                    other.commit()

                    // Assert
                    assertThat(lifted.await()).isTrue()
                    assertThat(pendenz.resources.readBlocks()).isEmpty()
                }
            }

        private fun Connection.deleteBlock(name: String) {
            createStatement().use { it.executeUpdate("DELETE FROM ${blockTable.name} WHERE name = '$name'") }
        }

        @Test
        fun `runMaintenance - block whose time has passed - its row is deleted`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> }
                pendenz.resources.block("partner-api", inAnHour, "quota used up")
                clock.now = inAnHour

                pendenz.runMaintenance()

                assertThat(db.count("SELECT count(*) FROM ${blockTable.name}")).isZero()
            }

        @Test
        fun `resource unavailable - task cancelled by an operator meanwhile - outcome dropped, no block written`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz { ctx, _ ->
                        db.sql(
                            "UPDATE ${table.name} SET status = 'CANCELLED', version = version + 1 WHERE id = ${ctx.id}",
                        )
                        throw ResourceUnavailableException(inAnHour, "quota used up")
                    }
                pendenz.enqueue(syncType, Sync("acme")) { resource = "partner-api" }

                pendenz.runPending()

                assertThat(db.count("SELECT count(*) FROM ${blockTable.name}")).isZero()
            }

        @Test
        fun `resource unavailable - 200 underscores, generated tables - PENDING, the block is written`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = quotaUntil(inAnHour)
                val id = pendenz.enqueue(syncType, Sync("acme")) { resource = "_".repeat(200) }

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
                assertThat(db.count("SELECT count(*) FROM ${blockTable.name}")).isOne()
            }

        @Test
        fun `resource unavailable - escaped name too long for the block table - FAILED, no block written`() =
            runBlocking<Unit> {
                // Arrange
                db.sql("ALTER TABLE ${blockTable.name} ALTER COLUMN name TYPE varchar(200)")
                val pendenz = quotaUntil(inAnHour)
                val id = pendenz.enqueue(syncType, Sync("acme")) { resource = "_".repeat(6) + "a".repeat(189) }

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.FAILED)
                assertThat(db.count("SELECT count(*) FROM ${blockTable.name}")).isZero()
            }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "CREATE UNIQUE INDEX ON %1${'$'}s (resource) WHERE status = 'PENDING'",
                "CREATE FUNCTION %1${'$'}s_refuse() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN RAISE EXCEPTION ''this row is closed''; END'; " +
                    "CREATE TRIGGER refuse BEFORE UPDATE ON %1${'$'}s FOR EACH ROW " +
                    "WHEN (OLD.status = 'RUNNING' AND NEW.status = 'PENDING') EXECUTE FUNCTION %1${'$'}s_refuse()",
                // Refuses the first deferral as well; a sequence keeps its count when the write is rolled back
                "CREATE SEQUENCE %1${'$'}s_tries; " +
                    "CREATE FUNCTION %1${'$'}s_refuse() RETURNS trigger LANGUAGE plpgsql AS " +
                    "'BEGIN IF NEW.status = ''PENDING'' OR nextval(''%1${'$'}s_tries'') = 1 THEN " +
                    "RAISE EXCEPTION ''this row is closed''; END IF; RETURN NEW; END'; " +
                    "CREATE TRIGGER refuse BEFORE UPDATE ON %1${'$'}s FOR EACH ROW " +
                    "WHEN (OLD.status = 'RUNNING') EXECUTE FUNCTION %1${'$'}s_refuse()",
            ],
        )
        fun `resource unavailable - table refuses the row as PENDING - SCHEDULED at the given time, block written`(
            rule: String,
        ) = runBlocking<Unit> {
            // Arrange: the other task of the resource is enqueued while the first one runs
            db.sql(rule.format(table.name))
            lateinit var pendenz: Pendenz<Long>
            pendenz =
                pendenz { _, s ->
                    ran += s.customer
                    if (s.customer == "acme") {
                        pendenz.enqueue(syncType, Sync("globex")) { resource = "partner-api" }
                        throw ResourceUnavailableException(inAnHour, "quota used up")
                    }
                }
            val id = pendenz.enqueue(syncType, Sync("acme")) { resource = "partner-api" }

            // Act: far below half the lock timeout, for which a refusal by a trigger is repeated
            withTimeout(10_000) { pendenz.runPending() }

            // Assert
            val task = pendenz.find(id)!!
            assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
            assertThat(task.runAt).isEqualTo(inAnHour)
            assertThat(task.statusReason).isEqualTo("quota used up")
            assertThat(task.attempts).isZero()
            assertThat(pendenz.resources.readBlocks().map { it.name }).containsExactly("partner-api")
            assertThat(ran).containsExactly("acme")
        }

        @Test
        fun `resource unavailable - blocks not enabled - the task is deferred, the next one of the resource runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = quotaUntil(inAnHour, blocks = false)
                val first = pendenz.enqueue(syncType, Sync("acme")) { resource = "partner-api" }
                pendenz.runPending()
                pendenz.enqueue(syncType, Sync("globex")) { resource = "partner-api" }

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(first)!!.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(ran).containsExactly("acme", "globex")
            }

        @Test
        fun `block - resource limits enabled too - the blocked resource waits, a limited one still runs`() =
            runBlocking<Unit> {
                // Arrange
                val limitTable = ResourceLimitTable(db.uniqueName("limit"))
                db.sql(PostgresDdlGenerator.createResourceLimitTable(limitTable))
                val pendenz = pendenz(limitTable) { _, s -> ran += s.customer }
                pendenz.resources.setLimit("ledger", 1)
                pendenz.resources.block("partner-api", inAnHour, "quota used up")
                pendenz.enqueue(syncType, Sync("acme")) { resource = "partner-api" }
                pendenz.enqueue(syncType, Sync("globex")) { resource = "ledger" }

                pendenz.runPending()

                assertThat(ran).containsExactly("globex")
            }
    }

    /** A partner API whose quota is used up until [until]: every call before then reports it. */
    private fun quotaUntil(
        until: Instant,
        blocks: Boolean = true,
    ): Pendenz<Long> =
        pendenz(blocks = blocks) { _, s ->
            ran += s.customer
            if (clock.now.isBefore(until)) throw ResourceUnavailableException(until, "quota used up")
        }

    private fun pendenz(
        limitTable: ResourceLimitTable? = null,
        blocks: Boolean = true,
        handler: TaskHandler<Long, Sync>,
    ): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            clock(clock)
            if (blocks) enableResourceBlocks(blockTable)
            if (limitTable != null) enableResourceLimits(limitTable)
            register(syncType, handler)
        }

    companion object {
        /** Counts the statements that wait for a row of the block table named by `%s`. */
        private const val WAITING_DELETES =
            "SELECT count(*) FROM pg_stat_activity " +
                "WHERE wait_event_type = 'Lock' AND query LIKE 'DELETE FROM%%%s%%'"

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
