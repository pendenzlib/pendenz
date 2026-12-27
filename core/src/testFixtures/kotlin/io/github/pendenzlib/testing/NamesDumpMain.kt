package io.github.pendenzlib.testing

import java.nio.file.Path

/** Writes the list of names of a module: the root of its sources, then the file of the list. */
fun main(args: Array<String>) {
    val (sourceRoot, listFile) = args.map { Path.of(it) }
    NameList.writeList(sourceRoot, listFile)
}
