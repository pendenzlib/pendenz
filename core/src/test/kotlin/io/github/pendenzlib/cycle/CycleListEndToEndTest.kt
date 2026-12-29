package io.github.pendenzlib.cycle

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.schema.CycleColumnMapping
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

/** The list of cycles against PostgreSQL (ADR 0075): the mapping, the caller's transaction, rows written with SQL. */
class CycleListEndToEndTest {
    private val sendInvoiceType = TaskType.withJsonPayload<String>("send-invoice")
    private val customers = CycleTaskDefinition.of(listOf("Ada"))
    private val clock = MutableClock()

    private fun <ID : Any> pendenz(
        idType: IdType<ID>,
        columns: CycleColumnMapping = CycleColumnMapping(),
    ): Pair<Pendenz<ID>, CycleTable<ID>> {
        val tasks = db.createTable(idType, "listed")
        val cycles = CycleTable(idType, name = "${tasks.name}_cycle", columnMapping = columns)
        db.sql(PostgresDdlGenerator.createCycleTable(cycles))
        val pendenz =
            Pendenz.create(tasks) {
                dataSource(db.dataSource)
                clock(clock)
                enableCycles(cycles)
                register(sendInvoiceType) { _, _ -> }
            }
        return pendenz to cycles
    }

    @Test
    fun `read - renamed columns and uuid ids, three cycles of one creation time - two pages with each cycle once`() =
        runBlocking<Unit> {
            // Arrange
            val columns =
                CycleColumnMapping(
                    id = "run_id",
                    type = "kind",
                    status = "state",
                    createdAt = "inserted_at",
                    createdBy = "inserted_by",
                )
            val (pendenz, _) = pendenz(IdType.UUID, columns)
            val started = List(3) { pendenz.cycles.start(sendInvoiceType, customers) { createdBy = "ops" } }
            val query = CycleQuery(setOf("send-invoice"), setOf(CycleStatus.ACTIVE), "ops", limit = 2)

            // Act
            val first = pendenz.cycles.read(query)
            val second = pendenz.cycles.read(query.continueAfter(first.last()))

            // Assert
            assertThat(first).hasSize(2)
            assertThat((first + second).map { it.id }).containsExactlyInAnyOrderElementsOf(started)
        }

    @Test
    fun `read - cycle started on the caller's connection, not committed - is not in the list`() =
        runBlocking<Unit> {
            // Arrange
            val (pendenz, _) = pendenz(IdType.BIGINT)

            db.dataSource.connection.use { connection ->
                connection.autoCommit = false
                pendenz.cycles.start(connection, sendInvoiceType, customers)

                // Act
                val found = pendenz.cycles.read()

                // Assert
                assertThat(found).isEmpty()
            }
        }

    @Test
    fun `read - cycle started on the caller's connection, committed - is in the list`() =
        runBlocking<Unit> {
            // Arrange
            val (pendenz, _) = pendenz(IdType.BIGINT)
            val cycle =
                db.dataSource.connection.use { connection ->
                    connection.autoCommit = false
                    pendenz.cycles.start(connection, sendInvoiceType, customers).also { connection.commit() }
                }

            // Act
            val found = pendenz.cycles.read()

            // Assert
            assertThat(found.map { it.id }).containsExactly(cycle)
        }

    @Test
    fun `read - row inserted with SQL, of a type this queue does not know - is listed with its type`() =
        runBlocking<Unit> {
            // Arrange
            val (pendenz, cycles) = pendenz(IdType.BIGINT)
            db.sql("""INSERT INTO "${cycles.name}" (task_type, status) VALUES ('archive-invoice', 'ACTIVE')""")

            // Act
            val found = pendenz.cycles.read(CycleQuery(taskTypes = setOf("archive-invoice")))

            // Assert
            assertThat(found.map { it.taskType }).containsExactly("archive-invoice")
        }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
