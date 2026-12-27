package io.github.pendenzlib.testing

/** The rule for long constructors of ADR 0083, as far as the source text shows it. */
object ConstructorRules {
    /** From this number of parameters on, a public constructor needs a builder; it is detekt's bound. */
    const val BUILDER_THRESHOLD = 8

    /** The public classes with a long constructor and no builder, each with who calls the constructor. */
    val TYPES_WITHOUT_BUILDER: Map<String, String> =
        mapOf(
            "NewTask" to "the library, for a store",
            "ClaimedTask" to "a store, for the library",
            "NewCycle" to "the library, for a store",
            "QueueSchema" to "the library, for the schema check",
            "CycleEvent" to "the library and the test of a listener, which gives six or seven of the eight values",
        )

    /** One line per public class whose public primary constructor is long and that has no `Builder`. */
    fun findViolations(sources: List<SourceFile>): List<String> =
        sources.flatMap { source ->
            val types = DeclaredNameReader.readNames(source).filter { it.isType }
            types
                .filter { it.openConstructorSize >= BUILDER_THRESHOLD && isPublic(it, types) }
                .filter { it.name !in TYPES_WITHOUT_BUILDER }
                .filter { type -> types.none { it.qualifiedName == "${type.qualifiedName}.Builder" } }
                .map { "${source.path}:${it.line}: ${it.name} has ${it.openConstructorSize} parameters and no Builder" }
        }

    private fun isPublic(
        type: DeclaredName,
        types: List<DeclaredName>,
    ): Boolean =
        "public" in type.modifiers &&
            types.filter { it.name in type.outerTypes }.all { "public" in it.modifiers }
}
