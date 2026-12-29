package io.github.pendenzlib.payload

import io.github.pendenzlib.TaskType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Rewrites a stored payload from one schema version to the next, working
 * on the column values because the class of the old version may no longer
 * exist. Registered on a [TaskType] per version step; see ADR 0010.
 */
public fun interface PayloadMigrator {
    /**
     * Returns the column values of the next version.
     *
     * @param columnValues the payload columns by name, in the form of the version this migrator starts from.
     */
    public fun migrate(columnValues: Map<String, Any?>): Map<String, Any?>

    public companion object {
        /**
         * A migrator for a JSON payload that works on the parsed document in
         * [column], `payload` by default, and leaves other columns alone.
         *
         * @param json the format that parses and writes the document; `Json` by default.
         * @param rewrite returns the document of the next version for the one it is given.
         */
        @JvmStatic
        @JvmOverloads
        public fun forJson(
            json: Json = Json,
            column: String = JsonPayloadMapping.DEFAULT_COLUMN,
            rewrite: (JsonObject) -> JsonObject,
        ): PayloadMigrator =
            PayloadMigrator { columnValues ->
                val text =
                    columnValues[column] as? String ?: throw IllegalArgumentException("no JSON in column '$column'")
                val rewritten = rewrite(json.decodeFromString(JsonObject.serializer(), text))
                columnValues + (column to json.encodeToString(JsonObject.serializer(), rewritten))
            }
    }
}

/**
 * The stored payload carries a version the handler cannot read: newer than
 * the task type, older with no migrator registered for a step, or older with
 * a migrator that failed, which is then the [cause]. The task fails at
 * once; the retry policy is not consulted.
 *
 * @property taskType the name of the task type whose payload cannot be read.
 * @property storedVersion the version the payload was written with.
 * @property supportedVersion the version the registered type writes and reads.
 * @param cause what the migrator threw; null when there is no migrator for a step or the payload is newer.
 */
public class UnsupportedPayloadVersionException
    @JvmOverloads
    constructor(
        public val taskType: String,
        public val storedVersion: Int,
        public val supportedVersion: Int,
        cause: Throwable? = null,
    ) : RuntimeException(
            "task type '$taskType' handles payload version $supportedVersion, the task carries version $storedVersion" +
                (cause?.let { "; migrating it failed: ${it.message}" }.orEmpty()),
            cause,
        )
