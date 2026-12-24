package io.github.pendenzlib.testing

import java.io.File

/** One block of a page marked as `sql`, with the line it starts at and the `##` section it is in. */
data class MarkdownSqlBlock(
    val line: Int,
    val section: String,
    val sql: String,
) {
    override fun toString(): String = "line $line, $section"
}

/** Reads the SQL of a documentation page, so that a test runs what the page says. */
object MarkdownSqlReader {
    fun read(page: File): List<MarkdownSqlBlock> {
        val blocks = mutableListOf<MarkdownSqlBlock>()
        var section = ""
        var start: Int? = null
        val sql = StringBuilder()
        page.readLines().forEachIndexed { index, text ->
            val begun = start
            when {
                begun == null && text.startsWith("## ") -> {
                    section = text.removePrefix("## ")
                }

                begun == null && text.trim() == "```sql" -> {
                    start = index + 2
                }

                begun != null && text.trim() == "```" -> {
                    blocks += MarkdownSqlBlock(begun, section, sql.toString())
                    sql.clear()
                    start = null
                }

                begun != null -> {
                    sql.appendLine(text)
                }
            }
        }
        return blocks
    }
}
