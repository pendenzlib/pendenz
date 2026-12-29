package io.github.pendenzlib.payload

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

/**
 * Converts a payload to and from the text stored in the payload column.
 *
 * The default is JSON via kotlinx-serialization, see [KotlinxJsonPayloadCodec]. Teams
 * that prefer Jackson or a different wire format implement this interface.
 */
public interface PayloadCodec<P : Any> {
    /** @param payload the payload of a task, or the result of a handler where the codec is used for results. */
    public fun encode(payload: P): String

    /**
     * @param text the stored text after the migrators of the type: what [encode] returned, or what a migrator or a SQL
     *   statement wrote. For a tool of `pendenz-mcp` it is the JSON the agent sent. A JSON column may give it back with
     *   other whitespace and order of keys.
     */
    public fun decode(text: String): P
}

/**
 * JSON payloads through kotlinx-serialization.
 *
 * @param serializer writes and reads the payload; for a `@Serializable` class the generated one.
 * @param json the format and its settings, such as whether unknown keys are ignored; `Json` by default.
 */
public class KotlinxJsonPayloadCodec<P : Any>(
    private val serializer: KSerializer<P>,
    private val json: Json = Json,
) : PayloadCodec<P> {
    override fun encode(payload: P): String = json.encodeToString(serializer, payload)

    override fun decode(text: String): P = json.decodeFromString(serializer, text)

    public companion object {
        /**
         * Codec for any `@Serializable` type.
         *
         * @param json the format and its settings, such as whether unknown keys are ignored; `Json` by default.
         */
        public inline fun <reified P : Any> of(json: Json = Json): KotlinxJsonPayloadCodec<P> =
            KotlinxJsonPayloadCodec(serializer<P>(), json)
    }
}
