package io.github.pendenzlib.testing

/**
 * The code of a Kotlin source file without its comments and the content of its strings and character
 * literals: each of those characters becomes a space and every line break stays, so an offset into [text]
 * is one into the source and gives the same line. Braces and parentheses left in [text] are those of the
 * code.
 */
class KotlinCodeText(
    source: String,
) {
    val text: String = blankOut(source)

    /** The line of [offset], counted from 1. */
    fun getLine(offset: Int): Int = 1 + (0 until offset).count { text[it] == '\n' }

    private companion object {
        fun blankOut(source: String): String {
            val out = StringBuilder(source)
            CodeScanner(source, out).scanCode(0, isTemplate = false)
            return out.toString()
        }
    }

    /** Walks the source once, writing spaces into [out] for every character that is not code. */
    private class CodeScanner(
        private val source: String,
        private val out: StringBuilder,
    ) {
        /** Scans code from [start]; in a template it ends after the `}` that closes it. Returns where it ended. */
        fun scanCode(
            start: Int,
            isTemplate: Boolean,
        ): Int {
            var index = start
            var braceDepth = 0
            while (index < source.length) {
                val char = source[index]
                index =
                    when {
                        source.startsWith("//", index) -> {
                            blankUntil(index, source.indexOf('\n', index))
                        }

                        source.startsWith("/*", index) -> {
                            blankUntil(index, findCommentEnd(index))
                        }

                        source.startsWith("\"\"\"", index) -> {
                            scanString(index, isRaw = true)
                        }

                        char == '"' -> {
                            scanString(index, isRaw = false)
                        }

                        char == '\'' -> {
                            blankUntil(index, findCharEnd(index))
                        }

                        isTemplate && char == '}' && braceDepth == 0 -> {
                            return blank(index) + 1
                        }

                        else -> {
                            if (char == '{') braceDepth++
                            if (char == '}') braceDepth--
                            if (isTemplate) blank(index)
                            index + 1
                        }
                    }
            }
            return index
        }

        private fun scanString(
            start: Int,
            isRaw: Boolean,
        ): Int {
            val quote = if (isRaw) "\"\"\"" else "\""
            var index = blankUntil(start, start + quote.length)
            while (index < source.length) {
                when {
                    !isRaw && source[index] == '\\' -> {
                        index = blankUntil(index, index + 2)
                    }

                    source.startsWith("\${", index) -> {
                        index = scanCode(blankUntil(index, index + 2), isTemplate = true)
                    }

                    source.startsWith(quote, index) -> {
                        var end = index + quote.length
                        while (isRaw && end < source.length && source[end] == '"') end++
                        return blankUntil(index, end)
                    }

                    else -> {
                        index = blank(index) + 1
                    }
                }
            }
            return index
        }

        private fun findCommentEnd(start: Int): Int {
            var depth = 0
            var index = start
            while (index < source.length) {
                when {
                    source.startsWith("/*", index) -> {
                        depth++
                        index += 2
                    }

                    source.startsWith("*/", index) -> {
                        depth--
                        index += 2
                        if (depth == 0) return index
                    }

                    else -> {
                        index++
                    }
                }
            }
            return index
        }

        private fun findCharEnd(start: Int): Int {
            var index = start + 1
            while (index < source.length && source[index] != '\'') index += if (source[index] == '\\') 2 else 1
            return index + 1
        }

        private fun blank(index: Int): Int {
            if (index < out.length && out[index] != '\n') out.setCharAt(index, ' ')
            return index
        }

        /** Blanks from [start] to [end], the end of the source when [end] is negative; returns where it stopped. */
        private fun blankUntil(
            start: Int,
            end: Int,
        ): Int {
            val stop = if (end < 0) source.length else minOf(end, source.length)
            for (index in start until stop) blank(index)
            return stop
        }
    }
}
