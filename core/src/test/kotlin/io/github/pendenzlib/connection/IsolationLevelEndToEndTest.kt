package io.github.pendenzlib.connection

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.SessionDefaultDataSource
import kotlinx.coroutines.CompletableDeferred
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
import java.sql.SQLException
import java.time.Duration
import javax.sql.DataSource

/** The queue on sessions that default to another isolation level than `READ COMMITTED` (ADR 0080). */
class IsolationLevelEndToEndTest {
    @Serializable
    data class Call(
        val customer: String,
    )

    private val repeatableRead = SessionDefaultDataSource(db.dataSource, Connection.TRANSACTION_REPEATABLE_READ)

    @Nested
    inner class OwnTransactions {
        @ParameterizedTest
        @ValueSource(ints = [Connection.TRANSACTION_REPEATABLE_READ, Connection.TRANSACTION_SERIALIZABLE])
        fun `transaction - sessions default to another level - runs at READ COMMITTED for writes and reads`(
            level: Int,
        ) = runBlocking<Unit> {
            // Arrange
            val provider = DataSourceConnectionProvider(SessionDefaultDataSource(db.dataSource, level))

            // Act
            val levels =
                listOf(
                    provider.runInTransaction { it.transactionIsolation },
                    provider.runInReadTransaction { it.transactionIsolation },
                )

            assertThat(levels).containsOnly(Connection.TRANSACTION_READ_COMMITTED)
        }

        @Test
        fun `transaction - connection used again after it - has the level it came with`() =
            runBlocking<Unit> {
                // Arrange: one connection that close() leaves open, as a pool does
                db.dataSource.connection.use { pooled ->
                    pooled.transactionIsolation = Connection.TRANSACTION_SERIALIZABLE
                    val provider = DataSourceConnectionProvider(handingOut(pooled))

                    // Act
                    provider.runInTransaction { connection ->
                        connection.createStatement().use { it.execute("SELECT 1") }
                    }

                    assertThat(pooled.transactionIsolation).isEqualTo(Connection.TRANSACTION_SERIALIZABLE)
                }
            }

        @Test
        fun `transaction - connection in an open REPEATABLE READ transaction that has read - throws, block not run`() =
            runBlocking<Unit> {
                db.dataSource.connection.use { pooled ->
                    // Arrange
                    pooled.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
                    pooled.autoCommit = false
                    pooled.createStatement().use { it.execute("SELECT 1") }
                    var hasRun = false

                    // Act
                    val refused =
                        runCatching {
                            DataSourceConnectionProvider(
                                handingOut(pooled),
                            ).runInTransaction { hasRun = true }
                        }

                    // Assert
                    assertThat(refused.exceptionOrNull()).isInstanceOf(SQLException::class.java)
                    assertThat(hasRun).isFalse()
                }
            }

        private fun handingOut(pooled: Connection): DataSource =
            object : DataSource by db.dataSource {
                override fun getConnection(): Connection =
                    object : Connection by pooled {
                        override fun close() = Unit
                    }
            }
    }

