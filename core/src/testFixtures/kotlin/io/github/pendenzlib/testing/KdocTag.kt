package io.github.pendenzlib.testing

/** One `@param` or `@property` of a KDoc. */
class KdocTag(
    /** `param` or `property`. */
    val kind: String,
    /** The parameter or the property it describes. */
    val name: String,
    /** The text behind the name, up to the next tag. */
    val description: String,
)
