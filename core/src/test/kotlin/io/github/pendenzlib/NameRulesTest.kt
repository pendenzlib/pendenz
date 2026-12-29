package io.github.pendenzlib

import io.github.pendenzlib.testing.NameList
import io.github.pendenzlib.testing.NameRules
import io.github.pendenzlib.testing.SourceFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** The naming rules the source text shows exactly (ADR 0070, ADR 0071, ADR 0082 and ADR 0088). */
class NameRulesTest {
    /** A file whose types begin on line 3; the type behind them, on the last line, has the name of the file. */
    private fun sample(vararg body: String) =
        SourceFile(
            "worker/SampleTask.kt",
            listOf("package io.github.pendenzlib.worker", "") + body + "class SampleTask",
        )

    @Test
    fun `name rules - the sources of the core as they are - no finding`() {
        // Act
        val findings = NameRules.findViolations(SourceFile.readMainSources())

        // Assert
        assertThat(findings).isEmpty()
    }

    @Test
    fun `list of names - the sources of the core as they are - no difference`() {
        // Act
        val differences = NameList.findDifferences(SourceFile.readMainSources(), NameList.readListedNames())

        // Assert
        assertThat(differences).isEmpty()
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
                "worker/SampleTask.kt:3: the type RecurrencePlanning ends in Planning, " +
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
            ).containsExactly("worker/SampleTask.kt:3: the type OperatorMoveUtils ends in Utils but is no object")
        }

        @Test
        fun `utils - an object ending in Utils - no finding`() {
            // Act
            val findings = NameRules.findViolations(listOf(sample("internal object OperatorMoveUtils")))

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `nested type - one word - one finding`() {
            // Arrange
            val source = sample("internal class PollTracker {", "    private class State", "}")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).containsExactly(
                "worker/SampleTask.kt:4: the nested type PollTracker.State has no word in front of State",
            )
        }

        @Test
        fun `nested type - last word in neither list - one finding`() {
            // Arrange
            val source = sample("internal class PollTracker {", "    private class PollNumbers", "}")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).containsExactly(
                "worker/SampleTask.kt:4: the type PollNumbers ends in Numbers, which is in neither list of ADR 0070",
            )
        }

        @Test
        fun `nested type - Repair behind a constructor with a lambda as default - one finding`() {
            // Arrange
            val source =
                sample(
                    "internal class PromotionPass(",
                    "    private val onEnd: () -> Unit = {},",
                    ") : MaintenancePass() {",
                    "    private class Repair(val id: Long)",
                    "}",
                )

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).singleElement().asString().contains("the type Repair ends in Repair")
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "class TaskType { class Builder }",
                "sealed interface Retention { data object Keep : Retention }",
                "sealed class Retention(val days: Int) { class Delete(days: Int) : Retention(days) }",
                "enum class TaskStatus { PENDING; enum class Kind { OPEN } }",
                "class SchemaFinding { enum class Severity { ERROR } }",
            ],
        )
        fun `nested type - builder, variant of the outer type or excepted name - no finding`(declaration: String) {
            // Act
            val findings = NameRules.findViolations(listOf(sample(declaration)))

            // Assert
            assertThat(findings).describedAs(declaration).isEmpty()
        }

        @ParameterizedTest
        @ValueSource(strings = ["Comparable<Backlog>", "CountedRows(Backlog.EMPTY)", "Backlog.CountedRows()"])
        fun `nested type - outer type only as an argument or a qualifier of the supertype - one finding`(
            supertype: String,
        ) {
            // Act
            val findings = NameRules.findViolations(listOf(sample("class Backlog { class Row : $supertype }")))

            // Assert
            assertThat(findings)
                .describedAs(supertype)
                .singleElement()
                .asString()
                .contains("Backlog.Row has no word")
        }

        @Test
        fun `nested type - outer type with type arguments beside an interface - no finding`() {
            // Arrange
            val source = sample("sealed class Retention<T>(val days: Int) { class Keep : Rule<T>, Retention<T>(1) }")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `nested type - Kind in another type than TaskStatus - one finding`() {
            // Act
            val findings = NameRules.findViolations(listOf(sample("class CycleStatus { enum class Kind { OPEN } }")))

            // Assert
            assertThat(findings).singleElement().asString().contains("the type Kind ends in Kind")
        }

        @ParameterizedTest
        @ValueSource(strings = ["Pendenz", "PendenzMcp", "PendenzJava", "CyclesJava", "ResourcesJava", "PausesJava"])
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
            ).containsExactly("worker/SampleTask.kt:4: the function during is named by a preposition alone")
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
    inner class FirstWords {
        @ParameterizedTest
        @ValueSource(strings = ["freeze", "columns", "due"])
        fun `first word - no verb of the list - one finding`(name: String) {
            // Arrange
            val source = sample("internal class TaskStore {", "    private fun $name() {}", "}")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).containsExactly(
                "worker/SampleTask.kt:4: the function $name begins with $name, which is not in NameRules.VERBS",
            )
        }

        @Test
        fun `first word - top-level function with a receiver and type parameters - one finding`() {
            // Arrange
            val source = sample("internal class TaskStore", "internal fun <P : Any> Map<String, P>.frozen(): Int = 1")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(
                findings,
            ).singleElement().asString().contains("SampleTask.kt:4: the function frozen begins with frozen")
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "companion object { fun daily(): Schedule = TODO() }",
                "class Builder { fun table(name: String): Builder = this }",
                "@Bean fun taskQueue(): Any = TODO()",
                "@Bean(\"queue\") internal fun taskQueue(): Any = TODO()",
                "@Bean @Deprecated(\"old\", ReplaceWith(\"other()\")) fun taskQueue(): Any = TODO()",
                "override fun close() {}",
                "private inline fun toPayload() {}",
                "fun asPayload() {}",
                "fun onFailed() {}",
                "operator fun invoke() {}",
                "fun createWorkerState() {}",
            ],
        )
        fun `first word - the forms without a verb, an override and a verb of the list - no finding`(member: String) {
            // Act
            val findings = NameRules.findViolations(listOf(sample("internal class TaskSchedule {", member, "}")))

            // Assert
            assertThat(findings).describedAs(member).isEmpty()
        }

        @ParameterizedTest
        @ValueSource(strings = ["(() -> Unit)", "Map<String, (Int) -> Unit>", "<P : Comparable<P>> P"])
        fun `first word - receiver with brackets - one finding with the name of the function`(receiver: String) {
            // Arrange
            val source = sample("internal class TaskStore { fun $receiver.freeze() {} }")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings)
                .describedAs(receiver)
                .singleElement()
                .asString()
                .contains("the function freeze begins")
        }

        @Test
        fun `first word - private function of a companion object - one finding`() {
            // Arrange
            val source = sample("class TaskCodec {", "companion object { private fun defaultMapper() {} }", "}")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).singleElement().asString().contains("the function defaultMapper begins with default")
        }

        @Test
        fun `or - keepOrGiveBack - one finding`() {
            // Arrange
            val source = sample("internal class TaskWorker {", "    fun keepOrGiveBack() {}", "}")

            // Act
            val findings = NameRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).containsExactly("worker/SampleTask.kt:4: the function keepOrGiveBack joins two by Or")
        }

        @Test
        fun `or - getLongOrNull - no finding`() {
            // Act
            val findings = NameRules.findViolations(listOf(sample("class TaskRow {", "fun getLongOrNull() {}", "}")))

            // Assert
            assertThat(findings).isEmpty()
        }
    }

    @Nested
    inner class Files {
        private fun findInFile(
            path: String,
            vararg lines: String,
        ) = NameRules.findViolations(listOf(SourceFile(path, lines.toList())))

        @Test
        fun `file - functions and no type - one finding`() {
            // Act
            val findings = findInFile("Due.kt", "internal fun isDue(): Boolean = true")

            // Assert
            assertThat(findings).containsExactly("Due.kt: the file holds no type")
        }

        @Test
        fun `file - the name of none of its types - one finding`() {
            // Act
            val findings = findInFile("HandlerDecisions.kt", "class HandlerDecisionMapper", "class DeferTaskException")

            // Assert
            assertThat(findings).containsExactly("HandlerDecisions.kt: the file has the name of none of its types")
        }

        @Test
        fun `file - the name of its second type, and a function - no finding`() {
            // Act
            val findings =
                findInFile("worker/HandlerRunner.kt", "class RunResult", "class HandlerRunner", "fun runHandler() {}")

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `file - class for Java that JvmName gives a plural - one finding`() {
            // Act
            val findings = findInFile("JavaTaskHandler.kt", "@file:JvmName(\"JavaHandlers\")", "class JavaTaskHandler")

            // Assert
            assertThat(findings).containsExactly(
                "JavaTaskHandler.kt:1: the class JavaHandlers of a file does not end in Utils",
            )
        }

        @Test
        fun `file - class for Java that JvmName ends in Utils - no finding`() {
            // Act
            val findings =
                findInFile("JavaTaskHandler.kt", "@file:JvmName(\"JavaHandlerUtils\")", "class JavaTaskHandler")

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `file - main function in Main - one finding`() {
            // Act
            val findings = findInFile("Demo.kt", "fun main() {}")

            // Assert
            assertThat(findings).singleElement().asString().contains("neither ends in Main")
        }

        @ParameterizedTest
        @ValueSource(strings = ["DemoMain.kt", "ShopApplication.kt"])
        fun `file - main function in a file that ends in Main or has the name of its type - no finding`(path: String) {
            // Act
            val findings =
                NameRules.findExampleViolations(
                    listOf(SourceFile(path, listOf("class ShopApplication", "", "fun main() {}"))),
                    emptySet(),
                )

            // Assert
            assertThat(findings).describedAs(path).isEmpty()
        }
    }

    @Nested
    inner class Examples {
        @Test
        fun `example - type in the plural - one finding`() {
            // Act
            val findings =
                NameRules.findExampleViolations(
                    listOf(sample("class ProductReader", "class Products")),
                    emptySet(),
                )

            // Assert
            assertThat(findings).containsExactly("worker/SampleTask.kt:4: the type Products is a plural")
        }

        @Test
        fun `example - migration of Flyway in the plural - no finding`() {
            // Arrange
            val source = SourceFile("V2__operator_functions.kt", listOf("class V2__operator_functions"))

            // Act
            val findings = NameRules.findExampleViolations(listOf(source), emptySet())

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `example - last word of the application, nested type of one word - no finding`() {
            // Arrange
            val source = sample("object Billing {", "    data class Invoice(val id: Long)", "    class Address", "}")

            // Act
            val findings = NameRules.findExampleViolations(listOf(source), emptySet())

            // Assert
            assertThat(findings).isEmpty()
        }

        private val escalation = listOf(sample("class TicketDesk {", "    fun escalateTicket() {}", "}"))

        @Test
        fun `example - verb of the application, not listed - one finding`() {
            // Act
            val findings = NameRules.findExampleViolations(escalation, emptySet())

            // Assert
            assertThat(findings).singleElement().asString().contains("begins with escalate")
        }

        @Test
        fun `example - verb of the application, listed - no finding`() {
            // Act
            val findings = NameRules.findExampleViolations(escalation, setOf("escalate"))

            // Assert
            assertThat(findings).isEmpty()
        }
    }

    @Nested
    inner class Fields {
        @ParameterizedTest
        @ValueSource(
            strings = [
                "internal class TaskPromoter(private val store: TaskStore)",
                "internal class TaskPromoter(options: WorkerOptions)",
                "internal class TaskPromoter { private val registry = createRegistry() }",
                "internal class TaskPromoter { lateinit var context: TaskContext }",
            ],
        )
        fun `field - named by its role alone - one finding`(declaration: String) {
            // Act
            val findings = NameRules.findViolations(listOf(sample(declaration)))

            // Assert
            assertThat(findings)
                .describedAs(declaration)
                .singleElement()
                .asString()
                .contains("is named by its role alone")
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "internal class TaskPromoter(private val taskStore: TaskStore, clock: Clock)",
                "internal class TaskPromoter { fun promoteDueRows(store: TaskStore) { val listener = store } }",
                "class PendenzProperties { val worker: WorkerProperties = WorkerProperties() }",
            ],
        )
        fun `field - of what in front, a function's own name, or a configuration key - no finding`(
            declaration: String,
        ) {
            // Act
            val findings = NameRules.findViolations(listOf(sample(declaration)))

            // Assert
            assertThat(findings).describedAs(declaration).isEmpty()
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "internal class CycleEvent(val type: String)",
                "internal class ClaimRequest(val types: Set<String>)",
                "internal class DueCycle(val type: TaskType<*>?)",
                "internal class CycleRecord { class Builder(type: String) }",
                "internal class CycleTable { val types: List<TaskType<*>> = emptyList() }",
                "internal fun findCycle(type: String) {}",
                "internal fun readGroups(types: Collection<String>) {}",
            ],
        )
        fun `task type - a type or a function of something else - one finding`(declaration: String) {
            // Act
            val findings = NameRules.findViolations(listOf(sample(declaration)))

            // Assert
            assertThat(findings)
                .describedAs(declaration)
                .singleElement()
                .asString()
                .contains("holds a task type and is not named taskType")
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "internal class CycleEvent(val taskType: String)",
                "internal class TaskRecord(val type: String) { class Builder(type: String) }",
                "internal class TaskContext { companion object { fun builder(type: String) {} } }",
                "internal class PauseColumnMapping(val type: String)",
                "internal class LazyBean<T : Any>(private val type: Class<out T>)",
                "internal fun findCycle(type: TaskType<*>) {}",
                "internal class CycleQuery { class Builder { fun types(types: Set<String>) {} } }",
            ],
        )
        fun `task type - one task, a mapping, another type or a setter - no finding`(declaration: String) {
            // Act
            val findings = NameRules.findViolations(listOf(sample(declaration)))

            // Assert
            assertThat(findings.filter { "task type" in it }).describedAs(declaration).isEmpty()
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "internal class PollResult(val claimed: List<String>)",
                "internal class PollResult { private var next = 0 }",
                "internal fun releaseTasks(claimed: List<String>) {}",
                "internal fun deleteBlocks() { val deleted = 1 }",
                "internal fun deleteBlocks() { listOf(1).forEach { var last: Int? = it } }",
            ],
        )
        fun `participle - alone, for a field, a parameter or a local value - one finding`(declaration: String) {
            // Act
            val findings = NameRules.findViolations(listOf(sample(declaration)))

            // Assert
            assertThat(findings)
                .describedAs(declaration)
                .singleElement()
                .asString()
                .contains("is a participle or an adjective alone")
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "internal fun deleteBlocks() { val deletedBlockCount = 1 }",
                "internal class CycleRecord(val paused: Boolean, val enabled: Boolean)",
                "internal fun interceptTask(proceed: () -> Unit) {}",
                "internal class JitterRunner(seed: Long) { private val speed = 1 }",
                "class Retention { companion object { fun byStatus(succeeded: Retention, failed: Retention) {} } }",
                "internal class ResourceRate { override fun equals(other: Any?): Boolean = false }",
                "internal fun releaseTasks() { val (released, changed) = 1 to 2 }",
            ],
        )
        fun `participle - with a noun, a column, an excepted word or destructured - no finding`(declaration: String) {
            // Act
            val findings = NameRules.findViolations(listOf(sample(declaration)))

            // Assert
            assertThat(findings).describedAs(declaration).isEmpty()
        }
    }

    @Nested
    inner class ListOfNames {
        private val source =
            SourceFile(
                "PollTracker.kt",
                listOf(
                    "internal class PollTracker {",
                    "    val pollState = object : Any() { private fun hidden() {} }",
                    "    fun createWorkerState() { fun visit() {} }",
                    "    fun createWorkerState(id: Long) {}",
                    "    override fun toString() = \"\"",
                    "    companion object { fun of() = PollTracker() }",
                    "}",
                ),
            )

        @Test
        fun `list - overloads, a companion, an override and local functions - overloads once, the last two left out`() {
            // Act
            val lines = NameList.createLines(listOf(source))

            // Assert
            assertThat(lines).containsExactly(
                "PollTracker",
                "PollTracker.createWorkerState",
                "PollTracker.of",
                "PollTracker.pollState",
            )
        }

        @Test
        fun `list - fields - with the declared type, without overrides, constants and local values`() {
            // Arrange
            val sweep =
                SourceFile(
                    "MaintenancePass.kt",
                    listOf(
                        "internal class MaintenancePass<ID : Any>(",
                        "    private val taskStore: TaskStore<ID>,",
                        "    onEnd: (Int, String) -> Unit = {},",
                        "    override val columns: List<String>,",
                        ") {",
                        "    private val planner = createPlanner()",
                        "    val status: String get() = \"\"",
                        "    override val length: Int = 1",
                        "    fun run() { val rules = 1 }",
                        "    companion object { const val MAX_ROWS = 1 }",
                        "}",
                    ),
                )

            // Act
            val lines = NameList.createLines(listOf(sweep))

            // Assert
            assertThat(lines).containsExactly(
                "MaintenancePass",
                "MaintenancePass.onEnd: (Int, String) -> Unit",
                "MaintenancePass.planner",
                "MaintenancePass.run",
                "MaintenancePass.status: String",
                "MaintenancePass.taskStore: TaskStore<ID>",
            )
        }

        @Test
        fun `list - the type of a field has changed - one difference per line`() {
            // Arrange
            val sweep = SourceFile("PollState.kt", listOf("class PollState(val limit: Int)"))

            // Act
            val differences = NameList.findDifferences(listOf(sweep), listOf("PollState", "PollState.limit: Long"))

            // Assert
            assertThat(differences).hasSize(2)
        }

        @Test
        fun `list - one JvmName on two files - the class for Java is one line`() {
            // Arrange
            val sources =
                listOf("JavaTaskHandler", "JavaResultHandler").map {
                    SourceFile("$it.kt", listOf("@file:JvmName(\"JavaHandlerUtils\")", "class $it"))
                }

            // Act
            val lines = NameList.createLines(sources)

            // Assert
            assertThat(lines).containsExactly("JavaHandlerUtils", "JavaResultHandler", "JavaTaskHandler")
        }

        @Test
        fun `list - a name of the sources is missing - one difference`() {
            // Act
            val differences =
                NameList.findDifferences(
                    listOf(source),
                    listOf("PollTracker", "PollTracker.of", "PollTracker.pollState"),
                )

            // Assert
            assertThat(differences).containsExactly(
                "PollTracker.createWorkerState is not in the list of names; ./gradlew namesDump adds it",
            )
        }

        @Test
        fun `list - a line without a name in the sources - one difference`() {
            // Act
            val differences =
                NameList.findDifferences(
                    listOf(source),
                    NameList.createLines(listOf(source)) + "PollTracker.createState",
                )

            // Assert
            assertThat(differences).containsExactly(
                "PollTracker.createState is in the list of names and not in the sources",
            )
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
                "worker/SampleTask.kt:4: the property from is named by a preposition or a question word alone",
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
            assertThat(
                findings,
            ).containsExactly("worker/SampleTask.kt:4: the parameter tx has fewer than three letters")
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
                "worker/SampleTask.kt:4: the parameter to is named by a preposition or a question word alone",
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
