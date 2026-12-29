package io.github.pendenzlib.mcp

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.mcp.ToolJsonUtils.createObjectSchema
import io.github.pendenzlib.mcp.ToolJsonUtils.createStringSchema
import io.github.pendenzlib.mcp.ToolJsonUtils.getInt
import io.github.pendenzlib.mcp.ToolJsonUtils.getString
import io.github.pendenzlib.mcp.ToolJsonUtils.toDetailsJson
import io.github.pendenzlib.mcp.ToolJsonUtils.toSummaryJson
import io.github.pendenzlib.schema.IdType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * One tool: what the agent sees of it, and what a call does.
 *
 * @property name what the agent calls the tool by.
 * @property description what the tool does, for the agent.
 * @property inputSchema the JSON Schema of the arguments of a call.
 * @property isReadOnly whether a call writes nothing; clients get it as a hint.
 * @property call runs the tool on the arguments of the call.
 */
internal class McpToolDefinition(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val isReadOnly: Boolean,
    val call: (JsonObject) -> ToolReply,
)

/**
 * A tool's answer; an error is one the model can read, and can correct when the mistake was its own.
 *
 * @property body the content of the answer.
 * @property isError whether the call failed: by a mistake of the agent, because the gate refused the type, or by a
 *   failure of the server.
 */
internal class ToolReply(
    val body: JsonObject,
    val isError: Boolean,
) {
    companion object {
        fun ok(body: JsonObject) = ToolReply(body, isError = false)

        fun error(message: String) = ToolReply(buildJsonObject { put("error", message) }, isError = true)

        /** The same words for every cause; the cause is for the log. */
        fun serverFailure() = error("the call failed on the server; the error is in its log")
    }
}

/**
 * Something the agent got wrong; the message goes back to it as the tool's error.
 *
 * @param message why the call is refused, for the agent.
 * @param cause what the decoding of the payload, the parsing of `runAt`, the preview or the enqueue threw; null when
 *   the tool found the mistake itself, and for an id that cannot be read.
 */
private class ToolInputException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * The tools over the exposed task types, all acting as [actor]. See ADR 0021.
 *
 * @param pendenz the queue the tools enqueue into and read from.
 * @param idType reads the id an agent sends as text.
 * @param actor written as the creator of every task, and the only creator whose tasks are shown.
 * @param exposedTypes the task types that get an enqueue tool, and a preview tool when the type has a preview.
 * @param disclosureConfig decides what an agent reads of a task's error, status reason, result, provenance and preview.
 * @param enqueueGate asked before every enqueue by a tool; a refusal is an answer the agent can read.
 */
