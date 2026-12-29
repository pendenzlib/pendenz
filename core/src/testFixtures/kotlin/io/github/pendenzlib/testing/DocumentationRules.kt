package io.github.pendenzlib.testing

/**
 * The rule for the documentation of parameters (ADR 0089), as far as the source text shows it: that a
 * description is there, stands behind the right tag and says more than the name and the type. Whether it is
 * true is for a reader.
 */
object DocumentationRules {
    /** The builders an application configures the queue with. Their functions are described like any other. */
    val DESCRIBED_BUILDERS: Set<String> = setOf("Pendenz.Builder", "PendenzJava.Builder", "PendenzMcp.Builder")

    /** Words that carry nothing by themselves in a description. */
    private val fillWords =
        setOf(
            "a",
            "an",
            "and",
            "as",
            "at",
            "by",
            "for",
            "from",
            "in",
            "is",
            "it",
            "its",
            "of",
            "on",
            "or",
            "s",
            "that",
            "the",
            "this",
            "to",
            "with",
        )
    private val wordStart = Regex("""[A-Z]?[a-z]+|[A-Z]+(?![a-z])|\d+""")
    private val identifier = Regex("""[A-Za-z_]\w*""")
    private val secondaryConstructor = Regex("""\bconstructor\s*\(""")
    private val headerContinuation =
        Regex("""\s*([:{(@]|where\b|((public|internal|private|protected)\s+)?constructor\b)""")

    /** One line per finding, with file and line. */
    fun findViolations(sources: List<SourceFile>): List<String> = sources.flatMap { SourceCheck(it).findViolations() }

