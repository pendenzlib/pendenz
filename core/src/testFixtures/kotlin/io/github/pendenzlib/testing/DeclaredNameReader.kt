package io.github.pendenzlib.testing

/**
 * Reads the types, functions and properties of a source file with the types around them. A type
 * or function in the body of a function, of a property or of an anonymous object is local and left out.
 */
object DeclaredNameReader {
    private val typeHeader =
        Regex("""(?<!:)\b(companion\s+object|class|interface|object|typealias)\b[ \t]*([A-Za-z_]\w*)?""")
    private val functionHeader = Regex("""\bfun\s+(?!interface\b)""")
    private val propertyHeader = Regex("""\b(val|var)\s+(?!\()""")
    private val fileClassName = Regex("""@file:JvmName\("(\w+)"\)""")
    private val identifier = Regex("""[A-Za-z_]\w*""")
    private val constructorStart =
        Regex("""\s*((public|internal|private|protected)\s+|@\w+(\s*\([^()]*\))?\s+)*(constructor\s*)?\(""")
    private val modifierWord =
        Regex(
            """@[\w.:]+(\s*\(([^()]|\([^()]*\))*\))?|\b(public|internal|private|protected|""" +
                """override|suspend|inline|open|""" +
                """abstract|final|operator|infix|tailrec|external|data|sealed|enum|annotation|value|inner|fun|""" +
                """const|lateinit)\b""",
        )
    private val modifiersAtEnd = Regex("""((${modifierWord.pattern})\s+)+$""")

    /** The longest run of modifiers and annotations in front of a `fun` that is read. */
    private const val MODIFIERS_LENGTH = 400

    fun readNames(source: SourceFile): List<DeclaredName> {
        val code = KotlinCodeText(source.lines.joinToString("\n"))
        val types = readTypes(code.text)
        return (createTypeNames(code, types) + createFunctionNames(code, types)).sortedBy { it.line }
    }

    /** The properties and local values declared with `val` or `var`, without parameters and destructured ones. */
    fun readProperties(source: SourceFile): List<DeclaredProperty> {
        val text = KotlinCodeText(source.lines.joinToString("\n")).text
        val types = readTypes(text)
        val parameterOffsets = types.flatMap { it.parameters }.map { it.offset }.toSet()
        return propertyHeader
            .findAll(text)
            .mapNotNull { match ->
                val (offset, name) = readPropertyName(text, match.range.last + 1) ?: return@mapNotNull null
                val typeStart = offset + name.length
                val hasType = text.startsWith(":", typeStart)
                DeclaredProperty(
                    name = name,
                    type = if (hasType) ParameterListReader.readType(text, typeStart + 1, text.length) else "",
                    outerTypes = getOuterTypes(types, offset).filter { !it.isCompanion }.mapNotNull { it.name },
                    offset = offset,
                    modifiers = readModifiers(text, match.range.first),
                    isLocal = isLocal(text, types, offset),
                )
            }.filter { it.offset !in parameterOffsets }
            .toList()
    }

    /** The name of the property declared from [start], after `val` or `var`, and where it stands. */
    private fun readPropertyName(
        text: String,
        start: Int,
    ): Pair<Int, String>? {
        val end = text.indexOfAny(charArrayOf(':', '=', '\n', '{'), start).takeIf { it >= 0 } ?: text.length
        val header = text.substring(start, end).substringBefore(" by ").substringBefore(" get()")
        val withoutTypeParameters = if (header.trimStart().startsWith("<")) header.substringAfter(">") else header
        val name = identifier.findAll(withoutTypeParameters).lastOrNull() ?: return null
        return start + (header.length - withoutTypeParameters.length) + name.range.first to name.value
    }

    /** The name `@file:JvmName` gives the class of the top-level functions, with its line; null without one. */
    fun readFileClassName(source: SourceFile): Pair<Int, String>? =
        source.lines.withIndex().firstNotNullOfOrNull { (index, line) ->
            fileClassName.matchAt(line, 0)?.let { index + 1 to it.groupValues[1] }
        }

