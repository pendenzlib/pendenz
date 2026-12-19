package io.github.pendenzlib.store

/** As PostgreSQL reads a LIKE pattern: `%` any run, `_` one character, a backslash escapes the next one. */
internal fun createLikeRegex(pattern: String): Regex {
    val regex = StringBuilder()
    var index = 0
    while (index < pattern.length) {
        when (val character = pattern[index]) {
            '\\' -> if (index + 1 < pattern.length) regex.append(Regex.escape(pattern[++index].toString()))
            '%' -> regex.append(".*")
            '_' -> regex.append('.')
            else -> regex.append(Regex.escape(character.toString()))
        }
        index++
    }
    // `%` and `_` match line breaks too, as in PostgreSQL
    return Regex(regex.toString(), RegexOption.DOT_MATCHES_ALL)
}
