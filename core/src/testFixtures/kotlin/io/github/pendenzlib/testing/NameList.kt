package io.github.pendenzlib.testing

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.extension
import kotlin.io.path.readLines
import kotlin.io.path.writeLines

/**
 * The list of the types and functions of a module, `names/<module>.txt`: a name that is added or changed is
 * a line in a diff (ADR 0082). It holds every visibility, without overrides, parameters and properties;
 * overloads are one line. A class that `@file:JvmName` names for Java is a line as well.
 */
object NameList {
    /** The lines the list has for [sources], sorted. */
    fun createLines(sources: List<SourceFile>): List<String> =
        sources
            .flatMap { DeclaredNameReader.readNames(it) }
            .filter { "override" !in it.modifiers }
            .map { it.qualifiedName }
            .plus(sources.mapNotNull { DeclaredNameReader.readFileClassName(it)?.second })
            .distinct()
            .sorted()

    /** One line per name of [sources] that [listedNames] lacks, and per line of it that [sources] lack. */
    fun findDifferences(
        sources: List<SourceFile>,
        listedNames: List<String>,
    ): List<String> {
        val names = createLines(sources)
        return (names - listedNames.toSet()).map { "$it is not in the list of names; ./gradlew namesDump adds it" } +
            (listedNames - names.toSet()).map { "$it is in the list of names and not in the sources" }
    }

    /** The list of the module whose tests run, read from the directory Gradle runs them in. */
    fun readListedNames(): List<String> =
        Files
            .list(Path.of("names"))
            .use { files ->
                files.filter { it.extension == "txt" }.toList()
            }.single()
            .readLines()

    /** Writes the list for the sources below [sourceRoot] to [listFile]; the Gradle task `namesDump` calls it. */
    fun writeList(
        sourceRoot: Path,
        listFile: Path,
    ) {
        listFile.parent.createDirectories()
        listFile.writeLines(createLines(SourceFile.readSources(sourceRoot)))
    }
}
