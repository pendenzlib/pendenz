package io.github.pendenzlib

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class TaskStatusTransitionUtilsTest {
    @Test
    fun `transitions - every status - never targets itself`() {
        TaskStatus.entries.forEach { status ->
            assertThat(TaskStatusTransitionUtils.isAllowed(status, status))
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
            assertThat(TaskStatusTransitionUtils.getTargetsFrom(status)).containsExactly(TaskStatus.PENDING)
        }

        @Test
        fun `transitions - failed task - may be restarted or marked done, nothing else`() {
            assertThat(TaskStatusTransitionUtils.getTargetsFrom(TaskStatus.FAILED))
                .containsExactlyInAnyOrder(TaskStatus.PENDING, TaskStatus.SUCCEEDED)
        }
    }

    @Nested
    inner class Claiming {
        @Test
        fun `claim - any status - only PENDING may become RUNNING`() {
            val claimable = TaskStatus.entries.filter { TaskStatusTransitionUtils.isAllowed(it, TaskStatus.RUNNING) }

            assertThat(claimable).containsExactly(TaskStatus.PENDING)
        }
    }

    @Nested
    inner class Finishing {
        @Test
        fun `finish - running task - ends only in a handler outcome, a hand-over, a lock release or a cancel`() {
            assertThat(TaskStatusTransitionUtils.getTargetsFrom(TaskStatus.RUNNING))
                .containsExactlyInAnyOrder(
                    TaskStatus.SUCCEEDED,
                    // waits for its next attempt, after a failure or a deferral (ADR 0055)
                    TaskStatus.SCHEDULED,
                    TaskStatus.FAILED,
                    // the handler handed the task over to an operator (ADR 0035)
                    TaskStatus.ON_HOLD,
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
            assertThat(TaskStatusTransitionUtils.isAllowed(status, TaskStatus.CANCELLED)).isTrue()
        }

        @Test
        fun `cancellableStatuses and holdableStatuses - every status - contain no finished one`() {
            val finished = TaskStatus.entries.filter { it.isFinished }

            // Assert
            assertThat(TaskStatusTransitionUtils.cancellableStatuses).doesNotContainAnyElementsOf(finished)
            assertThat(TaskStatusTransitionUtils.holdableStatuses).doesNotContainAnyElementsOf(finished)
        }

        @Test
        fun `holdableStatuses - every status - the ones that wait to run, not RUNNING and not ON_HOLD`() {
            assertThat(TaskStatusTransitionUtils.holdableStatuses).containsExactlyInAnyOrder(
                TaskStatus.SCHEDULED,
                TaskStatus.PENDING,
            )
        }

        @Test
        fun `restartableStatuses - every status - exactly the three finished ones`() {
            assertThat(TaskStatusTransitionUtils.restartableStatuses).containsExactlyInAnyOrder(
                TaskStatus.SUCCEEDED,
                TaskStatus.FAILED,
                TaskStatus.CANCELLED,
            )
        }

        @Test
        fun `restartableStatuses - every status in it - may become PENDING`() {
            TaskStatusTransitionUtils.restartableStatuses.forEach { status ->
                assertThat(TaskStatusTransitionUtils.isAllowed(status, TaskStatus.PENDING))
                    .describedAs("%s", status)
                    .isTrue()
            }
        }

        @Test
        fun `completableStatuses - every status - exactly FAILED and ON_HOLD`() {
            assertThat(TaskStatusTransitionUtils.completableStatuses)
                .containsExactlyInAnyOrder(TaskStatus.FAILED, TaskStatus.ON_HOLD)
        }
    }

    @Nested
    inner class OnHold {
        @Test
        fun `kind - ON_HOLD - is held, neither active nor finished`() {
            assertThat(TaskStatus.ON_HOLD.kind).isEqualTo(TaskStatus.Kind.HELD)
            assertThat(TaskStatus.ON_HOLD.isFinished).isFalse()
        }

        @Test
        fun `kind - every status - only ON_HOLD is held`() {
            val held = TaskStatus.entries.filter { it.kind == TaskStatus.Kind.HELD }

            assertThat(held).containsExactly(TaskStatus.ON_HOLD)
        }

        @Test
        fun `transitions - held task - may be resumed, completed or cancelled, nothing else`() {
            assertThat(TaskStatusTransitionUtils.getTargetsFrom(TaskStatus.ON_HOLD)).containsExactlyInAnyOrder(
                TaskStatus.PENDING,
                TaskStatus.SCHEDULED,
                TaskStatus.SUCCEEDED,
                TaskStatus.CANCELLED,
            )
        }

        @Test
        fun `transitions - every status - only one that waits to run or runs may become ON_HOLD`() {
            val sources = TaskStatus.entries.filter { TaskStatusTransitionUtils.isAllowed(it, TaskStatus.ON_HOLD) }

            assertThat(sources).containsExactlyInAnyOrder(
                TaskStatus.SCHEDULED,
                TaskStatus.PENDING,
                TaskStatus.RUNNING,
            )
        }

        @Test
        fun `operator sets - ON_HOLD - can be completed and cancelled, not restarted and not held again`() {
            assertThat(TaskStatusTransitionUtils.completableStatuses).contains(TaskStatus.ON_HOLD)
            assertThat(TaskStatusTransitionUtils.cancellableStatuses).contains(TaskStatus.ON_HOLD)
            assertThat(TaskStatusTransitionUtils.restartableStatuses).doesNotContain(TaskStatus.ON_HOLD)
            assertThat(TaskStatusTransitionUtils.holdableStatuses).doesNotContain(TaskStatus.ON_HOLD)
        }
    }
}
