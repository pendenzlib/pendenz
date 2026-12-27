package io.github.pendenzlib.schedule

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.RetryLaterException
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.MarkdownSqlReader
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.io.File
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant

/**
 * The statements of the documentation that pick the open occurrence of a
 * schedule, run as they are written on rows the queue wrote. What an
 * occurrence starts inherits its creator (ADR 0019, ADR 0047), so the
 * creator alone does not tell an occurrence from the work it left.
 */
class ScheduleOccurrenceSqlEndToEndTest {
    @Serializable
    data class Report(
        val title: String,
    )

    private val reportType = TaskType.withJsonPayload<Report>("write-report")
    private val mailType = TaskType.withJsonPayload<Report>("mail-report")
    private val auditType = TaskType.withJsonPayload<Report>("audit-account")

    private lateinit var table: TaskTable<Long>

    @BeforeEach
    fun createTable() {
        table = TaskTable(name = "task_${db.uniqueSuffix()}")
        db.sql(PostgresDdlGenerator.createTable(table, reportType, mailType, auditType))
    }

    @Test
    fun `leaving - an occurrence left a follow-up and a cycle - cancels the next occurrence alone`() =
        runBlocking<Unit> {
            // Arrange
            leaveWorkOfAnOccurrenceOpen()

            // Act
            db.sql(findStatement("guide.md", "Leaving Pendenz", "billing_task"))

            // Assert
            assertThat(readStatusByType()).isEqualTo(ONLY_THE_OCCURRENCE_CANCELLED)
        }

    @Test
    fun `skip a run - an occurrence left a follow-up and a cycle - cancels the next occurrence alone`() =
        runBlocking<Unit> {
            // Arrange
            leaveWorkOfAnOccurrenceOpen()

            // Act
            db.sql(findStatement("sql-recipes.md", "Skip tonight's run", "pendenz_task"))

            // Assert
            assertThat(readStatusByType()).isEqualTo(ONLY_THE_OCCURRENCE_CANCELLED)
        }

    @Test
    fun `next run - an occurrence left a follow-up and a cycle - shows the next occurrence alone`() =
        runBlocking<Unit> {
            // Arrange
            leaveWorkOfAnOccurrenceOpen()
            val statement = findStatement("sql-recipes.md", "When does each schedule run next?", "pendenz_task")

            // Act
            val types = readRows(statement) { it.getString("task_type") }

            // Assert
            assertThat(types).containsExactly("write-report")
        }

    /**
     * One occurrence has run. It left a follow-up for later and a cycle whose tasks were deferred, and the
     * next occurrence waits for its fire time: all of them are `SCHEDULED`.
     */
    private suspend fun leaveWorkOfAnOccurrenceOpen() {
        val cycleTable = CycleTable(name = "${table.name}_cycle")
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        val clock = MutableClock(Instant.parse("2026-10-19T09:30:00Z"))
        val inTwoHours = Instant.parse("2026-10-19T12:00:00Z")
        val pendenz =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                clock(clock)
                enableCycles(cycleTable)
                register(reportType) { ctx, report ->
                    ctx.enqueue(mailType, report) { runAt = inTwoHours }
                    ctx.startCycle(auditType, CycleTaskDefinition.of(listOf(Report("Globex"), Report("Initech"))))
                }
                register(mailType) { _, _ -> }
                register(auditType) { _, _ -> throw RetryLaterException(inTwoHours, "the ledger is closed") }
                schedule("nightly-report", reportType, Report("October"), Schedule.every(Duration.ofHours(1)))
            }
        pendenz.runPending()
        clock.now = Instant.parse("2026-10-19T10:00:00Z")
        pendenz.runPending()
        assertThat(readStatusByType()).containsExactlyInAnyOrder(
            "write-report SUCCEEDED",
            "write-report SCHEDULED",
            "mail-report SCHEDULED",
            "audit-account SCHEDULED",
            "audit-account SCHEDULED",
        )
    }

    /** The first statement of the section, on the table of this test. */
    private fun findStatement(
        page: String,
        section: String,
        documentedTable: String,
    ): String =
        MarkdownSqlReader
            .read(File("../docs/$page"))
            .first { it.section == section }
            .sql
            .replace(documentedTable, "\"${table.name}\"")

    private fun readStatusByType(): List<String> =
        readRows("""SELECT task_type, status FROM "${table.name}" ORDER BY task_type, id""") {
            "${it.getString("task_type")} ${it.getString("status")}"
        }

    private fun <T> readRows(
        query: String,
        read: (ResultSet) -> T,
    ): List<T> =
        db.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(query).use { rows -> buildList { while (rows.next()) add(read(rows)) } }
            }
        }

    private companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()

        val ONLY_THE_OCCURRENCE_CANCELLED =
            listOf(
                "audit-account SCHEDULED",
                "audit-account SCHEDULED",
                "mail-report SCHEDULED",
                "write-report SUCCEEDED",
                "write-report CANCELLED",
            )
    }
}
