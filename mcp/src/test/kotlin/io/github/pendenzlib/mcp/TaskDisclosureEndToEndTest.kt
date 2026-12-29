package io.github.pendenzlib.mcp

import io.github.pendenzlib.HoldOnEnqueueRule
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskResultConfig
import io.github.pendenzlib.TaskResultVerdict
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.mcp.testing.McpHttpClient
import io.github.pendenzlib.mcp.testing.ToolAnswer
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** What an agent reads of the result, the provenance and the preview of a task (ADR 0090). */
class TaskDisclosureEndToEndTest {
    @Serializable
    data class Reply(
        val ticketId: Long,
        val text: String,
    )

    @Serializable
    data class AccountCheck(
        val customer: String,
    )

    @Serializable
    data class Score(
        val risk: Int,
        val iban: String,
    )

    private val replyType =
        TaskType.withJsonPayload<Reply>(
            "reply-to-ticket",
            retryPolicy = NoRetryPolicy,
            preview = { "Reply to ticket ${it.ticketId}" },
        )
    private val checkType =
        TaskType.withJsonPayload<AccountCheck>(
            "check-account",
            retryPolicy = NoRetryPolicy,
            preview = { "Check the account of ${it.customer}" },
        )

    /** Refuses the result of a reply without a text. */
    private val replyResult =
        TaskResultConfig.forJson<Reply, Score> { reply, _ ->
            if (reply.text.isEmpty()) TaskResultVerdict.reject("the reply is empty") else TaskResultVerdict.accept()
        }
    private val checkResult = TaskResultConfig.forJson<AccountCheck, Score> { _, _ -> TaskResultVerdict.accept() }

    /** Removes a field and keeps the condition of the default, as `docs/agents.md` shows it. */
    private val withoutIban =
        AgentResultFilter { task ->
            AgentResultFilter.OF_SUCCEEDED_TASKS.filter(task)?.let { result ->
                JsonObject(Json.parseToJsonElement(result).jsonObject - "iban").toString()
            }
        }

    private lateinit var table: TaskTable<Long>
    private val closeables = mutableListOf<AutoCloseable>()

    @BeforeEach
    fun createTable() {
        table = db.createTable("disclosure")
    }

    @AfterEach
    fun close() = closeables.reversed().forEach { it.close() }

    @Nested
    inner class TypeNotNamed {
        @Test
        fun `get_task - follow-up of a type not named, finished - its status, no result, provenance or preview`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { it.enqueue(checkType, AccountCheck("Ada Miller")) }
                val client = client(pendenz)
                val followUpId = replyAndFindCheck(pendenz, client)

                // Act
                val answer = client.getTask(followUpId)

                // Assert
                assertThat(answer.text("type")).isEqualTo("check-account")
                assertThat(answer.text("status")).isEqualTo("SUCCEEDED")
                assertThat(answer.body).doesNotContainKeys("result", "provenance", "preview")
            }

        @Test
        fun `get_task - follow-up of a type not named, filters EVERYTHING - no result, provenance or preview`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { it.enqueue(checkType, AccountCheck("Ada Miller")) }
                val client =
                    client(pendenz) {
                        resultFilter(AgentResultFilter.EVERYTHING)
                        provenanceFilter(AgentProvenanceFilter.EVERYTHING)
                    }
                val followUpId = replyAndFindCheck(pendenz, client)

                // Act
                val answer = client.getTask(followUpId)