internal class TaskToolFactory<ID : Any>(
    private val pendenz: Pendenz<ID>,
    private val idType: IdType<ID>,
    private val actor: String,
    private val exposedTypes: List<ExposedTaskType<*>>,
    private val disclosureConfig: TaskDisclosureConfig,
    private val enqueueGate: EnqueueGate,
) {
    fun createAll(): List<McpToolDefinition> =
        exposedTypes.map { createEnqueueTool(it) } +
            exposedTypes.filter { it.taskType.preview != null }.map { createPreviewTool(it) } +
            listOf(getTaskTool, listTasksTool)

    private fun <P : Any> createEnqueueTool(exposedType: ExposedTaskType<P>): McpToolDefinition =
        McpToolDefinition(
            name = exposedType.taskType.name,
            description = exposedType.description + ENQUEUE_NOTE,
            inputSchema =
                createObjectSchema(
                    requiredNames = listOf("payload"),
                    "payload" to exposedType.payloadSchema,
                    "runAt" to
                        createStringSchema(
                            "When the task is due, ISO-8601 with offset; now when omitted.",
                            "date-time",
                        ),
                    "idempotencyKey" to
                        createStringSchema(
                            "A key unique per task type; a repeat returns the existing task.",
                            maxLength = maxKeyLength,
                        ),
                    "correlationId" to
                        createStringSchema(
                            "Groups this task with others of the same matter, for list_tasks.",
                            maxLength = MAX_COLUMN_LENGTH,
                        ),
                ),
            isReadOnly = false,
        ) { args ->
            runToolCall {
                val payload = decodePayload(exposedType, args)
                // Outside `runRefusingInput`: whatever the gate throws is a failure of the server, not of the input
                if (!enqueueGate.allows(exposedType.taskType.name)) {
                    throw ToolInputException("task type '${exposedType.taskType.name}' is not accepted at the moment")
                }
                val id =
                    runRefusingInput {
                        runBlocking {
                            pendenz.enqueue(exposedType.taskType, payload) {
                                runAt = args.getString("runAt")?.let(::parseInstant)
                                idempotencyKey =
                                    args
                                        .getString(
                                            "idempotencyKey",
                                        )?.let { toActorKey(it.requireLengthAtMost(maxKeyLength)) }
                                createdBy = actor
                                correlationId = args.getString("correlationId")?.requireLengthAtMost(MAX_COLUMN_LENGTH)
                            }
                        }
                    }
                // A key another creator used under the agent's prefix still names a task the agent may not see
                val task =
                    runBlocking { pendenz.find(id) }?.takeIf { it.createdBy == actor }
                        ?: throw ToolInputException("idempotency key already used")
                buildJsonObject {
                    put("id", task.id.toString())
                    put("status", task.status.name)
                    task.preview?.let { put("preview", it) }
                    // Through the rule get_task shows the reason by: a repeat with a taken key answers with the
                    // existing task, which an operator or its handler may have held or deferred (ADR 0056)
                    disclosureConfig.reasonTextFilter.filter(task)?.let { put("reason", it) }
                    if (task.status == TaskStatus.ON_HOLD) put("note", ON_HOLD_NOTE)
                }
            }
        }

    /**
     * The agent's idempotency key in a namespace of its own, so it can neither
     * reach a task another creator enqueued under the same key nor take a key the
     * business process will use (ADR 0021, corrected on review).
     */
    private fun toActorKey(key: String): String = createIdempotencyKeyPrefix(actor) + key

    private val maxKeyLength = getMaxIdempotencyKeyLength(actor)

    /** Checked here as well as by the schema, so a client that skips the schema gets a readable error too. */
    private fun String.requireLengthAtMost(length: Int): String {
        if (this.length > length) throw ToolInputException("at most $length characters, got ${this.length}")
        return this
    }

    private fun <P : Any> createPreviewTool(exposedType: ExposedTaskType<P>): McpToolDefinition =
        McpToolDefinition(
            name = "preview_${exposedType.taskType.name}",
            description = "What a '${exposedType.taskType.name}' task with this payload would do. Writes nothing.",
            inputSchema = createObjectSchema(requiredNames = listOf("payload"), "payload" to exposedType.payloadSchema),
            isReadOnly = true,
        ) { args ->
            runToolCall {
                val preview = checkNotNull(exposedType.taskType.preview)
                val payload = decodePayload(exposedType, args)
                buildJsonObject { put("preview", runRefusingInput { preview(payload) }) }
            }
        }

    private val getTaskTool =
        McpToolDefinition(
            name = "get_task",
            description =
                "Status, attempts and preview of a task you created or of a follow-up of it, and the reason " +
                    "it is held, cancelled, deferred, waits for an unavailable resource or its result was " +
                    "refused for, when there is one. A result, if there is one to show, is normally shown only " +
                    "while the task is SUCCEEDED; some tasks show no result or preview at all.",
            inputSchema =
                createObjectSchema(
                    requiredNames = listOf("id"),
                    "id" to createStringSchema("The id an enqueue tool or list_tasks returned."),
                ),
            isReadOnly = true,
        ) { args ->
            runToolCall {
                val text = args.getString("id") ?: throw ToolInputException("id is missing")
                val id = runCatching { idType.parse(text) }.getOrElse { throw ToolInputException("no task $text") }
                val task = runBlocking { pendenz.find(id) }?.takeIf { it.createdBy == actor }
                task?.toDetailsJson(disclosureConfig) ?: throw ToolInputException("no task $text")
            }
        }

    private val listTasksTool =
        McpToolDefinition(
            name = "list_tasks",
            description = "The tasks you created and their follow-ups, newest first.",
            inputSchema =
                createObjectSchema(
                    requiredNames = emptyList(),
                    "type" to createStringSchema("Only tasks of this type."),
                    "status" to
                        buildJsonObject {
                            put("type", "string")
                            put("enum", JsonArray(TaskStatus.entries.map { JsonPrimitive(it.name) }))
                        },
                    "correlationId" to
                        createStringSchema("Only tasks with this correlation id.", maxLength = MAX_COLUMN_LENGTH),
                    "limit" to
                        buildJsonObject {
                            put("type", "integer")
                            put("minimum", 1)
                            put("maximum", MAX_LIST_LIMIT)
                        },
                ),
            isReadOnly = true,
        ) { args ->
            runToolCall {
                val query =
                    TaskQuery(
                        createdBy = actor,
                        types = setOfNotNull(args.getString("type")),
                        statuses = setOfNotNull(args.getString("status")?.let(::parseStatus)),
                        correlationId = args.getString("correlationId"),
                        limit = args.getInt("limit")?.coerceIn(1, MAX_LIST_LIMIT) ?: DEFAULT_LIST_LIMIT,
                    )
                val tasks = runBlocking { pendenz.readTasks(query) }
                buildJsonObject { put("tasks", JsonArray(tasks.map { it.toSummaryJson(disclosureConfig) })) }
            }
        }

    // After the tool properties: the check reads them.
    init {
        val names = createAll().map { it.name }
        val duplicates = names.groupBy { it }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "tool names must be unique; taken twice: $duplicates" }
        names.forEach { require(it.matches(TOOL_NAME_PATTERN)) { "'$it' is not a valid MCP tool name" } }
    }

    private fun <P : Any> decodePayload(
        exposedType: ExposedTaskType<P>,
        args: JsonObject,
    ): P {
        val payload = args["payload"] ?: throw ToolInputException("payload is missing")
        // Codecs throw whatever their library throws; all of it means "bad payload".
        @Suppress("TooGenericExceptionCaught")
        return try {
            exposedType.decode(payload.toString())
        } catch (exception: RuntimeException) {
            throw ToolInputException(
                "the payload does not fit '${exposedType.taskType.name}': ${exception.message}",
                exception,
            )
        }
    }

    /**
     * Runs the type's own code over the agent's input, its preview or its
     * hold rule. An IllegalArgumentException from there refuses the
     * input: the agent learns why, and the log gets a warning, not an error.
     * The reason may quote what the agent sent, so the log has it as one
     * short line.
     */
    private fun <T> runRefusingInput(block: () -> T): T =
        try {
            block()
        } catch (exception: IllegalArgumentException) {
            log.warn("MCP tool call refused for actor {}: {}", actor, exception.message?.let(::formatForLog))
            throw ToolInputException("the input was refused: ${exception.message}", exception)
        }

    private fun parseStatus(text: String): TaskStatus =
        TaskStatus.entries.firstOrNull { it.name == text } ?: throw ToolInputException("no status $text")

    private fun parseInstant(text: String): Instant =
        try {
            Instant.parse(text)
        } catch (exception: DateTimeParseException) {
            throw ToolInputException("runAt is not an ISO-8601 instant: ${exception.message}", exception)
        }

    /**
     * The last line of defence: whatever a call throws, the agent gets a
     * reply that says nothing about the cause. That includes the checked
     * exceptions Kotlin does not declare, above all the SQLException of the
     * driver: past this point the SDK would answer with its message, which
     * names tables and hosts and quotes rows. An `Error` is no exception to
     * this: a filter or a preview of the application can throw one, such as
     * a `NotImplementedError`.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun runToolCall(block: () -> JsonObject): ToolReply =
        try {
            ToolReply.ok(block())
        } catch (exception: ToolInputException) {
            ToolReply.error(exception.message.orEmpty())
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            log.error("MCP tool call failed", exception)
            ToolReply.serverFailure()
        } catch (failure: Throwable) {
            log.error("MCP tool call failed", failure)
            ToolReply.serverFailure()
        }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(TaskToolFactory::class.java)
        val TOOL_NAME_PATTERN = Regex("^[A-Za-z0-9_.-]{1,128}$")
        const val DEFAULT_LIST_LIMIT = 20
        const val MAX_LIST_LIMIT = 100
        const val ENQUEUE_NOTE = " Enqueues a task and returns its id and status; it runs later, see get_task."
        const val ON_HOLD_NOTE = "The task is on hold: it does not run until an operator resumes it."
    }
}

/** One line of at most [MAX_LOGGED_LENGTH] characters, as the core logs the reason of a hand-over. */
private fun formatForLog(text: String): String {
    val line = text.take(MAX_LOGGED_LENGTH).replace(LINE_BREAKING_CHARACTERS, " ")
    return if (text.length <= MAX_LOGGED_LENGTH) line else "$line... (${text.length} characters)"
}

private const val MAX_LOGGED_LENGTH = 500

private val LINE_BREAKING_CHARACTERS = Regex("[\\p{Cc}\\u2028\\u2029]")

/** The length of the queue's text columns in the generated DDL, `varchar(200)`. */
private const val MAX_COLUMN_LENGTH = 200

/**
 * What the server puts in front of the idempotency keys of [actor]. A `:` in the name is written as `%3A` and
 * a `%` as `%25`, so the name ends at the second `:` and no two actors can store the same key (ADR 0021).
 */
private fun createIdempotencyKeyPrefix(actor: String): String =
    "mcp:" + actor.replace("%", "%25").replace(":", "%3A") + ":"

/** What remains of the key column for a key of [actor] once its prefix is in front. */
internal fun getMaxIdempotencyKeyLength(actor: String): Int =
    MAX_COLUMN_LENGTH - createIdempotencyKeyPrefix(actor).length
