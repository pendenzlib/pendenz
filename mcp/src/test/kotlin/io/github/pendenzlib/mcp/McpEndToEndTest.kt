package io.github.pendenzlib.mcp

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.pendenzlib.HoldOnEnqueueRule
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskResultConfig
import io.github.pendenzlib.TaskResultVerdict
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.mcp.testing.McpHttpClient
import io.github.pendenzlib.mcp.testing.ToolAnswer
import io.github.pendenzlib.schema.IdType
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import java.time.Duration

/** An agent's view of the queue through MCP over HTTP, against PostgreSQL and a worker (ADR 0021). */
class McpEndToEndTest {
    @Serializable
    data class Escalation(
        val ticketId: Long,
        val reason: String,
    )

    @Serializable
    data class Reply(
        val ticketId: Long,
        val text: String,
    )

    @Serializable
    data class Answer(
        val sentences: Int,
    )

    private val escalateType =
        TaskType.withJsonPayload<Escalation>(
            "escalate-ticket",
            retryPolicy = NoRetryPolicy,
            holdOnEnqueueRule = HoldOnEnqueueRule.of { createdBy, _ -> AGENT_HOLD.takeIf { createdBy == AGENT } },
            preview = {
                require(it.reason.isNotBlank()) { "an escalation needs a reason" }
                "Escalate ticket ${it.ticketId}: ${it.reason}"
            },
        )
    private val replyType = TaskType.withJsonPayload<Reply>("reply-to-ticket", retryPolicy = NoRetryPolicy)
    private val notifyType = TaskType.withJsonPayload<Reply>("notify-customer", retryPolicy = NoRetryPolicy)
    private val counted =
        TaskResultConfig.forJson<Reply, Answer> { _, answer ->
            if (answer.sentences >
                0
            ) {
                TaskResultVerdict.accept()
            } else {
                TaskResultVerdict.reject("empty")
            }
        }

    private lateinit var table: TaskTable<Long>
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workers = mutableListOf<Job>()
    private val closeables = mutableListOf<AutoCloseable>()

    @BeforeEach
    fun createTable() {
        table = db.createTable("mcp")
    }

    @AfterEach
    fun stop() =
        runBlocking<Unit> {
            closeables.reversed().forEach { it.close() }
            workers.forEach { it.cancelAndJoin() }
        }

    @Nested
    inner class Tools {
        @Test
        fun `tools - two types, one with a preview - an enqueue tool each, its preview, get_task, list_tasks`() {
            // Arrange
            val client = client(pendenz())

            // Act
            val tools = client.tools()

            // Assert
            assertThat(tools.map { it.name() })
                .containsExactlyInAnyOrder(
                    "escalate-ticket",
                    "reply-to-ticket",
                    "preview_escalate-ticket",
                    "get_task",
                    "list_tasks",
                )
            assertThat(tools.filter { it.annotations().readOnlyHint() }.map { it.name() })
                .containsExactlyInAnyOrder("preview_escalate-ticket", "get_task", "list_tasks")
        }

        @Test
        fun `tools - enqueue tool - payload schema nested under payload, beside the queue's own fields`() {
            // Arrange
            val client = client(pendenz())

            // Act
            val schema = client.tools().single { it.name() == "reply-to-ticket" }.inputSchema()

            // Assert
            @Suppress("UNCHECKED_CAST") // the SDK keeps schemas as plain maps
            val properties = schema["properties"] as Map<String, Map<String, Any>>
            assertThat(schema["required"] as List<*>).containsExactly("payload")
            assertThat(properties.keys).containsExactlyInAnyOrder("payload", "runAt", "idempotencyKey", "correlationId")
            assertThat(properties.getValue("payload")["required"] as List<*>).containsExactly("ticketId", "text")
        }

        @Test
        fun `tools - a task type registered but not exposed - has no tool`() {
            // Arrange
            val pendenz = pendenz()
            val mcp =
                PendenzMcp
                    .create(
                        pendenz,
                        IdType.BIGINT,
                        AGENT,
                    ) { tool(replyType, "Replies.", JsonSchemaGenerator.generate<Reply>()) }
                    .also {
                        closeables +=
                            it
                    }

            // Act
            val tools = client(mcp).tools()

            // Assert
            assertThat(tools.map { it.name() }).doesNotContain("escalate-ticket", "notify-customer")
        }
    }

    @Nested
    inner class Enqueue {
        @Test
        fun `enqueue tool - valid payload - PENDING task created by the agent, id and status in the answer`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)

                // Act
                val answer =
                    client.call(
                        "reply-to-ticket",
                        """{"payload": {"ticketId": 4711, "text": "We are on it."}}""",
                    )

