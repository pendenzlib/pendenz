package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.EnqueueOptions;
import io.github.pendenzlib.DuplicateKeyAction;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import org.junit.jupiter.api.Test;

/** A task type built in Java whose repeat enqueue replaces the waiting task (ADR 0044). */
class DuplicateKeyFromJavaTest {

    @Test
    void enqueue_keyTakenByWaitingTaskOfReplacingType_returnsItsIdWithTheNewPayload() {
        TaskType<Greeting> greetType = TaskType.builder("greet", GreetingCodec.INSTANCE)
                .duplicateKeyAction(DuplicateKeyAction.REPLACE)
                .build();
        try (PendenzJava<Long> pendenz =
                PendenzJava.builder().inMemory().register(greetType, (ctx, p) -> {}).build()) {
            // Arrange
            EnqueueOptions<Long> keyed = EnqueueOptions.<Long>builder().idempotencyKey("welcome-42").build();
            Long first = pendenz.enqueue(greetType, new Greeting("Ada"), keyed);

            // Act
            Long repeat = pendenz.enqueue(greetType, new Greeting("Ada Lovelace"), keyed);

            // Assert
            assertThat(repeat).isEqualTo(first);
            assertThat(pendenz.find(first).orElseThrow().getPayload().get("payload").toString())
                    .contains("Ada Lovelace");
        }
    }
}
