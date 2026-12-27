package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.EnqueueOptions;
import io.github.pendenzlib.cycle.CycleTaskDefinition;
import io.github.pendenzlib.ExponentialBackoffRetryPolicy;
import io.github.pendenzlib.HoldOnEnqueueRule;
import io.github.pendenzlib.Retention;
import io.github.pendenzlib.TaskRecord;
import io.github.pendenzlib.resource.TaskResourceAssignment;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Hold rules written in Java, and the operations on a held task (ADR 0054). */
class HoldFromJavaTest {

    static final String UNKNOWN_SENDER = "sender not known";

    /** A type whose rule holds some payloads, built with the full constructor as a Java team would. */
    static final TaskType<Greeting> VETTED_TYPE = new TaskType<>(
            "vetted",
            GreetingCodec.INSTANCE,
            new ExponentialBackoffRetryPolicy(),
            1,
            Map.of(),
            Retention.keep(),
            TaskResourceAssignment.none(),
            1,
            HoldOnEnqueueRule.of((createdBy, payload) ->
                    payload == null || payload.name().startsWith("M") ? UNKNOWN_SENDER : null));

    static final TaskType<Greeting> GREET_TYPE = TaskType.builder("greet", GreetingCodec.INSTANCE).build();

    private static PendenzJava<Long> pendenz() {
        return PendenzJava.builder()
                .inMemory()
                .register(VETTED_TYPE, (ctx, p) -> {})
                .register(GREET_TYPE, (ctx, p) -> {})
                .build();
    }

    @Test
    void enqueue_ruleFromALambdaHoldsThePayload_taskIsOnHoldWithTheReason() {
        try (PendenzJava<Long> pendenz = pendenz()) {
            Long id = pendenz.enqueue(VETTED_TYPE, new Greeting("Mallory"), EnqueueOptions.<Long>builder().createdBy("clerk").build());

            // Assert
            TaskRecord<Long> task = pendenz.find(id).orElseThrow();
            assertThat(task.getStatus()).isEqualTo(TaskStatus.ON_HOLD);
            assertThat(task.getStatusReason()).isEqualTo(UNKNOWN_SENDER);
        }
    }

    @Test
    void enqueue_ruleFromALambdaLetsThePayloadPass_taskIsPending() {
        try (PendenzJava<Long> pendenz = pendenz()) {
            Long id = pendenz.enqueue(VETTED_TYPE, new Greeting("Ada"));

            assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.PENDING);
        }
    }

    @Test
    void resume_heldTask_becomesPendingAndNamesWhoResumed() {
        // Arrange
        try (PendenzJava<Long> pendenz = pendenz()) {
            Long id = pendenz.enqueue(VETTED_TYPE, new Greeting("Mallory"), EnqueueOptions.<Long>builder().createdBy("clerk").build());

            boolean resumed = pendenz.resume(id, "manager");

            // Assert
            assertThat(resumed).isTrue();
            TaskRecord<Long> task = pendenz.find(id).orElseThrow();
            assertThat(task.getStatus()).isEqualTo(TaskStatus.PENDING);
            assertThat(task.getResumedBy()).isEqualTo("manager");
            assertThat(task.getResumedAt()).isNotNull();
            assertThat(task.getStatusReason()).isNull();
        }
    }

    @Test
    void hold_pendingTaskWithAReason_isOnHoldWithTheReason() {
        // Arrange
        try (PendenzJava<Long> pendenz = pendenz()) {
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));

            boolean held = pendenz.hold(id, "address unclear", "manager");

            // Assert
            assertThat(held).isTrue();
            TaskRecord<Long> task = pendenz.find(id).orElseThrow();
            assertThat(task.getStatus()).isEqualTo(TaskStatus.ON_HOLD);
            assertThat(task.getStatusReason()).isEqualTo("address unclear");
        }
    }

    @Test
    void cancel_heldTaskWithAReason_isCancelledWithThatReason() {
        // Arrange
        try (PendenzJava<Long> pendenz = pendenz()) {
            Long id = pendenz.enqueue(VETTED_TYPE, new Greeting("Mallory"));

            boolean cancelled = pendenz.cancel(id, "duplicate greeting", "manager");

            // Assert
            assertThat(cancelled).isTrue();
            TaskRecord<Long> task = pendenz.find(id).orElseThrow();
            assertThat(task.getStatus()).isEqualTo(TaskStatus.CANCELLED);
            assertThat(task.getStatusReason()).isEqualTo("duplicate greeting");
        }
    }

    @Test
    void resumeHeld_cycleOfHeldTasksAndTheirReason_resumesAllOfThem() {
        // Arrange
        try (PendenzJava<Long> pendenz = pendenz()) {
            Long cycle = pendenz.cycles().start(
                    VETTED_TYPE, CycleTaskDefinition.of(List.of(new Greeting("Mallory"), new Greeting("Mike"))));

            int resumed = pendenz.cycles().resumeHeldTasks(cycle, UNKNOWN_SENDER, "manager");

            // Assert
            assertThat(resumed).isEqualTo(2);
            assertThat(pendenz.cycles().readProgress(cycle)).containsEntry(TaskStatus.PENDING, 2);
        }
    }

    @Test
    void resumeHeld_anotherReason_resumesNothing() {
        // Arrange
        try (PendenzJava<Long> pendenz = pendenz()) {
            Long cycle = pendenz.cycles().start(VETTED_TYPE, CycleTaskDefinition.of(List.of(new Greeting("Mallory"))));

            int resumed = pendenz.cycles().resumeHeldTasks(cycle, "address unclear", "manager");

            // Assert
            assertThat(resumed).isZero();
            assertThat(pendenz.cycles().readProgress(cycle)).containsEntry(TaskStatus.ON_HOLD, 1);
        }
    }
}
