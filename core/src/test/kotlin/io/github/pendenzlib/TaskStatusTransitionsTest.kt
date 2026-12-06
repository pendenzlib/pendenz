package io.github.pendenzlib

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class TaskStatusTransitionsTest {
    @Test
    fun `transitions - every status - never targets itself`() {
        TaskStatus.entries.forEach { status ->
            assertThat(TaskStatusTransitions.isAllowed(status, status))
                .describedAs("%s -> %s", status, status)
                .isFalse()
        }
    }

    @Test
    fun `isFinished - every status - agrees with its kind`() {
        TaskStatus.entries.forEach { status ->
            assertThat(status.isFinished)
                .describedAs("%s", status)
                .isEqualTo(status.kind == TaskStatus.Kind.FINISHED)
        }
    }

    @Nested
    inner class FinishedStatuses {
        @Test
        fun `finished - every status - exactly SUCCEEDED, FAILED and CANCELLED`() {
            val finished = TaskStatus.entries.filter { it.isFinished }

            assertThat(finished)
                .containsExactlyInAnyOrder(TaskStatus.SUCCEEDED, TaskStatus.FAILED, TaskStatus.CANCELLED)
        }

        @ParameterizedTest
        @EnumSource(TaskStatus::class, names = ["SUCCEEDED", "CANCELLED"])
        fun `transitions - succeeded or cancelled task - may be restarted, nothing else`(status: TaskStatus) {
            assertThat(TaskStatusTransitions.targetsFrom(status)).containsExactly(TaskStatus.PENDING)
        }

        @Test
        fun `transitions - failed task - may be restarted or marked done, nothing else`() {
            assertThat(TaskStatusTransitions.targetsFrom(TaskStatus.FAILED))
                .containsExactlyInAnyOrder(TaskStatus.PENDING, TaskStatus.SUCCEEDED)
        }
    }

    @Nested
    inner class Claiming {
        @Test
        fun `claim - any status - only PENDING may become RUNNING`() {
            val claimable = TaskStatus.entries.filter { TaskStatusTransitions.isAllowed(it, TaskStatus.RUNNING) }

            assertThat(claimable).containsExactly(TaskStatus.PENDING)
        }
    }

    @Nested
    inner class Finishing {
        @Test
        fun `finish - running task - ends only in a handler outcome, a hand-over, a lock release or a cancel`() {
            assertThat(TaskStatusTransitions.targetsFrom(TaskStatus.RUNNING))
                .containsExactlyInAnyOrder(
                    TaskStatus.SUCCEEDED,
                    TaskStatus.RETRY_PENDING,
                    TaskStatus.FAILED,
                    // the handler handed the task over to a person (ADR 0035)
                    TaskStatus.QUARANTINED,
                    // lock expired, worker presumed dead
                    TaskStatus.PENDING,
                    TaskStatus.CANCELLED,
                )
        }
    }

    @Nested
    inner class OperatorDecisions {
        @ParameterizedTest
        @EnumSource(TaskStatus::class, mode = EnumSource.Mode.EXCLUDE, names = ["SUCCEEDED", "FAILED", "CANCELLED"])
        fun `cancel - status that is not finished - is allowed`(status: TaskStatus) {
            assertThat(TaskStatusTransitions.isAllowed(status, TaskStatus.CANCELLED)).isTrue()
        }

        @Test
        fun `cancellable and quarantinable - every status - hold no finished one`() {
            val finished = TaskStatus.entries.filter { it.isFinished }

            // Assert
            assertThat(TaskStatusTransitions.cancellable).doesNotContainAnyElementsOf(finished)
            assertThat(TaskStatusTransitions.quarantinable).doesNotContainAnyElementsOf(finished)
        }

        @Test
        fun `quarantinable - RUNNING, which only the handler sets aside - is not an operator's quarantine`() {
            assertThat(TaskStatusTransitions.quarantinable).containsExactlyInAnyOrder(
                TaskStatus.SCHEDULED,
                TaskStatus.PENDING,
                TaskStatus.RETRY_PENDING,
            )
        }

        @Test
        fun `release - QUARANTINED task with a run time ahead - may go back to SCHEDULED`() {
            assertThat(TaskStatusTransitions.isAllowed(TaskStatus.QUARANTINED, TaskStatus.SCHEDULED)).isTrue()
        }

        @ParameterizedTest
        @EnumSource(TaskStatus::class, names = ["FAILED", "QUARANTINED"])
        fun `restart or complete - failed or quarantined task - is allowed`(status: TaskStatus) {
            assertThat(TaskStatusTransitions.isAllowed(status, TaskStatus.PENDING)).isTrue()
            assertThat(TaskStatusTransitions.isAllowed(status, TaskStatus.SUCCEEDED)).isTrue()
        }

        @Test
        fun `restartable - every status - exactly the three finished ones and QUARANTINED`() {
            assertThat(TaskStatusTransitions.restartable).containsExactlyInAnyOrder(
                TaskStatus.SUCCEEDED,
                TaskStatus.FAILED,
                TaskStatus.CANCELLED,
                TaskStatus.QUARANTINED,
            )
        }

        @Test
        fun `restartable - every status in it - may become PENDING`() {
            TaskStatusTransitions.restartable.forEach { status ->
                assertThat(TaskStatusTransitions.isAllowed(status, TaskStatus.PENDING))
                    .describedAs("%s", status)
                    .isTrue()
            }
        }

        @Test
        fun `completable - every status - exactly FAILED and QUARANTINED`() {
            assertThat(TaskStatusTransitions.completable)
                .containsExactlyInAnyOrder(TaskStatus.FAILED, TaskStatus.QUARANTINED)
        }

        @Test
        fun `restart or complete - AWAITING_APPROVAL - is not an operator's move, only an approval moves it on`() {
            assertThat(TaskStatusTransitions.restartable).doesNotContain(TaskStatus.AWAITING_APPROVAL)
            assertThat(TaskStatusTransitions.completable).doesNotContain(TaskStatus.AWAITING_APPROVAL)
            assertThat(TaskStatusTransitions.isAllowed(TaskStatus.AWAITING_APPROVAL, TaskStatus.QUARANTINED)).isFalse()
        }
    }
}
