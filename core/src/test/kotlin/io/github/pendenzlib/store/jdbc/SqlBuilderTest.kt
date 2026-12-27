package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.TaskTable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The builders with which a dialect replaces statements of another one (ADR 0083). */
class SqlBuilderTest {
    private val taskTable = TaskTable(name = "billing_task")
    private val payloadColumns = listOf(PayloadColumn("payload", SqlType.JSONB))
    private val taskSql = PostgresSqlDialect.createTaskSql(taskTable, payloadColumns, null, null)
    private val cycleSql = PostgresSqlDialect.createCycleSql(taskTable, CycleTable(name = "billing_cycle"))

    /** What every getter of the statements returns, by its name. */
    private fun getStatements(sql: Any): Map<String, Any?> =
        sql.javaClass.methods
            .filter { it.name.startsWith("get") && it.name != "getClass" && it.parameterCount == 0 }
            .associate { it.name to it.invoke(sql) }

    @Test
    fun `task statements - one replaced through the builder - that one is new and the others are the same`() {
        // Act
        val changed = taskSql.toBuilder().readBacklog("SELECT 1").build()

        // Assert
        assertThat(getStatements(changed)).isEqualTo(getStatements(taskSql) + ("getReadBacklog" to "SELECT 1"))
    }

    @Test
    fun `cycle statements - one replaced through the builder - that one is new and the others are the same`() {
        // Act
        val changed = cycleSql.toBuilder().holdLane("SELECT 1").build()

        // Assert
        assertThat(getStatements(changed)).isEqualTo(getStatements(cycleSql) + ("getHoldLane" to "SELECT 1"))
    }

    @Test
    fun `task and cycle statements - every one replaced - each getter has the value of its setter`() {
        listOf(taskSql.toBuilder(), cycleSql.toBuilder()).forEach { builder ->
            // Arrange
            val setters =
                builder.javaClass.methods.filter {
                    it.returnType == builder.javaClass &&
                        it.parameterCount == 1
                }
            val statement = { _: Any -> "SELECT 1" }
            val searchedFor = { _: Any, _: Any, _: Any -> "SELECT 1" }
            val values =
                setters.associate { setter ->
                    "get" + setter.name.replaceFirstChar { it.uppercase() } to
                        when (setter.parameterTypes.single()) {
                            String::class.java -> "statement ${setter.name}"
                            Function3::class.java -> searchedFor
                            else -> statement
                        }
                }

            // Act
            setters.forEach { it.invoke(builder, values.getValue("get" + it.name.replaceFirstChar(Char::uppercase))) }
            val built = builder.javaClass.getMethod("build").invoke(builder)

            // Assert
            assertThat(getStatements(built)).describedAs(built.javaClass.simpleName).isEqualTo(values)
        }
    }
}
