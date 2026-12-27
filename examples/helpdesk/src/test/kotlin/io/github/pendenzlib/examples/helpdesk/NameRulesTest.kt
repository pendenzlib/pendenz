package io.github.pendenzlib.examples.helpdesk

import io.github.pendenzlib.testing.NameRules
import io.github.pendenzlib.testing.SourceFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The naming rules that hold for an example (ADR 0082); the cases are in the core's test. */
class NameRulesTest {
    @Test
    fun `name rules - the sources of this example as they are - no finding`() {
        // Act
        val findings = NameRules.findExampleViolations(SourceFile.readMainSources(), VERBS)

        // Assert
        assertThat(findings).isEmpty()
    }

    private companion object {
        /** The verbs of this example that the library does not use. */
        val VERBS = setOf("escalate", "prioritise", "reply", "triage")
    }
}
