package io.github.pendenzlib.store

/** Reads and writes the patterns of `LIKE`, by which limits, rates and blocks name their resources. */
internal object LikePatternUtils {
    /**
     * As PostgreSQL reads a LIKE pattern: `%` any run, `_` one character, a backslash escapes the next one. A
     * backslash at the end that escapes nothing stands for itself, see [escapeTrailingBackslash].
     */
    fun createLikeRegex(pattern: String): Regex {
        val escapedPattern = escapeTrailingBackslash(pattern)
        val regex = StringBuilder()
        var index = 0
        while (index < escapedPattern.length) {
            when (val character = escapedPattern[index]) {
                '\\' -> regex.append(Regex.escape(escapedPattern[++index].toString()))
                '%' -> regex.append(".*")
                '_' -> regex.append('.')
                else -> regex.append(Regex.escape(character.toString()))
            }
            index++
        }
        // `%` and `_` match line breaks too, as in PostgreSQL
        return Regex(regex.toString(), RegexOption.DOT_MATCHES_ALL)
    }

    /** The pattern that matches [text] and nothing else: `%`, `_` and the backslash are escaped (ADR 0077). */
    fun createExactLikePattern(text: String): String =
        buildString {
            text.forEach { character ->
                if (character in LIKE_SPECIAL_CHARACTERS) append('\\')
                append(character)
            }
        }

    /**
     * The one text [pattern] matches, or null when it has a wildcard. A backslash at the end escapes nothing and
     * stands for itself, where PostgreSQL refuses the pattern (ADR 0077).
     */
    fun findLiteralText(pattern: String): String? {
        val text = StringBuilder()
        var index = 0
        while (index < pattern.length) {
            val character = pattern[index]
            if (character == '%' || character == '_') return null
            if (character == '\\' && index + 1 < pattern.length) index++
            text.append(pattern[index++])
        }
        return text.toString()
    }

    /** [pattern] with a backslash at the end that escapes nothing doubled, so that PostgreSQL accepts it (ADR 0077). */
    fun escapeTrailingBackslash(pattern: String): String {
        val trailingBackslashCount = pattern.length - pattern.trimEnd('\\').length
        return if (trailingBackslashCount % 2 == 0) pattern else pattern + '\\'
    }

    private const val LIKE_SPECIAL_CHARACTERS = "%_\\"
}
