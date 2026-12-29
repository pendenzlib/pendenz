package io.github.pendenzlib.testing

/** A parameter of a constructor or of a function as the source text declares it (ADR 0088, ADR 0089). */
class DeclaredParameter(
    val name: String,
    /** The type as it is written, on one line. */
    val type: String,
    /** Where the name stands in the source. */
    val offset: Int,
    /** `val`, `var`, `private`, `override` and the other words in front of the name. */
    val modifiers: Set<String>,
) {
    /** Whether the parameter is a property of its class. */
    val isProperty: Boolean get() = "val" in modifiers || "var" in modifiers
}
