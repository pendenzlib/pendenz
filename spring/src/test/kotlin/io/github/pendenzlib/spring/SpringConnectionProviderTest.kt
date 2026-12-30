package io.github.pendenzlib.spring

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.connection.TransactionTimeLimit
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.spring.testing.Billing.Invoice
import io.github.pendenzlib.spring.testing.Billing.SEND_INVOICE_TYPE
import io.github.pendenzlib.spring.testing.Invoices
import io.github.pendenzlib.spring.testing.Jpa
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.SessionDefaultDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

class SpringConnectionProviderTest {
    private val dataSource = db.dataSource
    private val transactionManager = DataSourceTransactionManager(dataSource)
    private lateinit var table: TaskTable<Long>
    private lateinit var invoices: Invoices

    @BeforeEach
    fun createTables() {
        table = db.createTable("spring")
        invoices = Invoices(db)
    }

    private fun pendenz(
        provider: SpringConnectionProvider = SpringConnectionProvider(dataSource, transactionManager),
        listener: TaskListener<Long> = object : TaskListener<Long> {},
    ): Pendenz<Long> =
        Pendenz
            .builder(table)
            .connectionProvider(provider)
            .listener(listener)
            .register(SEND_INVOICE_TYPE) { _, _ -> }
            .build()

    /** Records the ids of enqueued tasks. */
    private class Enqueued : TaskListener<Long> {
        val ids = CopyOnWriteArrayList<Long>()

        override fun onEnqueued(
            id: Long,
            taskType: String,
        ) {
            ids += id
        }
    }

    private fun tasks(): Long = db.count("SELECT count(*) FROM ${table.name}")

    private fun <T> inTransaction(
        manager: PlatformTransactionManager = transactionManager,
        configure: TransactionTemplate.() -> Unit = {},
        block: (TransactionStatus) -> T,
    ): T? = TransactionTemplate(manager).apply(configure).execute(block)

    @Nested
    inner class OwnTransaction {
        @Test
        fun `transaction - none of Spring, every thread of the IO dispatcher blocked - runs all the same`() =
            runBlocking<Unit> {
                // Arrange
                val threadCount = maxOf(DEFAULT_IO_THREAD_COUNT, Runtime.getRuntime().availableProcessors())
                val blocked = CountDownLatch(threadCount)
                val release = CountDownLatch(1)
                val blockers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                repeat(threadCount) {
                    blockers.launch {
                        blocked.countDown()
                        release.await()
                    }
                }
                check(blocked.await(10, TimeUnit.SECONDS)) { "the threads of the IO dispatcher are not all blocked" }
                val provider = SpringConnectionProvider(dataSource, transactionManager)

                try {
                    // Act
                    val transaction = blockers.async(Dispatchers.Default) { provider.runInTransaction { !it.isClosed } }

                    // Assert
                    assertThat(withTimeoutOrNull(5_000) { transaction.await() }).isTrue()
                } finally {
                    release.countDown()
                }
            }
    }

