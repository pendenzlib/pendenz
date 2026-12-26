package io.github.pendenzlib.testing

/**
 * The parts of the naming rules of ADR 0070 and ADR 0071 that the source text shows exactly. The reviews
 * judge the rest: whether a last word is true of its type, and whether the words in front say of what.
 */
object NameRules {
    /** The last words of a type that does something (ADR 0070). */
    val DOING_WORDS: Set<String> =
        setOf(
            "Policy",
            "Strategy",
            "Rule",
            "Provider",
            "Source",
            "Factory",
            "Generator",
            "Handler",
            "Listener",
            "Interceptor",
            "Validator",
            "Gate",
            "Filter",
            "Job",
            "Codec",
            "Mapper",
            "Formatter",
            "Migrator",
            "Quoter",
            "Binder",
            "Store",
            "Dialect",
            "Registry",
            "Buffer",
            "Planner",
            "Starter",
            "Writer",
            "Reader",
            "Runner",
            "Recorder",
            "Promoter",
            "Seeder",
            "Inserter",
            "Extender",
            "Registrar",
            "Pass",
            "Check",
            "Detector",
            "Guard",
            "Limiter",
            "Tracker",
            "Monitor",
            "Service",
            "Chain",
            "Handle",
            "Lifecycle",
            "Worker",
            "Configuration",
            "Customizer",
            "Analyzer",
            "Metrics",
            "Indicator",
        )

    /** The last words of a type that holds something (ADR 0070). */
    val HOLDING_WORDS: Set<String> =
        setOf(
            "Task",
            "Cycle",
            "Lock",
            "Run",
            "Attempt",
            "Occurrence",
            "Recurrence",
            "Schedule",
            "Backlog",
            "Retention",
            "Transaction",
            "Resource",
            "Block",
            "Limit",
            "Rate",
            "Move",
            "Plan",
            "Group",
            "End",
            "Operation",
            "Action",
            "Type",
            "Status",
            "State",
            "Exclusion",
            "Width",
            "Options",
            "Request",
            "Query",
            "Cursor",
            "Setting",
            "Input",
            "Registration",
            "Definition",
            "Assignment",
            "Config",
            "Properties",
            "Record",
            "Event",
            "Result",
            "Outcome",
            "Verdict",
            "Finding",
            "Reply",
            "Error",
            "Exception",
            "Table",
            "Column",
            "Row",
            "Mapping",
            "Schema",
            "Sql",
            "Context",
            "Pair",
            "Bean",
        )

    /** The entry points of the library and its facade, excepted from the last word (ADR 0070). */
    val EXCEPTED_TYPE_NAMES: Set<String> =
        setOf("Pendenz", "PendenzMcp", "PendenzJava", "CyclesJava", "ResourcesJava")

    /** The prepositions that name no function outside a companion object (ADR 0070). */
    val FUNCTION_PREPOSITIONS: Set<String> =
        setOf("of", "during", "to", "from", "after", "until", "since", "before", "at", "except")

    /** The prepositions and question words that name no property and no parameter alone (ADR 0071). */
    val VALUE_PREPOSITIONS: Set<String> =
        setOf("from", "to", "at", "until", "after", "before", "except", "all", "who", "why", "what", "where")

    private val typeHeader =
        Regex("""\b(class|interface|object|typealias)\s+(?!:)([A-Za-z_][A-Za-z0-9_]*)""")
    private val functionHeader = Regex("""\bfun\s+(?!interface\b)""")
    private val propertyHeader = Regex("""\b(val|var)\s+(?!\()""")
    private val constructorHeader =
        Regex(
            """\bclass\s+[A-Za-z_]\w*\s*(<[^{(]*?>)?\s*""" +
                """((public|internal|private|protected)\s+)?(@\w+\s+)*(constructor\s*)?\(""",
        )
    private val secondaryConstructor = Regex("""\bconstructor\s*\(""")
    private val identifier = Regex("""[A-Za-z_][A-Za-z0-9_]*""")
    private val wordBoundary = Regex("""(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])""")

    /** One line per finding: the file, the line number, and the rule the name is against. */
    fun findViolations(sources: List<SourceFile>): List<String> = sources.flatMap { findViolations(it) }

