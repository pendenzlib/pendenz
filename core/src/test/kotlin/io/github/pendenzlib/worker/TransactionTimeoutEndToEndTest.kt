package io.github.pendenzlib.worker

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.connection.DataSourceConnectionProvider
import io.github.pendenzlib.connection.TransactionTimeLimit
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskRunOutcome
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.jdbc.JdbcTaskStore
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.SilencingProxy
import io.github.pendenzlib.testing.awaitStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/** The time limit of a worker's own transactions against PostgreSQL (ADR 0084). */
class TransactionTimeoutEndToEndTest {
    @Serializable
    data class Letter(
        val recipient: String,
    )

    /** The calls of the store before which a test silences the connections. */
    private enum class WorkerStep { POLL, HEARTBEAT, OUTCOME, SWEEP }

    /** Hands every call on, silences the proxy before the next [silencedStep], and keeps what transactions threw. */
    private class SilencingTaskStore(
        private val inner: TaskStore<Long>,
        private val proxy: SilencingProxy? = null,
    ) : TaskStore<Long> by inner {
        val silencedStep = AtomicReference<WorkerStep?>()
        val failures = CopyOnWriteArrayList<SQLException>()

        @Suppress("TooGenericExceptionCaught") // recorded and thrown on, whatever it is
        override suspend fun <T> runInTransaction(block: (StoreTransaction) -> T): T =
            try {
                inner.runInTransaction(block)
            } catch (exception: Exception) {
                failures += generateSequence<Throwable>(exception) { it.cause }.filterIsInstance<SQLException>().take(1)
                throw exception
            }

        private fun silenceBefore(step: WorkerStep) {
            if (silencedStep.compareAndSet(step, null)) proxy?.silenceConnections()
        }

        override fun lockDueIds(
            transaction: StoreTransaction,
            now: Instant,
            limit: Int,
            excludedIds: Collection<Long>,
        ): List<Long> {
            silenceBefore(WorkerStep.POLL)
            return inner.lockDueIds(transaction, now, limit, excludedIds)
        }

        override fun extendLock(
            transaction: StoreTransaction,
            id: Long,
            expectedVersion: Long,
            lockedUntil: Instant,
        ): Boolean {
            silenceBefore(WorkerStep.HEARTBEAT)
            return inner.extendLock(transaction, id, expectedVersion, lockedUntil)
        }

        override fun finish(
            transaction: StoreTransaction,
            id: Long,
            expectedVersion: Long,
            outcome: TaskRunOutcome,
            now: Instant,
        ): Boolean {
            silenceBefore(WorkerStep.OUTCOME)
            return inner.finish(transaction, id, expectedVersion, outcome, now)
        }

        override fun unlockExpiredCancelled(
            transaction: StoreTransaction,
            now: Instant,
        ): Int {
            silenceBefore(WorkerStep.SWEEP)
            return inner.unlockExpiredCancelled(transaction, now)
        }
    }

    private val sendLetterType = TaskType.withJsonPayload<Letter>("send-letter", retryPolicy = NoRetryPolicy)
    private val payloadColumns = listOf(PayloadColumn("payload", SqlType.JSONB))
    private lateinit var table: TaskTable<Long>
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    /** Short limits, and a lock timeout no test waits for: a task set aside or a lost lock shows as a timeout. */
    private val options =
        WorkerOptions(
            pollInterval = Duration.ofMillis(20),
            heartbeatInterval = Duration.ofMillis(200),
            lockTimeout = Duration.ofSeconds(60),
            transactionTimeout = Duration.ofMillis(300),
        )

    @BeforeEach
    fun createTable() {
        table = db.createTable("letter", sendLetterType)
    }

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    private fun createJdbcStore(dataSource: DataSource = db.dataSource): JdbcTaskStore<Long> =
        JdbcTaskStore(table, DataSourceConnectionProvider(dataSource), payloadColumns)

    private fun queue(
        store: TaskStore<Long>,
        type: TaskType<Letter> = sendLetterType,
        handler: suspend (Letter) -> Unit = {},
    ): Pendenz<Long> = Pendenz.create { store(store).register(type) { _, letter -> handler(letter) } }

