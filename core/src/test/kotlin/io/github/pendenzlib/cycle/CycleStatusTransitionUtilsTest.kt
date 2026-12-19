package io.github.pendenzlib.cycle

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class CycleStatusTransitionUtilsTest {
    @ParameterizedTest
    @EnumSource(CycleStatus::class)
    fun `transitions - every status - never targets itself`(status: CycleStatus) {
        assertThat(CycleStatusTransitionUtils.isAllowed(status, status)).isFalse()
    }

    @ParameterizedTest
    @EnumSource(CycleStatus::class, names = ["PLANNED", "ACTIVE", "PAUSED"])
    fun `transitions - PLANNED, ACTIVE or PAUSED cycle - may be cancelled`(status: CycleStatus) {
        assertThat(CycleStatusTransitionUtils.getTargetsFrom(status)).contains(CycleStatus.CANCELLED)
    }

    @Test
    fun `transitions - PLANNED cycle - may become ACTIVE or CANCELLED, nothing else`() {
        assertThat(CycleStatusTransitionUtils.getTargetsFrom(CycleStatus.PLANNED))
            .containsExactlyInAnyOrder(CycleStatus.ACTIVE, CycleStatus.CANCELLED)
    }

    @ParameterizedTest
    @EnumSource(CycleStatus::class)
    fun `transitions - every status - never targets PLANNED`(status: CycleStatus) {
        assertThat(CycleStatusTransitionUtils.isAllowed(status, CycleStatus.PLANNED)).isFalse()
    }

    @Test
    fun `isFinal - PLANNED cycle - is not final`() {
        assertThat(CycleStatus.PLANNED.isFinal).isFalse()
    }

    @Test
    fun `transitions - CANCELLED cycle - has no targets`() {
        assertThat(CycleStatusTransitionUtils.getTargetsFrom(CycleStatus.CANCELLED)).isEmpty()
    }

    @Test
    fun `transitions - FINISHED cycle - may become ACTIVE again, nothing else`() {
        assertThat(CycleStatusTransitionUtils.getTargetsFrom(CycleStatus.FINISHED)).containsExactly(CycleStatus.ACTIVE)
    }

    @Test
    fun `pause - any status - only an ACTIVE cycle may become PAUSED`() {
        assertThat(CycleStatusTransitionUtils.getSourcesOf(CycleStatus.PAUSED)).containsExactly(CycleStatus.ACTIVE)
    }

    @Test
    fun `activate - any status - a PLANNED cycle by its start, a PAUSED by its resume, a FINISHED by a restart`() {
        assertThat(CycleStatusTransitionUtils.getSourcesOf(CycleStatus.ACTIVE))
            .containsExactlyInAnyOrder(CycleStatus.PLANNED, CycleStatus.PAUSED, CycleStatus.FINISHED)
    }

    @Test
    fun `finish - any status - only an ACTIVE cycle may become FINISHED`() {
        assertThat(CycleStatusTransitionUtils.getSourcesOf(CycleStatus.FINISHED)).containsExactly(CycleStatus.ACTIVE)
    }

    @ParameterizedTest
    @EnumSource(CycleStatus::class)
    fun `getSourcesOf - every status - names exactly the states isAllowed accepts`(to: CycleStatus) {
        val sources = CycleStatusTransitionUtils.getSourcesOf(to)

        CycleStatus.entries.forEach { from ->
            assertThat(from in sources)
                .describedAs("%s -> %s", from, to)
                .isEqualTo(CycleStatusTransitionUtils.isAllowed(from, to))
        }
    }
}
