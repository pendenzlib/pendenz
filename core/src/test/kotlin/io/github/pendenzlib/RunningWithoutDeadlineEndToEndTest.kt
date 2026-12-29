package io.github.pendenzlib

import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.cycle.PlanOptions
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.MarkdownSqlReader
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.io.File
import java.time.Duration
import java.time.Instant

/**
 * What becomes of a task that SQL left `RUNNING` without `locked_until`, and that the statements of
 * `docs/sql-recipes.md` release it (ADR 0091). They are run as the page has them, with the table and the id of
 * the test in place of `pendenz_task` and 42.
 */
class RunningWithoutDeadlineEndToEndTest {
    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()

        private const val SECTION = "Release a running task without a deadline"
    }

    @Serializable
    data class Greeting(
        val name: String,
    )

    private val greetType =
        TaskType.withJsonPayload<Greeting>(
            "greet",
            retryPolicy = NoRetryPolicy,
            resource = TaskResourceAssignment.fixed("mail-server", maxRunning = 1),
        )
    private lateinit var table: TaskTable<Long>
    private lateinit var pendenz: Pendenz<Long>

    @BeforeEach
    fun createSchema() {
        table = db.createTable()
        val limitTable = ResourceLimitTable(db.uniqueName("limit"))
        db.sql(PostgresDdlGenerator.createResourceLimitTable(limitTable))
        val cycleTable = CycleTable(name = db.uniqueName("cycle"))
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        pendenz =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                enableCycles(cycleTable)
                cycleSource(greetType) { CycleTaskDefinition.of(listOf(Greeting("Bob"))) }
                enableResourceLimits(limitTable)
                register(greetType) { _, _ -> }
            }
    }

    @Test
    fun `run pending - RUNNING without a deadline - leaves it and the task that waits for its slot`() =
        runBlocking<Unit> {
            // Arrange
            val stuck = enqueueStuck()
            val waiting = pendenz.enqueue(greetType, Greeting("Bob"))

            // Act
            val ran = pendenz.runPending()

            // Assert
            assertThat(ran).isZero()
            assertThat(pendenz.find(stuck)!!.status).isEqualTo(TaskStatus.RUNNING)
            assertThat(pendenz.find(waiting)!!.status).isEqualTo(TaskStatus.PENDING)
        }

    @Test
    fun `release recipe - deadline set to now - records a failed attempt and frees the slot`() =
        runBlocking<Unit> {
            // Arrange
            val stuck = enqueueStuck()
            val waiting = pendenz.enqueue(greetType, Greeting("Bob"))

            // Act
            runRecipe(0, stuck)
            pendenz.runPending()

            // Assert
            val released = pendenz.find(stuck)!!
            assertThat(released.status).isEqualTo(TaskStatus.FAILED)
            assertThat(released.lastError).contains("lock expired")
            assertThat(pendenz.find(waiting)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
        }

    @Test
    fun `release recipe - set to PENDING - runs again`() =
        runBlocking<Unit> {
            // Arrange
            val stuck = enqueueStuck()

            // Act
            runRecipe(1, stuck)
            pendenz.runPending()

            // Assert
            assertThat(pendenz.find(stuck)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
        }

    @Test
    fun `release recipe - planned for tomorrow, then set RUNNING - set to PENDING it is due and runs`() =
        runBlocking<Unit> {
            // Arrange
            val tomorrow = Instant.now().plus(Duration.ofDays(1))
            val planned = pendenz.enqueue(greetType, Greeting("Ada")) { runAt = tomorrow }
            db.sql("UPDATE \"${table.name}\" SET status_reason = 'closed until tomorrow' WHERE id = $planned")
            clearDeadline(planned)

            // Act
            runRecipe(1, planned)

            // Assert
            val released = pendenz.find(planned)!!
            assertThat(released.status).isEqualTo(TaskStatus.PENDING)
            assertThat(released.statusReason).isNull()
            assertThat(pendenz.runPending()).isEqualTo(1)
        }

    @Test
    fun `release recipe - RUNNING with a deadline - changes no row`() =
        runBlocking<Unit> {
            // Arrange
            val running = enqueueStuck()
            db.sql("UPDATE \"${table.name}\" SET locked_until = now() + interval '1 minute' WHERE id = $running")

            // Act
            val changedRowCounts = listOf(runRecipe(0, running), runRecipe(1, running))

            // Assert
            assertThat(changedRowCounts).containsOnly(0)
        }

    @Test
    fun `restart - CANCELLED with a lock without a deadline - false, and true after the recipe cleared the lock`() =
        runBlocking<Unit> {
            // Arrange
            val stuck = enqueueStuck()
            pendenz.cancel(stuck)
            val restartedBefore = pendenz.restart(stuck)

            // Act
            runRecipe(2, stuck)

            // Assert
            assertThat(restartedBefore).isFalse()
            assertThat(pendenz.restart(stuck)).isTrue()
        }

    @Test
    fun `release recipe - CANCELLED without a lock - changes no row`() =
        runBlocking<Unit> {
            // Arrange
            val cancelled = pendenz.enqueue(greetType, Greeting("Ada"))
            pendenz.cancel(cancelled)

            val changedRowCount = runRecipe(2, cancelled)

            assertThat(changedRowCount).isZero()
        }

    @Test
    fun `cancel a cycle - its task RUNNING without a deadline - holds the next cycle until the recipe ran`() =
        runBlocking<Unit> {
            // Arrange
            val first = pendenz.cycles.start(greetType, CycleTaskDefinition.of(listOf(Greeting("Ada"))))
            val stuck = db.long("SELECT id FROM \"${table.name}\"")
            clearDeadline(stuck)
            val behindFirst = PlanOptions(predecessorId = first, awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY)
            val next = pendenz.cycles.plan(greetType, behindFirst)
            pendenz.cycles.cancel(first)
            pendenz.runMaintenance()
            val statusBefore = pendenz.cycles.find(next)!!.status

            // Act
            runRecipe(2, stuck)
            pendenz.runMaintenance()

            // Assert
            assertThat(statusBefore).isEqualTo(CycleStatus.PLANNED)
            assertThat(pendenz.cycles.find(next)!!.status).isEqualTo(CycleStatus.ACTIVE)
        }

    /** A task as SQL leaves it that clears the deadline alone: the worker it names is gone. */
    private suspend fun enqueueStuck(): Long {
        val id = pendenz.enqueue(greetType, Greeting("Ada"))
        clearDeadline(id)
        return id
    }

    private fun clearDeadline(id: Long) {
        db.sql(
            "UPDATE \"${table.name}\" SET status = 'RUNNING', attempts = 1, locked_by = 'gone', locked_until = NULL " +
                "WHERE id = $id",
        )
    }

    /** Runs the statement at [position] in the section of the page on the task with this [id]; returns the rows. */
    private fun runRecipe(
        position: Int,
        id: Long,
    ): Int {
        val recipe = MarkdownSqlReader.read(File("../docs/sql-recipes.md")).filter { it.section == SECTION }[position]
        return db.sql(recipe.sql.replace("pendenz_task", "\"${table.name}\"").replace("id = 42", "id = $id"))
    }
}
