package io.github.pendenzlib.testing

/** A property or a local value a source file declares with `val` or `var` outside a list of parameters (ADR 0088). */
class DeclaredProperty(
    val name: String,
    /** The type as it is written, on one line; empty where it is inferred. */
    val type: String,
    /** The types around it, the outermost first; a companion object is left out. */
    val outerTypes: List<String>,
    /** Where the name stands in the source. */
    val offset: Int,
    val modifiers: Set<String>,
    /** Whether it stands in the body of a function, of a property or of an anonymous object. */
    val isLocal: Boolean,
)
