package io.github.pendenzlib.schema

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.sql.Connection

/** What `Pendenz.schema` reports for the tables a builder turned on (ADR 0037). */
class QueueSchemaTest {
    /** The tables are only reported, so no test here needs a connection. */
    private val noConnections =
        object : ConnectionProvider {
            override suspend fun <T> runInTransaction(block: (Connection) -> T): T =
                error("this test opens no connection")
        }

    private val invoices = TaskTable(IdType.BIGINT, "billing.invoice_task")

    @Test
    fun `schema - database store without optional tables - reports the task table and null for the others`() {
        val pendenz = Pendenz.create(invoices) { connectionProvider(noConnections) }

        val tables = pendenz.queueSchema!!

        assertThat(tables.tasks).isSameAs(invoices)
        assertThat(listOf(tables.cycles, tables.resourceLimits, tables.resourceBlocks)).containsOnlyNulls()
    }

    @Test
    fun `schema - cycles, limits and blocks turned on - reports each table as the builder got it`() {
        // Arrange
        val cycles = CycleTable(IdType.BIGINT, "billing.invoice_cycle")
        val limits = ResourceLimitTable("billing.partner_limit")
        val blocks = ResourceBlockTable("billing.partner_block")

        // Act
        val pendenz =
            Pendenz.create(invoices) {
                connectionProvider(noConnections)
                enableCycles(cycles)
                enableResourceLimits(limits)
                enableResourceBlocks(blocks)
            }

        // Assert
        val tables = pendenz.queueSchema!!
        assertThat(tables.cycles).isSameAs(cycles)
        assertThat(tables.resourceLimits).isSameAs(limits)
        assertThat(tables.resourceBlocks).isSameAs(blocks)
    }

    @Test
    fun `schema - execution timeouts turned on - reports the timeout table as the builder got it`() {
        // Arrange
        val timeouts = ExecutionTimeoutTable("billing.invoice_timeout")

        // Act
        val pendenz =
            Pendenz.create(invoices) {
                connectionProvider(noConnections)
                enableExecutionTimeouts(timeouts)
            }

        assertThat(pendenz.queueSchema!!.executionTimeouts).isSameAs(timeouts)
    }

    @Test
    fun `schema - pauses turned on - reports the pause table as the builder got it`() {
        // Arrange
        val pauses = PauseTable("billing.invoice_pause")

        // Act
        val pendenz =
            Pendenz.create(invoices) {
                connectionProvider(noConnections)
                enablePauses(pauses)
            }

        assertThat(pendenz.queueSchema!!.pauses).isSameAs(pauses)
    }

    @Test
    fun `schema - recurring cycles turned on - reports the recurrence table as the builder got it`() {
        // Arrange
        val recurrences = CycleRecurrenceTable("billing.invoice_recurrence")

        // Act
        val pendenz =
            Pendenz.create(invoices) {
                connectionProvider(noConnections)
                enableCycles()
                enableRecurringCycles(recurrences)
            }

        assertThat(pendenz.queueSchema!!.cycleRecurrences).isSameAs(recurrences)
    }

    @Test
    fun `build - recurring cycles turned on without cycles - IllegalArgumentException naming enableCycles`() {
        val refused =
            runCatching {
                Pendenz.create(invoices) {
                    connectionProvider(noConnections)
                    enableRecurringCycles()
                }
            }

        assertThat(refused.exceptionOrNull())
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("enableCycles()")
    }

    @Test
    fun `schema - in-memory mode - null`() {
        val pendenz = Pendenz.create { inMemory() }

        assertThat(pendenz.queueSchema).isNull()
    }

    @Test
    fun `schema - store of the application - null, since the store may not use the task table`() {
        val pendenz = Pendenz.create { store(InMemoryTaskStore(IdType.BIGINT)) }

        assertThat(pendenz.queueSchema).isNull()
    }
}
