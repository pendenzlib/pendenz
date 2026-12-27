package io.github.pendenzlib

import io.github.pendenzlib.testing.ConstructorRules
import io.github.pendenzlib.testing.DeclaredNameReader
import io.github.pendenzlib.testing.SourceFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** The rule for long constructors (ADR 0083). */
class ConstructorRulesTest {
    @Test
    fun `long constructor - the sources of this module as they are - no finding`() {
        // Act
        val findings = ConstructorRules.findViolations(SourceFile.readMainSources())

        // Assert
        assertThat(findings).isEmpty()
    }

    @Test
    fun `long constructor - public class with eight parameters and no builder - one finding`() {
        // Act
        val findings = ConstructorRules.findViolations(listOf(sample("public class CycleSummary", 8)))

        // Assert
        assertThat(findings).containsExactly("CycleSummary.kt:1: CycleSummary has 8 parameters and no Builder")
    }

    @Test
    fun `long constructor - annotations with an argument in front of it - one finding`() {
        // Arrange
        val header = "public class CycleSummary<ID : Any>\n    @Suppress(\"Long\") // why\n    constructor"

        // Act
        val findings = ConstructorRules.findViolations(listOf(sample(header, 8)))

        // Assert
        assertThat(findings).singleElement().asString().contains("CycleSummary has 8 parameters")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "internal class CycleSummary",
            "public class CycleSummary internal constructor",
            "public class CycleSummary<ID : Any>\n    private constructor",
        ],
    )
    fun `long constructor - class or constructor that is not public - no finding`(header: String) {
        // Act
        val findings = ConstructorRules.findViolations(listOf(sample(header, 8)))

        // Assert
        assertThat(findings).describedAs(header).isEmpty()
    }

    @Test
    fun `long constructor - seven parameters - no finding`() {
        // Act
        val findings = ConstructorRules.findViolations(listOf(sample("public class CycleSummary", 7)))

        // Assert
        assertThat(findings).isEmpty()
    }

    @Test
    fun `long constructor - eight parameters and a builder - no finding`() {
        // Arrange
        val source = sample("public class CycleSummary", 8, " {\n    public class Builder\n}")

        // Act
        val findings = ConstructorRules.findViolations(listOf(source))

        // Assert
        assertThat(findings).isEmpty()
    }

    @Test
    fun `long constructor - each type that stays without a builder - is a class of the core with a long one`() {
        // Act
        val longConstructors =
            SourceFile
                .readMainSources()
                .flatMap { DeclaredNameReader.readNames(it) }
                .filter { it.openConstructorSize >= ConstructorRules.BUILDER_THRESHOLD }
                .map { it.name }

        // Assert
        assertThat(longConstructors).containsAll(ConstructorRules.TYPES_WITHOUT_BUILDER.keys)
    }

    /** A class with [size] parameters of a type with a comma in it, and [body] behind them. */
    private fun sample(
        header: String,
        size: Int,
        body: String = "",
    ): SourceFile {
        val parameters = (1..size).joinToString("") { "    public val count$it: Map<String, Int>,\n" }
        return SourceFile("CycleSummary.kt", "$header(\n$parameters)$body".lines())
    }
}
