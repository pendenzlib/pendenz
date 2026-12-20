package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.payload.PayloadCodec;
import io.github.pendenzlib.TaskRecord;
import io.github.pendenzlib.TaskResultConfig;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.TaskResultVerdict;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import org.junit.jupiter.api.Test;

/** A result handler with a validator, written in Java. */
class ResultsFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);

    /** The result is a plain string; a hand-written codec quotes it as JSON. */
    static final PayloadCodec<String> TEXT = new PayloadCodec<>() {
        @Override
        public String encode(String payload) {
            return "\"" + payload + "\"";
        }

        @Override
        public String decode(String text) {
            return text.substring(1, text.length() - 1);
        }
    };

    static final TaskResultConfig<Greeting, String> POLITE = new TaskResultConfig<>(TEXT, (greeting, reply) ->
            reply.startsWith("Dear") ? TaskResultVerdict.accept() : TaskResultVerdict.reject("not polite: " + reply));

    @Test
    void resultHandler_politeReply_succeedsWithTheResultStored() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, POLITE, (ctx, g) -> "Dear " + g.name())
                .build()) {
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));

            pendenz.runPending();

            // Assert
            assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.SUCCEEDED);
            assertThat(pendenz.find(id).orElseThrow().getResult()).isEqualTo("\"Dear Ada\"");
        }
    }

    @Test
    void resultHandler_rudeReply_rejectedWithTheReason() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, POLITE, (ctx, g) -> "Hey " + g.name())
                .build()) {
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Bob"));

            pendenz.runPending();

            // Assert
            assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.FAILED);
            assertThat(pendenz.find(id).orElseThrow().getStatusReason()).isEqualTo("not polite: Hey Bob");
        }
    }

    @Test
    void resultHandler_returnsNull_failsTheAttemptNamingTheType() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, POLITE, (ctx, g) -> null)
                .build()) {
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Cleo"));

            pendenz.runPending();

            // Assert
            TaskRecord<Long> task = pendenz.find(id).orElseThrow();
            assertThat(task.getStatus()).isEqualTo(TaskStatus.SCHEDULED);
            assertThat(task.getLastError()).contains("'greet'", "returned null", "return a result");
        }
    }
}
