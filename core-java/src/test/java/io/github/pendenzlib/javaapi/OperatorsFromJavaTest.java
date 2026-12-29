package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.NoRetryPolicy;
import io.github.pendenzlib.resource.ResourceLimit;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.listener.QueueOperation;
import io.github.pendenzlib.listener.OperatorMove;
import io.github.pendenzlib.listener.TaskListener;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** What an operator does to tasks and resources, from Java (ADR 0018). */
class OperatorsFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE =
            new TaskType<>("greet", GreetingCodec.INSTANCE, NoRetryPolicy.INSTANCE);

    @Test
    void operatorMove_builtInTheTestOfAListener_theListenerHandlesIt() {
        // Arrange
        List<String> heard = new CopyOnWriteArrayList<>();
        TaskListener<Long> listener = new TaskListener<>() {
            @Override
            public void onOperatorMove(OperatorMove<Long> move) {
                heard.add(move.getOperation() + " of " + move.getTaskType() + " by " + move.getActor());
            }
        };
        OperatorMove<Long> move = new OperatorMove<>(
                7L, "greet", QueueOperation.RESTART, TaskStatus.FAILED, TaskStatus.PENDING, "ada", "mail server is back");

        // Act
        listener.onOperatorMove(move);

        // Assert
        assertThat(heard).containsExactly("RESTART of greet by ada");
    }

    @Test
    void restart_failedTask_runsAgainAndSucceeds() {
        // Arrange: Mallory fails the first time only
        boolean[] failed = {false};
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {
                    if (!failed[0]) {
                        failed[0] = true;
                        throw new IllegalStateException("mail server down");
                    }
                }).build()) {
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Mallory"));
            pendenz.runPending();

            // Act
            boolean restarted = pendenz.restart(id, "ops");

            // Assert
            assertThat(restarted).isTrue();
            pendenz.runPending();
            assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.SUCCEEDED);
        }
    }

    @Test
    void holdThenComplete_pendingTask_endsSucceededWithoutRunning() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {
                    throw new AssertionError("must not run");
                }).build()) {
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));
            pendenz.hold(id, "ticket #123");

            // Act
            boolean completed = pendenz.complete(id);

            // Assert
            assertThat(completed).isTrue();
            assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.SUCCEEDED);
        }
    }

    @Test
    void cancel_pendingTask_isCancelledAndNeverRuns() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {
                    throw new AssertionError("must not run");
                }).build()) {
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Bob"));

            // Act
            boolean cancelled = pendenz.cancel(id);

            // Assert
            assertThat(cancelled).isTrue();
            assertThat(pendenz.runPending()).isZero();
            assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.CANCELLED);
        }
    }

    @Test
    void setLimit_setThenRemoved_limitsListTheChange() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {
            pendenz.resources().setLimit("mail-server", 2);

            // Act
            boolean removed = pendenz.resources().removeLimit("mail-server");

            // Assert
            assertThat(removed).isTrue();
            assertThat(pendenz.resources().readLimits()).doesNotContain(new ResourceLimit("mail-server", 2));
        }
    }
}
