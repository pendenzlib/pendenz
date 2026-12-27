import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.net.URLDecoder

/**
 * Fails when a link of the Markdown [pages] names a file that does not exist, or a heading that its
 * page does not have. Links with a scheme, such as `https:`, are not followed: the build needs no
 * network and does not depend on the pages of others.
 *
 * The task has no output and so runs every time: a link also breaks when a file that is no page is
 * moved. It takes well under a second.
 */
abstract class MarkdownLinkCheckTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val pages: ConfigurableFileCollection

    private val anchorsByPage = mutableMapOf<File, Set<String>>()

    @TaskAction
    fun checkLinks() {
        val links = pages.files.sorted().flatMap(::findLinks)
        if (links.isEmpty()) throw GradleException("no link found: the pages are missing or the check reads them wrongly")
        val findings = links.mapNotNull { link -> checkLink(link)?.let { "${link.page}:${link.line}: ${link.target}: $it" } }
        if (findings.isNotEmpty()) {
            throw GradleException("${findings.size} broken links\n${findings.joinToString("\n")}")
        }
        logger.info("{} links checked", links.size)
    }

    private fun findLinks(page: File): List<MarkdownLink> {
        val text = blankCode(page.readText())
        return LINK_FORMS
            .flatMap { form -> form.findAll(text).map { it.groups[1]!! } }
            .map { MarkdownLink(page, text.substring(0, it.range.first).count { char -> char == '\n' } + 1, it.value) }
            .filterNot { it.target.contains(SCHEME) }
            .sortedBy { it.line }
    }

    /** What is wrong with the [link], or null. */
    private fun checkLink(link: MarkdownLink): String? {
        val path = URLDecoder.decode(link.target.substringBefore('#').replace("+", "%2B"), "UTF-8")
        val anchor = link.target.substringAfter('#', missingDelimiterValue = "")
        val file = if (path.isEmpty()) link.page else link.page.parentFile.resolve(path).normalize()
        return when {
            !file.exists() -> "no such file"
            anchor.isEmpty() || file.extension != "md" -> null
            anchor !in anchorsByPage.getOrPut(file) { readAnchors(file) } -> "no such heading"
            else -> null
        }
    }

    /** The anchors GitHub gives the headings of a page; a repeated heading gets a number. */
    private fun readAnchors(page: File): Set<String> {
        val counts = mutableMapOf<String, Int>()
        return blankFences(page.readText())
            .lines()
            .mapNotNull { HEADING.find(it)?.groupValues?.get(1) }
            .map { heading ->
                val anchor = createAnchor(heading)
                val count = counts.merge(anchor, 1, Int::plus)!! - 1
                if (count == 0) anchor else "$anchor-$count"
            }.toSet()
    }

    private fun createAnchor(heading: String): String =
        heading
            .replace(Regex("\\[([^]]*)]\\([^)]*\\)"), "$1")
            .lowercase()
            .filter { it.isLetterOrDigit() || it in " -_" }
            .replace(' ', '-')

    /** Code shows links without being one; blanks in its place keep the number of every line. */
    private fun blankCode(text: String): String = blank(blankFences(text), INLINE_CODE)

    private fun blankFences(text: String): String = blank(text, FENCE)

    private fun blank(
        text: String,
        code: Regex,
    ): String = code.replace(text) { it.value.replace(Regex("[^\n]"), " ") }

    private class MarkdownLink(
        val page: File,
        val line: Int,
        val target: String,
    )

    private companion object {
        val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
        val HEADING = Regex("^#{1,6} +(.*?)(?: +#+)? *$")
        val FENCE = Regex("^( *)```.*?^\\1``` *$", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))

        /** Within a paragraph, so that a single backtick does not hide the links behind it. */
        val INLINE_CODE = Regex("(?<!`)(`+)(?!`)(?:(?!\\n *\\n)[\\s\\S])+?(?<!`)\\1(?!`)")

        /** A link or an image, the definition of a reference, and the attributes of HTML. */
        val LINK_FORMS =
            listOf(
                Regex("]\\(\\s*<?([^)\\s>]+)"),
                Regex("^ {0,3}\\[[^]]+]: +<?([^\\s>]+)", RegexOption.MULTILINE),
                Regex("\\b(?:href|src|srcset)=\"([^\"\\s]+)"),
            )
    }
}
