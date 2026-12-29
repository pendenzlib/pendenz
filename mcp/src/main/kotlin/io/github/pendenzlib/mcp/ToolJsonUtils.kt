package io.github.pendenzlib.mcp

import io.github.pendenzlib.TaskRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The JSON of the tools: what they show of a task, how they read arguments, and the schemas of both. */
internal object ToolJsonUtils {
    private val UNQUOTED_JSON_VALUE_PATTERN = Regex("""true|false|null|-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""")

    /** What `list_tasks` shows of a task; the preview only when [disclosureConfig] discloses its type. */
    fun TaskRecord<*>.toSummaryJson(disclosureConfig: TaskDisclosureConfig): JsonObject =
        buildJsonObject {
            put("id", id.toString())
            put("type", type)
            put("status", status.name)
            put("createdAt", createdAt.toString())
            if (disclosureConfig.isTypeDisclosed(this@toSummaryJson)) preview?.let { put("preview", it) }
        }

    /**
     * What `get_task` shows of a task: everything an agent may act on, nothing
     * about locks or versions, and of the error, the status reason, the
     * result, the provenance and the preview what [disclosureConfig] lets
     * through.
     */
    fun TaskRecord<*>.toDetailsJson(disclosureConfig: TaskDisclosureConfig): JsonObject =
        buildJsonObject {
            put("id", id.toString())
            put("type", type)
            put("status", status.name)
            put("attempts", attempts)
            put("runAt", runAt.toString())
            put("createdAt", createdAt.toString())
            finishedAt?.let { put("finishedAt", it.toString()) }
            disclosureConfig.reasonTextFilter.filter(this@toDetailsJson)?.let { put("reason", it) }
            disclosureConfig.errorTextFilter.filter(this@toDetailsJson)?.let { put("lastError", it) }
            if (disclosureConfig.isTypeDisclosed(this@toDetailsJson)) {
                preview?.let { put("preview", it) }
                disclosureConfig.resultFilter.filter(this@toDetailsJson)?.let { put("result", toJsonElement(it)) }
                val shownProvenance = disclosureConfig.provenanceFilter.filter(this@toDetailsJson)
                if (shownProvenance.isNotEmpty()) {
                    put("provenance", JsonObject(shownProvenance.mapValues { JsonPrimitive(it.value) }))
                }
            }
            correlationId?.let { put("correlationId", it) }
            parentId?.let { put("parentId", it.toString()) }
        }

    /** What PostgreSQL stored is JSON; what else a filter or the in-memory store returns goes out as text. */
    private fun toJsonElement(json: String): JsonElement =
        runCatching { Json.parseToJsonElement(json) }.getOrNull()?.takeIf(::isStrictJson) ?: JsonPrimitive(json)

    /** Whether every value is one JSON knows: the parser also takes a word without quotes and writes it back so. */
    private fun isStrictJson(element: JsonElement): Boolean =
        when (element) {
            is JsonObject -> element.values.all(::isStrictJson)
            is JsonArray -> element.all(::isStrictJson)
            is JsonPrimitive -> element.isString || element.content.matches(UNQUOTED_JSON_VALUE_PATTERN)
        }

    fun JsonObject.getString(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

    fun JsonObject.getInt(key: String): Int? = get(key)?.jsonPrimitive?.intOrNull

    /** The schema of a string argument. */
    fun createStringSchema(
        description: String,
        format: String? = null,
        maxLength: Int? = null,
    ): JsonObject =
        buildJsonObject {
            put("type", "string")
            format?.let { put("format", it) }
            maxLength?.let { put("maxLength", it) }
            put("description", description)
        }

    /** The schema of a tool's arguments: an object with exactly these properties. */
    fun createObjectSchema(
        requiredNames: List<String>,
        vararg properties: Pair<String, JsonObject>,
    ): JsonObject =
        buildJsonObject {
            put("type", "object")
            put("properties", JsonObject(properties.toMap()))
            if (requiredNames.isNotEmpty()) put("required", JsonArray(requiredNames.map(::JsonPrimitive)))
            put("additionalProperties", false)
        }
}
