package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.testing.NameRules
import io.github.pendenzlib.testing.SourceFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The naming rules the source text shows exactly (ADR 0070 and ADR 0071); the cases are in the core's test. */
class NameRulesTest {
    @Test
    fun `name rules - the sources of this module as they are - no finding`() {
        // Act
        val findings = NameRules.findViolations(SourceFile.readMainSources())

        // Assert
        assertThat(findings).isEmpty()
    }
}
