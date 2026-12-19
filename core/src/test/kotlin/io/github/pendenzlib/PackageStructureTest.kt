package io.github.pendenzlib

import io.github.pendenzlib.testing.PackageRules
import io.github.pendenzlib.testing.SourceFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** The directions between the packages of the core and the worker without public declarations (ADR 0062). */
class PackageStructureTest {
    private fun source(
        below: String,
        vararg body: String,
    ) = SourceFile("${below.replace('.', '/')}/Sample.kt", listOf("package io.github.pendenzlib.$below", "") + body)

    @Test
    fun `package rules - the sources of the core as they are - no finding`() {
        // Act
        val findings = PackageRules.findViolations(SourceFile.readMainSources())

        // Assert
        assertThat(findings).isEmpty()
    }

    @ParameterizedTest
    @CsvSource(
        "cycle, store.jdbc.JdbcTaskStore",
        "cycle, store.memory.InMemoryTaskStore",
        "cycle, worker.Worker",
        "payload, store.jdbc.SqlDialect",
        "schedule, store.memory.InMemoryTaskStore",
        "resource, store.jdbc.JdbcTaskStore",
        "claim, store.jdbc.JdbcTaskStore",
        "listener, worker.TaskRunner",
        "connection, store.jdbc.JdbcTaskStore",
        "store, store.jdbc.JdbcTaskStore",
        "store, store.memory.InMemoryTaskStore",
        "store, worker.Worker",
        "schema, store.jdbc.PostgresSqlDialect",
        "schema, store.memory.InMemoryTaskStore",
        "schema, worker.MaintenancePass",
        "store.jdbc, worker.Worker",
        "store.memory, worker.Worker",
    )
    fun `package rules - an import against a direction - a finding with the file and the line`(
        below: String,
        imported: String,
    ) {
        // Arrange
        val sample = source(below, "import io.github.pendenzlib.$imported")

        // Act
        val findings = PackageRules.findViolations(listOf(sample))

        // Assert
        assertThat(findings).describedAs("$below imports $imported").hasSize(1)
        assertThat(findings.single()).startsWith("${below.replace('.', '/')}/Sample.kt:3: ")
    }

    @ParameterizedTest
    @CsvSource(
        "cycle, store.CycleStore",
        "store.jdbc, schema.TaskTable",
        "store.jdbc, store.TaskStore",
        "schema, store.CycleStore",
        "worker, store.jdbc.JdbcTaskStore",
        "worker, cycle.CyclePass",
    )
    fun `package rules - an import along a direction - no finding`(
        below: String,
        imported: String,
    ) {
        // Arrange
        val sample = source(below, "import io.github.pendenzlib.$imported")

        // Act
        val findings = PackageRules.findViolations(listOf(sample))

        // Assert
        assertThat(findings).describedAs("$below imports $imported").isEmpty()
    }

    @Test
    fun `package rules - the root package imports from the worker - no finding`() {
        // Arrange
        val lines = listOf("package io.github.pendenzlib", "", "import io.github.pendenzlib.worker.Worker")
        val facade = SourceFile("Sample.kt", lines)

        // Act
        val findings = PackageRules.findViolations(listOf(facade))

        // Assert
        assertThat(findings).isEmpty()
    }

    @Test
    fun `package rules - a package the rules do not name - a finding at its declaration`() {
        // Arrange
        val sample = source("archive", "import io.github.pendenzlib.worker.Worker")

        // Act
        val findings = PackageRules.findViolations(listOf(sample))

        // Assert
        assertThat(findings).hasSize(1)
        assertThat(findings.single()).startsWith("archive/Sample.kt:1: the package archive has no rules")
    }

    @Test
    fun `package rules - a public declaration in the worker - a finding with the file and the line`() {
        // Arrange
        val sample = source("worker", "internal class Poll {", "    public fun once() {}", "}")

        // Act
        val findings = PackageRules.findViolations(listOf(sample))

        // Assert
        assertThat(findings).containsExactly("worker/Sample.kt:4: the package worker declares nothing public")
    }
}
