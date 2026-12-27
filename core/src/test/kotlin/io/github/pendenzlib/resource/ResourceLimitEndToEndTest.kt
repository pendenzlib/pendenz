package io.github.pendenzlib.resource

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskHandler
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Concurrency limits against PostgreSQL (ADR 0017): exact across workers, changeable with SQL, per customer. */
class ResourceLimitEndToEndTest {
    data class Mail(
        val invoiceId: Long,
        val customer: String,
    )

    private val mailType =
        TaskType.withColumnPayload<Mail>(
            "mail",
            listOf(PayloadColumn("invoice_id", SqlType.BIGINT), PayloadColumn("customer", SqlType.TEXT)),
            toColumnValues = { mapOf("invoice_id" to it.invoiceId, "customer" to it.customer) },
            toPayload = { Mail(it.getLong("invoice_id"), it.getString("customer")) },
            resource = TaskResourceAssignment.fixed("mail-server", maxRunning = 2),
        )

    private lateinit var table: TaskTable<Long>
    private lateinit var cycleTable: CycleTable<Long>
    private lateinit var limitTable: ResourceLimitTable
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @BeforeEach
    fun createTables() {
        val suffix = db.uniqueSuffix()
        table = TaskTable(name = "task_$suffix")
        cycleTable = CycleTable(name = "cycle_$suffix")
        limitTable = ResourceLimitTable(name = "limit_$suffix")
        db.sql(PostgresDdlGenerator.createTable(table, mailType))
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        db.sql(PostgresDdlGenerator.createResourceLimitTable(limitTable))
    }

