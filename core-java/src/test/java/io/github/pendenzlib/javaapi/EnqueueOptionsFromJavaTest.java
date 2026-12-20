package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.EnqueueOptions;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import org.junit.jupiter.api.Test;
import io.github.pendenzlib.TaskRecord;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

class EnqueueOptionsFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);

    @Test
    void options_sharedBaseRefinedForOneCall_theBaseStaysAsItWas() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {
            EnqueueOptions<Long> base = EnqueueOptions.<Long>builder().createdBy("clerk").build();
            pendenz.enqueue(GREET_TYPE, new Greeting("Ada"), base.toBuilder().lane("tenant-a").build());

            // Act
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Bob"), base);

            // Assert
            assertThat(pendenz.find(id).orElseThrow().getLane()).isNull();
            assertThat(pendenz.find(id).orElseThrow().getCreatedBy()).isEqualTo("clerk");
        }
    }

    @Test
    void enqueue_everyAttributeThroughTheBuilder_theRecordHasEachOfThem() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {
            // Arrange
            Instant tomorrow = Instant.now().plus(Duration.ofDays(1)).truncatedTo(ChronoUnit.MILLIS);
            EnqueueOptions<Long> options = EnqueueOptions.<Long>builder()
                    .runAt(tomorrow)
                    .id(4711L)
                    .idempotencyKey("welcome-ada")
                    .createdBy("clerk")
                    .lane("tenant-a")
                    .priority(3)
                    .resource("mail-server")
                    .correlationId("signup-77")
                    .build();

            // Act
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"), options);

            // Assert
            TaskRecord<Long> task = pendenz.find(id).orElseThrow();
            assertThat(task.getId()).isEqualTo(4711L);
            assertThat(task.getRunAt()).isEqualTo(tomorrow);
            assertThat(task.getIdempotencyKey()).isEqualTo("welcome-ada");
            assertThat(task.getCreatedBy()).isEqualTo("clerk");
            assertThat(task.getLane()).isEqualTo("tenant-a");
            assertThat(task.getPriority()).isEqualTo(3);
            assertThat(task.getResource()).isEqualTo("mail-server");
            assertThat(task.getCorrelationId()).isEqualTo("signup-77");
        }
    }
}