    /** A type as it stands in the text; [body] is empty when it has none. */
    private class TypeDeclaration(
        val keyword: String,
        val name: String?,
        val nameOffset: Int,
        val supertypes: String,
        val body: IntRange,
        val modifiers: Set<String>,
        val parameters: List<DeclaredParameter>,
        val isConstructorOpen: Boolean,
    ) {
        val isCompanion: Boolean = keyword.startsWith("companion")
    }

    private fun readTypes(text: String): List<TypeDeclaration> =
        typeHeader
            .findAll(text)
            .filter { it.groupValues[2].isNotEmpty() || it.groupValues[1].startsWith("companion") }
            .map { match ->
                val afterConstructor = findHeaderEnd(text, match.range.last + 1)
                val end = findSupertypesEnd(text, afterConstructor)
                val body = if (text.getOrNull(end) == '{') end..findClose(text, end) else IntRange.EMPTY
                val constructor = findPrimaryConstructor(text, match.range.last + 1)
                TypeDeclaration(
                    keyword = match.groupValues[1],
                    name = match.groupValues[2].ifEmpty { null },
                    nameOffset = match.groups[2]?.range?.first ?: match.range.first,
                    supertypes = text.substring(afterConstructor, end),
                    body = body,
                    modifiers = readModifiers(text, match.range.first),
                    parameters =
                        constructor
                            ?.let { ParameterListReader.readParameters(text, it.range.last + 1) }
                            .orEmpty(),
                    isConstructorOpen =
                        constructor != null &&
                            listOf("internal", "private", "protected").none { it in constructor.value },
                )
            }.toList()
            .let { types -> types.filter { !isLocal(text, types, it.nameOffset) } }

    private fun createTypeNames(
        code: KotlinCodeText,
        types: List<TypeDeclaration>,
    ): List<DeclaredName> =
        types.filter { it.name != null && !it.isCompanion }.map { type ->
            DeclaredName(
                name = checkNotNull(type.name),
                outerTypes = getOuterTypes(types, type.nameOffset).mapNotNull { it.name },
                line = code.getLine(type.nameOffset),
                offset = type.nameOffset,
                kind = if (type.keyword == "object") DeclarationKind.OBJECT else DeclarationKind.OTHER_TYPE,
                supertypes = type.supertypes,
                modifiers = type.modifiers,
                isInCompanion = false,
                parameters = type.parameters,
                isConstructorOpen = type.isConstructorOpen,
            )
        }

    private fun createFunctionNames(
        code: KotlinCodeText,
        types: List<TypeDeclaration>,
    ): List<DeclaredName> =
        functionHeader
            .findAll(code.text)
            .filter { !isLocal(code.text, types, it.range.first) }
            .mapNotNull { match ->
                val (offset, name) = readFunctionName(code.text, match.range.last + 1) ?: return@mapNotNull null
                val outer = getOuterTypes(types, offset)
                DeclaredName(
                    name = name,
                    outerTypes = outer.filter { !it.isCompanion }.mapNotNull { it.name },
                    line = code.getLine(offset),
                    offset = offset,
                    kind = DeclarationKind.FUNCTION,
                    supertypes = "",
                    modifiers = readModifiers(code.text, match.range.first),
                    isInCompanion = outer.lastOrNull()?.isCompanion == true,
                    parameters = readFunctionParameters(code.text, match.range.last + 1),
                    isConstructorOpen = false,
                )
            }.toList()

    /** The name in front of the parameter list, behind type parameters and a receiver; null for a function type. */
    private fun readFunctionName(
        text: String,
        start: Int,
    ): Pair<Int, String>? {
        val open = findParameterList(text, start) ?: return null
        val name = identifier.findAll(text.substring(start, open)).last()
        return start + name.range.first to name.value
    }

