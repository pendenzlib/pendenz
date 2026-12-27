package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.testing.NameList
import io.github.pendenzlib.testing.NameRules
import io.github.pendenzlib.testing.SourceFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The naming rules (ADR 0070, ADR 0071 and ADR 0082) for this module; the cases are in the test of the core. */
class NameRulesTest {
    @Test
    fun `name rules - the sources of this module as they are - no finding`() {
        // Act
        val findings = NameRules.findViolations(SourceFile.readMainSources())

        // Assert
        assertThat(findings).isEmpty()
    }

    @Test
    fun `list of names - the sources of this module as they are - no difference`() {
        // Act
        val differences = NameList.findDifferences(SourceFile.readMainSources(), NameList.readListedNames())

        // Assert
        assertThat(differences).isEmpty()
    }
}