    /** Lets a handler that ignores cancellation return; opened at the latest when the test ends. */
    private val release = CountDownLatch(1)

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            release.countDown()
            workers.forEach { it.cancelAndJoin() }
        }

    @Nested
    inner class AcrossWorkers {
        @Test
        fun `worker - two of parallelism four, resource limited to two - never more than two run at once`() =
            runBlocking<Unit> {
                // Arrange
                val running = AtomicInteger()
                val mostRunning = AtomicInteger()
                val pendenz =
                    pendenz { _, _ ->
                        mostRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                        delay(100)
                        running.decrementAndGet()
                    }
                (1..12).forEach { pendenz.enqueue(mailType, Mail(it.toLong(), "customer-$it")) }

                // Act
                startWorker(pendenz, parallelism = 4)
                startWorker(pendenz, parallelism = 4)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(
                        db.count("""SELECT count(*) FROM "${table.name}" WHERE status = 'SUCCEEDED'"""),
                    ).isEqualTo(12)
                }
                assertThat(mostRunning.get()).isBetween(1, 2)
            }

        @Test
        fun `worker - resource limited to one, five minute poll - the second task starts as the first ends`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { _, _ -> delay(100) }
                pendenz.resources.setLimit("mail-server", 1)
                (1..2).forEach { pendenz.enqueue(mailType, Mail(it.toLong(), "c")) }

                // Act
                workers +=
                    pendenz.startWorker(scope, WorkerOptions(parallelism = 2, pollInterval = Duration.ofMinutes(5)))

                // Assert: far below the poll interval, the worker woke itself when its first handler ended
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(
                        db.count("""SELECT count(*) FROM "${table.name}" WHERE status = 'SUCCEEDED'"""),
                    ).isEqualTo(2)
                }
            }

        @Test
        fun `worker - limit raised with SQL while running - the next polls run more than one at a time`() =
            runBlocking<Unit> {
                // Arrange
                val running = AtomicInteger()
                val mostRunning = AtomicInteger()
                val pendenz =
                    pendenz { _, _ ->
                        mostRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                        delay(200)
                        running.decrementAndGet()
                    }
                pendenz.resources.setLimit("mail-server", 1)
                (1..8).forEach { pendenz.enqueue(mailType, Mail(it.toLong(), "c")) }
                startWorker(pendenz, parallelism = 4)
                // The limit of one holds until the operator acts, as the test above shows
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(
                        db.count("""SELECT count(*) FROM "${table.name}" WHERE status = 'SUCCEEDED'"""),
                    ).isPositive()
                }

                // Act
                val c = limitTable.columnMapping
                db.sql("""UPDATE "${limitTable.name}" SET "${c.maxRunning}" = 4 WHERE "${c.name}" = 'mail-server'""")

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(mostRunning.get()).isGreaterThanOrEqualTo(2)
                }
            }
    }

    /** A running task cancelled by an operator while its handler cannot be interrupted (ADR 0031). */
    @Nested
    inner class CancelWhileRunning {
        private val started = CountDownLatch(1)
        private val sent = ConcurrentHashMap.newKeySet<Long>()

        /** Invoice 1 blocks its thread until [release] opens and ignores cancellation, as a JDBC or SMTP call does. */
        private fun blockingPendenz(): Pendenz<Long> =
            pendenz { _, mail ->
                if (mail.invoiceId == 1L) {
                    started.countDown()
                    release.await()
                }
                sent += mail.invoiceId
            }

        private fun status(id: Long) = db.string("""SELECT status FROM "${table.name}" WHERE id = $id""")

        private fun lockedBy(id: Long) = db.string("""SELECT locked_by FROM "${table.name}" WHERE id = $id""")

        private fun startQuickWorker(pendenz: Pendenz<Long>) {
            val options =
                WorkerOptions(
                    parallelism = 2,
                    pollInterval = Duration.ofMillis(30),
                    heartbeatInterval = Duration.ofMillis(50),
                    lockTimeout = Duration.ofSeconds(2),
                )
            workers += pendenz.startWorker(scope, options)
        }

        @Test
        fun `cancel - handler ignores it, resource limited to one - the next task does not start meanwhile`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = blockingPendenz()
                pendenz.resources.setLimit("mail-server", 1)
                val first = pendenz.enqueue(mailType, Mail(1, "acme"))
                startQuickWorker(pendenz)
                started.await()
                val second = pendenz.enqueue(mailType, Mail(2, "acme"))

                // Act
                pendenz.cancel(first)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(status(first)).isEqualTo("CANCELLED") }
                // A fixed wait, to show something does not happen: many polls and more than the lock timeout
                delay(3000)
                assertThat(status(second)).isEqualTo("PENDING")
                assertThat(lockedBy(first)).isNotNull()
            }

        @Test
        fun `cancel - handler that ignored it returns - its lock is released and the next task runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = blockingPendenz()
                pendenz.resources.setLimit("mail-server", 1)
                val first = pendenz.enqueue(mailType, Mail(1, "acme"))
                startQuickWorker(pendenz)
                started.await()
                val second = pendenz.enqueue(mailType, Mail(2, "acme"))
                pendenz.cancel(first)

                // Act
                release.countDown()

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(status(second)).isEqualTo("SUCCEEDED")
                    assertThat(lockedBy(first)).isNull()
                }
                assertThat(status(first)).isEqualTo("CANCELLED")
            }
    }

    @Nested
    inner class Cycles {
        @Test
        fun `start - resource expression per customer and a pattern limit - one task per customer at a time`() =
            runBlocking<Unit> {
                // Arrange
                val invoices = "invoice_${db.uniqueSuffix()}"
                db.sql("""CREATE TABLE "$invoices" (id bigint PRIMARY KEY, customer text NOT NULL)""")
                (1..6).forEach { db.sql("""INSERT INTO "$invoices" VALUES ($it, 'customer-${it % 2}')""") }
                val perCustomer = ConcurrentHashMap<String, AtomicInteger>()
                val overlap = AtomicInteger()
                val pendenz =
                    pendenz { ctx, _ ->
                        val count = perCustomer.computeIfAbsent(ctx.resource!!) { AtomicInteger() }
                        if (count.incrementAndGet() > 1) overlap.incrementAndGet()
                        delay(100)
                        count.decrementAndGet()
                    }
                pendenz.resources.setLimit("customer:%", 1)

                // Act
                val cycle =
                    pendenz.cycles.start(
                        mailType,
                        CycleTaskDefinition.query(
                            """SELECT id, customer FROM "$invoices" ORDER BY id""",
                            resource = "'customer:' || q.customer",
                        ),
                    )
                startWorker(pendenz, parallelism = 4)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(
                        runBlocking { pendenz.cycles.readProgress(cycle) }[TaskStatus.SUCCEEDED] ?: 0,
                    ).isEqualTo(6)
                }
                assertThat(overlap.get()).isZero()
                assertThat(db.count("""SELECT count(DISTINCT resource) FROM "${table.name}"""")).isEqualTo(2)
            }
    }

    @Nested
    inner class NotEnabled {
        private val withoutTables by lazy {
            Pendenz.create(table) {
                dataSource(db.dataSource)
                register(TaskType.withJsonPayload<String>("send-note")) { _, _ -> }
            }
        }

        @Test
        fun `setLimit - queue without the limit table - throws IllegalStateException naming the builder call`() {
            val attempt = ThrowingCallable { runBlocking { withoutTables.resources.setLimit("mail-server", 2) } }

            assertThatThrownBy(attempt)
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessage("resource limits are not enabled; call enableResourceLimits() on the builder")
        }

        @Test
        fun `readRates - queue without the rate table - throws IllegalStateException naming the builder call`() {
            val attempt = ThrowingCallable { runBlocking { withoutTables.resources.readRates() } }

            assertThatThrownBy(attempt)
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessage("resource rates are not enabled; call enableResourceRates() on the builder")
        }

        @Test
        fun `unblock - queue without the block table - throws IllegalStateException naming the builder call`() {
            val attempt = ThrowingCallable { runBlocking { withoutTables.resources.unblock("mail-server") } }

            assertThatThrownBy(attempt)
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessage("resource blocks are not enabled; call enableResourceBlocks() on the builder")
        }
    }

    private fun pendenz(handler: TaskHandler<Long, Mail>): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            enableCycles(cycleTable)
            enableResourceLimits(limitTable)
            register(mailType, handler)
        }

    private fun startWorker(
        pendenz: Pendenz<Long>,
        parallelism: Int,
    ) {
        workers +=
            pendenz.startWorker(scope, WorkerOptions(parallelism = parallelism, pollInterval = Duration.ofMillis(30)))
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
