package io.github.pendenzlib.testing

/**
 * The parts of the naming rules of ADR 0070, ADR 0071, ADR 0082 and ADR 0088 that the source text shows exactly. The
 * reviews judge the rest: whether a last word is true of its type, whether the words in front say of what,
 * and whether a verb is true of its function.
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
        setOf("Pendenz", "PendenzMcp", "PendenzJava", "CyclesJava", "ResourcesJava", "PausesJava")

    /** The nested types that keep one word (ADR 0082), beside `Builder` and the variants of an outer type. */
    val EXCEPTED_NESTED_TYPE_NAMES: Set<String> = setOf("TaskStatus.Kind", "SchemaFinding.Severity")

    /** The first words of a function (ADR 0070, ADR 0082); a new one is added here and to the table there. */
    val VERBS: Set<String> =
        setOf(
            "acquire",
            "add",
            "allows",
            "apply",
            "archive",
            "assign",
            "await",
            "bind",
            "block",
            "build",
            "calculate",
            "call",
            "can",
            "cancel",
            "cast",
            "check",
            "claim",
            "close",
            "complete",
            "configure",
            "connect",
            "continue",
            "count",
            "create",
            "customize",
            "cut",
            "decide",
            "decode",
            "delete",
            "deliver",
            "encode",
            "enqueue",
            "ensure",
            "escape",
            "evaluate",
            "extend",
            "filter",
            "find",
            "finish",
            "format",
            "generate",
            "get",
            "handle",
            "has",
            "hold",
            "holds",
            "insert",
            "intercept",
            "is",
            "keeps",
            "listen",
            "lock",
            "log",
            "mark",
            "matches",
            "measure",
            "migrate",
            "move",
            "notify",
            "parse",
            "pause",
            "plan",
            "poll",
            "proceed",
            "promote",
            "quote",
            "read",
            "receive",
            "record",
            "refresh",
            "register",
            "release",
            "remove",
            "replace",
            "replan",
            "report",
            "require",
            "reserve",
            "resolve",
            "restart",
            "restore",
            "resume",
            "rethrow",
            "rotate",
            "run",
            "search",
            "seed",
            "serve",
            "set",
            "sleep",
            "start",
            "stop",
            "take",
            "throw",
            "truncate",
            "try",
            "unblock",
            "unlock",
            "update",
            "validate",
            "visit",
            "wake",
            "warn",
            "watch",
            "wrap",
            "write",
        )

    /** The functions of the facade that stand for the properties of the same name of `Pendenz`. */
    val EXCEPTED_FUNCTION_NAMES: Set<String> =
        setOf("PendenzJava.cycles", "PendenzJava.resources", "PendenzJava.pauses")

    /** The first words of a conversion and of a callback, two of the five forms without a verb (ADR 0070). */
    private val WORDS_WITHOUT_VERB = setOf("to", "as", "on")

    /** The prepositions that name no function outside a companion object (ADR 0070). */
    val FUNCTION_PREPOSITIONS: Set<String> =
        setOf("of", "during", "to", "from", "after", "until", "since", "before", "at", "except")

    /** The prepositions and question words that name no property and no parameter alone (ADR 0071). */
    val VALUE_PREPOSITIONS: Set<String> =
        setOf("from", "to", "at", "until", "after", "before", "except", "all", "who", "why", "what", "where")

    /** The words that say which role a field has and not of what it is, alone (ADR 0088). */
    val ROLE_WORDS: Set<String> =
        DOING_WORDS.map { word -> word.replaceFirstChar { it.lowercase() } }.toSet() +
            setOf("options", "properties", "config", "context", "table", "schema")

    /** The fields that are configuration keys, by their type, and keep a role alone (ADR 0088). */
    val EXCEPTED_ROLE_FIELDS: Set<Pair<String, String>> =
        setOf("PendenzProperties" to "worker", "PendenzProperties" to "metrics")

    /** The words beside those in `ed` that name no value alone (ADR 0088). */
    val BARE_ADJECTIVES: Set<String> =
        setOf("first", "full", "held", "last", "latest", "left", "longest", "newest", "next", "other", "rest", "used")

    /** The words of two columns, and the function an interceptor calls (ADR 0088). */
    val EXCEPTED_PARTICIPLES: Set<String> = setOf("paused", "enabled", "proceed")

    /** Words that end in `ed` and are nouns or numbers, so that they name a value alone (ADR 0088). */
    private val NOUNS_IN_ED: Set<String> = setOf("feed", "hundred", "need", "seed", "speed")

    /** The words `Retention.byStatus` is called with (ADR 0071). */
    private val RETENTION_STATUSES = setOf("succeeded", "failed", "cancelled")

    /** The types in which `type` reads as the type of the task (ADR 0088). */
    val TYPES_OF_ONE_TASK: Set<String> =
        setOf("TaskRecord", "ClaimedTask", "NewTask", "InMemoryRow", "TaskContext", "TaskQuery")

    /** A task type, its name, or a collection of either. */
    private val taskTypeValue =
        Regex("""((Collection|List|Set|Iterable)<)?(String|TaskType(<[^<>]*>)?)>?\??""")

    private val functionHeader = Regex("""\bfun\s+(?!interface\b)""")
    private val constructorHeader =
        Regex(
            """\bclass\s+[A-Za-z_]\w*\s*(<[^{(]*?>)?\s*""" +
                """((public|internal|private|protected)\s+)?(@\w+\s+)*(constructor\s*)?\(""",
        )
    private val secondaryConstructor = Regex("""\bconstructor\s*\(""")

    private val innermostBrackets = Regex("""<[^<>()]*>|\([^<>()]*\)""")

    /** The prefix Flyway reads the version of a migration from; the words behind it describe the change. */
    private val migrationName = Regex("""V\d+__""")
    private val identifier = Regex("""[A-Za-z_][A-Za-z0-9_]*""")
    private val wordBoundary = Regex("""(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])""")

    /** One line per finding: the file, the line number, and the rule the name is against. */
    fun findViolations(sources: List<SourceFile>): List<String> =
        sources.flatMap { source ->
            val names = DeclaredNameReader.readNames(source)
            val code = KotlinCodeText(source.lines.joinToString("\n"))
            val values =
                checkFunctions(code, CodeBlocks(code.text)) + checkConstructors(code) +
                    names.flatMap { checkDeclaredParameters(it) } +
                    DeclaredNameReader.readProperties(source).mapNotNull { property ->
                        checkProperty(property)?.let { property.offset to it }
                    }
            val findings =
                names.mapNotNull { name -> checkType(name)?.let { name.line to it } } +
                    names.mapNotNull { name -> checkFirstWord(name, VERBS)?.let { name.line to it } } +
                    values.distinctBy { it.first }.map { (offset, reason) -> code.getLine(offset) to reason }
            formatFindings(source, findings) + checkFile(source, names) + checkFileClassName(source)
        }

    /**
     * The rules for an application under `examples/`: files, the first word of a function and the plural of a
     * type. Its [verbs] join those of the library, since `bill` and `escalate` are words of an application.
     */
    fun findExampleViolations(
        sources: List<SourceFile>,
        verbs: Set<String>,
    ): List<String> =
        sources.flatMap { source ->
            val names = DeclaredNameReader.readNames(source)
            val findings =
                names.mapNotNull { name -> checkPlural(name)?.let { name.line to it } } +
                    names.mapNotNull { name -> checkFirstWord(name, VERBS + verbs)?.let { name.line to it } }
            formatFindings(source, findings) + checkFile(source, names) + checkFileClassName(source)
        }

    private fun formatFindings(
        source: SourceFile,
        findings: List<Pair<Int, String>>,
    ): List<String> = findings.sortedBy { it.first }.map { (line, reason) -> "${source.path}:$line: $reason" }

    /** The last word of a type, a word in front of it when it is nested, and `Utils` only on an object. */
    private fun checkType(type: DeclaredName): String? {
        val words = type.name.split(wordBoundary)
        val lastWord = words.last()
        return when {
            !type.isType -> {
                null
            }

            lastWord == "Utils" -> {
                "the type ${type.name} ends in Utils but is no object".takeIf { type.kind != DeclarationKind.OBJECT }
            }

            type.isTopLevel && type.name in EXCEPTED_TYPE_NAMES -> {
                null
            }

            !type.isTopLevel && isExceptedNestedType(type) -> {
                null
            }

            lastWord !in DOING_WORDS && lastWord !in HOLDING_WORDS -> {
                "the type ${type.name} ends in $lastWord, which is in neither list of ADR 0070"
            }

            !type.isTopLevel && words.size == 1 -> {
                "the nested type ${type.qualifiedName} has no word in front of ${type.name}"
            }

            else -> {
                null
            }
        }
    }

    private fun isExceptedNestedType(type: DeclaredName): Boolean =
        type.name == "Builder" || type.qualifiedName in EXCEPTED_NESTED_TYPE_NAMES || isVariantOfOuterType(type)

    /** Whether the type extends or implements the type it stands in, as `Retention.Keep` does. */
    private fun isVariantOfOuterType(type: DeclaredName): Boolean =
        type.supertypes
            .replace("->", "")
            .let { removeBrackets(it) }
            .split(",")
            .map { it.substringBefore(" by ").trim(':', ' ', '\n') }
            .any { it.substringAfterLast(".") == type.outerTypes.last() }

    /** Leaves out type arguments and constructor arguments, which name other types than the supertypes. */
    private fun removeBrackets(supertypes: String): String {
        val shorter = supertypes.replace(innermostBrackets, "")
        return if (shorter == supertypes) supertypes else removeBrackets(shorter)
    }

    private fun checkPlural(type: DeclaredName): String? {
        val lastWord = type.name.split(wordBoundary).last()
        val isPlural = lastWord.endsWith("s") && listOf("ss", "us", "is").none { lastWord.endsWith(it) }
        val isListed = lastWord == "Utils" || lastWord in DOING_WORDS || lastWord in HOLDING_WORDS
        val isMigration = migrationName.matchesAt(type.name, 0)
        return "the type ${type.name} is a plural".takeIf { type.isType && isPlural && !isListed && !isMigration }
    }

    /** The first word of a function outside the forms that have no verb, and no two behaviours joined by `Or`. */
    private fun checkFirstWord(
        function: DeclaredName,
        verbs: Set<String>,
    ): String? {
        val words = function.name.split(wordBoundary)
        return when {
            function.isType || "override" in function.modifiers -> null

            "Or" in words && words.takeLast(
                2,
            ) != listOf("Or", "Null") -> "the function ${function.name} joins two by Or"

            hasNoVerbByForm(function, words.first()) || words.first() in verbs -> null

            else -> "the function ${function.name} begins with ${words.first()}, which is not in NameRules.VERBS"
        }
    }

    private fun hasNoVerbByForm(
        function: DeclaredName,
        firstWord: String,
    ): Boolean =
        // A private one creates the type for no caller
        (function.isInCompanion && "private" !in function.modifiers) ||
            "Builder" in function.outerTypes ||
            "@Bean" in function.modifiers ||
            firstWord in WORDS_WITHOUT_VERB ||
            function.name == "invoke" ||
            // Reported by the rule for prepositions
            function.name in FUNCTION_PREPOSITIONS ||
            (function.name == "main" && function.isTopLevel) ||
            function.qualifiedName in EXCEPTED_FUNCTION_NAMES

    /** `@file:JvmName` names a class of functions for Java, which follows the rule for a group of functions. */
    private fun checkFileClassName(source: SourceFile): List<String> =
        DeclaredNameReader
            .readFileClassName(source)
            ?.takeIf { (_, name) -> !name.endsWith("Utils") }
            ?.let { (line, name) -> listOf("${source.path}:$line: the class $name of a file does not end in Utils") }
            .orEmpty()

    /** A file has the name of one of its types; the file of a `main` may end in `Main` instead. */
    private fun checkFile(
        source: SourceFile,
        names: List<DeclaredName>,
    ): List<String> {
        val fileName = source.path.substringAfterLast("/").removeSuffix(".kt")
        val types = names.filter { it.isType && it.isTopLevel }
        val hasMain = names.any { it.name == "main" && it.isTopLevel && !it.isType }
        return when {
            types.any { it.name == fileName } || (hasMain && fileName.endsWith("Main")) -> emptyList()
            hasMain -> listOf("${source.path}: the file of a main function neither ends in Main nor has a type's name")
            types.isEmpty() -> listOf("${source.path}: the file holds no type")
            else -> listOf("${source.path}: the file has the name of none of its types")
        }
    }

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

    private fun checkConstructors(code: KotlinCodeText): List<Pair<Int, String>> =
        (constructorHeader.findAll(code.text) + secondaryConstructor.findAll(code.text))
            .flatMap { checkParameters(code.text, it.range.last + 1) }
            .toList()

    /** The rules of ADR 0071 and ADR 0088 for what stands outside a list of parameters. */
    private fun checkProperty(property: DeclaredProperty): String? {
        val kind = if (property.isLocal) "local value" else "property"
        val fieldReason =
            if (property.isLocal) {
                null
            } else {
                checkValueName(kind, property.name)
                    ?: checkRoleAlone(kind, property.name, property.outerTypes)
                    ?: checkTypeName(kind, property.name, property.type, property.outerTypes)
            }
        return fieldReason ?: checkParticiple(kind, property.name, property.outerTypes)
    }

    /** The rules of ADR 0088 for the parameters of a primary constructor or of a function. */
    private fun checkDeclaredParameters(declaration: DeclaredName): List<Pair<Int, String>> {
        val types = if (declaration.isType) declaration.outerTypes + declaration.name else declaration.outerTypes
        val kind = "parameter"
        // Named by the standard library
        if (declaration.name == "equals") return emptyList()
        return declaration.parameters.mapNotNull { parameter ->
            val isSetterValue = !declaration.isType && "Builder" in types
            // The type of a function's parameter stands in the same signature
            val isNamedByOwnType = !declaration.isType && "TaskType" in parameter.type
            val reason =
                checkRoleAlone(kind, parameter.name, types).takeIf { declaration.isType }
                    ?: checkTypeName(kind, parameter.name, parameter.type, types)
                        .takeIf { !isSetterValue && !isNamedByOwnType }
                    ?: checkParticiple(kind, parameter.name, types)
            reason?.let { parameter.offset to it }
        }
    }

    /** A field says of what it is, not only which role it has (ADR 0088). */
    private fun checkRoleAlone(
        kind: String,
        name: String,
        outerTypes: List<String>,
    ): String? =
        "the $kind $name is named by its role alone"
            .takeIf { name in ROLE_WORDS && (outerTypes.lastOrNull() to name) !in EXCEPTED_ROLE_FIELDS }

    /** A participle or an adjective alone leaves open what kind of value it is (ADR 0088). */
    private fun checkParticiple(
        kind: String,
        name: String,
        outerTypes: List<String>,
    ): String? {
        val isBare = name in BARE_ADJECTIVES || (name.endsWith("ed") && name.none { it.isUpperCase() })
        val isExcepted =
            name in EXCEPTED_PARTICIPLES ||
                name in NOUNS_IN_ED ||
                ("Retention" in outerTypes && name in RETENTION_STATUSES)
        return "the $kind $name is a participle or an adjective alone".takeIf { isBare && !isExcepted }
    }

    /** The name of a task type is `taskType`, outside the types that are one task (ADR 0088). */
    private fun checkTypeName(
        kind: String,
        name: String,
        type: String,
        outerTypes: List<String>,
    ): String? {
        val isExcepted = outerTypes.any { it in TYPES_OF_ONE_TASK || it.endsWith("ColumnMapping") }
        return "the $kind $name holds a task type and is not named task${name.replaceFirstChar { it.uppercase() }}"
            .takeIf { name in setOf("type", "types") && taskTypeValue.matches(type) && !isExcepted }
    }

    private fun checkParameters(
        text: String,
        parametersStart: Int,
    ): List<Pair<Int, String>> =
        ParameterListReader.readParameters(text, parametersStart).mapNotNull { parameter ->
            checkValueName("parameter", parameter.name)?.let { parameter.offset to it }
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
                val open = DeclaredNameReader.findParameterList(text, start) ?: return null
                val header = text.substring(start, open)
                val name = identifier.findAll(header).lastOrNull() ?: return null
                return FunctionDeclaration(name.value, start + name.range.first, open + 1)
            }
        }
    }

    /** The blocks in braces of a file, each as the body of a type, of a companion object, or of code. */
    private class CodeBlocks(
        text: String,
    ) {
        private val blocks: List<Block> = readBlocks(text)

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
