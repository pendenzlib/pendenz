package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.testing.DocumentationRules
import io.github.pendenzlib.testing.SourceFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The rule for the documentation of parameters (ADR 0089) for this module; the cases are in the test of the core. */
class DocumentationRulesTest {
    @Test
    fun `documentation rules - the sources of this module as they are - no finding`() {
        // Act
        val findings = DocumentationRules.findViolations(SourceFile.readMainSources())

        // Assert
        assertThat(findings).isEmpty()
    }
}
