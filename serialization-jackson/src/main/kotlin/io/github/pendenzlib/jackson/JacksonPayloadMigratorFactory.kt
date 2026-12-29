package io.github.pendenzlib.jackson

import io.github.pendenzlib.payload.JsonPayloadMapping
import io.github.pendenzlib.payload.PayloadMigrator
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.util.function.UnaryOperator

/**
 * [PayloadMigrator] steps for JSON payloads, working on Jackson nodes so
 * that the class of the old version need not exist. The same shape as
 * `PayloadMigrator.forJson` of the core: mapper, column, then the rewrite.
 * A step that fails, say because the stored document is not what it
 * expects, fails the task at once, without retries. See ADR 0010.
 */
public object JacksonPayloadMigratorFactory {
    /**
     * A migrator that hands the JSON object stored in [column], `payload` by default, to [rewrite] and gives what comes
     * back to the next migrator or the codec; the row in the table is not changed. Other columns stay.
     *
     * @param mapper reads the stored document and writes the new one; a plain `JsonMapper` by default.
     */
    @JvmStatic
    @JvmOverloads
    public fun createJsonMigrator(
        mapper: ObjectMapper = JsonMapper.builder().build(),
        column: String = JsonPayloadMapping.DEFAULT_COLUMN,
        rewrite: UnaryOperator<ObjectNode>,
    ): PayloadMigrator =
        createNodeMigrator(mapper, column) { node ->
            require(node is ObjectNode) { "payload is not a JSON object" }
            rewrite.apply(node)
        }

    /**
     * Like [createJsonMigrator] for any JSON document, an array included, as the codec
     * stores a `List` payload.
     *
     * @param mapper reads the stored document and writes the new one; a plain `JsonMapper` by default.
     * @param column the payload column with the document; `payload` by default.
     * @param rewrite gets the document in the form of the version this migrator starts from and returns that of the
     *   next version; the row in the table is not changed.
     */
    @JvmStatic
    @JvmOverloads
    public fun createNodeMigrator(
        mapper: ObjectMapper = JsonMapper.builder().build(),
        column: String = JsonPayloadMapping.DEFAULT_COLUMN,
        rewrite: UnaryOperator<JsonNode>,
    ): PayloadMigrator =
        PayloadMigrator { columnValues ->
            val text =
                columnValues[column] as? String ?: throw IllegalArgumentException("no JSON in column '$column'")
            columnValues + (column to mapper.writeValueAsString(rewrite.apply(mapper.readTree(text))))
        }
}
