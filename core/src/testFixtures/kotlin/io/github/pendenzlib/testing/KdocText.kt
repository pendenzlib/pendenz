package io.github.pendenzlib.testing

/** The KDoc in front of one declaration, without its asterisks; empty for a declaration that has none. */
class KdocText(
    /** The text without the comment signs, tags included. */
    val text: String,
) {
    /** The tags `@param` and `@property` in their order. One inside a code block is part of the example and no tag. */
    val tags: List<KdocTag> = readTags(text.replace(codeBlock, ""))

    /** Whether the text links to [name], as `[name]` or as `[label][name]`. */
    fun linksTo(name: String): Boolean = "[$name]" in text

    /** Whether the text links to a function or a property of a type: `[Pendenz.readTasks]`. */
    fun linksToMember(): Boolean = memberLink.containsMatchIn(text)

    private fun readTags(prose: String): List<KdocTag> =
        tagStart
            .findAll(prose)
            .map { match ->
                val end = anyTag.find(prose, match.range.last + 1)?.range?.first ?: prose.length
                KdocTag(match.groupValues[1], match.groupValues[2], prose.substring(match.range.last + 1, end).trim())
            }.toList()

    companion object {
        private val codeBlock = Regex("""(?ms)^```.*?^```""")
        private val tagStart = Regex("""(?m)^@(param|property)\s+(\w+)""")
        private val anyTag = Regex("""(?m)^@\w+""")
        private val memberLink = Regex("""\[[A-Z][\w.]*\.[a-z]\w*]""")
        private val declarationWord = Regex("""\b(fun|class|interface|object|typealias|val|var|constructor|init)\b""")
        private val brackets = Regex("""\([^()<>]*\)|<[^()<>]*>""")

        /**
         * The KDoc of the declaration whose name, or whose word `constructor`, stands at [offset] of [source].
         * [code] is the same source without its comments; between the KDoc and the name it has annotations,
         * modifiers and one declaring word only.
         */
        fun readBefore(
            source: String,
            code: String,
            offset: Int,
        ): KdocText {
            val end = source.lastIndexOf("*/", offset)
            val start = if (end < 0) -1 else source.lastIndexOf("/**", end)
            if (start < 0 || code.substring(start, end).isNotBlank()) return KdocText("")
            val between = removeBrackets(code.substring(end + 2, offset))
            val isOwn =
                between.none { it in "{};," || it == '=' } && declarationWord.findAll(between).count() <= 1
            return KdocText(if (isOwn) stripCommentSigns(source.substring(start, end)) else "")
        }

        private fun removeBrackets(code: String): String {
            var text = code
            while (brackets.containsMatchIn(text)) text = text.replace(brackets, "")
            return text
        }

        private fun stripCommentSigns(comment: String): String =
            comment.removePrefix("/**").lines().joinToString("\n") { it.trim().removePrefix("*").trim() }
    }
}