    /** The time limit a worker gives its transactions (ADR 0084). */
    @Nested
    inner class TimeLimit {
        private val provider = SpringConnectionProvider(dataSource, transactionManager)
        private val limit = TransactionTimeLimit(Duration.ofSeconds(20))

        private fun readTimeout(connection: Connection): String =
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT current_setting('statement_timeout')").use { rows ->
                    check(rows.next()) { "no setting" }
                    rows.getString(1)
                }
            }

        @Test
        fun `transaction - none of Spring, limit in the context - the limit is in effect`() =
            runBlocking<Unit> {
                val timeout = withContext(limit) { provider.runInTransaction { readTimeout(it) } }

                assertThat(timeout).isEqualTo("20s")
            }

        @Test
        fun `transaction - inside one of Spring, limit in the context - keeps the setting of the application`() {
            val timeout =
                inTransaction { runBlocking { withContext(limit) { provider.runInTransaction { readTimeout(it) } } } }

            assertThat(timeout).isEqualTo("0")
        }
    }

    /** The isolation level of own and of joined transactions (ADR 0080). */
    @Nested
    inner class IsolationLevel {
        private val sessions = SessionDefaultDataSource(dataSource, Connection.TRANSACTION_REPEATABLE_READ)
        private val manager = DataSourceTransactionManager(sessions)
        private val provider = SpringConnectionProvider(sessions, manager)

        @Test
        fun `transaction - none of Spring, sessions default to REPEATABLE READ - runs at READ COMMITTED`() =
            runBlocking<Unit> {
                val level = provider.runInTransaction { it.transactionIsolation }

                assertThat(level).isEqualTo(Connection.TRANSACTION_READ_COMMITTED)
            }

        @Test
        fun `enqueue - inside a REPEATABLE READ transaction that has read - joins it, the level stays`() {
            // Arrange
            val pendenz = pendenz(provider)

            // Act
            val level =
                inTransaction(manager) {
                    runBlocking {
                        provider.runInTransaction { connection -> readSomething(connection) }
                        pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0103"))
                        provider.runInTransaction { it.transactionIsolation }
                    }
                }

            // Assert
            assertThat(level).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ)
            assertThat(tasks()).isEqualTo(1)
        }

        @Test
        fun `enqueue - key committed since the snapshot of a REPEATABLE READ transaction - throws, no second task`() {
            // Arrange
            val pendenz = pendenz(provider)
            val elsewhere = pendenz()
            val enqueueLate =
                ThrowingCallable {
                    inTransaction(manager) {
                        runBlocking {
                            provider.runInTransaction { connection -> readSomething(connection) }
                            withContext(Dispatchers.IO) { elsewhere.enqueueOnce() }
                            pendenz.enqueueOnce()
                        }
                    }
                }

            // Act
            assertThatThrownBy(enqueueLate).hasStackTraceContaining("could not serialize access")

            // Assert
            assertThat(tasks()).isEqualTo(1)
        }

        private suspend fun Pendenz<Long>.enqueueOnce(): Long =
            enqueue(SEND_INVOICE_TYPE, Invoice("2026-0104")) { idempotencyKey = "2026-0104" }

        private fun readSomething(connection: Connection) =
            connection.createStatement().use { it.execute("SELECT count(*) FROM ${table.name}") }
    }

    @Nested
    inner class ListenerEvents {
        @Test
        fun `enqueue - caller's transaction commits - the listener hears of the task after the commit, not before`() {
            // Arrange
            val enqueued = Enqueued()
            val pendenz = pendenz(listener = enqueued)

            // Act
            val (id, heardBeforeCommit) =
                inTransaction {
                    val id = runBlocking { pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0101")) }
                    id to enqueued.ids.toList()
                }!!

            // Assert
            assertThat(heardBeforeCommit).isEmpty()
            assertThat(enqueued.ids).containsExactly(id)
        }

        @Test
        fun `enqueue - caller's transaction rolls back - the listener hears nothing`() {
            // Arrange
            val enqueued = Enqueued()
            val pendenz = pendenz(listener = enqueued)

            // Act
            inTransaction { status ->
                runBlocking { pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0102")) }
                status.setRollbackOnly()
            }

            // Assert
            assertThat(tasks()).isZero()
            assertThat(enqueued.ids).isEmpty()
        }

        @Test
        fun `enqueue - outside a transaction - the listener hears of the task when enqueue returns`() =
            runBlocking<Unit> {
                // Arrange
                val enqueued = Enqueued()
                val pendenz = pendenz(listener = enqueued)

                val id = pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0103"))

                assertThat(enqueued.ids).containsExactly(id)
            }
    }

    @Nested
    inner class JoiningTransactions {
        @Test
        fun `enqueue - caller's transaction rolls back - leaves neither the invoice nor the task`() {
            // Arrange
            val pendenz = pendenz()

            // Act
            inTransaction { status ->
                invoices.store(dataSource, "2026-0001")
                runBlocking { pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0001")) }
                status.setRollbackOnly()
            }

            // Assert
            assertThat(invoices.count()).isZero()
            assertThat(tasks()).isZero()
        }

        @Test
        fun `enqueue - caller's transaction commits - stores the invoice and the task together`() {
            // Arrange
            val pendenz = pendenz()

            // Act
            inTransaction {
                invoices.store(dataSource, "2026-0002")
                runBlocking { pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0002")) }
            }

            // Assert
            assertThat(invoices.count()).isOne()
            assertThat(tasks()).isOne()
        }

        @Test
        fun `enqueue - unregistered type refused, caught by the caller - the invoice commits, without a task`() {
            // Arrange
            val pendenz = pendenz()
            val archiveInvoiceType = TaskType.withJsonPayload<Invoice>("archive-invoice")

            // Act
            val refused =
                inTransaction {
                    invoices.store(dataSource, "2026-0003")
                    runCatching {
                        runBlocking { pendenz.enqueue(archiveInvoiceType, Invoice("2026-0003")) }
                    }.exceptionOrNull()
                }

            // Assert
            assertThat(refused).isInstanceOf(IllegalArgumentException::class.java)
            assertThat(invoices.count()).isOne()
            assertThat(tasks()).isZero()
        }

        @Test
        fun `enqueue - JPA transaction rolls back - leaves neither the invoice nor the task`() {
            // Arrange
            val jpaManager = Jpa.transactionManager(jpa)
            val pendenz = pendenz(SpringConnectionProvider(dataSource, jpaManager))

            // Act
            inTransaction(jpaManager) { status ->
                invoices.storeWithJpa(jpa, "2026-0004")
                runBlocking { pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0004")) }
                status.setRollbackOnly()
            }

            // Assert
            assertThat(invoices.count()).isZero()
            assertThat(tasks()).isZero()
        }

        @Test
        fun `enqueue - JPA transaction commits - stores the invoice and the task together`() {
            // Arrange
            val jpaManager = Jpa.transactionManager(jpa)
            val pendenz = pendenz(SpringConnectionProvider(dataSource, jpaManager))

            // Act
            inTransaction(jpaManager) {
                invoices.storeWithJpa(jpa, "2026-0005")
                runBlocking { pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0005")) }
            }

            // Assert
            assertThat(invoices.count()).isOne()
            assertThat(tasks()).isOne()
        }

        @Test
        fun `enqueue - transaction-aware proxy on the provider's side only - joins the transaction`() {
            // Arrange
            val proxy = TransactionAwareDataSourceProxy(dataSource)
            val pendenz = pendenz(SpringConnectionProvider(proxy, transactionManager))

            // Act
            inTransaction { status ->
                runBlocking { pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0006")) }
                status.setRollbackOnly()
            }

            // Assert
            assertThat(tasks()).isZero()
        }
    }

    /** An application that records who cancelled a task in the transaction of the cancel. */
    @Nested
    inner class OperatorInterventions {
        private lateinit var recordTable: String

        @BeforeEach
        fun createRecordTable() {
            recordTable = db.uniqueName("operation")
            db.sql("CREATE TABLE $recordTable (task_id bigint NOT NULL, actor text NOT NULL)")
        }

        private fun record(
            taskId: Long,
            actor: String?,
        ) = JdbcTemplate(dataSource).update("INSERT INTO $recordTable (task_id, actor) VALUES (?, ?)", taskId, actor)

        private fun readActors(): List<String?> =
            JdbcTemplate(dataSource).queryForList("SELECT actor FROM $recordTable", String::class.java)

        @Test
        fun `cancel - recorded in the caller's transaction, which commits - keeps the cancel and the actor`() {
            // Arrange
            val pendenz = pendenz()
            val id = runBlocking { pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0201")) }

            // Act
            inTransaction { if (runBlocking { pendenz.cancel(id, actor = "Ada") }) record(id, "Ada") }

            // Assert
            assertThat(runBlocking { pendenz.find(id) }?.status).isEqualTo(TaskStatus.CANCELLED)
            assertThat(readActors()).containsExactly("Ada")
        }

        @Test
        fun `cancel - the record in the caller's transaction is refused - the task stays PENDING`() {
            // Arrange
            val pendenz = pendenz()
            val id = runBlocking { pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0202")) }

            // Act
            assertThatThrownBy { inTransaction { if (runBlocking { pendenz.cancel(id) }) record(id, null) } }
                .isInstanceOf(DataIntegrityViolationException::class.java)

            // Assert
            assertThat(runBlocking { pendenz.find(id) }?.status).isEqualTo(TaskStatus.PENDING)
            assertThat(readActors()).isEmpty()
        }
    }

    @Nested
    inner class OwnTransactions {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        @AfterEach
        fun stopScope() = scope.cancel()

        @Test
        fun `enqueue - no transaction active - commits the task at once`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()

                // Act
                pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0007"))

                // Assert
                assertThat(tasks()).isOne()
            }

        @Test
        fun `worker - task enqueued in a committed transaction - runs it in transactions of its own`() {
            // Arrange
            val pendenz = pendenz()
            val id = inTransaction { runBlocking { pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0008")) } }!!

            // Act
            pendenz.startWorker(scope, WorkerOptions(pollInterval = Duration.ofMillis(50)))

            // Assert
            await atMost Duration.ofSeconds(10) untilAsserted {
                assertThat(runBlocking { pendenz.find(id) }?.status).isEqualTo(TaskStatus.SUCCEEDED)
            }
        }
    }

    @Nested
    inner class Reads {
        @Test
        fun `find - inside a read-only transaction - joins it and reads the task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0010"))

                val found = inTransaction(configure = { isReadOnly = true }) { runBlocking { pendenz.find(id) } }

                assertThat(found?.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `read cycles - cycle started in the same open transaction - is in the list before the commit`() {
            // Arrange
            val cycles = CycleTable(IdType.BIGINT, name = "${table.name}_cycle")
            db.sql(PostgresDdlGenerator.createCycleTable(cycles))
            val pendenz =
                Pendenz
                    .builder(table)
                    .connectionProvider(SpringConnectionProvider(dataSource, transactionManager))
                    .enableCycles(cycles)
                    .register(SEND_INVOICE_TYPE) { _, _ -> }
                    .build()

            // Act
            val (started, listed) =
                inTransaction {
                    runBlocking {
                        val id =
                            pendenz.cycles.start(
                                SEND_INVOICE_TYPE,
                                CycleTaskDefinition.of(listOf(Invoice("2026-0011"))),
                            )
                        id to pendenz.cycles.read().map { it.id }
                    }
                }!!

            // Assert
            assertThat(listed).containsExactly(started)
        }
    }

    @Nested
    inner class Refusals {
        @Test
        fun `enqueue - read-only transaction - throws IllegalStateException naming it`() {
            // Arrange
            val pendenz = pendenz()

            // Act
            val thrown =
                runCatching {
                    inTransaction(configure = { isReadOnly = true }) {
                        runBlocking { pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0009")) }
                    }
                }.exceptionOrNull()

            // Assert
            assertThat(
                thrown,
            ).isInstanceOf(IllegalStateException::class.java).hasMessageContaining("that is not read-only")
            assertThat(tasks()).isZero()
        }

        @Test
        fun `enqueue - transaction over another data source - throws IllegalStateException, stores nothing`() {
            // Arrange
            val pendenz = pendenz()
            val otherManager = DataSourceTransactionManager(otherDataSource())

            // Act
            val thrown =
                runCatching {
                    inTransaction(
                        otherManager,
                    ) { runBlocking { pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0010")) } }
                }.exceptionOrNull()

            // Assert
            assertThat(thrown)
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("another")
                .hasMessageContaining("enqueue outside this transaction")
            assertThat(tasks()).isZero()
        }
    }

    @Nested
    inner class Construction {
        @Test
        fun `construction - manager over another data source - throws IllegalStateException`() {
            // Arrange
            val manager = DataSourceTransactionManager(otherDataSource())

            // Act
            val construction = ThrowingCallable { SpringConnectionProvider(dataSource, manager) }

            // Assert
            assertThatThrownBy(construction)
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("same data source")
        }

        @Test
        fun `construction - manager binding no JDBC connection, such as JTA - throws IllegalStateException`() {
            // Arrange
            val manager =
                object : PlatformTransactionManager {
                    override fun getTransaction(definition: TransactionDefinition?): TransactionStatus = error("unused")

                    override fun commit(status: TransactionStatus) = Unit

                    override fun rollback(status: TransactionStatus) = Unit
                }

            // Act
            val construction = ThrowingCallable { SpringConnectionProvider(dataSource, manager) }

            // Assert
            assertThatThrownBy(construction)
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("JTA")
        }
    }

    /** A second data source for the same database, a different object, as a second pool would be. */
    private fun otherDataSource(): DataSource =
        PostgresDatabase.Access(db.jdbcUrl, db.username, db.password).dataSource()

    companion object {
        /** The threads of `Dispatchers.IO` unless the machine has more processors. */
        private const val DEFAULT_IO_THREAD_COUNT = 64

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()

        /** One entity manager factory for the whole class; Hibernate takes a while to start. */
        private val jpa by lazy { Jpa.entityManagerFactory(db.dataSource) }
    }
}
