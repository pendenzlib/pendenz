package io.github.pendenzlib.testing

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readLines

/** A Kotlin source file: its [path] below the source root, with `/` between the parts, and its [lines]. */
class SourceFile(
    val path: String,
    val lines: List<String>,
) {
    companion object {
        /**
         * The main sources of the module whose tests run, read from the directory Gradle runs them in. The
         * build of every module names this directory as an input of its tests.
         */
        fun readMainSources(): List<SourceFile> = readSources(Path.of("src/main/kotlin"))

        /** The Kotlin files below [root], by path. */
        fun readSources(root: Path): List<SourceFile> =
            Files.walk(root).use { paths ->
                paths
                    .filter { it.extension == "kt" }
                    .map { SourceFile(root.relativize(it).joinToString("/"), it.readLines()) }
                    .toList()
                    .sortedBy { it.path }
            }
    }
}