    /** The check of one file. */
    private class SourceCheck(
        private val source: SourceFile,
    ) {
        private val text = source.lines.joinToString("\n")
        private val code = KotlinCodeText(text)
        private val names = DeclaredNameReader.readNames(source)
        private val types = names.filter { it.isType }
        private val propertyNames = DeclaredNameReader.readProperties(source).groupBy({ it.outerTypes }, { it.name })

        /** Whether the file belongs to the facade, whose functions may link to their counterpart instead. */
        private val isFacade = source.lines.any { it == "package io.github.pendenzlib.javaapi" }

        fun findViolations(): List<String> =
            types.flatMap { checkType(it) + checkSecondaryConstructors(it) } +
                names.filter { !it.isType }.flatMap { checkFunction(it) }

        private fun checkType(type: DeclaredName): List<String> {
            val kdoc = readKdoc(type.offset)
            val typeParameters = readTypeParameters(type.offset + type.name.length)
            val ownProperties = propertyNames[type.outerTypes + type.name].orEmpty()
            return type.parameters.filter { "override" !in it.modifiers }.flatMap {
                checkField(
                    type,
                    it,
                    kdoc,
                    ownProperties,
                )
            } +
                findStaleTags(type, kdoc, type.parameters.map { it.name } + typeParameters + ownProperties) +
                kdoc.tags.flatMap { checkDescription(type, it, type.parameters) }
        }

        /**
         * A visible property is described with `@property`, a private one and a plain parameter with `@param`.
         * A plain parameter that a property of the same name in the body takes up may have either.
         */
        private fun checkField(
            type: DeclaredName,
            parameter: DeclaredParameter,
            kdoc: KdocText,
            ownProperties: List<String>,
        ): List<String> {
            val expectedTag = if (parameter.isProperty && "private" !in parameter.modifiers) "property" else "param"
            val tag = kdoc.tags.firstOrNull { it.name == parameter.name }
            val isTakenUp = !parameter.isProperty && parameter.name in ownProperties
            return when (tag?.kind) {
                expectedTag -> {
                    emptyList()
                }

                "property" if isTakenUp -> {
                    emptyList()
                }

                null -> {
                    listOf(createFinding(parameter.offset, type, parameter.name, "has no @$expectedTag"))
                }

                else -> {
                    val finding = "is described with @${tag.kind}, not @$expectedTag"
                    listOf(createFinding(parameter.offset, type, parameter.name, finding))
                }
            }
        }

        private fun checkSecondaryConstructors(type: DeclaredName): List<String> {
            if (!isPublic(type)) return emptyList()
            return secondaryConstructor
                .findAll(code.text)
                .filter { getInnermostType(it.range.first)?.qualifiedName == type.qualifiedName }
                .filter { !isPrimary(type, it.range.first) }
                .filter { "public" in readLineBefore(it.range.first) }
                .flatMap { match ->
                    val parameters = ParameterListReader.readParameters(code.text, match.range.last + 1)
                    val kdoc = readKdoc(match.range.first)
                    val sharedNames = if (kdoc.linksTo(type.name)) type.parameters.map { it.name } else emptyList()
                    checkParameters(type, parameters.filter { it.name !in sharedNames }, kdoc) +
                        findStaleTags(type, kdoc, parameters.map { it.name }) +
                        kdoc.tags.flatMap { checkDescription(type, it, parameters) }
                }.toList()
        }

        private fun checkFunction(function: DeclaredName): List<String> {
            val kdoc = readKdoc(function.offset)
            val typeParameters = readTypeParameters(code.text.lastIndexOf("fun ", function.offset) + "fun ".length)
            val undescribed =
                if (needsDescription(function, kdoc)) {
                    checkParameters(function, function.parameters.filter { !isStoreTransaction(function, it) }, kdoc)
                } else {
                    emptyList()
                }
            return undescribed +
                findStaleTags(function, kdoc, function.parameters.map { it.name } + typeParameters) +
                kdoc.tags.flatMap { checkDescription(function, it, function.parameters) }
        }

        private fun needsDescription(
            function: DeclaredName,
            kdoc: KdocText,
        ): Boolean {
            val outerName = function.outerTypes.joinToString(".")
            val isSetter = function.outerTypes.lastOrNull() == "Builder" && outerName !in DESCRIBED_BUILDERS
            return isPublic(function) &&
                "override" !in function.modifiers &&
                !isSetter &&
                !(isFacade && kdoc.linksToMember())
        }

        /** The transaction of a store function, which the interface describes once for all of them. */
        private fun isStoreTransaction(
            function: DeclaredName,
            parameter: DeclaredParameter,
        ): Boolean {
            val store = types.find { it.qualifiedName == function.outerTypes.joinToString(".") } ?: return false
            return store.name.endsWith("Store") &&
                parameter.type == "StoreTransaction" &&
                "transaction" in readKdoc(store.offset).text
        }

        private fun checkParameters(
            declaration: DeclaredName,
            parameters: List<DeclaredParameter>,
            kdoc: KdocText,
        ): List<String> =
            parameters
                .filter { parameter -> !kdoc.linksTo(parameter.name) && kdoc.tags.none { it.name == parameter.name } }
                .map { createFinding(it.offset, declaration, it.name, "has neither a @param nor a link in the text") }

        private fun findStaleTags(
            declaration: DeclaredName,
            kdoc: KdocText,
            knownNames: List<String>,
        ): List<String> =
            kdoc.tags
                .filter { it.name !in knownNames }
                .map {
                    createFinding(
                        declaration.offset,
                        declaration,
                        it.name,
                        "has a @${it.kind} and is not declared",
                    )
                }

        private fun checkDescription(
            declaration: DeclaredName,
            tag: KdocTag,
            parameters: List<DeclaredParameter>,
        ): List<String> {
            val type = parameters.find { it.name == tag.name }?.type.orEmpty()
            val words = splitWords(tag.description) - fillWords
            if (words.any { it !in splitWords(tag.name) + splitWords(type) }) return emptyList()
            val finding = "is described by its name and type alone"
            return listOf(createFinding(declaration.offset, declaration, tag.name, finding))
        }

        private fun createFinding(
            offset: Int,
            declaration: DeclaredName,
            name: String,
            finding: String,
        ): String = "${source.path}:${code.getLine(offset)}: $name of ${declaration.qualifiedName} $finding"

        private fun readKdoc(offset: Int): KdocText = KdocText.readBefore(text, code.text, offset)

        /** The names between the angle brackets that begin at [offset]; none when there are no brackets. */
        private fun readTypeParameters(offset: Int): List<String> {
            if (!code.text.startsWith("<", offset)) return emptyList()
            val list = code.text.substring(offset, code.text.indexOf(">", offset))
            return identifier.findAll(list).map { it.value }.toList()
        }

        /** Whether the constructor at [offset] is the primary one of [type]: no body has begun in front of it. */
        private fun isPrimary(
            type: DeclaredName,
            offset: Int,
        ): Boolean = '{' !in code.text.substring(type.offset, offset)

        private fun readLineBefore(offset: Int): String =
            code.text.substring(code.text.lastIndexOf('\n', offset) + 1, offset)

        /** The type whose body [offset] is in, the innermost one; for a header the type itself. */
        private fun getInnermostType(offset: Int): DeclaredName? =
            types.filter { it.offset < offset && offset < findEnd(it) }.maxByOrNull { it.offset }

        /** Where the body of [type] ends, or its header when it has none. */
        private fun findEnd(type: DeclaredName): Int {
            var depth = 0
            for (index in type.offset until code.text.length) {
                val char = code.text[index]
                if (char in "({") depth++
                if (char in ")}") depth--
                if (depth < 0 || (char == '}' && depth == 0)) return index
                if (char == '\n' && depth == 0 && !headerContinuation.matchesAt(code.text, index)) return index
            }
            return code.text.length
        }

        /** Whether the declaration and the types around it say `public`, as the explicit API mode asks. */
        private fun isPublic(declaration: DeclaredName): Boolean =
            "public" in declaration.modifiers &&
                types
                    .filter { declaration.qualifiedName.startsWith(it.qualifiedName + ".") }
                    .all { "public" in it.modifiers }
    }

    /** The words of [text] in lower case, a camel-case name split and a plural without its `s`. */
    private fun splitWords(text: String): Set<String> =
        wordStart
            .findAll(text)
            .map { it.value.lowercase() }
            .map { if (it.length > 2) it.removeSuffix("s") else it }
            .toSet()
}
