package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.ExecutionTimeoutSetting;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.schema.ExecutionTimeoutTable;
import io.github.pendenzlib.schema.PostgresDdlGenerator;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.testing.MutableClock;
import io.github.pendenzlib.testing.PostgresDatabase;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** The execution timeout of a task type as data (ADR 0060) from Java: the three calls and the builder. */
class ExecutionTimeoutsFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);
    static final Duration HALF_AN_HOUR = Duration.ofMinutes(30);

    @RegisterExtension
    static final PostgresDatabase db = new PostgresDatabase();

    @Test
    void setExecutionTimeout_halfAnHourForTheType_theRunGetsADeadlineHalfAnHourAfterItsStart() {
        // Arrange
        Instant start = Instant.parse("2026-12-12T09:00:00Z");
        AtomicReference<Instant> deadline = new AtomicReference<>();
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .clock(new MutableClock(start))
                .register(GREET_TYPE, (ctx, greeting) -> deadline.set(ctx.getDeadline()))
                .build()) {
            pendenz.setExecutionTimeout(GREET_TYPE, HALF_AN_HOUR);
            pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));

            // Act
            pendenz.runPending();

            // Assert
            assertThat(deadline.get()).isEqualTo(start.plus(HALF_AN_HOUR));
        }
    }

    @Test
    void readExecutionTimeouts_typeWithATimeout_listsTheRowAsUsable() {
        try (PendenzJava<Long> pendenz = inMemory()) {
            // Arrange
            pendenz.setExecutionTimeout(GREET_TYPE, HALF_AN_HOUR);

            // Act
            List<ExecutionTimeoutSetting> listed = pendenz.readExecutionTimeouts();

            // Assert
            assertThat(listed).hasSize(1);
            assertThat(listed.get(0).getTaskType()).isEqualTo("greet");
            assertThat(listed.get(0).getTimeout()).isEqualTo(HALF_AN_HOUR);
            assertThat(listed.get(0).isUsable()).isTrue();
        }
    }

    @Test
    void removeExecutionTimeout_typeWithARow_trueAndTheRowIsGone() {
        try (PendenzJava<Long> pendenz = inMemory()) {
            // Arrange
            pendenz.setExecutionTimeout(GREET_TYPE, HALF_AN_HOUR);

            // Act
            boolean removed = pendenz.removeExecutionTimeout("greet");

            // Assert
            assertThat(removed).isTrue();
            assertThat(pendenz.readExecutionTimeouts()).isEmpty();
        }
    }

    @Test
    void builder_executionTimeoutsInATableOfTheApplication_setExecutionTimeoutWritesItsRowThere() {
        // Arrange
        TaskTable<Long> table = db.createTable();
        ExecutionTimeoutTable timeouts = new ExecutionTimeoutTable(table.getName() + "_timeout");
        db.sql(PostgresDdlGenerator.createExecutionTimeoutTable(timeouts));
        try (PendenzJava<Long> pendenz = PendenzJava.builder(table)
                .dataSource(db.getDataSource())
                .enableExecutionTimeouts(timeouts)
                .register(GREET_TYPE, (ctx, greeting) -> {})
                .build()) {

            // Act
            pendenz.setExecutionTimeout(GREET_TYPE, HALF_AN_HOUR);

            // Assert
            String halfAnHour = "execution_timeout = interval '30 minutes'";
            String rows = "SELECT count(*) FROM \"" + timeouts.getName() + "\" WHERE " + halfAnHour;
            assertThat(db.count(rows)).isEqualTo(1);
        }
    }

    @Test
    void builder_executionTimeoutsWithoutATable_theQueueUsesTheDefaultTable() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .dataSource(db.getDataSource())
                .enableExecutionTimeouts()
                .register(GREET_TYPE, (ctx, greeting) -> {})
                .build()) {

            ExecutionTimeoutTable table = pendenz.asKotlin().getQueueSchema().getExecutionTimeouts();

            assertThat(table.getName()).isEqualTo("pendenz_execution_timeout");
        }
    }

    private static PendenzJava<Long> inMemory() {
        return PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, greeting) -> {}).build();
    }
}
