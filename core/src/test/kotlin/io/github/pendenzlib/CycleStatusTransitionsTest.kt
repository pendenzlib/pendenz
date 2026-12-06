package io.github.pendenzlib

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CycleStatusTransitionsTest {
    @ParameterizedTest
    @EnumSource(CycleStatus::class)
    fun `transitions - every status - never targets itself`(status: CycleStatus) {
        assertThat(CycleStatusTransitions.isAllowed(status, status)).isFalse()
    }

    @ParameterizedTest
    @EnumSource(CycleStatus::class, names = ["ACTIVE", "PAUSED"])
    fun `transitions - ACTIVE or PAUSED cycle - may be cancelled`(status: CycleStatus) {
        assertThat(CycleStatusTransitions.targetsFrom(status)).contains(CycleStatus.CANCELLED)
    }

    @Test
    fun `transitions - CANCELLED cycle - has no targets`() {
        assertThat(CycleStatusTransitions.targetsFrom(CycleStatus.CANCELLED)).isEmpty()
    }

    @Test
    fun `transitions - FINISHED cycle - may become ACTIVE again, nothing else`() {
        assertThat(CycleStatusTransitions.targetsFrom(CycleStatus.FINISHED)).containsExactly(CycleStatus.ACTIVE)
    }

    @Test
    fun `pause - any status - only an ACTIVE cycle may become PAUSED`() {
        assertThat(CycleStatusTransitions.sourcesOf(CycleStatus.PAUSED)).containsExactly(CycleStatus.ACTIVE)
    }

    @Test
    fun `activate - any status - a PAUSED cycle by its resume, a FINISHED one by a restart`() {
        assertThat(CycleStatusTransitions.sourcesOf(CycleStatus.ACTIVE))
            .containsExactlyInAnyOrder(CycleStatus.PAUSED, CycleStatus.FINISHED)
    }

    @Test
    fun `finish - any status - only an ACTIVE cycle may become FINISHED`() {
        assertThat(CycleStatusTransitions.sourcesOf(CycleStatus.FINISHED)).containsExactly(CycleStatus.ACTIVE)
    }

    @ParameterizedTest
    @EnumSource(CycleStatus::class)
    fun `sourcesOf - every status - names exactly the states isAllowed accepts`(to: CycleStatus) {
        val sources = CycleStatusTransitions.sourcesOf(to)

        CycleStatus.entries.forEach { from ->
            assertThat(from in sources)
                .describedAs("%s -> %s", from, to)
                .isEqualTo(CycleStatusTransitions.isAllowed(from, to))
        }
    }
}
