package io.github.pendenzlib

import io.github.pendenzlib.schema.ExecutionTimeoutTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.LogRecorder
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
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
import org.junit.jupiter.params.provider.ValueSource
import java.sql.SQLException
import java.time.Duration

/**
 * The execution timeout table against PostgreSQL (ADR 0060): rows written with SQL, rows a worker cannot
 * use, the generated table, and a table the poll cannot read.
 */
class ExecutionTimeoutEndToEndTest {
    @Serializable
    data class Orders(
        val partner: String,
    )

    @JvmField
    @RegisterExtension
    val log = LogRecorder()

    private val tenSeconds = Duration.ofSeconds(10)
    private lateinit var table: TaskTable<Long>
    private lateinit var timeoutTable: ExecutionTimeoutTable
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @BeforeEach
    fun createTables() {
        table = db.createTable()
        timeoutTable = ExecutionTimeoutTable("${table.name}_timeout")
        db.sql(PostgresDdlGenerator.createExecutionTimeoutTable(timeoutTable))
    }

    @AfterEach
    fun stopWorkers() = runBlocking<Unit> { workers.forEach { it.cancelAndJoin() } }

    private fun importOrders(inCode: Duration? = null): TaskType<Orders> =
        TaskType.withJsonPayload<Orders>("import-orders", retryPolicy = NoRetryPolicy, executionTimeout = inCode)

