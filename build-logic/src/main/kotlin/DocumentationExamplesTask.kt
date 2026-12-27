import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Writes one source file for each Kotlin and Java block of the Markdown [pages], so the compiler
 * checks what a reader copies.
 *
 * A line of a block has the same number in its source file as in the page, and the name of the file
 * names the page: an error in `guide_352.kt:355` is in line 355 of `guide.md`.
 *
 * The code of a block becomes the body of a function; a Java block that begins with `package` is
 * taken as a whole file. A comment before the block, which a rendered page does not show, says
 * otherwise:
 *
 * - `<!-- example: builder -->`: the lines belong into `Pendenz.create { ... }`;
 * - `<!-- example: file -->`: the declarations stand at the top level of a file;
 * - `<!-- example: not compiled, REASON -->`: the block is left out.
 */
@CacheableTask
abstract class DocumentationExamplesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val pages: ConfigurableFileCollection

    /** What every Kotlin example has imported, each as it stands after `import`. */
    @get:Input
    abstract val kotlinImports: ListProperty<String>

    /** The same for a Java example, without the semicolon. */
    @get:Input
    abstract val javaImports: ListProperty<String>

    @get:OutputDirectory
    abstract val kotlinSources: DirectoryProperty

    @get:OutputDirectory
    abstract val javaSources: DirectoryProperty

    @TaskAction
    fun writeSources() {
        listOf(kotlinSources, javaSources).forEach { it.get().asFile.deleteRecursively() }
        pages.files.sortedBy { it.name }.forEach { page -> findExamples(page).forEach(::writeSource) }
    }

    private fun findExamples(page: File): List<ExampleBlock> {
        val lines = page.readLines()
        val examples = mutableListOf<ExampleBlock>()
        var marker: String? = null
        var index = 0
        while (index < lines.size) {
            val line = lines[index].trim()
            val place = "${page.name}:${index + 1}"
            if (line.startsWith("```")) {
                val end = (index + 1 until lines.size).firstOrNull { lines[it].trim() == "```" }
                    ?: throw GradleException("$place: the block has no end")
                val language = line.removePrefix("```").trim()
                if (language == "kotlin" || language == "java") {
                    examples += ExampleBlock(page, index + 1, language, marker, lines.subList(index + 1, end))
                } else if (marker != null) {
                    throw GradleException("$place: only a Kotlin or Java block takes an example comment")
                }
                marker = null
                index = end
            } else if (line.startsWith("<!-- example:")) {
                marker = line.removePrefix("<!-- example:").removeSuffix("-->").trim()
            } else if (line.isNotEmpty() && marker != null) {
                throw GradleException("$place: an example comment stands directly before its block")
            }
            index++
        }
        return examples
    }

    private fun writeSource(example: ExampleBlock) {
        if (example.marker?.matches(Regex("not compiled, \\S.*")) == true) return
        if (example.language == "kotlin") writeKotlin(example) else writeJava(example)
    }

    private fun writeKotlin(example: ExampleBlock) {
        val (start, end) =
            when (example.marker) {
                null -> "suspend fun example() {" to "}"
                "builder" -> "fun example() { io.github.pendenzlib.Pendenz.create(documentation.table) {" to "} }"
                "file" -> "" to ""
                else -> throw GradleException("${example.place}: unknown example comment '${example.marker}'")
            }
        // The imports of the block come first: they win over the ones every example gets
        val imports = example.imports + kotlinImports.get().map { "import $it" }
        // An example shows a declaration without using it, and several open the application's own name again
        val suppressed = "@file:Suppress(\"UNUSED_VARIABLE\", \"UNUSED_PARAMETER\")"
        val header = "$suppressed package documentation.${example.name}; ${imports.joinToString("; ")}; $start"
        example.writeTo(kotlinSources.get().asFile.resolve("${example.name}.kt"), header, end)
    }

    private fun writeJava(example: ExampleBlock) {
        val sources = javaSources.get().asFile
        if (example.marker != null) {
            throw GradleException("${example.place}: unknown example comment '${example.marker}' for Java")
        }
        val wholeFile = example.lines.first().startsWith("package ")
        if (wholeFile) {
            val packageName = example.lines.first().removePrefix("package ").removeSuffix(";")
            val type =
                example.lines.firstNotNullOfOrNull { Regex("^public (?:class|record|interface) (\\w+)").find(it) }
                    ?: throw GradleException("${example.place}: a whole Java file needs a public type")
            val directory = sources.resolve(packageName.replace('.', '/'))
            example.writeTo(directory.resolve("${type.groupValues[1]}.java"), header = "", end = "")
            return
        }
        val imports = (example.imports + javaImports.get().map { "import $it;" }).joinToString(" ")
        val header = "package documentation; $imports class ${example.name} { static void example() throws Exception {"
        example.writeTo(sources.resolve("documentation/${example.name}.java"), header, "} }")
    }
}

/** A block of a page: [line] is the one of its opening fence, counted from 1. */
private class ExampleBlock(
    val page: File,
    val line: Int,
    val language: String,
    val marker: String?,
    val lines: List<String>,
) {
    val name = "${page.nameWithoutExtension.lowercase()}_$line"
    val place = "${page.name}:$line"
    val imports = lines.map { it.trim() }.filter { it.startsWith("import ") }

    /** Writes the [header] to the line of the opening fence, so that every line of the block keeps its number. */
    fun writeTo(
        file: File,
        header: String,
        end: String,
    ) {
        val body = lines.map { if (header.isNotEmpty() && it.trim() in imports) "" else it }
        file.parentFile.mkdirs()
        file.writeText((List(line - 1) { "" } + header + body + end).joinToString("\n", postfix = "\n"))
    }
}
