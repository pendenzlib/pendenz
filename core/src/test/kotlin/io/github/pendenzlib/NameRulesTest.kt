package io.github.pendenzlib

import io.github.pendenzlib.testing.NameRules
import io.github.pendenzlib.testing.SourceFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** The naming rules the source text shows exactly (ADR 0070 and ADR 0071). */
class NameRulesTest {
    private fun sample(vararg body: String) =
        SourceFile("worker/Sample.kt", listOf("package io.github.pendenzlib.worker", "") + body)

    @Test
    fun `name rules - the sources of the core as they are - no finding`() {
        // Act
        val findings = NameRules.findViolations(SourceFile.readMainSources())

        // Assert
        assertThat(findings).isEmpty()
    }

    @Nested
    inner class Types {
        @Test
        fun `last word - top-level type ending in neither list - one finding with file and line`() {
            // Arrange
            val source = sample("internal class RecurrencePlanning")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).containsExactly(
                "worker/Sample.kt:3: the type RecurrencePlanning ends in Planning, " +
                    "which is in neither list of ADR 0070",
            )
        }

        @ParameterizedTest
        @ValueSource(strings = ["internal class DueCyclePlanner", "internal class ClaimedTask(val id: Long)"])
        fun `last word - one word of each list - no finding`(declaration: String) {
            // Act
            val findings = NameRules.findViolations(listOf(sample(declaration)))

            // Assert
            assertThat(findings).describedAs(declaration).isEmpty()
        }

        @Test
        fun `last word - plural that is not one of the four - one finding`() {
            // Arrange
            val source = sample("internal class QueueTables")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).singleElement().asString().contains("QueueTables ends in Tables")
        }

        @Test
        fun `utils - a class, not an object, ending in Utils - one finding`() {
            // Arrange
            val source = sample("internal class OperatorMoveUtils")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(
                findings,
            ).containsExactly("worker/Sample.kt:3: the type OperatorMoveUtils ends in Utils but is no object")
        }

        @Test
        fun `utils - an object ending in Utils - no finding`() {
            // Act
            val findings = NameRules.findViolations(listOf(sample("internal object OperatorMoveUtils")))

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `last word - nested type of one word - no finding`() {
            // Arrange
            val source = sample("internal class TaskType {", "    class Builder", "}")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).isEmpty()
        }

        @ParameterizedTest
        @ValueSource(strings = ["Pendenz", "PendenzMcp", "PendenzJava", "CyclesJava", "ResourcesJava"])
        fun `last word - each of the five excepted names - no finding`(name: String) {
            // Act
            val findings = NameRules.findViolations(listOf(sample("public class $name")))

            // Assert
            assertThat(findings).describedAs(name).isEmpty()
        }
    }

    @Nested
    inner class Functions {
        @Test
        fun `preposition - function during in a class - one finding`() {
            // Arrange
            val source = sample("internal class CycleStartReentryGuard {", "    fun during(id: Long) {}", "}")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(
                findings,
            ).containsExactly("worker/Sample.kt:4: the function during is named by a preposition alone")
        }

        @ParameterizedTest
        @ValueSource(strings = ["during", "of"])
        fun `preposition - function in a companion object - no finding`(name: String) {
            // Arrange
            val source =
                sample(
                    "internal class CycleStartReentryGuard {",
                    "    companion object {",
                    "        fun $name(id: Long): CycleStartReentryGuard = CycleStartReentryGuard()",
                    "    }",
                    "}",
                )

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).describedAs(name).isEmpty()
        }
    }

    @Nested
    inner class Values {
        @Test
        fun `property - named from - one finding`() {
            // Arrange
            val source = sample("internal class OperatorMove {", "    val from: String = \"PENDING\"", "}")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).containsExactly(
                "worker/Sample.kt:4: the property from is named by a preposition or a question word alone",
            )
        }

        @Test
        fun `property - named fromStatus - no finding`() {
            // Arrange
            val source = sample("internal class OperatorMove {", "    val fromStatus: String = \"PENDING\"", "}")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `parameter - tx of a function - one finding`() {
            // Arrange
            val source = sample("internal fun insertTask(", "    tx: Any,", "    id: Long,", ") {}")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).containsExactly("worker/Sample.kt:4: the parameter tx has fewer than three letters")
        }

        @Test
        fun `parameter - tx of a lambda, it, catch, destructuring and type parameter - no finding`() {
            // Arrange
            val source =
                sample(
                    "internal fun <P> insertTasks(tasks: List<Pair<String, P>>) {",
                    "    tasks.forEach { tx -> println(tx) }",
                    "    tasks.forEach { println(it) }",
                    "    val (from, to) = tasks.first()",
                    "    try { println(from + to) } catch (e: Exception) { println(e) }",
                    "}",
                )

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `parameter - tx inside the function type of a parameter - no finding`() {
            // Arrange
            val source = sample("internal fun runInTransaction(block: (tx: Any) -> Unit) {}")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `parameter - to of a constructor without val - one finding`() {
            // Arrange
            val source = sample("internal class OperatorMove(", "    to: String,", ")")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).containsExactly(
                "worker/Sample.kt:4: the parameter to is named by a preposition or a question word alone",
            )
        }

        @Test
        fun `text - a name in a string or a comment - no finding`() {
            // Arrange
            val source = sample("// val to = 1", "internal val greeting: String = \"val to = \${1 + 1} class Plans\"")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).isEmpty()
        }
    }
}