    private fun queue(
        type: TaskType<Orders>,
        handler: TaskHandler<Long, Orders>,
    ): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            enableExecutionTimeouts(timeoutTable)
            register(type, handler)
        }

    private fun startWorker(pendenz: Pendenz<Long>) {
        val options =
            WorkerOptions(pollInterval = Duration.ofMillis(20), heartbeatInterval = 50.ms, lockTimeout = tenSeconds)
        workers += pendenz.startWorker(scope, options)
    }

    private fun awaitStatus(
        pendenz: Pendenz<Long>,
        id: Long,
        status: TaskStatus,
    ): TaskRecord<Long> {
        await atMost tenSeconds untilAsserted {
            assertThat(runBlocking { pendenz.find(id) }!!.status).isEqualTo(status)
        }
        return runBlocking { pendenz.find(id) }!!
    }

    private fun insertRow(interval: String) =
        db.sql("""INSERT INTO "${timeoutTable.name}" VALUES ('import-orders', interval '$interval')""")

    /** The timeout table of the test without its check, as an application may have written it. */
    private fun withoutCheck() {
        db.sql("""DROP TABLE "${timeoutTable.name}"""")
        db.sql(
            """CREATE TABLE "${timeoutTable.name}" (task_type varchar(200) PRIMARY KEY, execution_timeout interval)""",
        )
    }

    private fun rename(
        from: String,
        to: String,
    ) = db.sql("""ALTER TABLE "$from" RENAME TO "$to"""")

    @Nested
    inner class ChangedWithSql {
        @Test
        fun `enqueue - 50 ms inserted with SQL after the worker ran a task - the next task fails with the timeout`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders(inCode = tenSeconds)
                val pendenz = queue(type) { _, _ -> delay(300) }
                startWorker(pendenz)
                awaitStatus(pendenz, pendenz.enqueue(type, Orders("Nordwind")), TaskStatus.SUCCEEDED)
                insertRow("50 milliseconds")

                // Act
                val id = pendenz.enqueue(type, Orders("Südwind"))

                // Assert
                assertThat(awaitStatus(pendenz, id, TaskStatus.FAILED).lastError).contains("Timed out")
            }

        @Test
        fun `runPending - row deleted with SQL, 50 ms on the type - the run fails with the type's timeout`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders(inCode = 50.ms)
                val pendenz = queue(type) { _, _ -> delay(5_000) }
                pendenz.setExecutionTimeout(type, tenSeconds)
                db.sql("""DELETE FROM "${timeoutTable.name}" WHERE task_type = 'import-orders'""")
                val id = pendenz.enqueue(type, Orders("Nordwind"))

                pendenz.runPending()

                assertThat(pendenz.find(id)!!.lastError).contains("Timed out")
            }

        @Test
        fun `setExecutionTimeout - 30 minutes and 250 ms - the row holds that interval`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders()
                val pendenz = queue(type) { _, _ -> }

                pendenz.setExecutionTimeout(type, Duration.ofMinutes(30).plusMillis(250))

                // Assert
                val micros = "(extract(epoch FROM execution_timeout) * 1000000)::bigint"
                assertThat(db.long("""SELECT $micros FROM "${timeoutTable.name}"""")).isEqualTo(1_800_250_000L)
            }
    }

    @Nested
    inner class LongestTimeout {
        @Test
        fun `setExecutionTimeout - a hundred thousand years - the run ends SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders(inCode = 50.ms)
                val pendenz = queue(type) { _, _ -> delay(200) }
                val id = pendenz.enqueue(type, Orders("Nordwind"))
                pendenz.setExecutionTimeout(type, Duration.ofDays(36_500_000))

                pendenz.runPending()

                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `runPending - row of two billion days, more than a bigint of microseconds - the run ends SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                insertRow("2000000000 days")
                val type = importOrders(inCode = 50.ms)
                val pendenz = queue(type) { _, _ -> delay(200) }
                val id = pendenz.enqueue(type, Orders("Nordwind"))

                pendenz.runPending()

                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }
    }

    @Nested
    inner class RowsAWorkerCannotUse {
        @ParameterizedTest
        @ValueSource(strings = ["1 month", "1 year"])
        fun `runPending - row by the calendar, 50 ms on the type - the run fails with the type's timeout`(
            interval: String,
        ) = runBlocking<Unit> {
            // Arrange: under a timeout of a month the handler would end after two seconds, SUCCEEDED
            withoutCheck()
            insertRow(interval)
            val type = importOrders(inCode = 50.ms)
            val pendenz = queue(type) { _, _ -> delay(2_000) }
            val id = pendenz.enqueue(type, Orders("Nordwind"))

            // Act
            pendenz.runPending()

            // Assert
            val task = pendenz.find(id)!!
            assertThat(task.status).describedAs(interval).isEqualTo(TaskStatus.FAILED)
            assertThat(task.lastError).describedAs(interval).contains("Timed out")
        }

        @ParameterizedTest
        @ValueSource(strings = ["0", "500 microseconds", "-1 second"])
        fun `runPending - row below one millisecond - the run ends SUCCEEDED under the type's ten seconds`(
            interval: String,
        ) = runBlocking<Unit> {
            // Arrange
            withoutCheck()
            insertRow(interval)
            val type = importOrders(inCode = tenSeconds)
            val pendenz = queue(type) { _, _ -> delay(100) }
            val id = pendenz.enqueue(type, Orders("Nordwind"))

            // Act
            pendenz.runPending()

            assertThat(pendenz.find(id)!!.status).describedAs(interval).isEqualTo(TaskStatus.SUCCEEDED)
        }

        @ParameterizedTest
        @CsvSource("1 month, has months or years", "0, is below 1 ms")
        fun `runPending - unusable row, two tasks due - one warning with the type and the reason`(
            interval: String,
            reason: String,
        ) = runBlocking<Unit> {
            // Arrange
            withoutCheck()
            insertRow(interval)
            val type = importOrders()
            val pendenz = queue(type) { _, _ -> }
            repeat(2) { pendenz.enqueue(type, Orders("Nordwind")) }

            // Act
            pendenz.runPending()

            // Assert
            val warning = log.getEntries("skips the execution timeout of task type import-orders").single()
            assertThat(warning.formattedMessage).contains(reason)
        }

        @Test
        fun `runPending - row of NULL, 50 ms on the type - the run fails with the type's timeout`() =
            runBlocking<Unit> {
                // Arrange: under the longest timeout the handler would end after two seconds, SUCCEEDED
                withoutCheck()
                db.sql("""INSERT INTO "${timeoutTable.name}" VALUES ('import-orders', NULL)""")
                val type = importOrders(inCode = 50.ms)
                val pendenz = queue(type) { _, _ -> delay(2_000) }
                val id = pendenz.enqueue(type, Orders("Nordwind"))

                // Act
                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.FAILED)
                assertThat(task.lastError).contains("Timed out")
            }

        @Test
        fun `readExecutionTimeouts - rows of a month, of zero and of NULL for three types - lists all as not usable`() =
            runBlocking<Unit> {
                // Arrange
                withoutCheck()
                insertRow("1 month")
                db.sql("""INSERT INTO "${timeoutTable.name}" VALUES ('export-orders', interval '0')""")
                db.sql("""INSERT INTO "${timeoutTable.name}" VALUES ('archive-orders', NULL)""")
                val pendenz = queue(importOrders()) { _, _ -> }

                val rows = pendenz.readExecutionTimeouts()

                assertThat(
                    rows.map { "${it.taskType} isCalendarBased=${it.isCalendarBased} isUsable=${it.isUsable}" },
                ).containsExactly(
                    "archive-orders isCalendarBased=false isUsable=false",
                    "export-orders isCalendarBased=false isUsable=false",
                    "import-orders isCalendarBased=true isUsable=false",
                )
            }
    }

    @Nested
    inner class GeneratedTable {
        @ParameterizedTest
        @ValueSource(strings = ["1 month", "1 year", "0", "999 microseconds", "-1 second"])
        fun `generated table - row by the calendar or below one millisecond - refused by its check`(interval: String) {
            assertThatThrownBy { insertRow(interval) }
                .describedAs(interval)
                .isInstanceOf(SQLException::class.java)
                .hasMessageContaining("violates check constraint")
        }

        @ParameterizedTest
        @ValueSource(strings = ["1 millisecond", "36 hours", "2 days"])
        fun `generated table - row of a fixed length from one millisecond - accepted`(interval: String) {
            insertRow(interval)

            assertThat(db.count("""SELECT count(*) FROM "${timeoutTable.name}"""")).describedAs(interval).isEqualTo(1)
        }
    }

    @Nested
    inner class TableThatCannotBeRead {
        @Test
        fun `runPending - timeout table renamed, a task due - throws SQLException and leaves the task PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders()
                val pendenz = queue(type) { _, _ -> }
                val id = pendenz.enqueue(type, Orders("Nordwind"))
                rename(timeoutTable.name, "${timeoutTable.name}_away")

                // Act
                val outcome = runCatching { pendenz.runPending() }

                // Assert
                assertThat(outcome.exceptionOrNull()).isInstanceOf(SQLException::class.java)
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `runPending - timeout table renamed, nothing due - returns 0`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queue(importOrders()) { _, _ -> }
                rename(timeoutTable.name, "${timeoutTable.name}_away")

                val ran = pendenz.runPending()

                assertThat(ran).isEqualTo(0)
            }

        @Test
        fun `enqueue - timeout table renamed while a worker runs - the task stays PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders()
                val pendenz = queue(type) { _, _ -> }
                startWorker(pendenz)
                awaitStatus(pendenz, pendenz.enqueue(type, Orders("Nordwind")), TaskStatus.SUCCEEDED)
                rename(timeoutTable.name, "${timeoutTable.name}_away")

                // Act
                val id = pendenz.enqueue(type, Orders("Südwind"))

                // Assert: a fixed wait of 25 poll intervals, to show that the task is not claimed
                delay(500)
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `worker - renamed timeout table gets its name back - the task that stayed PENDING ends SUCCEEDED`() =
            runBlocking<Unit> {
                // Arrange
                val type = importOrders()
                val pendenz = queue(type) { _, _ -> }
                startWorker(pendenz)
                awaitStatus(pendenz, pendenz.enqueue(type, Orders("Nordwind")), TaskStatus.SUCCEEDED)
                rename(timeoutTable.name, "${timeoutTable.name}_away")
                val id = pendenz.enqueue(type, Orders("Südwind"))
                // A fixed wait of 25 poll intervals, to show that the worker did not claim the task meanwhile
                delay(500)
                check(pendenz.find(id)!!.status == TaskStatus.PENDING) { "the task was claimed without the table" }

                // Act
                rename("${timeoutTable.name}_away", timeoutTable.name)

                // Assert
                awaitStatus(pendenz, id, TaskStatus.SUCCEEDED)
            }
    }

    @Nested
    inner class NotEnabled {
        @Test
        fun `setExecutionTimeout - queue without enableExecutionTimeouts - IllegalStateException naming it`() {
            // Arrange
            val type = importOrders()
            val pendenz =
                Pendenz.create(table) {
                    dataSource(db.dataSource)
                    register(type) { _, _ -> }
                }

            // Act
            val outcome = runCatching { runBlocking { pendenz.setExecutionTimeout(type, tenSeconds) } }

            // Assert
            assertThat(outcome.exceptionOrNull())
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("enableExecutionTimeouts()")
        }

        @Test
        fun `runPending - queue without enableExecutionTimeouts, a row for its type - the row is not read`() =
            runBlocking<Unit> {
                // Arrange
                insertRow("50 milliseconds")
                val type = importOrders(inCode = tenSeconds)
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        register(type) { _, _ -> delay(200) }
                    }
                val id = pendenz.enqueue(type, Orders("Nordwind"))

                pendenz.runPending()

                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}

private val Int.ms: Duration get() = Duration.ofMillis(toLong())
