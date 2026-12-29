package io.github.pendenzlib.mcp

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.payload.JsonPayloadMapping
import io.github.pendenzlib.payload.PayloadCodec
import io.github.pendenzlib.payload.PayloadRow
import io.github.pendenzlib.schema.IdType
import io.modelcontextprotocol.json.McpJsonDefaults
import io.modelcontextprotocol.json.McpJsonMapper
import io.modelcontextprotocol.server.McpServer
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification
import io.modelcontextprotocol.server.McpSyncServer
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider
import io.modelcontextprotocol.spec.McpSchema
import jakarta.servlet.http.HttpServlet
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.InputStream
import java.io.OutputStream
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An MCP server over the task types the application exposes (ADR 0021).
 * Each exposed type is a tool that enqueues; `preview_<type>`,
 * `get_task` and `list_tasks` let the agent look before and after. Every
 * call acts as [actor]: it is the tasks' creator, and the agent sees only
 * the tasks with this creator. Follow-ups, and the tasks of a cycle a
 * handler starts, inherit it. Of a task whose type is named neither with
 * [Builder.tool] nor with [Builder.readableType], it sees no result,
 * provenance or preview (ADR 0090).
 *
 * The module opens no port and starts no process. [serveStdio] serves the
 * standard streams of an application an agent host starts; [createServlet]
 * returns a servlet for Streamable HTTP that the application mounts in
 * its own container. [close] stops every server this instance started.
 *
 * @param pendenz the queue the tools enqueue into and read from.
 * @param idType reads the id an agent sends as text.
 * @param actor written as the creator of every task, and the only creator whose tasks are shown.
 * @param exposedTypes the task types that become tools.
 * @param serverName the name the server reports to clients.
 * @param disclosureConfig decides what an agent reads of a task's error, status reason, result, provenance and
 *   preview.
 * @param enqueueGate asked before every enqueue by a tool.
 */