    /**
     * The `(` of the parameter list of the function declared from [start], after `fun`: the first one behind a
     * name. Brackets in front of it belong to type parameters or to a receiver, as in `(() -> Unit).runTwice()`.
     */
    fun findParameterList(
        text: String,
        start: Int,
    ): Int? {
        var index = start
        while (index < text.length) {
            val char = text[index]
            when {
                char == '(' && index > start && (text[index - 1].isLetterOrDigit() || text[index - 1] in "_`") -> {
                    return index
                }

                char == '(' || char == '<' -> {
                    index = findClose(text, index)
                }

                char in "{}=" -> {
                    return null
                }
            }
            index++
        }
        return null
    }

    private fun readModifiers(
        text: String,
        functionOffset: Int,
    ): Set<String> {
        val before = text.substring(maxOf(0, functionOffset - MODIFIERS_LENGTH), functionOffset)
        val modifiers = modifiersAtEnd.find(before)?.value.orEmpty()
        return modifierWord.findAll(modifiers).map { it.value.substringBefore("(").trim() }.toSet()
    }

    private fun getOuterTypes(
        types: List<TypeDeclaration>,
        offset: Int,
    ): List<TypeDeclaration> = types.filter { offset in it.body }.sortedBy { it.body.first }

    /** Whether a brace is open between the body of the innermost type around [offset] and [offset]. */
    private fun isLocal(
        text: String,
        types: List<TypeDeclaration>,
        offset: Int,
    ): Boolean {
        val start = types.filter { offset in it.body }.maxOfOrNull { it.body.first + 1 } ?: 0
        var depth = 0
        for (index in start until offset) {
            if (text[index] == '{') depth++
            if (text[index] == '}') depth--
        }
        return depth != 0
    }

    /** The header of the primary constructor behind [start], up to its `(`; null without one. */
    private fun findPrimaryConstructor(
        text: String,
        start: Int,
    ): MatchResult? {
        val index = if (text.startsWith("<", start)) findClose(text, start) + 1 else start
        return constructorStart.matchAt(text, index)
    }

    private fun readFunctionParameters(
        text: String,
        start: Int,
    ): List<DeclaredParameter> =
        findParameterList(text, start)?.let { ParameterListReader.readParameters(text, it + 1) }.orEmpty()

    /** Where the header of a type ends behind its type parameters and its constructor. */
    private fun findHeaderEnd(
        text: String,
        start: Int,
    ): Int {
        val index = if (text.startsWith("<", start)) findClose(text, start) + 1 else start
        val constructor = constructorStart.matchAt(text, index) ?: return index
        return findClose(text, constructor.range.last) + 1
    }

    /** The `{` that opens the body, or what ends a type without one: its line, a `}` or a `;`. */
    private fun findSupertypesEnd(
        text: String,
        start: Int,
    ): Int {
        var index = start
        var last = ' '
        while (index < text.length && text[index] !in "{};") {
            val char = text[index]
            if (char == '\n' && last !in ",:" && !isContinued(text, index)) return index
            if (char == '(' || char == '<') index = findClose(text, index)
            if (!char.isWhitespace()) last = char
            index++
        }
        return index
    }

    /** Whether the line behind [lineEnd] goes on with the supertypes or the body of the type in front of it. */
    private fun isContinued(
        text: String,
        lineEnd: Int,
    ): Boolean {
        val next = text.substring(lineEnd).trimStart()
        return next.startsWith(":") || next.startsWith("where ") || next.startsWith("{")
    }

    /** Where the bracket that closes the one at [open] stands; the `>` of an arrow closes nothing. */
    private fun findClose(
        text: String,
        open: Int,
    ): Int {
        val opening = text[open]
        val closing = mapOf('(' to ')', '{' to '}', '<' to '>').getValue(opening)
        var depth = 0
        for (index in open until text.length) {
            if (text[index] == opening) depth++
            if (text[index] == closing && !(closing == '>' && text[index - 1] == '-')) depth--
            if (depth == 0) return index
        }
        return text.length - 1
    }
}
