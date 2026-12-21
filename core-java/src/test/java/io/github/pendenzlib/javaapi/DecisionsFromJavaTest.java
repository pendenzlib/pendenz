package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.EnqueueOptions;
import io.github.pendenzlib.HandOverException;
import io.github.pendenzlib.NoRetryPolicy;
import io.github.pendenzlib.resource.ResourceBlock;
import io.github.pendenzlib.ResourceUnavailableException;
import io.github.pendenzlib.RetryLaterException;
import io.github.pendenzlib.TaskRecord;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.testing.MutableClock;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Decisions a blocking Java handler reports by throwing, and the resource blocks of the facade (ADR 0035). */
class DecisionsFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE, NoRetryPolicy.INSTANCE);

    final MutableClock clock = new MutableClock(Instant.parse("2026-11-04T09:00:00Z"));

    final Instant inAnHour = Instant.parse("2026-11-04T10:00:00Z");

    @Test
    void retryLater_thrownByAJavaHandler_deferredWithoutCountingTheAttempt() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().clock(clock).register(GREET_TYPE, (ctx, p) -> {
                    throw new RetryLaterException(inAnHour, "mail server in maintenance");
                }).build()) {
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));

            // Act
            pendenz.runPending();

            // Assert
            TaskRecord<Long> task = pendenz.find(id).orElseThrow();
            assertThat(task.getStatus()).isEqualTo(TaskStatus.SCHEDULED);
            assertThat(task.getRunAt()).isEqualTo(inAnHour);
            assertThat(task.getAttempts()).isZero();
        }
    }

    @Test
    void retryLater_runTimeCappedByAJavaInterceptor_deferredToTheCap() {
        // Arrange
        Instant inADay = Instant.parse("2026-11-05T09:00:00Z");
        BlockingTaskInterceptor<Long> atMostAnHour = (context, chain) -> {
            try {
                chain.proceed();
            } catch (RetryLaterException exception) {
                if (!exception.getNextRunTime().isAfter(inAnHour)) throw exception;
                throw new RetryLaterException(inAnHour, exception.getReason(), exception);
            }
        };
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .clock(clock)
                .interceptor(atMostAnHour)
                .register(GREET_TYPE, (ctx, p) -> {
                    throw new RetryLaterException(inADay, "mail server in maintenance");
                })
                .build()) {
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));

            // Act
            pendenz.runPending();

            // Assert
            TaskRecord<Long> task = pendenz.find(id).orElseThrow();
            assertThat(task.getStatus()).isEqualTo(TaskStatus.SCHEDULED);
            assertThat(task.getRunAt()).isEqualTo(inAnHour);
        }
    }

    @Test
    void decision_thrownWithTheExceptionOfAClientAsCause_recordedAsWithoutOne() {
        // Arrange
        IOException refused = new IOException("503 from the mail server");
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().clock(clock).register(GREET_TYPE, (ctx, p) -> {
                    switch (p.name()) {
                        case "Ada" -> throw new RetryLaterException(inAnHour, "mail server in maintenance", refused);
                        case "Grace" -> throw new ResourceUnavailableException(inAnHour, "quota used up", null, refused);
                        default -> throw new HandOverException("address unknown", refused);
                    }
                }).build()) {
            Long deferred = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));
            Long blocked = pendenz.enqueue(GREET_TYPE, new Greeting("Grace"));
            Long handedOver = pendenz.enqueue(GREET_TYPE, new Greeting("Linus"));

            // Act
            pendenz.runPending();

            // Assert
            assertThat(pendenz.find(deferred).orElseThrow().getStatus()).isEqualTo(TaskStatus.SCHEDULED);
            assertThat(pendenz.find(blocked).orElseThrow().getStatus()).isEqualTo(TaskStatus.SCHEDULED);
            assertThat(pendenz.find(handedOver).orElseThrow().getStatus()).isEqualTo(TaskStatus.ON_HOLD);
        }
    }

    @Test
    void resourceUnavailable_namingAResource_blocksThatResource() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().clock(clock).register(GREET_TYPE, (ctx, p) -> {
                    throw new ResourceUnavailableException(inAnHour, "quota used up", "mail-server");
                }).build()) {
            pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));

            // Act
            pendenz.runPending();

            // Assert
            List<ResourceBlock> blocks = pendenz.resources().readBlocks();
            assertThat(blocks).extracting(ResourceBlock::getName).containsExactly("mail-server");
            assertThat(blocks).extracting(ResourceBlock::getBlockedUntil).containsExactly(inAnHour);
        }
    }

    @Test
    void handOver_thrownByAJavaHandler_onHoldWithTheReason() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().clock(clock).register(GREET_TYPE, (ctx, p) -> {
                    throw new HandOverException("no such recipient");
                }).build()) {
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));

            // Act
            pendenz.runPending();

            // Assert
            TaskRecord<Long> task = pendenz.find(id).orElseThrow();
            assertThat(task.getStatus()).isEqualTo(TaskStatus.ON_HOLD);
            assertThat(task.getStatusReason()).isEqualTo("no such recipient");
        }
    }

    @Test
    void block_thenUnblock_theResourcesTaskRunsAtTheNextPoll() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().clock(clock).register(GREET_TYPE, (ctx, p) -> {
                }).build()) {
            pendenz.resources().block("mail-server", inAnHour, "maintenance window");
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"), EnqueueOptions.<Long>builder().resource("mail-server").build());
            pendenz.runPending();
            pendenz.resources().unblock("mail-server");

            // Act
            pendenz.runPending();

            // Assert
            assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.SUCCEEDED);
        }
    }
}