public class PendenzMcp<ID : Any> internal constructor(
    pendenz: Pendenz<ID>,
    idType: IdType<ID>,
    actor: String,
    exposedTypes: List<ExposedTaskType<*>>,
    private val serverName: String,
    disclosureConfig: TaskDisclosureConfig,
    enqueueGate: EnqueueGate,
) : AutoCloseable {
    private val jsonMapper: McpJsonMapper = McpJsonDefaults.getMapper()
    private val tools: List<McpToolDefinition> =
        TaskToolFactory(
            pendenz,
            idType,
            actor,
            exposedTypes,
            disclosureConfig,
            enqueueGate,
        ).createAll()
    private val servers = CopyOnWriteArrayList<McpSyncServer>()

    /** The names of the tools an agent sees. */
    public val toolNames: List<String> get() = tools.map { it.name }

    /**
     * Serves MCP over [input] and [output], the standard streams by
     * default, and returns at once; the server reads on a thread of its
     * own until [close]. Nothing else may write to [output]: send logs to
     * standard error.
     */
    @JvmOverloads
    public fun serveStdio(
        input: InputStream = System.`in`,
        output: OutputStream = System.out,
    ) {
        val spec = McpServer.sync(StdioServerTransportProvider(jsonMapper, input, output))
        configureServer(spec)
        servers += spec.build()
    }

    /**
     * A servlet that serves Streamable HTTP at [endpoint]; register it in
     * the application's servlet container under the same path.
     *
     * The servlet has no authentication of its own: every caller that
     * reaches it acts as this server's actor, so put it behind the
     * application's security. A request whose `Origin` header is not in
     * [allowedOrigins] is refused with 403, which keeps web pages from
     * reaching it through DNS rebinding; agent hosts send no `Origin`. An
     * entry may end in `:*` for any port, as in `http://localhost:*`.
     */
    @JvmOverloads
    public fun createServlet(
        endpoint: String = "/mcp",
        allowedOrigins: List<String> = emptyList(),
    ): HttpServlet {
        val origins = DefaultServerTransportSecurityValidator.builder().allowedOrigins(allowedOrigins).build()
        val transport =
            HttpServletStreamableServerTransportProvider
                .builder()
                .jsonMapper(jsonMapper)
                .mcpEndpoint(endpoint)
                .httpHeaderValidator(origins)
                .build()
        val spec = McpServer.sync(transport)
        configureServer(spec)
        servers += spec.build()
        return transport
    }

    /** Stops every server this instance started; their sessions end. */
    override fun close() {
        servers.forEach { it.closeGracefully() }
        servers.clear()
    }

    private fun configureServer(spec: McpServer.SyncSpecification<*>) {
        spec
            .serverInfo(serverName, VERSION)
            .capabilities(
                McpSchema.ServerCapabilities
                    .builder()
                    .tools(false)
                    .build(),
            ).tools(tools.map { createToolSpecification(it) })
    }

    private fun createToolSpecification(tool: McpToolDefinition): SyncToolSpecification =
        SyncToolSpecification
            .builder()
            .tool(
                McpSchema.Tool
                    .builder(tool.name, jsonMapper, tool.inputSchema.toString())
                    .description(tool.description)
                    .annotations(
                        McpSchema.ToolAnnotations
                            .builder()
                            .readOnlyHint(tool.isReadOnly)
                            .build(),
                    ).build(),
            ).callHandler { _, request -> toCallToolResult(tool.call(parseArguments(request))) }
            .build()

    private fun parseArguments(request: McpSchema.CallToolRequest): JsonObject =
        Json.parseToJsonElement(jsonMapper.writeValueAsString(request.arguments().orEmpty())).jsonObject

    private fun toCallToolResult(reply: ToolReply): McpSchema.CallToolResult {
        val text = reply.body.toString()
        val result =
            McpSchema.CallToolResult
                .builder()
                .addTextContent(text)
                .isError(reply.isError)
        if (!reply.isError) result.structuredContent(jsonMapper, text)
        return result.build()
    }

    /**
     * Collects the task types to expose or to show; an agent enqueues no type that is not exposed here.
     *
     * @param pendenz the queue; a type has to be registered on it before it is named with [tool] or [readableType].
     * @param idType reads the id an agent sends as text.
     * @param actor written as the creator of every task, and the only creator whose tasks are shown.
     */
    @Suppress("TooManyFunctions") // one setter per value, by design
    public class Builder<ID : Any> internal constructor(
        private val pendenz: Pendenz<ID>,
        private val idType: IdType<ID>,
        private val actor: String,
    ) {
        private val exposedTypes = mutableListOf<ExposedTaskType<*>>()
        private val disclosedTypeNames = mutableSetOf<String>()
        private var serverName = "pendenz"
        private var errorTextFilter = AgentErrorTextFilter.NOTHING
        private var reasonTextFilter = AgentReasonTextFilter.EVERYTHING
        private var resultFilter = AgentResultFilter.OF_SUCCEEDED_TASKS
        private var provenanceFilter = AgentProvenanceFilter.NOTHING
        private var enqueueGate = EnqueueGate.OPEN

        /**
         * Exposes [type] as a tool. [inputSchema] is the JSON Schema of the
         * payload, see [JsonSchemaGenerator]. [arguments] decodes the payload from
         * the tool's JSON; by default the type's own codec, which only a
         * type that stores one JSON document has (ADR 0013).
         *
         * Of the tasks of the type it may see, the agent also reads the preview, and the result and provenance as far
         * as [resultFilter] and [provenanceFilter] let them through.
         *
         * @param type the same object that is registered at the queue, not another one with its name.
         * @param description what the tool does and when to call it; the agent reads it to choose a tool.
         * @throws IllegalArgumentException when the type is not registered, is named already with [tool] or
         *   [readableType], or stores its payload in columns and [arguments] is null; also when [inputSchema] is not a
         *   JSON object.
         */
        @JvmOverloads
        public fun <P : Any> tool(
            type: TaskType<P>,
            description: String,
            inputSchema: String,
            arguments: PayloadCodec<P>? = null,
        ): Builder<ID> =
            apply {
                requireNotDisclosedYet(type)
                val tool =
                    ExposedTaskType(
                        type,
                        description,
                        parseSchemaObject(type, inputSchema),
                        createPayloadDecoder(type, arguments),
                    )
                requireRegisteredAtQueue(type)
                exposedTypes += tool
                disclosedTypeNames += type.name
            }

        /**
         * Shows the agent the tasks of [type] in detail without a tool that enqueues them, for a type whose tasks are
         * follow-ups of the agent's: `get_task` and `list_tasks` show their preview, and `get_task` their result and
         * provenance as far as [resultFilter] and [provenanceFilter] let them through. The agent still sees only tasks
         * whose creator is its actor. See ADR 0090.
         *
         * @param type the same object that is registered at the queue, not another one with its name.
         * @throws IllegalArgumentException when the type is not registered, or is named already with [tool] or
         *   [readableType].
         */
        public fun readableType(type: TaskType<*>): Builder<ID> =
            apply {
                requireNotDisclosedYet(type)
                requireRegisteredAtQueue(type)
                disclosedTypeNames += type.name
            }

        /**
         * The name the server reports to clients; `pendenz` by default.
         *
         * @param name shown by the client to people and in its logs; it is part of no tool name.
         */
        public fun serverName(name: String): Builder<ID> = apply { serverName = name }

        /**
         * What `get_task` shows of a task's error as `lastError`; [AgentErrorTextFilter.NOTHING] by default.
         * The reason a task is held, cancelled or deferred for is not an error, see [reasonTextFilter].
         *
         * @param errorTextFilter gets the stored task and returns the text to show, or null for none.
         */
        public fun errorTextFilter(errorTextFilter: AgentErrorTextFilter): Builder<ID> =
            apply {
                this.errorTextFilter =
                    errorTextFilter
            }

        /**
         * What `get_task` and the answer of an enqueue tool show of a task's status reason as `reason`;
         * [AgentReasonTextFilter.EVERYTHING] by default. See ADR 0056.
         *
         * @param reasonTextFilter gets the stored task and returns the text to show, or null for none.
         */
        public fun reasonTextFilter(reasonTextFilter: AgentReasonTextFilter): Builder<ID> =
            apply {
                this.reasonTextFilter =
                    reasonTextFilter
            }

        /**
         * What `get_task` shows of the result of a task whose type is named with [tool] or [readableType];
         * [AgentResultFilter.OF_SUCCEEDED_TASKS] by default. See ADR 0090.
         *
         * The filter replaces the default and its condition on the status: one that returns a part of
         * [io.github.pendenzlib.TaskRecord.result] shows that part of a refused result too. A filter that keeps the
         * condition starts from what `OF_SUCCEEDED_TASKS.filter(task)` returns.
         *
         * @param resultFilter gets the stored task and returns the JSON to show, or null for none.
         */
        public fun resultFilter(resultFilter: AgentResultFilter): Builder<ID> =
            apply { this.resultFilter = resultFilter }

        /**
         * What `get_task` shows of the provenance of a task whose type is named with [tool] or [readableType];
         * [AgentProvenanceFilter.NOTHING] by default. See ADR 0090.
         *
         * @param provenanceFilter gets the stored task and returns the pairs to show, an empty map for none.
         */
        public fun provenanceFilter(provenanceFilter: AgentProvenanceFilter): Builder<ID> =
            apply { this.provenanceFilter = provenanceFilter }

        /**
         * Asked with the type's name in every call of an enqueue tool whose payload could be decoded, before the other
         * arguments are read and anything is written; false is a tool error that says the type is not accepted at the
         * moment. `preview_<type>`, `get_task` and `list_tasks` do not ask it. Every call is taken by default. See ADR
         * 0052.
         *
         * @param enqueueGate returns whether a task of the type may be enqueued now.
         */
        public fun enqueueGate(enqueueGate: EnqueueGate): Builder<ID> = apply { this.enqueueGate = enqueueGate }

        public fun build(): PendenzMcp<ID> =
            PendenzMcp(
                pendenz,
                idType,
                actor,
                exposedTypes.toList(),
                serverName,
                TaskDisclosureConfig(
                    disclosedTypeNames.toSet(),
                    errorTextFilter,
                    reasonTextFilter,
                    resultFilter,
                    provenanceFilter,
                ),
                enqueueGate,
            )

        private fun requireNotDisclosedYet(type: TaskType<*>) =
            require(type.name !in disclosedTypeNames) {
                "task type '${type.name}' is named twice; name it once, with tool or with readableType"
            }

        private fun requireRegisteredAtQueue(type: TaskType<*>) =
            require(pendenz.isRegistered(type)) {
                "task type '${type.name}' is not registered at the queue, or as another instance; " +
                    "register it on the queue's builder and name the same instance here"
            }

        private fun parseSchemaObject(
            type: TaskType<*>,
            inputSchema: String,
        ): JsonObject =
            requireNotNull(runCatching { Json.parseToJsonElement(inputSchema) as? JsonObject }.getOrNull()) {
                "the input schema of '${type.name}' is not a JSON object"
            }

        private fun <P : Any> createPayloadDecoder(
            type: TaskType<P>,
            arguments: PayloadCodec<P>?,
        ): (String) -> P {
            if (arguments != null) return arguments::decode
            val mapping = type.payloadMapping
            require(mapping is JsonPayloadMapping<P>) {
                "task type '${type.name}' stores its payload in columns; name a codec for its tool arguments"
            }
            return { text -> mapping.toPayload(PayloadRow(mapOf(mapping.column to text))) }
        }
    }

    public companion object {
        /** Written by the build beside the classes. */
        private val VERSION: String =
            PendenzMcp::class.java
                .getResourceAsStream("version.properties")
                ?.use { Properties().apply { load(it) }.getProperty("version") }
                ?: "unversioned"
        private const val MAX_ACTOR_LENGTH = 100

        /** The length of a UUID, which an agent may take for a key. */
        private const val MIN_KEY_LENGTH = 36

        /**
         * An MCP server over [pendenz], whose ids are of [idType], acting as [actor].
         *
         * @param configure names the task types and sets what differs from the defaults.
         */
        public fun <ID : Any> create(
            pendenz: Pendenz<ID>,
            idType: IdType<ID>,
            actor: String,
            configure: Builder<ID>.() -> Unit,
        ): PendenzMcp<ID> = builder(pendenz, idType, actor).apply(configure).build()

        /**
         * The builder [create] uses, for Java.
         *
         * @param pendenz the queue the tools enqueue into and read from.
         * @param idType reads the id an agent sends as text; it has to be the id type of the queue.
         * @param actor written as the creator of every task, and the only creator whose tasks are shown; not blank and
         *   at most 100 characters. One with so many `:` or `%`, stored as three characters each in front of an
         *   idempotency key, that fewer than 36 of the column's 200 characters remain for the key is refused too.
         */
        @JvmStatic
        public fun <ID : Any> builder(
            pendenz: Pendenz<ID>,
            idType: IdType<ID>,
            actor: String,
        ): Builder<ID> {
            require(actor.isNotBlank()) { "the actor must not be blank" }
            // Stored as creator and in front of the agent's idempotency keys, both columns of 200 characters
            require(actor.length <= MAX_ACTOR_LENGTH) { "the actor is longer than $MAX_ACTOR_LENGTH characters" }
            require(getMaxIdempotencyKeyLength(actor) >= MIN_KEY_LENGTH) {
                "the actor has too many ':' or '%', each stored as three characters in front of an idempotency " +
                    "key: fewer than $MIN_KEY_LENGTH of the column's 200 characters remain for the key"
            }
            return Builder(pendenz, idType, actor)
        }
    }
}

/**
 * A task type the application exposes, with what its tool needs.
 *
 * @property taskType the type that is enqueued.
 * @property description what the tool does, for the agent.
 * @property payloadSchema the JSON Schema of the payload, part of the tool's input schema.
 * @property decode reads the payload from the JSON text of the call; a `RuntimeException` it throws is an error of the
 *   agent.
 */
internal class ExposedTaskType<P : Any>(
    val taskType: TaskType<P>,
    val description: String,
    val payloadSchema: JsonObject,
    val decode: (String) -> P,
)