    /** Two queues with a type each on one resource; the second waits for the claim lock while the first claims. */
    @Nested
    inner class SharedResource {
        private val callType = typeOn("call-partner")
        private val reportType = typeOn("report-to-partner")
        private lateinit var table: TaskTable<Long>
        private lateinit var limitTable: ResourceLimitTable
        private lateinit var rateTable: ResourceRateTable
        private lateinit var startTable: ResourceStartTable
        private val firstHasClaimed = CompletableDeferred<Unit>()
        private val firstMayReturn = CompletableDeferred<Unit>()

        private fun typeOn(name: String) =
            TaskType.withJsonPayload<Call>(
                name,
                retryPolicy = NoRetryPolicy,
                resource = TaskResourceAssignment.fromPayload({ "partner-api" }),
            )

        @BeforeEach
        fun createTables() {
            val suffix = db.uniqueSuffix()
            table = TaskTable(name = "task_$suffix")
            limitTable = ResourceLimitTable(name = "limit_$suffix")
            rateTable = ResourceRateTable(name = "rate_$suffix")
            startTable = ResourceStartTable(name = "start_$suffix")
            db.sql(PostgresDdlGenerator.createTable(table, callType))
            db.sql(PostgresDdlGenerator.createResourceLimitTable(limitTable))
            db.sql(PostgresDdlGenerator.createResourceRateTable(rateTable))
            db.sql(PostgresDdlGenerator.createResourceStartTable(startTable))
        }

        @Test
        fun `claim - limit of one, another queue commits its claim during the wait - claims nothing`() =
            runBlocking<Unit> {
                // Arrange
                val first = firstQueue()
                val second = secondQueue()
                first.resources.setLimit("partner-api", 1)
                first.enqueue(callType, Call("Ada"))
                second.enqueue(reportType, Call("Grace"))
                val running = async(Dispatchers.IO) { first.runPending() }
                withTimeout(10_000) { firstHasClaimed.await() }

                // Act
                val ran = second.runPending()

                // Assert
                assertThat(ran).isZero()
                firstMayReturn.complete(Unit)
                assertThat(running.await()).isOne()
            }

        @Test
        fun `claim - rate of one per hour, another queue commits its start during the wait - claims nothing`() =
            runBlocking<Unit> {
                // Arrange
                val first = firstQueue()
                val second = secondQueue()
                first.resources.setRate("partner-api", 1, Duration.ofHours(1))
                first.enqueue(callType, Call("Ada"))
                second.enqueue(reportType, Call("Grace"))
                val running = async(Dispatchers.IO) { first.runPending() }
                withTimeout(10_000) { firstHasClaimed.await() }

                // Act
                val ran = second.runPending()

                // Assert
                assertThat(ran).isZero()
                firstMayReturn.complete(Unit)
                assertThat(running.await()).isOne()
            }

        @Test
        fun `claim - limit of one, a queue at SERIALIZABLE commits its claim during the wait - claims nothing`() =
            runBlocking<Unit> {
                // Arrange
                val first = firstQueue(AtSerializable(DataSourceConnectionProvider(db.dataSource)))
                val second = secondQueue()
                first.resources.setLimit("partner-api", 1)
                first.enqueue(callType, Call("Ada"))
                second.enqueue(reportType, Call("Grace"))
                val running = async(Dispatchers.IO) { first.runPending() }
                withTimeout(10_000) { firstHasClaimed.await() }

                // Act
                val ran = second.runPending()

                // Assert
                assertThat(ran).isZero()
                firstMayReturn.complete(Unit)
                assertThat(running.await()).isOne()
            }

        private fun firstQueue(
            connections: ConnectionProvider = DataSourceConnectionProvider(repeatableRead),
        ): Pendenz<Long> =
            Pendenz.create(table) {
                connectionProvider(CommittingClaimLate(connections))
                enableResourceLimits(limitTable)
                enableResourceRates(rateTable, startTable)
                register(callType) { _, _ -> firstMayReturn.await() }
            }

        private fun secondQueue(): Pendenz<Long> =
            Pendenz.create(table) {
                dataSource(repeatableRead)
                enableResourceLimits(limitTable)
                enableResourceRates(rateTable, startTable)
                register(reportType) { _, _ -> }
            }

        /** A provider of an application that wraps the one of the library and keeps another level. */
        private inner class AtSerializable(
            private val inner: ConnectionProvider,
        ) : ConnectionProvider by inner {
            override suspend fun <T> runInTransaction(block: (Connection) -> T): T =
                inner.runInTransaction { connection ->
                    connection.createStatement().use { it.execute("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE") }
                    block(connection)
                }
        }

        /** Keeps the transaction of the first claim open until another one waits for the claim lock it holds. */
        private inner class CommittingClaimLate(
            private val inner: ConnectionProvider,
        ) : ConnectionProvider by inner {
            override suspend fun <T> runInTransaction(block: (Connection) -> T): T =
                inner.runInTransaction { connection ->
                    block(connection).also {
                        if (!firstHasClaimed.isCompleted && seesClaim(connection)) {
                            firstHasClaimed.complete(Unit)
                            awaitWaitingForTheClaimLock()
                        }
                    }
                }
        }

        private fun seesClaim(connection: Connection): Boolean =
            connection.createStatement().use { statement ->
                statement
                    .executeQuery("""SELECT 1 FROM "${table.name}" WHERE status = 'RUNNING'""")
                    .use { it.next() }
            }

        private fun awaitWaitingForTheClaimLock() {
            await atMost Duration.ofSeconds(10) untilAsserted {
                val waiting =
                    db.count(
                        """
                        SELECT count(*) FROM pg_stat_activity
                        WHERE wait_event_type = 'Lock' AND query LIKE '%"${table.name}"%' AND pid <> pg_backend_pid()
                        """.trimIndent(),
                    )
                assertThat(waiting).isEqualTo(1)
            }
        }
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
