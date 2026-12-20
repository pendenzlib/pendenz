package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.HoldOnEnqueueRule;
import io.github.pendenzlib.NoRetryPolicy;
import io.github.pendenzlib.TaskRecord;
import io.github.pendenzlib.resource.TaskResourceAssignment;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.WorkerOptions;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Task types built from Java with the builder, setting only what they need (ADR 0041). */
class TaskTypeBuilderFromJavaTest {

    @Test
    void builder_holdAndPreviewOnly_taskIsOnHoldWithItsPreview() {
        TaskType<Greeting> vettedType = TaskType.builder("vetted", GreetingCodec.INSTANCE)
                .holdOnEnqueueRule(HoldOnEnqueueRule.always("second pair of eyes"))
                .preview(greeting -> "greets " + greeting.name())
                .build();
        try (PendenzJava<Long> pendenz =
                PendenzJava.builder().inMemory().register(vettedType, (ctx, p) -> {}).build()) {
            // Act
            Long id = pendenz.enqueue(vettedType, new Greeting("Ada"));

            // Assert
            TaskRecord<Long> task = pendenz.find(id).orElseThrow();
            assertThat(task.getStatus()).isEqualTo(TaskStatus.ON_HOLD);
            assertThat(task.getPreview()).isEqualTo("greets Ada");
        }
    }

    @Test
    void builder_executionTimeoutAndNoRetry_blockingHandlerFailsAfterTheTypesTimeout() {
        TaskType<Greeting> quickType = TaskType.builder("greet-quickly", GreetingCodec.INSTANCE)
                .retryPolicy(NoRetryPolicy.INSTANCE)
                .resource(TaskResourceAssignment.fixed("mail-server"))
                .executionTimeout(Duration.ofMillis(100))
                .build();
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(quickType, (ctx, p) -> Thread.sleep(5_000))
                .build()) {
            Long id = pendenz.enqueue(quickType, new Greeting("Bob"));

            // Act
            pendenz.runPending();

            // Assert
            TaskRecord<Long> task = pendenz.find(id).orElseThrow();
            assertThat(task.getStatus()).isEqualTo(TaskStatus.FAILED);
            assertThat(task.getResource()).isEqualTo("mail-server");
        }
    }

    @Test
    void builders_refusedWriteRetryPeriodSetOnTypeAndWorker_bothCarryTheirValue() {
        TaskType<Greeting> patientType = TaskType.builder("greet-patiently", GreetingCodec.INSTANCE)
                .refusedWriteRetryPeriod(Duration.ofSeconds(20))
                .build();

        WorkerOptions options = WorkerOptions.builder().refusedWriteRetryPeriod(Duration.ofSeconds(1)).build();

        // Assert
        assertThat(patientType.getRefusedWriteRetryPeriod()).isEqualTo(Duration.ofSeconds(20));
        assertThat(options.getRefusedWriteRetryPeriod()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void workerOptionsBuilder_promotionBatchSizeOf500_optionsCarryIt() {
        WorkerOptions options = WorkerOptions.builder().promotionBatchSize(500).build();

        assertThat(options.getPromotionBatchSize()).isEqualTo(500);
    }

    @Test
    void workerOptionsBuilder_failureLogIntervalOfZero_optionsCarryIt() {
        WorkerOptions options = WorkerOptions.builder().failureLogInterval(Duration.ZERO).build();

        assertThat(options.getFailureLogInterval()).isEqualTo(Duration.ZERO);
    }
}
