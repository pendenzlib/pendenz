package io.github.pendenzlib.worker

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.WorkerState
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.awaitStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.time.Duration

/** The open poll of a worker (ADR 0079) under faults of the tables on PostgreSQL. */
class WorkerStateEndToEndTest {
    @Serializable
    data class Reminder(
        val customer: String,
    )

    private val reminderType =
        TaskType.withJsonPayload<Reminder>(
            "send-reminder",
            retryPolicy = NoRetryPolicy,
            resource = TaskResourceAssignment.fixed("mail-server", maxRunning = 2),
        )

    private lateinit var table: TaskTable<Long>
    private lateinit var limits: String
    private lateinit var pendenz: Pendenz<Long>
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()

    @BeforeEach
    fun createTables() {
        table = db.createTable("worker_state", reminderType)
        limits = db.uniqueName("worker_state_limit")
        db.sql(PostgresDdlGenerator.createResourceLimitTable(ResourceLimitTable(limits)))
        pendenz =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                enableResourceLimits(ResourceLimitTable(limits))
                register(reminderType) { _, _ -> }
            }
    }

    @AfterEach
    fun stopWorkers() =
        runBlocking<Unit> {
            workers.forEach { it.cancelAndJoin() }
        }

    private fun startWorker() {
        val options =
            WorkerOptions(
                pollInterval = Duration.ofMillis(20),
                maintenanceInterval = Duration.ZERO,
            )
        workers += pendenz.startWorker(scope, options)
    }

    private fun awaitState(assertion: (WorkerState) -> Unit) {
        await atMost Duration.ofSeconds(10) untilAsserted { assertion(pendenz.getWorkerStates().single()) }
    }

    private fun awaitOpenPoll(atLeast: Duration = Duration.ofMillis(500)) =
        awaitState { assertThat(it.openPollDuration).isGreaterThan(atLeast) }

    private fun awaitSuccessfulPoll() =
        awaitState {
            assertThat(it.lastPollSucceededAt).isNotNull()
            assertThat(it.openPollDuration).isZero()
        }

    /** Runs [block] while another session holds the limit table. */
    private fun withLockedLimits(block: () -> Unit) {
        db.dataSource.connection.use { session ->
            session.autoCommit = false
            session.createStatement().use { it.execute("LOCK TABLE $limits IN ACCESS EXCLUSIVE MODE") }
            try {
                block()
            } finally {
                session.rollback()
            }
        }
    }

    private fun refusePromotionOf(customer: String) {
        val function = db.uniqueName("refuse")
        db.sql(
            "CREATE FUNCTION $function() RETURNS trigger LANGUAGE plpgsql AS " +
                "'BEGIN RAISE EXCEPTION ''this row is closed''; END'",
        )
        db.sql(
            """CREATE TRIGGER refuse BEFORE UPDATE ON "${table.name}" FOR EACH ROW """ +
                "WHEN (NEW.status = 'PENDING' AND NEW.correlation_id = '$customer') EXECUTE FUNCTION $function()",
        )
    }

    /** Stores [count] due tasks whose promotion the database refuses. */
    private fun insertRefusedReminders(count: Int) {
        refusePromotionOf("closed-customer")
        db.sql(
            """INSERT INTO "${table.name}" (task_type, payload, status, run_at, correlation_id) """ +
                "SELECT 'send-reminder', '{\"customer\":\"Ada\"}', 'SCHEDULED', now() - interval '1 minute', " +
                "'closed-customer' FROM generate_series(1, $count)",
        )
    }

    @Test
    fun `open poll - the limit table is renamed and renamed back - grows over the failed polls, then zero`() {
        // Arrange
        startWorker()
        awaitSuccessfulPoll()

        // Act
        db.sql("ALTER TABLE $limits RENAME TO ${limits}_away")

        // Assert
        awaitOpenPoll()
        db.sql("ALTER TABLE ${limits}_away RENAME TO $limits")
        awaitSuccessfulPoll()
    }

    @Test
    fun `open poll - another session locks the limit table - grows while the lock is held`() {
        // Arrange
        startWorker()
        awaitSuccessfulPoll()

        // Act
        withLockedLimits {
            // Assert
            awaitOpenPoll()
        }
        awaitSuccessfulPoll()
    }

    @Test
    fun `open poll - the insert of a declared limit waits for a lock - grows from the start of the worker`() {
        // Act
        withLockedLimits {
            startWorker()

            // Assert
            awaitOpenPoll()
            awaitState { assertThat(it.lastPollSucceededAt).isNull() }
        }
        awaitSuccessfulPoll()
    }

    @Test
    fun `open poll - 150 due rows refuse their promotion - zero once they are set aside, and a due task runs`() =
        runBlocking<Unit> {
            // Arrange
            insertRefusedReminders(150)
            val due = pendenz.enqueue(reminderType, Reminder("Bob"))

            // Act
            startWorker()

            // Assert
            awaitStatus(pendenz, due, TaskStatus.SUCCEEDED)
            awaitSuccessfulPoll()
        }

    @Test
    fun `open poll - more due rows refuse their promotion than a worker sets aside - grows, and nothing runs`() =
        runBlocking<Unit> {
            // Arrange
            insertRefusedReminders(1_001)
            val due = pendenz.enqueue(reminderType, Reminder("Bob"))

            // Act
            startWorker()

            // Assert
            awaitOpenPoll(atLeast = Duration.ofSeconds(3))
            assertThat(pendenz.find(due)!!.status).isEqualTo(TaskStatus.PENDING)
            awaitState { assertThat(it.lastPollSucceededAt).isNull() }
        }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