    private fun findViolations(source: SourceFile): List<String> {
        val code = KotlinCodeText(source.lines.joinToString("\n"))
        val blocks = CodeBlocks(code.text)
        val findings = checkTypes(code, blocks) + checkFunctions(code, blocks) + checkValues(code, blocks)
        return findings
            .sortedBy { it.first }
            .distinctBy { it.first }
            .map { (offset, reason) -> "${source.path}:${code.getLine(offset)}: $reason" }
    }

    /** The last word of a top-level type, and `Utils` only on an object. */
    private fun checkTypes(
        code: KotlinCodeText,
        blocks: CodeBlocks,
    ): List<Pair<Int, String>> =
        typeHeader
            .findAll(code.text)
            .mapNotNull { match ->
                val kind = match.groupValues[1]
                val name = match.groupValues[2]
                val offset = match.groups[2]?.range?.first ?: match.range.first
                val lastWord = name.split(wordBoundary).last()
                when {
                    lastWord == "Utils" && kind != "object" -> offset to "the type $name ends in Utils but is no object"
                    !blocks.isTopLevel(offset) || lastWord == "Utils" || name in EXCEPTED_TYPE_NAMES -> null
                    lastWord in DOING_WORDS || lastWord in HOLDING_WORDS -> null
                    else -> offset to "the type $name ends in $lastWord, which is in neither list of ADR 0070"
                }
            }.toList()

    private fun checkFunctions(
        code: KotlinCodeText,
        blocks: CodeBlocks,
    ): List<Pair<Int, String>> =
        functionHeader
            .findAll(code.text)
            .flatMap { match ->
                val declaration =
                    FunctionDeclaration.read(code.text, match.range.last + 1) ?: return@flatMap emptyList()
                val name = declaration.name
                val ownName =
                    if (name in FUNCTION_PREPOSITIONS && !blocks.isInCompanion(declaration.nameOffset)) {
                        listOf(declaration.nameOffset to "the function $name is named by a preposition alone")
                    } else {
                        emptyList()
                    }
                ownName + checkParameters(code.text, declaration.parametersStart)
            }.toList()

    private fun checkValues(
        code: KotlinCodeText,
        blocks: CodeBlocks,
    ): List<Pair<Int, String>> {
        val properties =
            propertyHeader
                .findAll(code.text)
                .filter { !blocks.isInCode(it.range.first) }
                .mapNotNull { readPropertyName(code.text, it.range.last + 1) }
                .mapNotNull { (offset, name) -> checkValueName("property", name)?.let { offset to it } }
        val constructors =
            (constructorHeader.findAll(code.text) + secondaryConstructor.findAll(code.text))
                .flatMap { checkParameters(code.text, it.range.last + 1) }
        return (properties + constructors).toList()
    }

    private fun checkParameters(
        text: String,
        parametersStart: Int,
    ): List<Pair<Int, String>> =
        ParameterList.read(text, parametersStart).mapNotNull { (offset, name) ->
            checkValueName("parameter", name)?.let { offset to it }
        }

    private fun checkValueName(
        kind: String,
        name: String,
    ): String? =
        when {
            name in VALUE_PREPOSITIONS -> "the $kind $name is named by a preposition or a question word alone"
            name.length <= 2 && name != "id" -> "the $kind $name has fewer than three letters"
            else -> null
        }

    /** The name of the property declared from [start], after `val` or `var`, and where it stands. */
    private fun readPropertyName(
        text: String,
        start: Int,
    ): Pair<Int, String>? {
        val end = text.indexOfAny(charArrayOf(':', '=', '\n', '{'), start).takeIf { it >= 0 } ?: text.length
        val header = text.substring(start, end).substringBefore(" by ")
        val withoutTypeParameters = if (header.trimStart().startsWith("<")) header.substringAfter(">") else header
        val name = identifier.findAll(withoutTypeParameters).lastOrNull() ?: return null
        val offset = start + (header.length - withoutTypeParameters.length) + name.range.first
        return offset to name.value
    }

    /** The name of a function declared from [start], after `fun`, and where its parameter list begins. */
    private class FunctionDeclaration(
        val name: String,
        val nameOffset: Int,
        val parametersStart: Int,
    ) {
        companion object {
            fun read(
                text: String,
                start: Int,
            ): FunctionDeclaration? {
                var index = start
                if (text.startsWith("<", index)) index = ParameterList.findClose(text, index, '<', '>') + 1
                val open = text.indexOf('(', index).takeIf { it >= 0 } ?: return null
                val header = text.substring(index, open)
                if (header.isBlank() || header.contains('{') || header.contains('=')) return null
                val name = identifier.findAll(header).lastOrNull() ?: return null
                return FunctionDeclaration(name.value, index + name.range.first, open + 1)
            }
        }
    }

