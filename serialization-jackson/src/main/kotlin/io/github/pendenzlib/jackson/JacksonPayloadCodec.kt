package io.github.pendenzlib.jackson

import io.github.pendenzlib.payload.PayloadCodec
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.JavaType
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper

/**
 * A [PayloadCodec] over Jackson 3, for payload classes without
 * kotlinx-serialization: Java records, beans, Kotlin classes with the
 * Jackson Kotlin module. The application supplies the `ObjectMapper`, so
 * its own modules and settings apply; a plain `JsonMapper` is the default.
 * Built with [of], which ties the codec's type to the Java type it reads.
 *
 * Payloads come from the table, which operators and other services write
 * too, so a mapper with default typing is refused: it would let a stored
 * document name any class on the classpath to instantiate. For the same
 * reason, payload classes should not carry `@JsonTypeInfo(use = CLASS)`;
 * name subtypes with `@JsonSubTypes` instead. See ADR 0012.
 *
 * @param objectMapper writes and reads the documents, with the modules and settings of the application.
 * @param payloadType the Java type a document is read as, type arguments included.
 */
public class JacksonPayloadCodec<P : Any> private constructor(
    private val objectMapper: ObjectMapper,
    private val payloadType: JavaType,
) : PayloadCodec<P> {
    override fun encode(payload: P): String = objectMapper.writeValueAsString(payload)

    override fun decode(text: String): P = objectMapper.readValue(text, payloadType)

    public companion object {
        /**
         * A codec for [payloadClass] with [mapper], a plain `JsonMapper` when omitted.
         *
         * @throws IllegalArgumentException when [mapper] has default typing activated.
         */
        @JvmStatic
        @JvmOverloads
        public fun <P : Any> of(
            payloadClass: Class<P>,
            mapper: ObjectMapper = createDefaultMapper(),
        ): JacksonPayloadCodec<P> =
            JacksonPayloadCodec(requireNoDefaultTyping(mapper), mapper.constructType(payloadClass))

        /**
         * A codec for a generic type such as `List<Invoice>`, which [payloadType] describes.
         *
         * @throws IllegalArgumentException when [mapper] has default typing activated.
         */
        @JvmStatic
        @JvmOverloads
        public fun <P : Any> of(
            payloadType: TypeReference<P>,
            mapper: ObjectMapper = createDefaultMapper(),
        ): JacksonPayloadCodec<P> =
            JacksonPayloadCodec(requireNoDefaultTyping(mapper), mapper.constructType(payloadType))

        /** Every kind of default typing covers `Object`, so asking for it finds any. */
        private fun requireNoDefaultTyping(mapper: ObjectMapper): ObjectMapper {
            val typer = mapper.deserializationConfig().getDefaultTyper(mapper.constructType(Any::class.java))
            require(typer == null) {
                "the ObjectMapper has default typing activated, which lets a stored payload name any class " +
                    "to instantiate; give the codec a mapper without it"
            }
            return mapper
        }

        private fun createDefaultMapper(): ObjectMapper = JsonMapper.builder().build()
    }
}
