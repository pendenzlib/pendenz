package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.Retention;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.testing.MutableClock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** A retention rule per finished status, set from Java (ADR 0045, ADR 0053). */
class RetentionByStatusFromJavaTest {

    final MutableClock clock = new MutableClock(Instant.parse("2026-11-08T09:00:00Z"));

    @Test
    void retention_byStatusWithItsThreeParts_removesOnlyTheSuccess() {
        TaskType<Greeting> greetType = TaskType.builder("greet", GreetingCodec.INSTANCE)
                .retention(Retention.byStatus(
                        Retention.delete(Duration.ofDays(1)), Retention.delete(Duration.ofDays(30)), Retention.keep()))
                .build();
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .clock(clock)
                .register(greetType, (ctx, p) -> {})
                .build()) {
            // Arrange
            Long greeted = pendenz.enqueue(greetType, new Greeting("Ada"));
            pendenz.runPending();
            Long cancelled = pendenz.enqueue(greetType, new Greeting("Bob"));
            pendenz.cancel(cancelled, null, "ops@example.com");
            clock.advance(Duration.ofDays(2));

            // Act
            pendenz.runMaintenance();

            // Assert
            assertThat(pendenz.find(greeted)).isEmpty();
            assertThat(pendenz.find(cancelled)).isPresent();
        }
    }
}
