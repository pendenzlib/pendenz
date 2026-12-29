package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.Backlog;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Reading the backlog from Java. */
class BacklogFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);

    @Test
    void readBacklog_twoPendingTasks_countsTwoPendingForTheType() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, (ctx, p) -> {})
                .build()) {
            // Arrange
            pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));
            pendenz.enqueue(GREET_TYPE, new Greeting("Grace"));

            // Act
            List<Backlog> backlog = pendenz.readBacklog();

            // Assert
            assertThat(backlog).extracting(Backlog::getTaskType).containsExactly("greet");
            assertThat(backlog.get(0).getCount(TaskStatus.PENDING)).isEqualTo(2L);
        }
    }
}
