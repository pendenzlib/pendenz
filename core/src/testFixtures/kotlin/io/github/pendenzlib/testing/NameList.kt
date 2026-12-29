package io.github.pendenzlib.testing

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.extension
import kotlin.io.path.readLines
import kotlin.io.path.writeLines

/**
 * The list of the types, functions and fields of a module, `names/<module>.txt`: a name that is added or
 * changed is a line in a diff (ADR 0082). A field, a parameter of a primary constructor or a property, stands
 * with its type where the source declares it (ADR 0088). The list holds every visibility, without overrides,
 * constants, local values and the parameters of functions; overloads are one line. A class that `@file:JvmName` names for Java is a line as well.
 */
object NameList {
    /** The lines the list has for [sources], sorted. */
    fun createLines(sources: List<SourceFile>): List<String> =
        sources
            .flatMap { DeclaredNameReader.readNames(it) }
            .filter { "override" !in it.modifiers }
            .map { it.qualifiedName }
            .plus(sources.flatMap { createFieldLines(it) })
            .plus(sources.mapNotNull { DeclaredNameReader.readFileClassName(it)?.second })
            .distinct()
            .sorted()

    /** The parameters of primary constructors and the properties, each with its type where it is declared. */
    private fun createFieldLines(source: SourceFile): List<String> {
        val parameters =
            DeclaredNameReader.readNames(source).filter { it.isType }.flatMap { type ->
                type.parameters
                    .filter { "override" !in it.modifiers }
                    .map { "${type.qualifiedName}.${it.name}: ${it.type}" }
            }
        val properties =
            DeclaredNameReader
                .readProperties(source)
                .filter { !it.isLocal && "override" !in it.modifiers && it.name.any(Char::isLowerCase) }
                .map { property ->
                    val name = (property.outerTypes + property.name).joinToString(".")
                    if (property.type.isEmpty()) name else "$name: ${property.type}"
                }
        return parameters + properties
    }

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
