package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.connection.DataSourceConnectionProvider
import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.TaskColumnMapping
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.NewCycle
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.TaskStoreContractTest
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.claim
import io.github.pendenzlib.testing.claimFromGroup
import io.github.pendenzlib.testing.createJdbcStore
import io.github.pendenzlib.testing.lockTasksWithExpiredLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.sql.SQLException
import java.time.Instant

class JdbcTaskStoreTest : TaskStoreContractTest() {
    private lateinit var table: TaskTable<Long>
    private val now = Instant.parse("2026-10-25T09:00:00Z")
    private val jsonColumn = listOf(PayloadColumn("payload", SqlType.JSONB))

    override fun newStore(): TaskStore<Long> {
        table = db.createTable()
        return db.createJdbcStore(table, jsonColumn)
    }

    override fun createArchiveTable(): String {
        val archive = "${table.name}_archive"
        db.sql("""CREATE TABLE "$archive" (LIKE "${table.name}" INCLUDING ALL EXCLUDING INDEXES)""")
        return archive
    }

    override fun archivedCount(archiveTable: String): Long = db.count("""SELECT count(*) FROM "$archiveTable"""")

    @Test
    fun `construction - payload column named like a queue column - throws IllegalArgumentException naming it`() {
        // Arrange
        val clashing = listOf(PayloadColumn("priority", SqlType.INTEGER))
        val provider = DataSourceConnectionProvider(db.dataSource)

        val attempt = ThrowingCallable { JdbcTaskStore(TaskTable(IdType.BIGINT, "refund"), provider, clashing) }

        assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("priority")
    }

    @Test
    fun `insert - payload with a column the store does not have - throws IllegalArgumentException naming it`() =
        runBlocking<Unit> {
            // Arrange
            val store = newStore()
            val now = Instant.parse("2026-10-25T09:00:00Z")
            val columns = mapOf("payload" to "{}", "amount" to 42)
            val task = NewTask<Long>(null, "refund", columns, now, TaskStatus.PENDING, now)

            val thrown = catchThrowable { runBlocking { store.runInTransaction { store.insert(it, task).id } } }

            assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("amount")
        }

    @Test
    fun `insertAll - one payload with a column the store does not have - throws, stores none`() =
        runBlocking<Unit> {
            // Arrange
            val store = newStore()
            val payloads = listOf(mapOf("payload" to "{}"), mapOf("payload" to "{}", "amount" to 42))
            val tasks = payloads.map { NewTask<Long>(null, "refund", it, now, TaskStatus.PENDING, now) }

            val thrown = catchThrowable { runBlocking { store.runInTransaction { store.insertAll(it, tasks) } } }

            // Assert
            assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("amount")
            assertThat(db.count("""SELECT count(*) FROM "${table.name}"""")).isZero()
        }

    @Test
    fun `find - provenance written by hand with a number and an object - reads them as their JSON text`() =
        runBlocking<Unit> {
            // Arrange
            val store = newStore()
            val now = Instant.parse("2026-10-25T09:00:00Z")
            val id =
                store.runInTransaction {
                    store
                        .insert(
                            it,
                            NewTask(null, "summarise", mapOf("payload" to "{}"), now, TaskStatus.SUCCEEDED, now),
                        ).id
                }
            db.sql(
                """UPDATE "${table.name}" SET provenance = '{"model": "small", "tokens": 1200, "cost": {"eur": 2}}'
                   WHERE id = $id""",
            )

            val record = store.runInTransaction { store.find(it, id) }!!

            assertThat(record.provenance).containsExactlyInAnyOrderEntriesOf(
                mapOf("model" to "small", "tokens" to "1200", "cost" to """{"eur":2}"""),
            )
        }

    @Test
    fun `acquireClaimLock - same table spelled with and without its schema - the second waits for the first`() =
        runBlocking<Unit> {
            // Arrange: one deployment names the table bare, the other with its schema
            val bare = newStore()
            val limits = ResourceLimitTable(name = "${table.name}_limit")
            val provider = DataSourceConnectionProvider(db.dataSource)
            val qualified =
                JdbcTaskStore(
                    TaskTable(IdType.BIGINT, "public.${table.name}"),
                    provider,
                    jsonColumn,
                    limitTable = limits,
                )
            db.dataSource.connection.use { first ->
                first.autoCommit = false
                bare.resourceLimits!!.acquireClaimLock(bare.wrapConnection(first))

                // Act: on its own thread, so a lock that is not shared shows as a claim that does not wait
                val second =
                    async(
                        Dispatchers.IO,
                    ) { qualified.runInTransaction { qualified.resourceLimits!!.acquireClaimLock(it) } }

                // Assert: a fixed wait, to show the second does not get the lock while the first holds it
                assertThat(withTimeoutOrNull(500) { second.await() }).isNull()
                first.rollback()
                assertThat(withTimeoutOrNull(5_000) { second.await() }).isEqualTo(Unit)
            }
        }

    @Test
    fun `promote - a due row locked by another transaction - promotes the others without waiting`() =
        runBlocking<Unit> {
            // Arrange: an operator's transaction holds one of two due scheduled rows
            val store = newStore()
            val due = Instant.parse("2026-10-25T09:00:00Z")
            val scheduled = { NewTask<Long>(null, "greet", mapOf("payload" to "{}"), due, TaskStatus.SCHEDULED, due) }
            val held = store.runInTransaction { store.insert(it, scheduled()).id }
            val free = store.runInTransaction { store.insert(it, scheduled()).id }
            db.dataSource.connection.use { operator ->
                operator.autoCommit = false
                operator.createStatement().use {
                    it.execute(
                        """SELECT 1 FROM "${table.name}" WHERE id = $held FOR UPDATE""",
                    )
                }

                // Act: on its own thread, so a promotion that waits for the lock fails the test instead of hanging
                val promoting =
                    async(Dispatchers.IO) {
                        store.runInTransaction { store.promote(it, listOf(held, free), due.plusSeconds(1)) }
                    }
                val promoted = withTimeoutOrNull(5_000) { promoting.await() }
                operator.rollback()

                // Assert
                assertThat(promoted).describedAs("promote waited for the locked row").isEqualTo(1)
                assertThat(store.runInTransaction { store.find(it, free) }!!.status).isEqualTo(TaskStatus.PENDING)
                assertThat(store.runInTransaction { store.find(it, held) }!!.status).isEqualTo(TaskStatus.SCHEDULED)
                promoting.await()
            }
        }

    @Test
    fun `claim - the oldest due row locked by another transaction - claims the next without waiting`() =
        runBlocking<Unit> {
            // Arrange
            val store = newStore()
            val (held, free) = store.insertTwo(TaskStatus.PENDING)

            val claimed =
                whileRowIsHeld(held) {
                    store.runInTransaction { store.claim(it, "w1", setOf("greet"), 2, now) }.map { it.id }
                }

            assertThat(claimed).describedAs("claim waited for the locked row").containsExactly(free)
        }

    @Test
    fun `lockTasksWithExpiredLock - a row locked by another transaction - returns the other without waiting`() =
        runBlocking<Unit> {
            // Arrange
            val store = newStore()
            val (held, free) = store.insertTwo(TaskStatus.PENDING)
            store.runInTransaction { store.claim(it, "dead-worker", setOf("greet"), 2, now, now.plusSeconds(60)) }

            val expired =
                whileRowIsHeld(held) {
                    store
                        .runInTransaction {
                            store.lockTasksWithExpiredLock(it, setOf("greet"), now.plusSeconds(61), 10, emptyList())
                        }.map { it.task.id }
                }

            assertThat(expired).describedAs("the read waited for the locked row").containsExactly(free)
        }

    @Test
    fun `archiveFinished - a row locked by another transaction - moves the other without waiting`() =
        runBlocking<Unit> {
            // Arrange
            val store = newStore()
            val archive = createArchiveTable()
            val (held, _) = store.insertTwo(TaskStatus.SUCCEEDED)

            val moved =
                whileRowIsHeld(held) {
                    store.runInTransaction { store.archiveFinished(it, "greet", now.plusSeconds(1), 10, archive) }
                }

            assertThat(moved).describedAs("archiving waited for the locked row").isOne()
        }

    @Test
    fun `finishCycles - cycle with an open task beside a finishable one - only the finishable row is locked`() =
        runBlocking<Unit> {
            // Arrange
            val store = newStore()
            val cycles = store.cycles!!
            val now = Instant.parse("2026-10-25T09:00:00Z")
            val (open, done) =
                store.runInTransaction { transaction ->
                    List(
                        2,
                    ) { cycles.insertCycle(transaction, NewCycle.started(null, "invoice-run", "October", now, "ops")) }
                }
            val task = { cycle: Long, status: TaskStatus ->
                NewTask<Long>(
                    null,
                    "greet",
                    mapOf("payload" to "{}"),
                    now,
                    status,
                    now,
                    lane = CycleLaneCodec.encode(cycle),
                )
            }
            store.runInTransaction { transaction ->
                store.insert(transaction, task(open, TaskStatus.PENDING))
                store.insert(transaction, task(done, TaskStatus.SUCCEEDED))
            }

            // Act: the sweep's transaction stays open while another connection asks for each row
            val free =
                store.runInTransaction { transaction ->
                    cycles.finishCycles(transaction, now)
                    listOf(open, done).map { lockableElsewhere(it) }
                }

            assertThat(free).containsExactly(true, false)
        }

    private suspend fun TaskStore<Long>.insertTwo(status: TaskStatus): List<Long> =
        runInTransaction { transaction ->
            List(2) { insert(transaction, NewTask(null, "greet", mapOf("payload" to "{}"), now, status, now)).id }
        }

    /** What [action] returns while another transaction holds the row lock of the task [id]; null when it waits. */
    private suspend fun <T> whileRowIsHeld(
        id: Long,
        action: suspend () -> T,
    ): T? =
        coroutineScope {
            db.dataSource.connection.use { operator ->
                operator.autoCommit = false
                operator.createStatement().use {
                    it.execute("""SELECT 1 FROM "${table.name}" WHERE id = $id FOR UPDATE""")
                }
                val acting = async(Dispatchers.IO) { action() }
                val result = withTimeoutOrNull(5_000) { acting.await() }
                operator.rollback()
                acting.await()
                result
            }
        }

    /** Whether another transaction gets the lock of the cycle row [id] at once. */
    private fun lockableElsewhere(id: Long): Boolean =
        db.dataSource.connection.use { other ->
            other.createStatement().use { statement ->
                try {
                    statement.execute("""SELECT 1 FROM "${table.name}_cycle" WHERE id = $id FOR UPDATE NOWAIT""")
                    true
                } catch (_: SQLException) {
                    false
                }
            }
        }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }

    /** What a claim returns of payloads around the bound of 100,000 bytes (ADR 0085). */
    @Nested
    inner class LargePayloads {
        private val columns =
            listOf(
                PayloadColumn("document", SqlType.JSONB),
                PayloadColumn("body", SqlType.TEXT),
                PayloadColumn("amount", SqlType.INTEGER),
            )
        private lateinit var letters: TaskTable<Long>
        private lateinit var letterStore: TaskStore<Long>

        @BeforeEach
        fun createLetterStore() {
            letters =
                db.createTable(
                    "letter",
                    TaskType.withColumnPayload<Unit>(
                        "letter",
                        columns,
                        toColumnValues = { emptyMap() },
                        toPayload = {},
                    ),
                )
            letterStore = db.createJdbcStore(letters, columns)
        }

        /** A JSON document whose text has [bytes] bytes. */
        private fun document(bytes: Int): String = "{\"text\": \"${"x".repeat(bytes - 12)}\"}"

        private suspend fun insertLetter(
            document: String?,
            body: String?,
            lane: String? = null,
        ) = letterStore.runInTransaction {
            val payload = mapOf("document" to document, "body" to body, "amount" to 42)
            letterStore.insert(
                it,
                NewTask(null, "letter", payload, now, TaskStatus.PENDING, now, lane = lane),
            )
        }

        private suspend fun claimLetter(): ClaimedTask<Long> =
            letterStore.runInTransaction { letterStore.claim(it, "w1", setOf("letter"), 1, now) }.single()

        @ParameterizedTest(name = "{0} bytes in lane {1}")
        @CsvSource("100000, , false", "100001, , true", "100000, north, false", "100001, north, true")
        fun `claimFromGroup - payload at the bound and one byte above - left out only above`(
            bytes: Int,
            lane: String?,
            isLeftOut: Boolean,
        ) = runBlocking<Unit> {
            // Arrange
            insertLetter(document(bytes), null, lane)

            // Act
            val claimed =
                letterStore
                    .runInTransaction {
                        letterStore.claimFromGroup(it, "w1", ClaimGroup(0, "letter", lane), 1, now)
                    }.single()

            // Assert
            assertThat(claimed.isPayloadLeftOut).isEqualTo(isLeftOut)
            assertThat(claimed.payload.keys).isEqualTo(if (isLeftOut) emptySet() else setOf("document", "amount"))
        }

        @ParameterizedTest(name = "{0} bytes")
        @CsvSource("100000, false", "100001, true")
        fun `claim - payload at the bound and one byte above - left out only above`(
            bytes: Int,
            isLeftOut: Boolean,
        ) = runBlocking<Unit> {
            // Arrange
            insertLetter(document(bytes), null)

            val claimed = claimLetter()

            // Assert
            assertThat(claimed.isPayloadLeftOut).isEqualTo(isLeftOut)
            assertThat(claimed.payload.keys).isEqualTo(if (isLeftOut) emptySet() else setOf("document", "amount"))
        }

        @ParameterizedTest(name = "{0} characters of text")
        @CsvSource("40000, false", "40001, true")
        fun `claim - text and JSON that reach the bound only together - left out only above`(
            characters: Int,
            isLeftOut: Boolean,
        ) = runBlocking<Unit> {
            // Arrange
            insertLetter(document(60_000), "x".repeat(characters))

            val claimed = claimLetter()

            assertThat(claimed.isPayloadLeftOut).isEqualTo(isLeftOut)
        }

        @Test
        fun `claim - 60,000 characters of two bytes each - left out`() =
            runBlocking<Unit> {
                // Arrange
                insertLetter(null, "ä".repeat(60_000))

                val claimed = claimLetter()

                assertThat(claimed.isPayloadLeftOut).isTrue()
            }

        @Test
        fun `claim - payload larger than the temporary files the server allows - claimed, left out`() =
            runBlocking<Unit> {
                // Arrange
                insertLetter(document(2_000_000), "x".repeat(2_000_000))

                // Act
                val claimed =
                    letterStore
                        .runInTransaction { transaction ->
                            transaction.jdbc.createStatement().use {
                                it.execute("SET LOCAL work_mem = '64kB'; SET LOCAL temp_file_limit = '1MB'")
                            }
                            letterStore.claim(transaction, "w1", setOf("letter"), 1, now)
                        }.single()

                // Assert
                assertThat(claimed.isPayloadLeftOut).isTrue()
            }

        @Test
        fun `readPayload - payload the claim left out - returns every column that has a value`() =
            runBlocking<Unit> {
                // Arrange
                val body = "x".repeat(200_000)
                insertLetter(null, body)
                val claimed = claimLetter()

                val payload =
                    letterStore.runInTransaction { letterStore.readPayload(it, claimed.id, claimed.version) }

                assertThat(payload).isEqualTo(mapOf("body" to body, "amount" to 42))
            }

        @Test
        fun `lockTasksWithExpiredLock - small payload - returned without it`() =
            runBlocking<Unit> {
                // Arrange
                insertLetter(document(100), "Dear Ada")
                claimLetter()
                val later = now.plusSeconds(3600)

                // Act
                val expired =
                    letterStore.runInTransaction {
                        letterStore.lockTasksWithExpiredLock(it, setOf("letter"), later, 10)
                    }

                // Assert
                assertThat(expired.single().task.payload).isEmpty()
                assertThat(expired.single().task.isPayloadLeftOut).isTrue()
            }

        @Test
        fun `construction - payload column named like the column of the claim - throws IllegalArgumentException`() {
            // Arrange
            val clashing = listOf(PayloadColumn("Payload_Left_Out", SqlType.TEXT))
            val provider = DataSourceConnectionProvider(db.dataSource)

            val attempt = ThrowingCallable { JdbcTaskStore(TaskTable(IdType.BIGINT, "refund"), provider, clashing) }

            assertThatThrownBy(attempt)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("payload_left_out")
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = ["payload_left_out", "Payload_Left_Out"])
        fun `construction - queue column named like the column of the claim - throws IllegalArgumentException`(
            name: String,
        ) {
            // Arrange
            val table = TaskTable(name = "refund", columnMapping = TaskColumnMapping(lane = name))
            val provider = DataSourceConnectionProvider(db.dataSource)

            val attempt = ThrowingCallable { JdbcTaskStore(table, provider, columns) }

            assertThatThrownBy(attempt)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("payload_left_out")
        }
    }
}
