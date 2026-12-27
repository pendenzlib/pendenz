package io.github.pendenzlib.schema

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

/**
 * A table name close to PostgreSQL's limit of 63 bytes: every name derived
 * from it is cut and given a hash, so nothing collides and the notify
 * trigger does not fail (ADR 0028).
 */
class LongTableNameEndToEndTest {
    @Serializable
    data class Greeting(
        val name: String,
    )

    private val greetType = TaskType.withJsonPayload<Greeting>("greet")

    @Test
    fun `generated DDL - table name of sixty characters - every index and view exists, an enqueue succeeds`() =
        runBlocking<Unit> {
            // Arrange
            val table = TaskTable(name = longName())
            db.sql(PostgresDdlGenerator.createTable(table, greetType))
            db.sql(PostgresOperatorDdlGenerator.createViews(table))
            db.sql(PostgresOperatorDdlGenerator.createFunctions(table))
            db.sql(PostgresDdlGenerator.createNotifyTrigger(table))
            val pendenz =
                Pendenz.create(table) {
                    dataSource(db.dataSource)
                    register(greetType) { _, _ -> }
                }

            // Act
            val id = pendenz.enqueue(greetType, Greeting("Ada"))

            // Assert: the primary key and the nine generated indexes, none lost to a cut name
            assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
            assertThat(db.count("SELECT count(*) FROM pg_indexes WHERE tablename = '${table.name}'")).isEqualTo(10)
            assertThat(db.count("SELECT count(*) FROM pg_views WHERE viewname LIKE '${table.name.take(40)}%'"))
                .isEqualTo(3)
        }

    @Test
    fun `notify channel - table name of sixty characters - fits into 63 bytes`() {
        // Arrange
        val table = TaskTable(name = longName())

        // Act
        val channel = PostgresDdlGenerator.resolveNotifyChannel(table)

        // Assert
        assertThat(channel.toByteArray(Charsets.UTF_8).size).isLessThanOrEqualTo(63)
    }

    @Test
    fun `generated DDL - name of two-byte letters, too long with a suffix - every index and view exists`() {
        // Arrange: 30 letters of two bytes each and what makes the name unique, 63 bytes at most
        val unique = db.uniqueSuffix()
        val table = TaskTable(name = unique.padEnd(unique.length + (63 - unique.length) / 2, 'ä'))

        // Act
        db.sql(PostgresDdlGenerator.createTable(table, greetType))
        db.sql(PostgresOperatorDdlGenerator.createViews(table))

        // Assert
        assertThat(db.count("SELECT count(*) FROM pg_indexes WHERE tablename = '${table.name}'")).isEqualTo(10)
        assertThat(db.count("SELECT count(*) FROM pg_views WHERE viewname LIKE '$unique%'")).isEqualTo(3)
    }

    /** Sixty characters, unique per call, as a long but legal table name. */
    private fun longName(): String {
        val unique = db.uniqueSuffix()
        return "customer_onboarding_document_verification_".padEnd(60 - unique.length, 'x') + unique
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
