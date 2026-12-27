package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.testing.ConstructorRules
import io.github.pendenzlib.testing.SourceFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The rule for long constructors (ADR 0083); the cases are in the test of the core. */
class ConstructorRulesTest {
    @Test
    fun `long constructor - the sources of this module as they are - no finding`() {
        // Act
        val findings = ConstructorRules.findViolations(SourceFile.readMainSources())

        // Assert
        assertThat(findings).isEmpty()
    }
}
