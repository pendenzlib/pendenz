package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskStatusTransitions;
import org.junit.jupiter.api.Test;

/**
 * Written in Java on purpose: these tests fail to compile if the Kotlin API stops
 * being pleasant to call from Java.
 */
class TaskStatusFromJavaTest {

    @Test
    void transitions_pendingTask_mayBecomeRunningWithoutInstanceAccess() {
        assertThat(TaskStatusTransitions.isAllowed(TaskStatus.PENDING, TaskStatus.RUNNING)).isTrue();
    }

    @Test
    void transitions_succeededTask_mayOnlyBeRestarted() {
        assertThat(TaskStatusTransitions.targetsFrom(TaskStatus.SUCCEEDED)).containsExactly(TaskStatus.PENDING);
    }

    @Test
    void status_failedTask_isFinished() {
        assertThat(TaskStatus.FAILED.getKind()).isEqualTo(TaskStatus.Kind.FINISHED);
        assertThat(TaskStatus.FAILED.isFinished()).isTrue();
    }

    @Test
    void restartable_changedFromJava_throwsUnsupportedOperationException() {
        Throwable thrown = catchThrowable(() -> TaskStatusTransitions.restartable.add(TaskStatus.RUNNING));

        assertThat(thrown).isInstanceOf(UnsupportedOperationException.class);
    }
}