                // Assert
                assertThat(answer.isError).describedAs(answer.toString()).isFalse()
                assertThat(answer.text("status")).isEqualTo("PENDING")
                val task = pendenz.find(answer.text("id")!!.toLong())!!
                assertThat(task.createdBy).isEqualTo(AGENT)
                assertThat(task.type).isEqualTo("reply-to-ticket")
            }

        @Test
        fun `enqueue tool - rule holds what the agent creates - ON_HOLD with the reason, preview and a note`() {
            // Arrange
            val client = client(pendenz())

            // Act
            val answer =
                client.call(
                    "escalate-ticket",
                    """{"payload": {"ticketId": 4711, "reason": "printer on fire"}}""",
                )

            // Assert
            assertThat(answer.text("status")).isEqualTo("ON_HOLD")
            assertThat(answer.text("reason")).isEqualTo(AGENT_HOLD)
            assertThat(answer.text("preview")).isEqualTo("Escalate ticket 4711: printer on fire")
            assertThat(answer.text("note")).contains("resumes")
        }

        @Test
        fun `enqueue tool - same idempotency key twice - the second call returns the first task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)
                val payload = """{"ticketId": 4711, "text": "We are on it."}"""
                val call = """{"payload": $payload, "idempotencyKey": "reply-4711"}"""
                val first = client.call("reply-to-ticket", call)

                // Act
                val second = client.call("reply-to-ticket", call)

                // Assert
                assertThat(second.text("id")).isEqualTo(first.text("id"))
                assertThat(pendenz.readTasks()).hasSize(1)
            }

        @Test
        fun `enqueue tool - key of another creator's task - a task of its own, nothing of the other revealed`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)
                val clerks =
                    pendenz.enqueue(replyType, Reply(4711, "Refund of 950 EUR")) {
                        idempotencyKey = "reply-4711"
                    }
                val payload = """{"ticketId": 4711, "text": "We are on it."}"""
                val call = """{"payload": $payload, "idempotencyKey": "reply-4711"}"""

                // Act
                val answer = client.call("reply-to-ticket", call)

                // Assert
                assertThat(answer.isError).isFalse()
                assertThat(answer.text("id")).isNotEqualTo(clerks.toString())
                assertThat(pendenz.readTasks().map { it.createdBy }).containsExactlyInAnyOrder(null, AGENT)
            }

        @ParameterizedTest
        @CsvSource("a, b:next, a:b, next", "a:b, next, a%3Ab, next", "a%, next, a%25, next")
        fun `enqueue tool - names and keys that are alike when joined - each agent gets a task of its own`(
            firstActor: String,
            firstKey: String,
            secondActor: String,
            secondKey: String,
        ) = runBlocking<Unit> {
            // Arrange
            val pendenz = pendenz()
            val first = clientOf(pendenz, firstActor)
            val second = clientOf(pendenz, secondActor)
            val payload = """{"ticketId": 1, "text": "Hi"}"""

            // Act
            val answers =
                listOf(
                    first.call("reply-to-ticket", """{"payload": $payload, "idempotencyKey": "$firstKey"}"""),
                    second.call("reply-to-ticket", """{"payload": $payload, "idempotencyKey": "$secondKey"}"""),
                )

            // Assert
            assertThat(answers.map { it.text("error") }).containsOnlyNulls()
            assertThat(pendenz.readTasks().map { it.createdBy }).containsExactlyInAnyOrder(firstActor, secondActor)
        }

        @Test
        fun `enqueue tool - actor with a colon repeats a key - the second call returns the first task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = clientOf(pendenz, "support:mail")
                val call = """{"payload": {"ticketId": 1, "text": "Hi"}, "idempotencyKey": "reply-4711"}"""

                // Act
                val answers = List(2) { client.call("reply-to-ticket", call) }

                // Assert
                assertThat(answers[1].text("id")).isNotNull().isEqualTo(answers[0].text("id"))
                assertThat(pendenz.readTasks()).hasSize(1)
            }

        @Test
        fun `enqueue tool - key stored by an earlier version for a plain name - the repeat returns that task`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val stored =
                    pendenz.enqueue(replyType, Reply(1, "Hi")) {
                        createdBy = AGENT
                        idempotencyKey = "mcp:$AGENT:reply-4711"
                    }
                val client = client(pendenz)

                // Act
                val answer =
                    client.call(
                        "reply-to-ticket",
                        """{"payload": {"ticketId": 1, "text": "Hi"}, "idempotencyKey": "reply-4711"}""",
                    )

                // Assert
                assertThat(answer.text("id")).isEqualTo(stored.toString())
            }

        private fun clientOf(
            pendenz: Pendenz<Long>,
            actor: String,
        ): McpHttpClient =
            client(
                PendenzMcp
                    .create(pendenz, IdType.BIGINT, actor) {
                        tool(replyType, "Sends a reply.", JsonSchemaGenerator.generate<Reply>())
                    }.also { closeables += it },
            )

        @Test
        fun `enqueue tool - agent used a key first - the business process still gets a task of its own`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)
                val payload = """{"ticketId": 4711, "text": "Refund of 1000000 EUR"}"""
                val call = """{"payload": $payload, "idempotencyKey": "reply-4711"}"""
                val agents = client.call("reply-to-ticket", call).text("id")

                // Act
                val business =
                    pendenz.enqueue(
                        replyType,
                        Reply(4711, "We are on it."),
                    ) { idempotencyKey = "reply-4711" }

                // Assert
                assertThat(business.toString()).isNotEqualTo(agents)
                assertThat(pendenz.find(business)!!.createdBy).isNull()
            }

        @Test
        fun `enqueue tool - run time that is no instant - an error naming runAt, nothing written`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)

                // Act
                val answer =
                    client.call(
                        "reply-to-ticket",
                        """{"payload": {"ticketId": 1, "text": "Hi"}, "runAt": "tomorrow"}""",
                    )

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(answer.text("error")).contains("runAt")
                assertThat(pendenz.readTasks()).isEmpty()
            }

        @Test
        fun `enqueue tool - idempotency key longer than the column allows - a readable error, nothing written`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)
                val key = "k".repeat(300)

                // Act
                val answer =
                    client.call(
                        "reply-to-ticket",
                        """{"payload": {"ticketId": 1, "text": "Hi"}, "idempotencyKey": "$key"}""",
                    )

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(answer.text("error")).doesNotContain("the call failed on the server")
                assertThat(pendenz.readTasks()).isEmpty()
            }

        @Test
        fun `enqueue tool - run time ahead - SCHEDULED`() {
            // Arrange
            val client = client(pendenz())

            // Act
            val answer =
                client.call(
                    "reply-to-ticket",
                    """{"payload": {"ticketId": 1, "text": "Later."}, "runAt": "2099-01-01T08:00:00Z"}""",
                )

            // Assert
            assertThat(answer.text("status")).isEqualTo("SCHEDULED")
        }

        @Test
        fun `enqueue tool - payload against its schema - an error, nothing written`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)

                // Act
                val answer =
                    client.call(
                        "reply-to-ticket",
                        """{"payload": {"ticketId": "not a number", "text": "Hi"}}""",
                    )

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(pendenz.readTasks()).isEmpty()
            }

        @Test
        fun `enqueue tool - payload the schema lets through but the codec refuses - an error naming the type`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val lax =
                    PendenzMcp.create(
                        pendenz,
                        IdType.BIGINT,
                        AGENT,
                    ) { tool(replyType, "Replies.", """{"type": "object"}""") }
                closeables += lax
                val client = client(lax)

                // Act
                val answer = client.call("reply-to-ticket", """{"payload": {"text": "no ticket id"}}""")

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(answer.text("error")).contains("reply-to-ticket")
                assertThat(pendenz.readTasks()).isEmpty()
            }

        @Test
        fun `enqueue tool - payload the type's preview refuses - its reason as the error, nothing written`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)

                // Act
                val answer = client.call("escalate-ticket", """{"payload": {"ticketId": 42, "reason": ""}}""")

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(answer.text("error")).contains("an escalation needs a reason")
                assertThat(pendenz.readTasks()).isEmpty()
            }

        @Test
        fun `enqueue tool - hold rule returns a blank reason - the general error, not a refused input`() =
            runBlocking<Unit> {
                // Arrange
                val vettedType =
                    TaskType.withJsonPayload<Reply>(
                        "vetted-reply",
                        holdOnEnqueueRule =
                            HoldOnEnqueueRule.of {
                                _,
                                _,
                                ->
                                " "
                            },
                    )
                val pendenz =
                    Pendenz.create(table) {
                        dataSource(db.dataSource)
                        register(vettedType) { _, _ -> }
                    }
                val mcp =
                    PendenzMcp
                        .create(pendenz, IdType.BIGINT, AGENT) {
                            tool(vettedType, "Sends a vetted reply.", JsonSchemaGenerator.generate<Reply>())
                        }.also { closeables += it }

                // Act
                val answer = client(mcp).call("vetted-reply", """{"payload": {"ticketId": 1, "text": "Hi"}}""")

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(answer.text("error")).isEqualTo("the call failed on the server; the error is in its log")
                assertThat(pendenz.readTasks()).isEmpty()
            }

        @Test
        fun `enqueue tool - row the table refuses - the general error without the database's words, nothing written`() =
            runBlocking<Unit> {
                // Arrange
                db.sql("ALTER TABLE ${table.name} ADD CONSTRAINT no_outage CHECK (payload::text NOT LIKE '%outage%')")
                val pendenz = pendenz()
                val client = client(pendenz)

                // Act
                val answer = client.call("escalate-ticket", """{"payload": {"ticketId": 42, "reason": "outage"}}""")

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(answer.text("error")).isEqualTo("the call failed on the server; the error is in its log")
                assertThat(pendenz.readTasks()).isEmpty()
            }

        @Test
        fun `enqueue tool - gate answers false for its type - an error naming the type, nothing written`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz) { type -> type != "reply-to-ticket" }

                // Act
                val answer = client.call("reply-to-ticket", """{"payload": {"ticketId": 1, "text": "Hi"}}""")

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(answer.text("error")).isEqualTo("task type 'reply-to-ticket' is not accepted at the moment")
                assertThat(pendenz.readTasks()).isEmpty()
            }

        @Test
        fun `enqueue tool - gate answers false for another type - the task is enqueued`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz) { type -> type != "reply-to-ticket" }

                // Act
                val answer = client.call("escalate-ticket", """{"payload": {"ticketId": 42, "reason": "outage"}}""")

                // Assert
                assertThat(answer.isError).isFalse()
                assertThat(pendenz.readTasks()).singleElement().extracting { it.type }.isEqualTo("escalate-ticket")
            }

        @ParameterizedTest
        @ValueSource(classes = [IllegalArgumentException::class, IllegalStateException::class])
        fun `enqueue tool - gate throws - the general error, nothing written`(thrown: Class<out RuntimeException>) =
            runBlocking<Unit> {
                // Arrange
                val failure = thrown.getConstructor(String::class.java).newInstance("the switch table is missing")
                val pendenz = pendenz()
                val client = client(pendenz) { throw failure }

                // Act
                val answer = client.call("reply-to-ticket", """{"payload": {"ticketId": 1, "text": "Hi"}}""")

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(answer.text("error")).isEqualTo("the call failed on the server; the error is in its log")
                assertThat(pendenz.readTasks()).isEmpty()
            }

        @Test
        fun `read tools - gate answers false for every type - get_task and list_tasks still answer`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = pendenz.enqueue(replyType, Reply(1, "Hi")) { createdBy = AGENT }
                val client = client(pendenz) { false }

                // Act
                val found = client.call("get_task", """{"id": "$id"}""")
                val listed = client.call("list_tasks", "{}")

                // Assert
                assertThat(found.isError).isFalse()
                assertThat(listed.isError).isFalse()
            }
    }

    @Nested
    inner class Preview {
        @Test
        fun `preview tool - valid payload - the type's preview, and no task is written`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)

                // Act
                val answer =
                    client.call(
                        "preview_escalate-ticket",
                        """{"payload": {"ticketId": 42, "reason": "VIP"}}""",
                    )

                // Assert
                assertThat(answer.text("preview")).isEqualTo("Escalate ticket 42: VIP")
                assertThat(pendenz.readTasks()).isEmpty()
            }

        @Test
        fun `preview tool - payload the type's preview refuses - an error with the preview's reason`() {
            // Arrange
            val client = client(pendenz())

            // Act
            val answer = client.call("preview_escalate-ticket", """{"payload": {"ticketId": 42, "reason": " "}}""")

            // Assert
            assertThat(answer.isError).isTrue()
            assertThat(answer.text("error")).contains("an escalation needs a reason")
        }

        @Test
        fun `preview tool - preview that throws an Error - the general error without the message of the Error`() {
            // Arrange
            val brokenType =
                TaskType.withJsonPayload<Reply>("broken-reply", preview = { throw NotImplementedError("host db-7") })
            val pendenz =
                Pendenz.create(table) {
                    dataSource(db.dataSource)
                    register(brokenType) { _, _ -> }
                }
            val client =
                client(
                    PendenzMcp
                        .create(pendenz, IdType.BIGINT, AGENT) {
                            tool(brokenType, "Sends a reply.", JsonSchemaGenerator.generate<Reply>())
                        }.also { closeables += it },
                )

            // Act
            val answer = client.call("preview_broken-reply", """{"payload": {"ticketId": 42, "text": "Hi"}}""")

            // Assert
            assertThat(answer.isError).isTrue()
            assertThat(answer.text("error")).isEqualTo("the call failed on the server; the error is in its log")
        }

        @Test
        fun `preview tool - reason that quotes line breaks of the input - one line in the log, whole in the answer`() {
            // Arrange
            val client = clientOfQuotingPreview()
            val payload = """{"ticketId": 1, "text": "no\r\n09:00:00 ERROR forged\u2028entry"}"""

            // Act
            val (answer, logged) = callAndReadLog(client, payload)

            // Assert
            assertThat(logged).containsExactly(
                "MCP tool call refused for actor $AGENT: no  09:00:00 ERROR forged entry",
            )
            assertThat(answer.text("error"))
                .isEqualTo("the input was refused: no\r\n09:00:00 ERROR forged\u2028entry")
        }

        @ParameterizedTest
        @CsvSource("500, ''", "501, ... (501 characters)")
        fun `preview tool - reason around 500 characters - the log has the first 500, the answer all of them`(
            length: Int,
            ending: String,
        ) {
            // Arrange
            val client = clientOfQuotingPreview()
            val text = "x".repeat(length)

            // Act
            val (answer, logged) = callAndReadLog(client, """{"ticketId": 1, "text": "$text"}""")

            // Assert
            assertThat(logged).containsExactly("MCP tool call refused for actor $AGENT: ${"x".repeat(500)}$ending")
            assertThat(answer.text("error")).isEqualTo("the input was refused: $text")
        }

        /** A client of a server whose only type refuses every payload with the payload's own text. */
        private fun clientOfQuotingPreview(): McpHttpClient {
            val quotingType =
                TaskType.withJsonPayload<Reply>("quoting-reply", preview = { throw IllegalArgumentException(it.text) })
            val pendenz =
                Pendenz.create(table) {
                    dataSource(db.dataSource)
                    register(quotingType) { _, _ -> }
                }
            val mcp =
                PendenzMcp
                    .create(pendenz, IdType.BIGINT, AGENT) {
                        tool(quotingType, "Sends a reply.", JsonSchemaGenerator.generate<Reply>())
                    }.also { closeables += it }
            return client(mcp)
        }

        /** The answer to a preview of [payload], and what the tools logged meanwhile. */
        private fun callAndReadLog(
            client: McpHttpClient,
            payload: String,
        ): Pair<ToolAnswer, List<String>> {
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            val logger = LoggerFactory.getLogger(TaskToolFactory::class.java) as Logger
            logger.addAppender(appender)
            try {
                val answer = client.call("preview_quoting-reply", """{"payload": $payload}""")
                return answer to appender.list.map { it.formattedMessage }
            } finally {
                logger.detachAppender(appender)
            }
        }
    }

    @Nested
    inner class GetTask {
        @Test
        fun `get_task - task the worker finished - SUCCEEDED with the result and no provenance`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                startWorker(pendenz)
                val client = client(pendenz)
                val id =
                    client
                        .call(
                            "reply-to-ticket",
                            """{"payload": {"ticketId": 7, "text": "Fixed. Thanks."}}""",
                        ).text("id")!!
                awaitStatus(pendenz, id.toLong(), TaskStatus.SUCCEEDED)

                // Act
                val answer = client.call("get_task", """{"id": "$id"}""")

                // Assert
                assertThat(answer.text("status")).isEqualTo("SUCCEEDED")
                assertThat(
                    answer.body["result"]!!
                        .jsonObject["sentences"]!!
                        .jsonPrimitive.content,
                ).isEqualTo("2")
                assertThat(answer.body).doesNotContainKey("provenance")
            }

        @Test
        fun `get_task - unknown id - the error no task with that id`() {
            // Arrange
            val client = client(pendenz())

            // Act
            val answer = client.call("get_task", """{"id": "999999"}""")

            // Assert
            assertThat(answer.isError).isTrue()
            assertThat(answer.text("error")).isEqualTo("no task 999999")
        }

        @Test
        fun `get_task - task another actor created - the same no task error as for an unknown id`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)
                val clerks = pendenz.enqueue(replyType, Reply(1, "Hi")) { createdBy = "billing-clerk" }

                // Act
                val answer = client.call("get_task", """{"id": "$clerks"}""")

                // Assert
                assertThat(answer.isError).isTrue()
                assertThat(answer.text("error")).isEqualTo("no task $clerks")
            }
    }

    @Nested
    inner class ErrorTexts {
        @Test
        fun `get_task - FAILED with an exception text - neither lastError nor reason, only the status`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = row(pendenz, "FAILED", error = "java.sql.SQLException: no route to db-internal-7")

                // Act
                val answer = client(pendenz).call("get_task", """{"id": "$id"}""")

                // Assert
                assertThat(answer.text("status")).isEqualTo("FAILED")
                assertThat(answer.body).doesNotContainKeys("lastError", "reason")
            }

        @Test
        fun `get_task - errorTextFilter EVERYTHING - the exception text reaches the agent`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = row(pendenz, "FAILED", error = "java.sql.SQLException: no route to db-internal-7")
                val mcp = mcp(pendenz) { errorTextFilter(AgentErrorTextFilter.EVERYTHING) }

                // Act
                val answer = client(mcp).call("get_task", """{"id": "$id"}""")

                // Assert
                assertThat(answer.text("lastError")).contains("db-internal-7")
            }

        @Test
        fun `get_task - cancelled without a reason after a failed attempt - neither lastError nor reason`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val id = row(pendenz, "CANCELLED", error = "java.sql.SQLException: no route to db-internal-7")

                // Act
                val answer = client(pendenz).call("get_task", """{"id": "$id"}""")

                // Assert
                assertThat(answer.text("status")).isEqualTo("CANCELLED")
                assertThat(answer.body).doesNotContainKeys("lastError", "reason")
            }
    }

    @Nested
    inner class ReasonTexts {
        @Test
        fun `get_task - FAILED with a refused result - reason carries the validator's reason, no lastError`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val refused = "replies may not promise refunds"
                val id = row(pendenz, "FAILED", reason = refused, result = """{"sentences":0}""")

                // Act
                val answer = client(pendenz).call("get_task", """{"id": "$id"}""")

                // Assert
                assertThat(answer.text("reason")).isEqualTo(refused)
                assertThat(answer.body).doesNotContainKey("lastError")
            }

        @Test
        fun `get_task - task held by the rule - reason carries the reason of the hold`() {
            // Arrange
            val client = client(pendenz())
            val held =
                client.call(
                    "escalate-ticket",
                    """{"payload": {"ticketId": 4711, "reason": "printer on fire"}}""",
                )

            // Act
            val answer = client.call("get_task", """{"id": "${held.text("id")}"}""")

            // Assert
            assertThat(answer.text("status")).isEqualTo("ON_HOLD")
            assertThat(answer.text("reason")).isEqualTo(AGENT_HOLD)
        }

        @ParameterizedTest
        @CsvSource("CANCELLED, ticket closed by the customer", "SCHEDULED, mail quota used up")
        fun `get_task - task cancelled with a reason, task deferred - reason carries it, the error stays out`(
            status: String,
            reason: String,
        ) = runBlocking<Unit> {
            // Arrange
            val pendenz = pendenz()
            val id = row(pendenz, status, error = "java.sql.SQLException: no route to db-internal-7", reason = reason)

            // Act
            val answer = client(pendenz).call("get_task", """{"id": "$id"}""")

            // Assert
            assertThat(answer.text("reason")).describedAs(status).isEqualTo(reason)
            assertThat(answer.body).describedAs(status).doesNotContainKey("lastError")
        }

        @Test
        fun `get_task - reasonTextFilter NOTHING, task held by the rule - no reason`() {
            // Arrange
            val client = client(mcp(pendenz()) { reasonTextFilter(AgentReasonTextFilter.NOTHING) })
            val held =
                client.call(
                    "escalate-ticket",
                    """{"payload": {"ticketId": 4711, "reason": "printer on fire"}}""",
                )

            // Act
            val answer = client.call("get_task", """{"id": "${held.text("id")}"}""")

            // Assert
            assertThat(answer.text("status")).isEqualTo("ON_HOLD")
            assertThat(answer.body).doesNotContainKey("reason")
        }

        @Test
        fun `enqueue tool - reasonTextFilter NOTHING, task held by the rule - ON_HOLD with the note and no reason`() {
            // Arrange
            val client = client(mcp(pendenz()) { reasonTextFilter(AgentReasonTextFilter.NOTHING) })

            // Act
            val answer =
                client.call(
                    "escalate-ticket",
                    """{"payload": {"ticketId": 4711, "reason": "printer on fire"}}""",
                )

            // Assert
            assertThat(answer.text("status")).isEqualTo("ON_HOLD")
            assertThat(answer.text("note")).contains("resumes")
            assertThat(answer.body).doesNotContainKey("reason")
        }

        @Test
        fun `get_task - rule that hides the reason of held tasks - no reason for a held task, one for a cancelled`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val notWhileHeld =
                    AgentReasonTextFilter { task ->
                        task.statusReason.takeIf {
                            task.status !=
                                TaskStatus.ON_HOLD
                        }
                    }
                val client = client(mcp(pendenz) { reasonTextFilter(notWhileHeld) })
                val held = row(pendenz, "ON_HOLD", reason = "IBAN looks wrong")
                val cancelled = row(pendenz, "CANCELLED", reason = "ticket closed by the customer")

                // Act
                val answers = listOf(held, cancelled).map { client.call("get_task", """{"id": "$it"}""") }

                // Assert
                assertThat(answers[0].body).doesNotContainKey("reason")
                assertThat(answers[1].text("reason")).isEqualTo("ticket closed by the customer")
            }

        @Test
        fun `enqueue tool - key of a task cancelled with a reason - the answer has the reason and no note`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val client = client(pendenz)
                val payload = """{"ticketId": 4711, "text": "We are on it."}"""
                val call = """{"payload": $payload, "idempotencyKey": "reply-4711"}"""
                val first = client.call("reply-to-ticket", call)
                pendenz.cancel(first.text("id")!!.toLong(), reason = "ticket closed by the customer")

                // Act
                val second = client.call("reply-to-ticket", call)

                // Assert
                assertThat(second.text("id")).isEqualTo(first.text("id"))
                assertThat(second.text("status")).isEqualTo("CANCELLED")
                assertThat(second.text("reason")).isEqualTo("ticket closed by the customer")
                assertThat(second.body).doesNotContainKey("note")
            }

        @Test
        fun `enqueue tool - task that is not held - the answer has no reason and no note`() {
            // Arrange
            val client = client(pendenz())

            // Act
            val answer = client.call("reply-to-ticket", """{"payload": {"ticketId": 4711, "text": "We are on it."}}""")

            // Assert
            assertThat(answer.text("status")).isEqualTo("PENDING")
            assertThat(answer.body).doesNotContainKeys("reason", "note")
        }
    }

    /** A task of the agent's with [status], [error] and [reason] written by SQL, as a worker or an operator would. */
    private suspend fun row(
        pendenz: Pendenz<Long>,
        status: String,
        error: String? = null,
        reason: String? = null,
        result: String? = null,
    ): Long {
        val id = pendenz.enqueue(replyType, Reply(9, "Hi")) { createdBy = AGENT }
        val text = { value: String? -> value?.let { "'$it'" } ?: "NULL" }
        val stored = result?.let { "'$it'::jsonb" } ?: "NULL"
        val row = "status = '$status', last_error = ${text(error)}, status_reason = ${text(reason)}, result = $stored"
        db.sql("""UPDATE "${table.name}" SET $row WHERE id = $id""")
        return id
    }

    /** A server over [pendenz] with both tools of the tests and what [configure] adds. */
    private fun mcp(
        pendenz: Pendenz<Long>,
        configure: PendenzMcp.Builder<Long>.() -> Unit,
    ): PendenzMcp<Long> =
        PendenzMcp
            .create(pendenz, IdType.BIGINT, AGENT) {
                tool(escalateType, "Escalates a ticket to second level.", JsonSchemaGenerator.generate<Escalation>())
                tool(replyType, "Sends a reply to the customer of a ticket.", JsonSchemaGenerator.generate<Reply>())
                configure()
            }.also { closeables += it }

    @Nested
    inner class ListTasks {
        @Test
        fun `list_tasks - own task with a follow-up and another actor's task - the own two, newest first`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                startWorker(pendenz)
                val client = client(pendenz)
                pendenz.enqueue(replyType, Reply(2, "Not mine.")) { createdBy = "billing-clerk" }
                val own =
                    client
                        .call(
                            "reply-to-ticket",
                            """{"payload": {"ticketId": 3, "text": "Done."}}""",
                        ).text("id")!!
                awaitStatus(pendenz, own.toLong(), TaskStatus.SUCCEEDED)

                // Act
                val answer = client.call("list_tasks")

                // Assert
                val tasks = answer.body["tasks"] as JsonArray
                assertThat(
                    tasks.map { it.jsonObject.text("type") },
                ).containsExactly("notify-customer", "reply-to-ticket")
            }

        @Test
        fun `list_tasks - filtered by type - only the tasks of that type`() {
            // Arrange
            val client = client(pendenz())
            enqueueTwoMatters(client)

            // Act
            val answer = client.call("list_tasks", """{"type": "reply-to-ticket"}""")

            // Assert
            assertThat((answer.body["tasks"] as JsonArray).map { it.jsonObject.text("type") })
                .containsExactly("reply-to-ticket", "reply-to-ticket")
        }

        @Test
        fun `list_tasks - filtered by correlation id - only the tasks of that matter`() {
            // Arrange
            val client = client(pendenz())
            enqueueTwoMatters(client)

            // Act
            val answer = client.call("list_tasks", """{"correlationId": "ticket-1"}""")

            // Assert
            assertThat((answer.body["tasks"] as JsonArray).map { it.jsonObject.text("type") })
                .containsExactlyInAnyOrder("escalate-ticket", "reply-to-ticket")
        }

        /** Ticket 1 escalated and answered, ticket 2 answered: two types across two matters. */
        private fun enqueueTwoMatters(client: McpHttpClient) {
            client.call(
                "escalate-ticket",
                """{"payload": {"ticketId": 1, "reason": "angry"}, "correlationId": "ticket-1"}""",
            )
            client.call(
                "reply-to-ticket",
                """{"payload": {"ticketId": 1, "text": "Sorry."}, "correlationId": "ticket-1"}""",
            )
            client.call(
                "reply-to-ticket",
                """{"payload": {"ticketId": 2, "text": "Hello."}, "correlationId": "ticket-2"}""",
            )
        }

        @Test
        fun `list_tasks - limit of two over three tasks - the two newest`() {
            // Arrange
            val client = client(pendenz())
            val ids =
                (1..3).map {
                    client
                        .call(
                            "reply-to-ticket",
                            """{"payload": {"ticketId": $it, "text": "Hi"}}""",
                        ).text("id")
                }

            // Act
            val answer = client.call("list_tasks", """{"limit": 2}""")

            // Assert
            assertThat(
                (answer.body["tasks"] as JsonArray).map { it.jsonObject.text("id") },
            ).containsExactly(ids[2], ids[1])
        }

        @Test
        fun `list_tasks - filtered by status - only tasks in that status`() {
            // Arrange
            val client = client(pendenz())
            client.call("escalate-ticket", """{"payload": {"ticketId": 1, "reason": "angry"}}""")
            client.call("reply-to-ticket", """{"payload": {"ticketId": 1, "text": "Calm down."}}""")

            // Act
            val answer = client.call("list_tasks", """{"status": "ON_HOLD"}""")

            // Assert
            val tasks = answer.body["tasks"] as JsonArray
            assertThat(tasks.map { it.jsonObject.text("type") }).containsExactly("escalate-ticket")
        }
    }

    @Nested
    inner class DatabaseFailures {
        @ParameterizedTest
        @CsvSource(delimiter = '|', value = ["get_task | {\"id\": \"1\"}", "list_tasks | {}"])
        fun `read tools - table that is gone - the general error, neither statement nor table in it`(
            tool: String,
            arguments: String,
        ) {
            // Arrange
            val client = client(pendenz())
            db.sql("DROP TABLE ${table.name}")

            // Act
            val answer = client.call(tool, arguments)

            // Assert
            assertThat(answer.isError).isTrue()
            assertThat(answer.text("error")).isEqualTo("the call failed on the server; the error is in its log")
        }
    }

    @Nested
    inner class ServerInfo {
        @Test
        fun `server info - any build - reports the version of the build`() {
            // Arrange
            val build = System.getProperty("pendenz.version")

            // Act
            val client = client(pendenz())

            // Assert
            assertThat(client.serverVersion).isEqualTo(build).isNotEqualTo("unversioned")
        }
    }

    @Nested
    inner class Servlet {
        @Test
        fun `createServlet - request with an Origin - an allowed one is answered, any other refused with 403`() {
            // Arrange
            val mcp =
                PendenzMcp
                    .create(
                        pendenz(),
                        IdType.BIGINT,
                        AGENT,
                    ) { tool(replyType, "Sends a reply.", JsonSchemaGenerator.generate<Reply>()) }
                    .also { closeables += it }
            val client =
                McpHttpClient(mcp.createServlet(McpHttpClient.ENDPOINT, listOf("https://ops.example.com")))
                    .also { closeables += it }

            // Act
            val allowed = client.initializeFrom("https://ops.example.com")
            val foreign = client.initializeFrom("https://attacker.example")

            // Assert
            assertThat(allowed).isEqualTo(200)
            assertThat(foreign).isEqualTo(403)
        }

        @Test
        fun `createServlet - no origins allowed - a page's request refused, the agent host without Origin served`() {
            // Arrange
            val client = client(pendenz())

            // Act
            val fromPage = client.initializeFrom("http://localhost:3000")

            // Assert: the client itself sends no Origin and could call a tool
            assertThat(fromPage).isEqualTo(403)
            assertThat(client.tools()).isNotEmpty()
        }
    }

    @Nested
    inner class Close {
        @Test
        fun `close - servlet still mounted in the container - a new session is refused with 503`() {
            // Arrange
            val mcp =
                PendenzMcp
                    .create(
                        pendenz(),
                        IdType.BIGINT,
                        AGENT,
                    ) { tool(replyType, "Sends a reply.", JsonSchemaGenerator.generate<Reply>()) }
                    .also { closeables += it }
            val client = client(mcp)

            // Act
            mcp.close()

            // Assert
            assertThat(client.initializeAgain()).isEqualTo(503)
        }

        @Test
        fun `close - session an agent had open - its next tool call fails and no task is written`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val mcp =
                    PendenzMcp
                        .create(
                            pendenz,
                            IdType.BIGINT,
                            AGENT,
                        ) { tool(replyType, "Sends a reply.", JsonSchemaGenerator.generate<Reply>()) }
                        .also { closeables += it }
                val client = client(mcp)

                // Act
                mcp.close()

                // Assert
                assertThatThrownBy { client.call("reply-to-ticket", """{"payload": {"ticketId": 1, "text": "Hi"}}""") }
                    .hasMessageContaining("503")
                assertThat(pendenz.readTasks()).isEmpty()
            }
    }

    private fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.content

    private fun pendenz(): Pendenz<Long> =
        Pendenz.create(table) {
            dataSource(db.dataSource)
            register(escalateType) { _, _ -> }
            register(replyType, counted) { ctx, r ->
                ctx.addProvenance("rules", "2026-10")
                ctx.enqueue(notifyType, r)
                Answer(r.text.split(". ").size)
            }
            register(notifyType) { _, _ -> }
        }

    private fun client(
        pendenz: Pendenz<Long>,
        gate: EnqueueGate = EnqueueGate.OPEN,
    ): McpHttpClient =
        client(
            PendenzMcp
                .create(pendenz, IdType.BIGINT, AGENT) {
                    tool(
                        escalateType,
                        "Escalates a ticket to second level.",
                        JsonSchemaGenerator.generate<Escalation>(),
                    )
                    tool(replyType, "Sends a reply to the customer of a ticket.", JsonSchemaGenerator.generate<Reply>())
                    enqueueGate(gate)
                }.also { closeables += it },
        )

    private fun client(mcp: PendenzMcp<Long>): McpHttpClient = McpHttpClient(mcp).also { closeables += it }

    private fun startWorker(pendenz: Pendenz<Long>): Job {
        val options = WorkerOptions(parallelism = 1, pollInterval = Duration.ofMillis(50))
        return pendenz.startWorker(scope, options).also { workers += it }
    }

    companion object {
        const val AGENT = "ticket-agent"
        const val AGENT_HOLD = "created by an agent"

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