    private fun startWorker(
        pendenz: Pendenz<Long>,
        workerOptions: WorkerOptions = options,
    ): Job = pendenz.startWorker(scope, workerOptions).also { workers += it }

    private fun execute(
        connection: Connection,
        statement: String,
    ) = connection.createStatement().use { it.execute(statement) }

    private fun readText(
        connection: Connection,
        query: String,
    ): String =
        connection.createStatement().use { statement ->
            statement.executeQuery(query).use { rows ->
                check(rows.next()) { "query returned no row: $query" }
                rows.getString(1)
            }
        }

    /** Runs [action] while another session holds [lockStatement]. */
    private suspend fun <T> runBehindLock(
        lockStatement: String,
        action: suspend () -> T,
    ): T =
        db.dataSource.connection.use { holder ->
            holder.autoCommit = false
            execute(holder, lockStatement)
            action().also { holder.rollback() }
        }

    private fun awaitLockWaits(
        store: SilencingTaskStore,
        count: Int,
    ) = await atMost Duration.ofSeconds(10) untilAsserted {
        assertThat(store.failures.count { it.sqlState == LOCK_WAIT_ENDED }).isGreaterThanOrEqualTo(count)
    }

    @Nested
    inner class SilentConnections {
        private lateinit var proxy: SilencingProxy
        private lateinit var store: SilencingTaskStore

        /** For the application, whose calls do not go through the proxy. */
        private lateinit var application: Pendenz<Long>

        @BeforeEach
        fun startProxy() {
            val address = checkNotNull(Regex("//([^:/]+):(\\d+)/").find(db.jdbcUrl)).groupValues
            proxy = SilencingProxy(address[1], address[2].toInt())
            val url = db.jdbcUrl.replace("//${address[1]}:${address[2]}/", "//localhost:${proxy.localPort}/")
            val proxied =
                object : DataSource by db.dataSource {
                    override fun getConnection(): Connection =
                        DriverManager.getConnection(url, db.username, db.password)
                }
            store = SilencingTaskStore(createJdbcStore(proxied), proxy)
            application = queue(createJdbcStore())
        }

        @AfterEach
        fun closeProxy() = proxy.close()

        private fun awaitSilence() =
            await atMost Duration.ofSeconds(10) untilAsserted { assertThat(store.silencedStep.get()).isNull() }

        @Test
        fun `poll - connection goes silent during it - a task enqueued afterwards runs`() =
            runBlocking<Unit> {
                // Arrange
                startWorker(queue(store))
                store.silencedStep.set(WorkerStep.POLL)
                awaitSilence()

                // Act
                val id = application.enqueue(sendLetterType, Letter("Ada"))

                awaitStatus(application, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `heartbeat - connection goes silent during it - the lock is renewed again`() =
            runBlocking<Unit> {
                // Arrange
                val done = CompletableDeferred<Unit>()
                startWorker(queue(store) { done.await() })
                val id = application.enqueue(sendLetterType, Letter("Ada"))

                // Act
                store.silencedStep.set(WorkerStep.HEARTBEAT)
                awaitSilence()
                val lockedUntil = db.string("""SELECT locked_until FROM "${table.name}"""")

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(db.string("""SELECT locked_until FROM "${table.name}"""")).isNotEqualTo(lockedUntil)
                }
                done.complete(Unit)
                assertThat(awaitStatus(application, id, TaskStatus.SUCCEEDED).attempts).isEqualTo(1)
            }

        @Test
        fun `outcome - connection goes silent during its write - SUCCEEDED after one run`() =
            runBlocking<Unit> {
                // Arrange
                val runs = AtomicInteger()
                store.silencedStep.set(WorkerStep.OUTCOME)

                // Act
                startWorker(queue(store) { runs.incrementAndGet() })
                val id = application.enqueue(sendLetterType, Letter("Ada"))

                // Assert
                awaitStatus(application, id, TaskStatus.SUCCEEDED)
                assertThat(store.silencedStep.get()).isNull()
                assertThat(runs).hasValue(1)
            }

        @Test
        fun `maintenance - connection goes silent during a part of the sweep - an expired task is deleted`() =
            runBlocking<Unit> {
                // Arrange
                val keptShortlyType =
                    TaskType.withJsonPayload<Letter>(
                        "send-letter",
                        retention = Retention.delete(Duration.ofDays(1)),
                    )
                val id = application.enqueue(sendLetterType, Letter("Ada"))
                application.runPending()
                db.sql("""UPDATE "${table.name}" SET finished_at = now() - interval '2 days'""")
                store.silencedStep.set(WorkerStep.SWEEP)

                // Act
                startWorker(
                    queue(store, keptShortlyType),
                    options.toBuilder().maintenanceInterval(Duration.ofMillis(50)).build(),
                )

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(runBlocking { application.find(id) }).isNull()
                }
                assertThat(store.silencedStep.get()).isNull()
            }

        @Test
        fun `poll - driver closes the silent connection - nothing is logged about its auto-commit`() =
            runBlocking<Unit> {
                // Arrange
                val logger = LoggerFactory.getLogger(DataSourceConnectionProvider::class.java) as Logger
                val appender = ListAppender<ILoggingEvent>().apply { start() }
                logger.addAppender(appender)
                startWorker(queue(store))

                // Act
                store.silencedStep.set(WorkerStep.POLL)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(store.failures).isNotEmpty() }
                logger.detachAppender(appender)
                assertThat(appender.list.map { it.formattedMessage }).noneMatch { "auto-commit" in it }
            }

        @Test
        fun `stop - connection went silent during a poll - the worker ends`() =
            runBlocking<Unit> {
                // Arrange
                val worker = startWorker(queue(store))
                store.silencedStep.set(WorkerStep.POLL)
                awaitSilence()

                // Act
                worker.cancel()

                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(worker.isCompleted).isTrue() }
            }
    }

    @Nested
    inner class HeldLocks {
        private val store by lazy { SilencingTaskStore(createJdbcStore()) }

        /** One task at a time, so no poll of the worker records the expired lock of its own task meanwhile. */
        private val shortLock =
            options
                .toBuilder()
                .parallelism(1)
                .lockTimeout(Duration.ofSeconds(2))
                .build()

        @Test
        fun `poll - due tasks behind a table lock for several limits - none is set aside, all run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(store)
                val ids = (1..4).map { pendenz.enqueue(sendLetterType, Letter("Ada $it")) }
                db.sql("""UPDATE "${table.name}" SET status = 'SCHEDULED', run_at = now() - interval '1 hour'""")

                // Act
                runBehindLock(shareLock()) {
                    startWorker(pendenz)
                    awaitLockWaits(store, 6)
                }

                // Assert: a task that was set aside would wait for the 60 s of the lock timeout
                ids.forEach { awaitStatus(pendenz, it, TaskStatus.SUCCEEDED) }
            }

        @Test
        fun `poll - table lock, session with a lock timeout below the limit - none is set aside, all run`() =
            runBlocking<Unit> {
                // Arrange
                val impatient =
                    object : DataSource by db.dataSource {
                        override fun getConnection(): Connection =
                            db.dataSource.connection.also { execute(it, "SET lock_timeout = '60ms'") }
                    }
                val impatientStore = SilencingTaskStore(createJdbcStore(impatient))
                val pendenz = queue(impatientStore)
                val ids = (1..4).map { pendenz.enqueue(sendLetterType, Letter("Ada $it")) }
                db.sql("""UPDATE "${table.name}" SET status = 'SCHEDULED', run_at = now() - interval '1 hour'""")

                // Act
                runBehindLock(shareLock()) {
                    startWorker(pendenz)
                    awaitLockWaits(impatientStore, 6)
                }

                ids.forEach { awaitStatus(pendenz, it, TaskStatus.SUCCEEDED) }
            }

        @Test
        fun `poll - expired lock behind a table lock for several limits - the attempt is recorded`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(store)
                val id = pendenz.enqueue(sendLetterType, Letter("Ada"))
                db.sql(
                    """UPDATE "${table.name}" SET status = 'RUNNING', attempts = 1, locked_by = 'gone',
                        locked_until = now() - interval '1 minute'""",
                )

                // Act
                runBehindLock(shareLock()) {
                    startWorker(pendenz)
                    awaitLockWaits(store, 4)
                }

                assertThat(awaitStatus(pendenz, id, TaskStatus.FAILED).lastError).contains("lock expired")
            }

        @Test
        fun `poll - another session holds the claim lock - at most one session waits, the task runs afterwards`() =
            runBlocking<Unit> {
                // Arrange
                val limited = createLimitedStore()
                val counting = SilencingTaskStore(limited)
                val pendenz = queue(counting)
                val id = pendenz.enqueue(sendLetterType, Letter("Ada"))
                var waiting = 0L

                // Act
                db.dataSource.connection.use { holder ->
                    holder.autoCommit = false
                    limited.resourceLimits!!.acquireClaimLock(limited.wrapConnection(holder))
                    startWorker(pendenz)
                    awaitLockWaits(counting, 4)
                    waiting = countWaitingSessions()
                    holder.rollback()
                }

                // Assert
                assertThat(waiting).isLessThanOrEqualTo(1)
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `outcome - table lock held for longer than half the lock timeout - SUCCEEDED after one attempt`() =
            runBlocking<Unit> {
                // Arrange
                val runs = AtomicInteger()
                val isLocked = CompletableDeferred<Unit>()
                val pendenz =
                    queue(store) {
                        runs.incrementAndGet()
                        isLocked.await()
                    }
                val id = pendenz.enqueue(sendLetterType, Letter("Ada"))
                startWorker(pendenz, shortLock)
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(runs).hasValue(1) }

                // Act
                runBehindLock(shareLock()) {
                    isLocked.complete(Unit)
                    // Longer than the second after which the write would be given up; it shows that it is not
                    delay(2_000)
                }

                // Assert
                assertThat(awaitStatus(pendenz, id, TaskStatus.SUCCEEDED).attempts).isEqualTo(1)
                assertThat(runs).hasValue(1)
            }

        @Test
        fun `outcome - works, then waits for a row lock for several limits - SUCCEEDED after one attempt`() =
            runBlocking<Unit> {
                // Arrange: the work and nine tenths of the limit together are longer than the limit
                val stock = db.uniqueName("stock")
                db.sql("CREATE TABLE $stock (id int)")
                db.sql("INSERT INTO $stock VALUES (1)")
                createUpdateTrigger(
                    "NEW.status = 'SUCCEEDED'",
                    "PERFORM pg_sleep(0.08); PERFORM 1 FROM $stock FOR UPDATE; RETURN NEW;",
                )
                val pendenz = queue(store)

                // Act
                val id =
                    runBehindLock("SELECT 1 FROM $stock FOR UPDATE") {
                        val id = pendenz.enqueue(sendLetterType, Letter("Ada"))
                        startWorker(pendenz, shortLock)
                        // Longer than the second after which the write would be given up; it shows that it is not
                        delay(2_500)
                        id
                    }

                assertThat(awaitStatus(pendenz, id, TaskStatus.SUCCEEDED).attempts).isEqualTo(1)
            }

        @Test
        fun `outcome - deadlock after a lock wait longer than half the lock timeout - SUCCEEDED after one attempt`() =
            runBlocking<Unit> {
                // Arrange
                val isLocked = CompletableDeferred<Unit>()
                val hasStarted = CompletableDeferred<Unit>()
                val pendenz =
                    queue(store) {
                        hasStarted.complete(Unit)
                        isLocked.await()
                    }
                val writes = db.uniqueName("writes")
                db.sql("CREATE SEQUENCE $writes")
                createUpdateTrigger(
                    "NEW.status = 'SUCCEEDED'",
                    "IF nextval(''$writes'') = 1 THEN RAISE EXCEPTION USING ERRCODE = ''40P01''; END IF; RETURN NEW;",
                )
                val id = pendenz.enqueue(sendLetterType, Letter("Ada"))
                startWorker(pendenz, shortLock)
                hasStarted.await()

                // Act
                runBehindLock(shareLock()) {
                    isLocked.complete(Unit)
                    // Longer than the second for which a write is repeated after another failure than a lock wait
                    delay(1_500)
                }

                assertThat(awaitStatus(pendenz, id, TaskStatus.SUCCEEDED).attempts).isEqualTo(1)
            }

        @Test
        fun `stop - table locked for several limits, handler running - the task is PENDING afterwards`() =
            runBlocking<Unit> {
                // Arrange
                val hasStarted = CompletableDeferred<Unit>()
                val pendenz =
                    queue(store) {
                        hasStarted.complete(Unit)
                        awaitCancellation()
                    }
                val id = pendenz.enqueue(sendLetterType, Letter("Ada"))
                val worker = startWorker(pendenz, options.toBuilder().shutdownTimeout(Duration.ofMillis(50)).build())
                hasStarted.await()

                // Act
                runBehindLock(shareLock()) {
                    worker.cancel()
                    awaitLockWaits(store, 3)
                }

                // Assert
                worker.join()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `stop - table locked for several limits right after a claim - the task is PENDING afterwards`() =
            runBlocking<Unit> {
                db.dataSource.connection.use { holder ->
                    // Arrange
                    holder.autoCommit = false
                    val pendenz = createStoppingAtClaim(scope) { execute(holder, shareLock()) }
                    val id = pendenz.enqueue(sendLetterType, Letter("Ada"))

                    // Act
                    val worker = startWorker(pendenz)
                    awaitLockWaits(store, 3)
                    holder.rollback()

                    // Assert
                    worker.join()
                    assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
                }
            }

        @Test
        fun `stop - row locked right after its claim, handler running - the handler ends before the row is free`() =
            runBlocking<Unit> {
                db.dataSource.connection.use { holder ->
                    // Arrange
                    holder.autoCommit = false
                    val hasStarted = CompletableDeferred<Unit>()
                    val hasEnded = CompletableDeferred<Unit>()
                    val pendenz =
                        createStoppingAtClaim(
                            scope,
                            isLastClaim = { hasStarted.isCompleted },
                            handler = {
                                hasStarted.complete(Unit)
                                try {
                                    awaitCancellation()
                                } finally {
                                    hasEnded.complete(Unit)
                                }
                            },
                        ) { execute(holder, """SELECT 1 FROM "${table.name}" WHERE id = $it FOR UPDATE""") }
                    val running = pendenz.enqueue(sendLetterType, Letter("Ada"))
                    val worker =
                        startWorker(pendenz, options.toBuilder().shutdownTimeout(Duration.ofMillis(50)).build())
                    hasStarted.await()

                    // Act
                    val claimed = pendenz.enqueue(sendLetterType, Letter("Grace"))

                    // Assert
                    await atMost Duration.ofSeconds(10) untilAsserted { assertThat(hasEnded.isCompleted).isTrue() }
                    awaitStatus(pendenz, running, TaskStatus.PENDING)
                    holder.rollback()
                    worker.join()
                    assertThat(pendenz.find(claimed)!!.status).isEqualTo(TaskStatus.PENDING)
                }
            }

        @Test
        fun `stop - the release right after a claim fails - the scope of the application stays active`() =
            runBlocking<Unit> {
                // Arrange
                val application = CoroutineScope(Job() + Dispatchers.Default)
                createUpdateTrigger("NEW.status = 'PENDING'", "RAISE EXCEPTION USING ERRCODE = ''23514'';")
                val pendenz = createStoppingAtClaim(application) {}
                pendenz.enqueue(sendLetterType, Letter("Ada"))

                // Act
                pendenz.startWorker(application, options).join()

                assertThat(application.isActive).isTrue()
            }

        /**
         * A queue whose worker in [workerScope] is cancelled once it has made the claim that [isLastClaim], after
         * [action] with the id of the task.
         */
        private fun createStoppingAtClaim(
            workerScope: CoroutineScope,
            isLastClaim: () -> Boolean = { true },
            handler: suspend () -> Unit = {},
            action: (Long) -> Unit,
        ): Pendenz<Long> =
            Pendenz.create {
                store(store)
                    .register(sendLetterType) { _, _ -> handler() }
                    .listener(
                        object : TaskListener<Long> {
                            override fun onClaimed(task: TaskContext<Long>) {
                                if (!isLastClaim()) return
                                action(task.id)
                                workerScope.coroutineContext.job.children
                                    .forEach { it.cancel() }
                            }
                        },
                    )
            }

        @Test
        fun `start - limit table locked for longer than the limit - the worker runs its task after the release`() =
            runBlocking<Unit> {
                // Arrange
                val limits = createLimitTable()
                val printedType =
                    TaskType.withJsonPayload<Letter>(
                        "send-letter",
                        resource = TaskResourceAssignment.fixed("printer", maxRunning = 1),
                    )
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        enableResourceLimits(limits)
                        register(printedType) { _, _ -> }
                    }
                val id = pendenz.enqueue(printedType, Letter("Ada"))

                // Act
                runBehindLock("""LOCK TABLE "${limits.name}" IN ACCESS EXCLUSIVE MODE""") {
                    startWorker(pendenz)
                    // Three limits long; it shows that the worker does not end meanwhile
                    delay(900)
                }

                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        private fun shareLock() = """LOCK TABLE "${table.name}" IN SHARE MODE"""

        private fun createLimitTable(): ResourceLimitTable =
            ResourceLimitTable(name = db.uniqueName("limits")).also {
                db.sql(PostgresDdlGenerator.createResourceLimitTable(it))
            }

        private fun createLimitedStore(): JdbcTaskStore<Long> =
            JdbcTaskStore(
                table,
                DataSourceConnectionProvider(db.dataSource),
                payloadColumns,
                limitTable = createLimitTable(),
            )

        private fun countWaitingSessions(): Long =
            db.count(
                """
                SELECT count(*) FROM pg_stat_activity WHERE wait_event = 'advisory' AND query LIKE '%${table.name}%'
                """.trimIndent(),
            )
    }

    @Nested
    inner class SlowStatements {
        @Test
        fun `poll - promotion of one task takes longer than the limit - the others run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(createJdbcStore())
                val ids = (1..4).map { pendenz.enqueue(sendLetterType, Letter("Ada $it")) }
                db.sql("""UPDATE "${table.name}" SET status = 'SCHEDULED', run_at = now() - interval '1 hour'""")
                createSleepingTrigger("OLD.id = ${ids.first()} AND NEW.status = 'PENDING'")

                // Act
                startWorker(pendenz)

                // Assert
                ids.drop(1).forEach { awaitStatus(pendenz, it, TaskStatus.SUCCEEDED) }
                assertThat(pendenz.find(ids.first())!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `outcome - its write takes longer than the limit each time - the attempt is recorded as FAILED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(createJdbcStore())
                createSleepingTrigger("NEW.status = 'SUCCEEDED'")
                val id = pendenz.enqueue(sendLetterType, Letter("Ada"))

                // Act
                startWorker(pendenz, options.toBuilder().lockTimeout(Duration.ofSeconds(2)).build())

                assertThat(awaitStatus(pendenz, id, TaskStatus.FAILED).lastError).contains("could not be recorded")
            }

        private fun createSleepingTrigger(condition: String) =
            createUpdateTrigger(condition, "PERFORM pg_sleep(5); RETURN NEW;")
    }

    /** A trigger of the application that takes a lock with NOWAIT answers `55P03` without a wait. */
    @Nested
    inner class LocksRefusedAtOnce {
        @Test
        fun `poll - promotion of one task answers 55P03 at once - the others run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(createJdbcStore())
                val ids = (1..4).map { pendenz.enqueue(sendLetterType, Letter("Ada $it")) }
                db.sql("""UPDATE "${table.name}" SET status = 'SCHEDULED', run_at = now() - interval '1 hour'""")
                createRefusingTrigger("OLD.id = ${ids.first()} AND NEW.status = 'PENDING'")

                // Act
                startWorker(pendenz)

                // Assert
                ids.drop(1).forEach { awaitStatus(pendenz, it, TaskStatus.SUCCEEDED) }
                assertThat(pendenz.find(ids.first())!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `poll - expired lock of one task answers 55P03 at once - another task runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(createJdbcStore())
                val expired = pendenz.enqueue(sendLetterType, Letter("Ada"))
                db.sql(
                    """UPDATE "${table.name}" SET status = 'RUNNING', attempts = 1, locked_by = 'gone',
                        locked_until = now() - interval '1 minute'""",
                )
                createRefusingTrigger("OLD.id = $expired")
                val id = pendenz.enqueue(sendLetterType, Letter("Grace"))

                // Act
                startWorker(pendenz)

                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }

        @Test
        fun `outcome - its write answers 55P03 at once each time - the attempt is recorded as FAILED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(createJdbcStore())
                createRefusingTrigger("NEW.status = 'SUCCEEDED'")
                val id = pendenz.enqueue(sendLetterType, Letter("Ada"))

                // Act
                startWorker(pendenz, options.toBuilder().lockTimeout(Duration.ofSeconds(2)).build())

                assertThat(awaitStatus(pendenz, id, TaskStatus.FAILED).lastError).contains("could not be recorded")
            }

        private fun createRefusingTrigger(condition: String) =
            createUpdateTrigger(condition, "RAISE EXCEPTION USING ERRCODE = ''55P03'', MESSAGE = ''busy'';")
    }

    /** Runs [statements] of PL/pgSQL, quotes doubled, before each update of a row that meets [condition]. */
    private fun createUpdateTrigger(
        condition: String,
        statements: String,
    ) {
        val name = db.uniqueName("trigger")
        db.sql("CREATE FUNCTION $name() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN $statements END'")
        db.sql(
            """
            CREATE TRIGGER $name BEFORE UPDATE ON "${table.name}"
            FOR EACH ROW WHEN ($condition) EXECUTE FUNCTION $name()
            """.trimIndent(),
        )
    }

    @Nested
    inner class ProviderTransactions {
        private val provider = DataSourceConnectionProvider(db.dataSource)

        /** The three limits of the server as a transaction sees them. */
        private fun readLimits(connection: Connection): List<String> =
            listOf("statement_timeout", "idle_in_transaction_session_timeout", "lock_timeout")
                .map { readText(connection, "SELECT current_setting('$it')") }

        /** A data source with one connection that close() leaves open, as a pool does. */
        private fun handingOut(pooled: Connection): DataSource =
            object : DataSource by db.dataSource {
                override fun getConnection(): Connection =
                    object : Connection by pooled {
                        override fun close() = Unit
                    }
            }

        @Test
        fun `transaction - limit in the context - in effect for writes and reads, none without it`() =
            runBlocking<Unit> {
                // Act
                val without = provider.runInTransaction { readLimits(it) }
                val with =
                    withContext(TransactionTimeLimit(Duration.ofSeconds(20))) {
                        listOf(
                            provider.runInTransaction { readLimits(it) },
                            provider.runInReadTransaction { readLimits(it) },
                        )
                    }

                // Assert
                assertThat(without).containsExactly("0", "0", "0")
                assertThat(with).containsOnly(listOf("20s", "20s", "10s"))
            }

        @Test
        fun `transaction - shorter and longer values of the session - the shorter ones stay, all are back after it`() =
            runBlocking<Unit> {
                db.dataSource.connection.use { pooled ->
                    // Arrange
                    execute(pooled, "SET statement_timeout = '5s'")
                    execute(pooled, "SET idle_in_transaction_session_timeout = '1h'")
                    execute(pooled, "SET lock_timeout = '700ms'")
                    pooled.setNetworkTimeout(Runnable::run, 90_000)
                    val pooling = DataSourceConnectionProvider(handingOut(pooled))

                    // Act
                    val inside =
                        withContext(TransactionTimeLimit(Duration.ofSeconds(20))) {
                            pooling.runInTransaction { readLimits(it) to it.networkTimeout }
                        }

                    // Assert
                    assertThat(inside).isEqualTo(listOf("5s", "20s", "700ms") to 21_000)
                    assertThat(readLimits(pooled)).containsExactly("5s", "1h", "700ms")
                    assertThat(pooled.networkTimeout).isEqualTo(90_000)
                }
            }

        @ParameterizedTest
        @CsvSource("0,20s", "300ms,300ms", "5s,5s", "1min,20s", "2h,20s", "3d,20s")
        fun `transaction - statement timeout of the session - the shorter of it and the limit applies`(
            ofSession: String,
            expected: String,
        ) = runBlocking<Unit> {
            db.dataSource.connection.use { pooled ->
                execute(pooled, "SET statement_timeout = '$ofSession'")

                val inside =
                    withContext(TransactionTimeLimit(Duration.ofSeconds(20))) {
                        DataSourceConnectionProvider(handingOut(pooled)).runInTransaction { readLimits(it).first() }
                    }

                assertThat(inside).isEqualTo(expected)
            }
        }

        @Test
        fun `transaction - limit in the context, block sets another isolation level first - runs at that level`() =
            runBlocking<Unit> {
                val level =
                    withContext(TransactionTimeLimit(Duration.ofSeconds(20))) {
                        provider.runInTransaction {
                            execute(it, "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE")
                            it.transactionIsolation
                        }
                    }

                assertThat(level).isEqualTo(Connection.TRANSACTION_SERIALIZABLE)
            }

        @Test
        fun `transaction - connection with a shorter network timeout - keeps it`() =
            runBlocking<Unit> {
                db.dataSource.connection.use { pooled ->
                    pooled.setNetworkTimeout(Runnable::run, 4_000)
                    val pooling = DataSourceConnectionProvider(handingOut(pooled))

                    val inside =
                        withContext(TransactionTimeLimit(Duration.ofSeconds(20))) {
                            pooling.runInTransaction { it.networkTimeout }
                        }

                    assertThat(inside).isEqualTo(4_000)
                }
            }

        @Test
        fun `transaction - driver without a network timeout - runs with the limits of the server`() =
            runBlocking<Unit> {
                // Arrange
                val withoutNetworkTimeout =
                    object : DataSource by db.dataSource {
                        override fun getConnection(): Connection =
                            object : Connection by db.dataSource.connection {
                                override fun getNetworkTimeout(): Int = throw java.sql.SQLFeatureNotSupportedException()
                            }
                    }

                // Act
                val limits =
                    withContext(TransactionTimeLimit(Duration.ofSeconds(20))) {
                        DataSourceConnectionProvider(withoutNetworkTimeout).runInTransaction { readLimits(it) }
                    }

                assertThat(limits).containsExactly("20s", "20s", "10s")
            }

        @Test
        fun `transaction - idle beyond the limit with the claim lock - another transaction gets the lock`() =
            runBlocking<Unit> {
                // Arrange
                val hasLock = CountDownLatch(1)
                val release = CountDownLatch(1)
                val key = db.uniqueSuffix().hashCode()
                val idle =
                    scope.async {
                        withContext(TransactionTimeLimit(Duration.ofMillis(300))) {
                            provider.runInTransaction {
                                execute(it, "SELECT pg_advisory_xact_lock($key)")
                                hasLock.countDown()
                                release.await(10, TimeUnit.SECONDS)
                            }
                        }
                    }
                hasLock.await(10, TimeUnit.SECONDS)

                // Act
                val gotLock =
                    withTimeoutOrNull(5_000) {
                        provider.runInTransaction { execute(it, "SELECT pg_advisory_xact_lock($key)") }
                    }

                // Assert
                assertThat(gotLock).isNotNull()
                release.countDown()
                assertThat(runCatching { idle.await() }.exceptionOrNull()).isInstanceOf(SQLException::class.java)
            }

        @Test
        fun `poll - provider that wraps another with by - its override runs, and the limit is in effect`() =
            runBlocking<Unit> {
                // Arrange
                val seen = CopyOnWriteArrayList<String>()
                val wrapping =
                    object : ConnectionProvider by provider {
                        override suspend fun <T> runInTransaction(block: (Connection) -> T): T =
                            provider.runInTransaction {
                                seen += readText(it, "SELECT current_setting('statement_timeout')")
                                block(it)
                            }
                    }
                val handlerSaw = CompletableDeferred<String>()
                val pendenz =
                    queue(JdbcTaskStore(table, wrapping, payloadColumns)) {
                        handlerSaw.complete(
                            provider.runInTransaction { readText(it, "SELECT current_setting('statement_timeout')") },
                        )
                    }
                val id = pendenz.enqueue(sendLetterType, Letter("Ada"))
                val seenByApplication = seen.toList()
                seen.clear()

                // Act
                startWorker(pendenz)

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
                assertThat(seenByApplication).containsOnly("0")
                assertThat(seen).contains("300ms")
                assertThat(handlerSaw.await()).isEqualTo("0")
            }
    }

    companion object {
        /** The SQL state of a wait for a lock that `lock_timeout` ended. */
        private const val LOCK_WAIT_ENDED = "55P03"

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
