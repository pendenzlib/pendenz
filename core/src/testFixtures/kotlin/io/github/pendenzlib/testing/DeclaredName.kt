package io.github.pendenzlib.testing

/** A type or a function a source file declares outside the body of a function or a property (ADR 0082). */
class DeclaredName(
    /** The name alone: `createWorkerState`. */
    val name: String,
    /** The types around it, the outermost first; a companion object is left out. */
    val outerTypes: List<String>,
    /** The line of the name in its file, counted from 1. */
    val line: Int,
    /** Where the name stands in the source. */
    val offset: Int,
    val kind: DeclarationKind,
    /** What stands behind the colon of a type; empty for a function. */
    val supertypes: String,
    /** The modifiers and the names of the annotations in front of the type or function. */
    val modifiers: Set<String>,
    /** Whether a function stands directly in a companion object. */
    val isInCompanion: Boolean,
    /** The parameters of the primary constructor or of the function, in their order. */
    val parameters: List<DeclaredParameter>,
    /** Whether the primary constructor has no modifier or `public`; false for a function. */
    val isConstructorOpen: Boolean,
) {
    /** The number of parameters of a primary constructor that has no modifier or `public`; 0 otherwise. */
    val openConstructorSize: Int get() = if (isConstructorOpen) parameters.size else 0

    val isType: Boolean get() = kind != DeclarationKind.FUNCTION

    val isTopLevel: Boolean get() = outerTypes.isEmpty()

    /** The name with the types around it, as the list of names has it: `PollTracker.createWorkerState`. */
    val qualifiedName: String get() = (outerTypes + name).joinToString(".")
}
