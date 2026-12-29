package io.github.pendenzlib

import io.github.pendenzlib.testing.DocumentationRules
import io.github.pendenzlib.testing.SourceFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** The rule for the documentation of parameters, as far as the source text shows it (ADR 0089). */
class DocumentationRulesTest {
    private fun sample(
        body: String,
        packageName: String = "io.github.pendenzlib.worker",
    ) = SourceFile("worker/Sample.kt", listOf("package $packageName", "") + body.trimIndent().lines())

    private fun findViolations(body: String): List<String> = DocumentationRules.findViolations(listOf(sample(body)))

    @Test
    fun `documentation rules - the sources of the core as they are - no finding`() {
        // Act
        val findings = DocumentationRules.findViolations(SourceFile.readMainSources())

        // Assert
        assertThat(findings).isEmpty()
    }

    @Nested
    inner class PrimaryConstructor {
        @ParameterizedTest
        @ValueSource(strings = ["public", "internal", "private"])
        fun `constructor parameter - class of any visibility, no tag - one finding with file and line`(
            visibility: String,
        ) {
            // Arrange
            val source =
                """
                /** Runs the polls. */
                $visibility class PollRunner(
                    private val batchSize: Int,
                )
                """

            // Act
            val findings = findViolations(source)

            // Assert
            assertThat(findings)
                .describedAs(visibility)
                .containsExactly("worker/Sample.kt:5: batchSize of PollRunner has no @param")
        }

        @Test
        fun `constructor parameter - private with param, visible with property - no finding`() {
            // Arrange
            val source =
                """
                /**
                 * Runs the polls.
                 *
                 * @param batchSize how many rows one poll promotes at most.
                 * @property workerId names the worker in the log.
                 */
                internal class PollRunner(
                    private val batchSize: Int,
                    val workerId: String,
                )
                """

            // Act
            val findings = findViolations(source)

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `constructor parameter - private with property, visible with param - one finding each`() {
            // Arrange
            val source =
                """
                /**
                 * Runs the polls.
                 *
                 * @property batchSize how many rows one poll promotes at most.
                 * @param workerId names the worker in the log.
                 */
                internal class PollRunner(
                    private val batchSize: Int,
                    val workerId: String,
                )
                """

            // Act
            val findings = findViolations(source)

            // Assert
            assertThat(findings).containsExactly(
                "worker/Sample.kt:10: batchSize of PollRunner is described with @property, not @param",
                "worker/Sample.kt:11: workerId of PollRunner is described with @param, not @property",
            )
        }

        @Test
        fun `constructor parameter - taken up by a property of the same name, with property - no finding`() {
            // Arrange
            val source =
                """
                /**
                 * Runs the polls.
                 *
                 * @property taskTypes the names of the types the worker handles.
                 */
                public class PollRunner(
                    taskTypes: Set<String>,
                ) {
                    public val taskTypes: Set<String> = taskTypes.toSet()
                }
                """

            // Act
            val findings = findViolations(source)

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `constructor parameter - override without a tag - no finding`() {
            // Act
            val findings = findViolations("internal class PollRunner(override val workerId: String) : WorkerRunner")

            // Assert
            assertThat(findings).isEmpty()
        }

        @ParameterizedTest
        @ValueSource(
            strings = ["internal class PollRunner(val batchSize: Int)", "internal data class PollRow(val id: Long)"],
        )
        fun `constructor parameter - class without KDoc - one finding`(declaration: String) {
            // Act
            val findings = findViolations(declaration)

            // Assert
            assertThat(findings)
                .describedAs(declaration)
                .singleElement()
                .asString()
                .contains("has no @property")
        }

        @Test
        fun `constructor - class without KDoc and without parameters - no finding`() {
            // Act
            val findings = findViolations("internal class PollRunner")

            // Assert
            assertThat(findings).isEmpty()
        }
    }

    @Nested
    inner class SecondaryConstructor {
        private fun createSource(firstLine: String) =
            """
            /**
             * What a task runs against.
             *
             * @property name the resource, exact or a pattern.
             */
            public class TaskResource(
                public val name: String,
            ) {
                /** $firstLine */
                public constructor(name: String, maxRunning: Int) : this(name)
            }
            """

        @Test
        fun `secondary constructor - linked to the class - one finding for the parameter it alone has`() {
            // Act
            val findings = findViolations(createSource("The other parameter is that of [TaskResource]."))

            // Assert
            assertThat(findings).containsExactly(
                "worker/Sample.kt:12: maxRunning of TaskResource has neither a @param nor a link in the text",
            )
        }

        @Test
        fun `secondary constructor - no link to the class - one finding per parameter`() {
            // Act
            val findings = findViolations(createSource("With a limit."))

            // Assert
            assertThat(findings).hasSize(2)
        }
    }

    @Nested
    inner class Functions {
        @ParameterizedTest
        @ValueSource(
            strings = ["Removes the tasks of [lane].", "Removes tasks.\n *\n * @param lane the group to empty."],
        )
        fun `function parameter - public, linked in the text or with a tag - no finding`(kdoc: String) {
            // Arrange
            val source = "/**\n * $kdoc\n */\npublic fun removeTasks(lane: String) = Unit"

            // Act
            val findings = findViolations(source)

            // Assert
            assertThat(findings).describedAs(kdoc).isEmpty()
        }

        @Test
        fun `function parameter - public, neither link nor tag - one finding`() {
            // Act
            val findings = findViolations("/** Removes tasks. */\npublic fun removeTasks(lane: String) = Unit")

            // Assert
            assertThat(findings).containsExactly(
                "worker/Sample.kt:4: lane of removeTasks has neither a @param nor a link in the text",
            )
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "internal fun removeTasks(lane: String) = Unit",
                "public class TaskRunner {\n    public override fun removeTasks(lane: String) = Unit\n}",
                "internal class TaskRunner {\n    public fun removeTasks(lane: String) = Unit\n}",
            ],
        )
        fun `function parameter - internal or overriding function - no finding`(declaration: String) {
            // Act
            val findings = findViolations(declaration)

            // Assert
            assertThat(findings).describedAs(declaration).isEmpty()
        }

        @Test
        fun `builder function - builder of options - no finding`() {
            // Act
            val findings = findViolations(createBuilderSource("WorkerOptions"))

            // Assert
            assertThat(findings).isEmpty()
        }

        @ParameterizedTest
        @ValueSource(strings = ["Pendenz", "PendenzJava", "PendenzMcp"])
        fun `builder function - builder of an entry point - one finding`(outerType: String) {
            // Act
            val findings = findViolations(createBuilderSource(outerType))

            // Assert
            assertThat(findings).singleElement().asString().contains("value of $outerType.Builder.clock")
        }

        private fun createBuilderSource(outerType: String) =
            """
            public class $outerType {
                public class Builder {
                    /** Sets the clock. */
                    public fun clock(value: Clock): Builder = this
                }
            }
            """

        @Test
        fun `facade function - linked to its counterpart - no finding`() {
            // Arrange
            val source = createFacadeSource("Reads a task back. See [Pendenz.find].")

            // Act
            val findings = DocumentationRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `facade function - no link - one finding per parameter`() {
            // Arrange
            val source = createFacadeSource("Reads a task back.")

            // Act
            val findings = DocumentationRules.findViolations(listOf(source))

            // Assert
            assertThat(findings).hasSize(2)
        }

        private fun createFacadeSource(kdoc: String) =
            sample(
                "/** $kdoc */\npublic fun find(id: Long, lane: String): String? = null",
                packageName = "io.github.pendenzlib.javaapi",
            )
    }

    @Nested
    inner class Stores {
        private fun createSource(
            kdoc: String,
            parameter: String,
        ) = """
            /** $kdoc */
            public interface LaneStore {
                /** Every lane. */
                public fun readLanes($parameter): List<String>
            }
            """

        @Test
        fun `store function - transaction described by the interface - no finding`() {
            // Arrange
            val source = createSource("Runs in the transaction it is given.", "transaction: StoreTransaction")

            // Act
            val findings = findViolations(source)

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `store function - transaction the interface does not mention - one finding`() {
            // Act
            val findings = findViolations(createSource("The lanes.", "transaction: StoreTransaction"))

            // Assert
            assertThat(findings).singleElement().asString().contains("transaction of LaneStore.readLanes")
        }

        @Test
        fun `store function - connection - one finding`() {
            // Arrange
            val source = createSource("Runs in the transaction it is given.", "connection: Connection")

            // Act
            val findings = findViolations(source)

            // Assert
            assertThat(findings).singleElement().asString().contains("connection of LaneStore.readLanes")
        }
    }

    @Nested
    inner class Descriptions {
        private fun createSource(tag: String) =
            """
            /**
             * Runs the polls.
             *
             * $tag
             */
            internal class PollRunner(
                private val taskStore: TaskStore<Long>,
            )
            """

        @Test
        fun `description - name and type alone - one finding`() {
            // Act
            val findings = findViolations(createSource("@param taskStore the task store."))

            // Assert
            assertThat(findings).containsExactly(
                "worker/Sample.kt:8: taskStore of PollRunner is described by its name and type alone",
            )
        }

        @Test
        fun `description - says what the parameter is for - no finding`() {
            // Act
            val findings = findViolations(createSource("@param taskStore runs the claim statements."))

            // Assert
            assertThat(findings).isEmpty()
        }

        @Test
        fun `tag - name that no parameter has any more - one finding beside the missing one`() {
            // Act
            val findings = findViolations(createSource("@param store runs the claim statements."))

            // Assert
            assertThat(findings).containsExactly(
                "worker/Sample.kt:9: taskStore of PollRunner has no @param",
                "worker/Sample.kt:8: store of PollRunner has a @param and is not declared",
            )
        }

        @Test
        fun `tag - inside a code block - one finding`() {
            // Act
            val findings = findViolations(createSource("```\n * @param taskStore runs the claims.\n * ```"))

            // Assert
            assertThat(findings).containsExactly("worker/Sample.kt:11: taskStore of PollRunner has no @param")
        }

        @Test
        fun `tag - type parameter - no finding`() {
            // Arrange
            val source =
                """
                /**
                 * Runs the polls.
                 *
                 * @param ID the id type of the table.
                 */
                internal class PollRunner<ID : Any>
                """

            // Act
            val findings = findViolations(source)

            // Assert
            assertThat(findings).isEmpty()
        }
    }

    @Nested
    inner class SourceForms {
        @Test
        fun `KDoc - annotation between it and the class - no finding`() {
            // Arrange
            val source =
                """
                /**
                 * Runs the polls.
                 *
                 * @param batchSize how many rows one poll promotes at most.
                 */
                @Suppress(
                    "LongParameterList", // one per aspect
                )
                internal class PollRunner(
                    private val batchSize: Int,
                )
                """

            // Act
            val findings = findViolations(source)

            // Assert
            assertThat(findings).isEmpty()
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "private val onEnd: (Long, String) -> Unit = { id, text -> log(id, text) }",
                "private val limits: Map<String, List<Int>>",
            ],
        )
        fun `parameter - default with a lambda or type with type arguments - one finding`(parameter: String) {
            // Act
            val findings = findViolations("internal class PollRunner(\n    $parameter,\n)")

            // Assert
            assertThat(findings).describedAs(parameter).hasSize(1)
        }
    }
}
