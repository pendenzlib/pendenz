package io.github.pendenzlib.testing

/** Reads the parameters of a list in parentheses out of a [KotlinCodeText]. */
object ParameterListReader {
    private val modifierWords =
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
    private val identifier = Regex("""[A-Za-z_]\w*""")
    private val whitespace = Regex("""\s+""")

    /** The parameters of the list in [text] whose `(` stands in front of [start]. */
    fun readParameters(
        text: String,
        start: Int,
    ): List<DeclaredParameter> {
        val end = findClose(text, start - 1)
        val parameters = mutableListOf<DeclaredParameter>()
        var partStart = start
        var depth = 0
        for (index in start..end) {
            if (isOpening(text, index)) depth++
            if (isClosing(text, index)) depth--
            if ((text[index] == ',' && depth == 0) || index == end) {
                readParameter(text, partStart, index)?.let { parameters += it }
                partStart = index + 1
            }
        }
        return parameters
    }

    private fun readParameter(
        text: String,
        start: Int,
        end: Int,
    ): DeclaredParameter? {
        val colon = text.indexOf(':', start).takeIf { it in start until end } ?: return null
        val words = identifier.findAll(text.substring(start, colon)).toList()
        val name =
            words.lastOrNull { it.value !in modifierWords && !text.startsWith("@", start + it.range.first - 1) }
        return name?.let {
            DeclaredParameter(
                name = it.value,
                type = readType(text, colon + 1, end),
                offset = start + it.range.first,
                modifiers = words.map { word -> word.value }.filter { word -> word in modifierWords }.toSet(),
            )
        }
    }

    /**
     * The type that begins at [start], on one line. It ends before a default or an initializer, a brace, or
     * the end of its line where no bracket is open; at [end] at the latest.
     */
    fun readType(
        text: String,
        start: Int,
        end: Int,
    ): String {
        var depth = 0
        var index = start
        while (index < end) {
            if (depth == 0 && (text[index] in "={" || (text[index] == '\n' && index > start))) break
            if (isOpening(text, index)) depth++
            if (isClosing(text, index)) depth--
            if (depth < 0) break
            index++
        }
        return text
            .substring(start, index)
            .replace(whitespace, " ")
            .replace("( ", "(")
            .replace(", )", ")")
            .trim()
            .removeSuffix(" get()")
            .substringBefore(" by ")
    }

    private fun isOpening(
        text: String,
        index: Int,
    ): Boolean = text[index] in "([{" || (text[index] == '<' && text.getOrNull(index - 1) != '-')

    private fun isClosing(
        text: String,
        index: Int,
    ): Boolean = text[index] in ")]}" || (text[index] == '>' && text.getOrNull(index - 1) != '-')

    /** Where the parenthesis that closes the one at [open] stands. */
    private fun findClose(
        text: String,
        open: Int,
    ): Int {
        var depth = 0
        for (index in open until text.length) {
            if (text[index] == '(') depth++
            if (text[index] == ')') depth--
            if (depth == 0) return index
        }
        return text.length - 1
    }
}