                // Assert
                assertThat(answer.text("status")).isEqualTo("SUCCEEDED")
                assertThat(answer.body).doesNotContainKeys("result", "provenance", "preview")
            }

        @Test
        fun `get_task - task of a cycle the handler started, type not named - no result, provenance or preview`() =
            runBlocking<Unit> {
                // Arrange
                val cycleTable = CycleTable(name = "${table.name}_cycle")
                db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
                val pendenz =
                    pendenz({ enableCycles(cycleTable) }) {
                        it.startCycle(checkType, CycleTaskDefinition.of(listOf(AccountCheck("Ada Miller"))))
                    }
                val client = client(pendenz)
                val cycleTaskId = replyAndFindCheck(pendenz, client)

                // Act
                val answer = client.getTask(cycleTaskId)

                // Assert
                assertThat(pendenz.find(cycleTaskId)!!.result).isNotNull()
                assertThat(answer.text("status")).isEqualTo("SUCCEEDED")
                assertThat(answer.body).doesNotContainKeys("result", "provenance", "preview")
            }

        @Test
        fun `get_task - follow-up of a type not named, on hold - the reason of the hold`() =
            runBlocking<Unit> {
                // Arrange
                val rule = HoldOnEnqueueRule.always("checked by a person")
                val heldType = checkType.toBuilder().holdOnEnqueueRule(rule).build()
                val pendenz = pendenz(checkType = heldType) { it.enqueue(heldType, AccountCheck("Ada Miller")) }
                val client = client(pendenz)
                val followUpId = replyAndFindCheck(pendenz, client)

                // Act
                val answer = client.getTask(followUpId)

                // Assert
                assertThat(answer.text("status")).isEqualTo("ON_HOLD")
                assertThat(answer.text("reason")).isEqualTo("checked by a person")
                assertThat(answer.body).doesNotContainKey("preview")
            }

        @Test
        fun `list_tasks - own task and a follow-up of a type not named - the preview of the own task only`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { it.enqueue(checkType, AccountCheck("Ada Miller")) }
                val client = client(pendenz)
                replyAndFindCheck(pendenz, client)

                // Act
                val answer = client.call("list_tasks")

                // Assert
                assertThat(previewsByType(answer))
                    .isEqualTo(mapOf("reply-to-ticket" to "Reply to ticket 7", "check-account" to null))
            }
    }

    @Nested
    inner class ReadableType {
        @Test
        fun `get_task - follow-up of a readable type, finished - its result and its preview, no provenance`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { it.enqueue(checkType, AccountCheck("Ada Miller")) }
                val client = client(pendenz) { readableType(checkType) }
                val followUpId = replyAndFindCheck(pendenz, client)

                // Act
                val answer = client.getTask(followUpId)

                // Assert
                assertThat(answer.body["result"]).isEqualTo(Json.parseToJsonElement(SCORE_JSON))
                assertThat(answer.text("preview")).isEqualTo("Check the account of Ada Miller")
                assertThat(answer.body).doesNotContainKey("provenance")
            }

        @Test
        fun `list_tasks - follow-up of a readable type - its preview`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { it.enqueue(checkType, AccountCheck("Ada Miller")) }
                val client = client(pendenz) { readableType(checkType) }
                replyAndFindCheck(pendenz, client)

                // Act
                val answer = client.call("list_tasks", """{"type": "check-account"}""")

                // Assert
                assertThat(previewsByType(answer))
                    .isEqualTo(mapOf("check-account" to "Check the account of Ada Miller"))
            }

        @Test
        fun `get_task - task of a readable type another actor created - the error for an unknown id`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz) { readableType(checkType) }
                val clerksId = pendenz.enqueue(checkType, AccountCheck("Ada Miller")) { createdBy = "billing-clerk" }

                // Act
                val answer = client.getTask(clerksId)

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(answer.text("error")).isEqualTo("no task $clerksId")
            }
    }

    @Nested
    inner class Result {
        @Test
        fun `get_task - result refused - FAILED with the validator's reason, no result`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)
                val id = reply(pendenz, client, text = "")

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(answer.text("status")).isEqualTo("FAILED")
                assertThat(answer.text("reason")).isEqualTo("the reply is empty")
                assertThat(answer.body).doesNotContainKey("result")
            }

        @Test
        fun `get_task - result refused, resultFilter EVERYTHING - FAILED with the result`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz) { resultFilter(AgentResultFilter.EVERYTHING) }
                val id = reply(pendenz, client, text = "")

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(answer.text("status")).isEqualTo("FAILED")
                assertThat(answer.body["result"]).isEqualTo(Json.parseToJsonElement(SCORE_JSON))
            }

        @Test
        fun `get_task - result refused, then restarted - PENDING without the result of the earlier run`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)
                val id = reply(pendenz, client, text = "")
                pendenz.restart(id)

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(pendenz.find(id)!!.result).isNotNull()
                assertThat(answer.text("status")).isEqualTo("PENDING")
                assertThat(answer.body).doesNotContainKey("result")
            }

        @Test
        fun `get_task - result refused, then completed by an operator - SUCCEEDED with the result`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)
                val id = reply(pendenz, client, text = "")
                pendenz.complete(id)

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(answer.text("status")).isEqualTo("SUCCEEDED")
                assertThat(answer.body["result"]).isEqualTo(Json.parseToJsonElement(SCORE_JSON))
            }

        @Test
        fun `get_task - resultFilter NOTHING, task succeeded - SUCCEEDED without a result`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz) { resultFilter(AgentResultFilter.NOTHING) }
                val id = reply(pendenz, client)

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(answer.text("status")).isEqualTo("SUCCEEDED")
                assertThat(answer.body).doesNotContainKey("result")
            }

        @Test
        fun `get_task - resultFilter that removes a field - the result without that field`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz) { resultFilter(withoutIban) }
                val id = reply(pendenz, client)

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(answer.body["result"]).isEqualTo(Json.parseToJsonElement("""{"risk": 3}"""))
            }

        @Test
        fun `get_task - result refused, resultFilter over the default that removes a field - no result`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz) { resultFilter(withoutIban) }
                val id = reply(pendenz, client, text = "")

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(answer.text("status")).isEqualTo("FAILED")
                assertThat(answer.body).doesNotContainKey("result")
            }

        @ParameterizedTest
        @ValueSource(strings = ["withheld", "not shown", "2026-01-01", """{"risk": low}""", ""])
        fun `get_task - resultFilter that returns text that is not JSON - the text as a JSON string`(text: String) =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz) { resultFilter { text } }
                val id = reply(pendenz, client)

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(answer.isError).isFalse()
                assertThat(answer.body["result"]).isEqualTo(JsonPrimitive(text))
            }

        @ParameterizedTest
        @ValueSource(strings = ["3", "-0.5e+3", "true", "false", "null", "\"done\"", """[1,"b",null]"""])
        fun `get_task - resultFilter that returns a JSON value - that value, not a string`(text: String) =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz) { resultFilter { text } }
                val id = reply(pendenz, client)

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(answer.isError).isFalse()
                assertThat(answer.body["result"].toString()).isEqualTo(text)
            }

        @Test
        fun `get_task - resultFilter that throws an Error - the general error without the message of the Error`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz) { resultFilter { throw NotImplementedError("no key for CH93 0076") } }
                val id = reply(pendenz, client)

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(answer.text("error")).isEqualTo("the call failed on the server; the error is in its log")
            }

        @Test
        fun `get_task - resultFilter that throws - the general error without the message of the exception`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz) { resultFilter { error("no key for CH93 0076") } }
                val id = reply(pendenz, client)

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(answer.text("error")).isEqualTo("the call failed on the server; the error is in its log")
                assertThat(answer.body).containsOnlyKeys("error")
            }
    }

    @Nested
    inner class Provenance {
        @Test
        fun `get_task - provenanceFilter EVERYTHING - all pairs the handler attached`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz) { provenanceFilter(AgentProvenanceFilter.EVERYTHING) }
                val id = reply(pendenz, client)

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(answer.body["provenance"].toString())
                    .isEqualTo("""{"rules":"2026-10","source":"http://scoring.internal:8080"}""")
            }

        @Test
        fun `get_task - provenanceFilter that keeps one pair - that pair`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val rulesOnly = AgentProvenanceFilter { task -> task.provenance.filterKeys { it == "rules" } }
                val client = client(pendenz) { provenanceFilter(rulesOnly) }
                val id = reply(pendenz, client)

                // Act
                val answer = client.getTask(id)

                // Assert
                assertThat(answer.body["provenance"].toString()).isEqualTo("""{"rules":"2026-10"}""")
            }
    }

    /** A queue whose reply handler also does [afterReply]; both handlers return a score and attach provenance. */
    private fun pendenz(
        configure: Pendenz.Builder<Long>.() -> Unit = {},
        checkType: TaskType<AccountCheck> = this.checkType,
        afterReply: (TaskContext<Long>) -> Unit = {},
    ): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            configure()
            register(replyType, replyResult) { context, _ ->
                afterReply(context)
                createScore(context)
            }
            register(checkType, checkResult) { context, _ -> createScore(context) }
        }

    private fun createScore(context: TaskContext<Long>): Score {
        context.addProvenance("rules", "2026-10")
        context.addProvenance("source", "http://scoring.internal:8080")
        return Score(risk = 3, iban = "CH93 0076")
    }

    /** A client of a server that exposes the reply type alone, and what [configure] adds. */
    private fun client(
        pendenz: Pendenz<Long>,
        configure: PendenzMcp.Builder<Long>.() -> Unit = {},
    ): McpHttpClient {
        val mcp =
            PendenzMcp.create(pendenz, IdType.BIGINT, AGENT) {
                tool(replyType, "Sends a reply to the customer of a ticket.", JsonSchemaGenerator.generate<Reply>())
                configure()
            }
        closeables += mcp
        return McpHttpClient(mcp).also { closeables += it }
    }

    /** Enqueues a reply as the agent, runs what is due and returns the id of the reply. */
    private suspend fun reply(
        pendenz: Pendenz<Long>,
        client: McpHttpClient,
        text: String = "We are on it.",
    ): Long {
        val answer = client.call("reply-to-ticket", """{"payload": {"ticketId": 7, "text": "$text"}}""")
        pendenz.runPending()
        return answer.text("id")!!.toLong()
    }

    /** The same, and returns the id of the account check the reply's handler caused. */
    private suspend fun replyAndFindCheck(
        pendenz: Pendenz<Long>,
        client: McpHttpClient,
    ): Long {
        reply(pendenz, client)
        return pendenz.readTasks(TaskQuery(types = setOf("check-account"))).single().id
    }

    private fun McpHttpClient.getTask(id: Long): ToolAnswer = call("get_task", """{"id": "$id"}""")

    private fun previewsByType(answer: ToolAnswer): Map<String, String?> =
        (answer.body["tasks"] as JsonArray)
            .map { it.jsonObject }
            .associate { it["type"]!!.jsonPrimitive.content to it["preview"]?.jsonPrimitive?.content }

    companion object {
        const val AGENT = "ticket-agent"
        const val SCORE_JSON = """{"risk": 3, "iban": "CH93 0076"}"""

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
