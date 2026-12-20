package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.testing.PostgresDatabase;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** The comparison of the queue's clock with the database's time from Java (ADR 0058). */
class ClockDifferenceFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);

    @RegisterExtension
    static final PostgresDatabase db = new PostgresDatabase();

    @Test
    void measureClockDifference_clockOneHourAheadOfPostgres_oneHourToWithinASecond() {
        // Arrange
        TaskTable<Long> table = db.createTable();
        Clock ahead = Clock.offset(Clock.systemUTC(), Duration.ofHours(1));
        try (PendenzJava<Long> pendenz = PendenzJava.builder(table)
                .dataSource(db.getDataSource())
                .clock(ahead)
                .register(GREET_TYPE, (ctx, p) -> {})
                .build()) {

            // Act
            Optional<Duration> difference = pendenz.measureClockDifference();

            // Assert
            assertThat(difference).isPresent();
            assertThat(difference.get()).isBetween(Duration.ofSeconds(3599), Duration.ofSeconds(3601));
        }
    }

    @Test
    void measureClockDifference_inMemoryStore_empty() {
        try (PendenzJava<Long> pendenz =
                PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {

            Optional<Duration> difference = pendenz.measureClockDifference();

            assertThat(difference).isEmpty();
        }
    }
}