    /** The names of the parameters in a list that begins after its `(`, each with where it stands. */
    private object ParameterList {
        private val modifiers =
            setOf(
                "val",
                "var",
                "vararg",
                "noinline",
                "crossinline",
                "private",
                "public",
                "internal",
                "protected",
                "override",
                "open",
            )

        fun read(
            text: String,
            start: Int,
        ): List<Pair<Int, String>> {
            val end = findClose(text, start - 1, '(', ')')
            val parameters = mutableListOf<Pair<Int, String>>()
            var partStart = start
            var depth = 0
            for (index in start..end) {
                val char = text[index]
                if (char in "([{" || (char == '<' && text.getOrNull(index - 1) != '-')) depth++
                if (char in ")]}" || (char == '>' && text.getOrNull(index - 1) != '-')) depth--
                if ((char == ',' && depth == 0) || index == end) {
                    readName(text, partStart, index)?.let { parameters += it }
                    partStart = index + 1
                }
            }
            return parameters
        }

        private fun readName(
            text: String,
            start: Int,
            end: Int,
        ): Pair<Int, String>? {
            val colon = text.indexOf(':', start).takeIf { it in start until end } ?: return null
            val words = identifier.findAll(text.substring(start, colon)).toList()
            val name = words.lastOrNull { it.value !in modifiers && !text.startsWith("@", start + it.range.first - 1) }
            return name?.let { start + it.range.first to it.value }
        }

        /** Where the bracket that closes the one at [open] stands. */
        fun findClose(
            text: String,
            open: Int,
            opening: Char,
            closing: Char,
        ): Int {
            var depth = 0
            for (index in open until text.length) {
                if (text[index] == opening) depth++
                if (text[index] == closing && !(closing == '>' && text.getOrNull(index - 1) == '-')) depth--
                if (depth == 0) return index
            }
            return text.length - 1
        }
    }

    /** The blocks in braces of a file, each as the body of a type, of a companion object, or of code. */
    private class CodeBlocks(
        text: String,
    ) {
        private val blocks: List<Block> = readBlocks(text)

        fun isTopLevel(offset: Int): Boolean = blocks.none { offset in it.range }

        fun isInCode(offset: Int): Boolean = blocks.any { offset in it.range && it.kind == Kind.CODE }

        fun isInCompanion(offset: Int): Boolean = blocks.any { offset in it.range && it.kind == Kind.COMPANION }

        private enum class Kind { TYPE, COMPANION, CODE }

        private class Block(
            val range: IntRange,
            val kind: Kind,
        )

        private companion object {
            val keyword =
                Regex("""\b(companion\s+object|class|interface|object|fun|init|val|var|constructor|get|set)\b""")
            val parentheses = Regex("""\([^()]*\)""")

            fun readBlocks(text: String): List<Block> {
                val open = ArrayDeque<Pair<Int, Kind>>()
                val blocks = mutableListOf<Block>()
                var headerStart = 0
                text.forEachIndexed { index, char ->
                    when (char) {
                        '{' -> {
                            open.addLast(index to readKind(text.substring(headerStart, index)))
                            headerStart = index + 1
                        }

                        '}' -> {
                            open.removeLastOrNull()?.let { (start, kind) -> blocks += Block(start..index, kind) }
                            headerStart = index + 1
                        }

                        ';' -> {
                            headerStart = index + 1
                        }
                    }
                }
                return blocks
            }

            /** The kind of a block by the last keyword of its header, with what stands in parentheses left out. */
            fun readKind(header: String): Kind {
                val withoutParentheses = header.replace(parentheses, "").replace(parentheses, "")
                val last = keyword.findAll(withoutParentheses).lastOrNull()?.value ?: return Kind.CODE
                return when {
                    last.startsWith("companion") -> Kind.COMPANION
                    last in setOf("class", "interface", "object") -> Kind.TYPE
                    else -> Kind.CODE
                }
            }
        }
    }
}
