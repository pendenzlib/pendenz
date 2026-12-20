package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.listener.LastErrorFormatter;
import io.github.pendenzlib.NoRetryPolicy;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import org.junit.jupiter.api.Test;

/** A last error formatter written in Java decides what a failed attempt leaves in last_error (ADR 0043). */
class LastErrorFormatterFromJavaTest {

    @Test
    void lastErrorFormatter_lambdaNamingTypeAndClass_isStoredAsLastError() {
        TaskType<Greeting> greetType = new TaskType<>("greet", GreetingCodec.INSTANCE, NoRetryPolicy.INSTANCE);
        LastErrorFormatter typeAndClass =
                (context, error) -> context.getType() + ": " + error.getClass().getSimpleName();
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .lastErrorFormatter(typeAndClass)
                .register(greetType, (ctx, p) -> {
                    throw new IllegalStateException("smtp password rejected for " + p.name());
                })
                .build()) {
            // Arrange
            Long id = pendenz.enqueue(greetType, new Greeting("Ada"));

            // Act
            pendenz.runPending();

            // Assert
            assertThat(pendenz.find(id).orElseThrow().getLastError()).isEqualTo("greet: IllegalStateException");
        }
    }
}
