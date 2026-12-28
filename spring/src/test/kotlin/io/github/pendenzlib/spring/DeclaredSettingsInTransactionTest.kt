package io.github.pendenzlib.spring

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.spring.testing.Billing.Invoice
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The insert of what code declares inside a transaction of the application (ADR 0086). */
class DeclaredSettingsInTransactionTest {
    private val transactionManager = DataSourceTransactionManager(db.dataSource)
    private val invoiceType =
        TaskType.withJsonPayload<Invoice>(
            "send-invoice",
            resource = TaskResourceAssignment.fixed("mail-server", maxRunning = 2),
        )
    private lateinit var table: TaskTable<Long>
    private lateinit var limits: String
    private lateinit var recurrences: String
    private lateinit var pendenz: Pendenz<Long>

    @BeforeEach
    fun createTables() {
        table = db.createTable("spring_start")
        limits = "${table.name}_limit"
        recurrences = "${table.name}_recurrence"
        val cycleTable = CycleTable("${table.name}_cycle")
        db.sql(PostgresDdlGenerator.createResourceLimitTable(ResourceLimitTable(limits)))
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(CycleRecurrenceTable(recurrences)))
        pendenz =
            Pendenz.create(table) {
                connectionProvider(SpringConnectionProvider(db.dataSource, transactionManager))
                enableResourceLimits(ResourceLimitTable(limits))
                enableCycles(cycleTable)
                enableRecurringCycles(CycleRecurrenceTable(recurrences))
                register(invoiceType) { _, _ -> }
                cycleSource(invoiceType) { CycleTaskDefinition.of(listOf(Invoice("2026-0101"))) }
                cycleRecurrence(invoiceType, CycleRecurrence.cron("0 3 * * *"))
            }
    }

    private fun rowsOf(name: String): Long = db.count("SELECT count(*) FROM $name")

    private fun runAndRollBack(call: suspend () -> Unit) {
        TransactionTemplate(transactionManager).executeWithoutResult { status ->
            runBlocking { call() }
            status.setRollbackOnly()
        }
    }

    @Test
    fun `start - runPending of the same queue was rolled back before - the worker inserts limit and recurrence`() =
        runBlocking<Unit> {
            // Arrange
            runAndRollBack { pendenz.runPending() }
            check(rowsOf(limits) == 0L) { "the rollback left the limit in its table" }

            // Act
            val worker = pendenz.startWorker(CoroutineScope(SupervisorJob() + Dispatchers.Default), WorkerOptions())

            // Assert
            await atMost Duration.ofSeconds(10) untilAsserted {
                assertThat(rowsOf(limits)).isEqualTo(1)
                assertThat(rowsOf(recurrences)).isEqualTo(1)
            }
            worker.cancelAndJoin()
        }

    @Test
    fun `runMaintenance - the call before was rolled back - inserts the recurrence`() =
        runBlocking<Unit> {
            // Arrange
            runAndRollBack { pendenz.runMaintenance() }

            // Act
            pendenz.runMaintenance()

            // Assert
            assertThat(rowsOf(recurrences)).isEqualTo(1)
        }

    @Test
    fun `runPending - twice in one transaction, another call waits for its insert in between - both calls end`() {
        // Arrange
        val inserted = CountDownLatch(1)
        val callAgain = CountDownLatch(1)

        // Act
        val first =
            CompletableFuture.runAsync {
                TransactionTemplate(transactionManager).executeWithoutResult {
                    runBlocking { pendenz.runPending() }
                    inserted.countDown()
                    check(callAgain.await(10, TimeUnit.SECONDS)) { "the other call never waited" }
                    runBlocking { pendenz.runPending() }
                }
            }
        val second =
            CompletableFuture.runAsync {
                check(inserted.await(10, TimeUnit.SECONDS)) { "the first call never returned" }
                TransactionTemplate(transactionManager).executeWithoutResult { runBlocking { pendenz.runPending() } }
            }
        awaitWaitingInsert()
        callAgain.countDown()

        // Assert
        assertThat(first).succeedsWithin(Duration.ofSeconds(10))
        assertThat(second).succeedsWithin(Duration.ofSeconds(10))
        assertThat(rowsOf(limits)).isEqualTo(1)
    }

    /** A session waits for the transaction of another one with its insert into the limit table. */
    private fun awaitWaitingInsert() {
        await atMost Duration.ofSeconds(10) untilAsserted {
            val waiting =
                "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' " +
                    "AND query LIKE 'INSERT INTO%$limits%'"
            assertThat(db.count(waiting)).isEqualTo(1)
        }
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
