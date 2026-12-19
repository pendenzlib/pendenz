package io.github.pendenzlib.testing

/**
 * The directions between the packages of the core (ADR 0062), checked on source text: which package may
 * import from which, and that the package of the worker declares nothing public.
 */
object PackageRules {
    private const val ROOT = "io.github.pendenzlib"
    private val features = listOf("payload", "schedule", "cycle", "resource", "claim", "listener", "connection")
    private val implementations = listOf("store.jdbc", "store.memory")

    /** Packages below the root, each with the packages below the root it must not import from. */
    private val forbidden: Map<String, List<String>> =
        features.associateWith { implementations + "worker" } +
            mapOf(
                "store" to implementations + "worker",
                "schema" to implementations + "worker",
                "store.jdbc" to listOf("worker"),
                "store.memory" to listOf("worker"),
            )

    /** Every package the rules cover: the root package, the worker, and those with a list in [forbidden]. */
    private val known: Set<String> = forbidden.keys + "worker" + ""

    /** One line per finding: the file, the line number, and the rule the line is against. */
    fun findViolations(sources: List<SourceFile>): List<String> = sources.flatMap { findViolations(it) }

    private fun findViolations(source: SourceFile): List<String> {
        val declared =
            source.lines
                .firstOrNull { it.startsWith("package ") }
                ?.removePrefix("package ")
                ?.trim()
        val below = declared?.removePrefix(ROOT)?.removePrefix(".") ?: return emptyList()
        return source.lines.withIndex().mapNotNull { (index, line) ->
            val reason = withoutRules(below, line) ?: importAgainstRule(below, line) ?: publicInWorker(below, line)
            reason?.let { "${source.path}:${index + 1}: $it" }
        }
    }

    /** A package the rules do not name would be checked against none of them, so its declaration is a finding. */
    private fun withoutRules(
        below: String,
        line: String,
    ): String? =
        if (line.startsWith("package ") && below !in known) {
            "the package $below has no rules; name it in PackageRules with the packages it must not import from"
        } else {
            null
        }

    private fun importAgainstRule(
        below: String,
        line: String,
    ): String? {
        if (!line.startsWith("import $ROOT.")) return null
        val imported = line.removePrefix("import $ROOT.")
        val from = forbidden[below].orEmpty().firstOrNull { imported.startsWith("$it.") }
        return from?.let { "the package $below must not import from $it" }
    }

    private fun publicInWorker(
        below: String,
        line: String,
    ): String? =
        if (below == "worker" && line.trimStart().startsWith("public ")) {
            "the package worker declares nothing public"
        } else {
            null
        }
}
