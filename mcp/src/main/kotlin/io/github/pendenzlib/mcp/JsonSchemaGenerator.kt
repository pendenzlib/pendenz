package io.github.pendenzlib.mcp

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer

/**
 * JSON Schemas for tool arguments, derived from the descriptor the
 * kotlinx-serialization plugin generates at compile time; no reflection
 * (ADR 0021). Covers classes, objects, enums, lists, maps with string
 * keys, primitives, value classes and nullable types. Polymorphic and
 * contextual types have no schema the descriptor could tell; write those
 * by hand.
 */
public object JsonSchemaGenerator {
    /** The schema of [P] as JSON text. */
    public inline fun <reified P : Any> generate(): String = generate(serializer<P>())

    /** The schema of what [serializer] reads, as JSON text. */
    @JvmStatic
    public fun generate(serializer: KSerializer<*>): String = generate(serializer.descriptor)

    /** The schema of what [descriptor] describes, as JSON text. */
    @JvmStatic
    public fun generate(descriptor: SerialDescriptor): String = createSchema(descriptor, emptyList()).toString()

    private fun createSchema(
        descriptor: SerialDescriptor,
        enclosing: List<String>,
    ): JsonElement {
        val plain =
            if (descriptor.isInline) {
                createSchema(
                    descriptor.getElementDescriptor(0),
                    enclosing,
                )
            } else {
                createPlainSchema(descriptor, enclosing)
            }
        if (!descriptor.isNullable) return plain
        return buildJsonObject { put("anyOf", JsonArray(listOf(plain, buildJsonObject { put("type", "null") }))) }
    }

    private fun createPlainSchema(
        descriptor: SerialDescriptor,
        enclosing: List<String>,
    ): JsonElement =
        when (val kind = descriptor.kind) {
            is PrimitiveKind -> {
                createPrimitiveSchema(kind)
            }

            SerialKind.ENUM -> {
                buildJsonObject {
                    put("type", "string")
                    put(
                        "enum",
                        JsonArray(
                            (0 until descriptor.elementsCount).map { JsonPrimitive(descriptor.getElementName(it)) },
                        ),
                    )
                }
            }

            StructureKind.CLASS, StructureKind.OBJECT -> {
                createStructureSchema(descriptor, enclosing)
            }

            StructureKind.LIST -> {
                buildJsonObject {
                    put("type", "array")
                    put("items", createSchema(descriptor.getElementDescriptor(0), enclosing))
                }
            }

            StructureKind.MAP -> {
                createMapSchema(descriptor, enclosing)
            }

            else -> {
                throwUnsupported(descriptor, "polymorphic and contextual types")
            }
        }

    private fun createPrimitiveSchema(kind: PrimitiveKind): JsonObject =
        when (kind) {
            PrimitiveKind.STRING -> {
                createTypeSchema("string")
            }

            PrimitiveKind.CHAR -> {
                buildJsonObject {
                    put("type", "string")
                    put("minLength", 1)
                    put("maxLength", 1)
                }
            }

            PrimitiveKind.BOOLEAN -> {
                createTypeSchema("boolean")
            }

            PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> {
                createTypeSchema("integer")
            }

            PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> {
                createTypeSchema("number")
            }
        }

    private fun createStructureSchema(
        descriptor: SerialDescriptor,
        enclosing: List<String>,
    ): JsonObject {
        val name = descriptor.serialName.removeSuffix("?")
        if (name in enclosing) throwUnsupported(descriptor, "recursive types")
        val inside = enclosing + name
        val elements = 0 until descriptor.elementsCount
        return buildJsonObject {
            put("type", "object")
            put(
                "properties",
                JsonObject(
                    elements.associate {
                        descriptor.getElementName(it) to
                            createSchema(descriptor.getElementDescriptor(it), inside)
                    },
                ),
            )
            val requiredNames =
                elements
                    .filterNot {
                        descriptor.isElementOptional(it)
                    }.map { JsonPrimitive(descriptor.getElementName(it)) }
            if (requiredNames.isNotEmpty()) put("required", JsonArray(requiredNames))
            put("additionalProperties", false)
        }
    }

    private fun createMapSchema(
        descriptor: SerialDescriptor,
        enclosing: List<String>,
    ): JsonObject {
        val key = descriptor.getElementDescriptor(0)
        if (key.kind != PrimitiveKind.STRING &&
            key.kind != SerialKind.ENUM
        ) {
            throwUnsupported(descriptor, "maps without string keys")
        }
        return buildJsonObject {
            put("type", "object")
            put("additionalProperties", createSchema(descriptor.getElementDescriptor(1), enclosing))
        }
    }

    private fun createTypeSchema(name: String): JsonObject = buildJsonObject { put("type", name) }

    private fun throwUnsupported(
        descriptor: SerialDescriptor,
        kindName: String,
    ): Nothing =
        throw IllegalArgumentException("${descriptor.serialName}: $kindName have no derived schema; write it by hand")
}
