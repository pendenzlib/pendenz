package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.EnqueueOptions;
import io.github.pendenzlib.TaskQuery;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.TaskRecord;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** A follow-up enqueued from a blocking handler, with the short call Java has (ADR 0019). */
class FollowUpsFromJavaTest {

    static final TaskType<Greeting> WELCOME_TYPE = new TaskType<>("welcome", GreetingCodec.INSTANCE);
    static final TaskType<Greeting> REMIND_TYPE = new TaskType<>("remind", GreetingCodec.INSTANCE);

    @Test
    void enqueue_onTheContextWithTypeAndPayloadOnly_followUpInheritsTheParentsLane() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(WELCOME_TYPE, (ctx, p) -> ctx.enqueue(REMIND_TYPE, new Greeting(p.name())))
                .register(REMIND_TYPE, (ctx, p) -> {})
                .build()) {
            pendenz.enqueue(WELCOME_TYPE, new Greeting("Ada"), EnqueueOptions.<Long>builder().lane("tenant-a").build());

            // Act
            pendenz.runPending();

            // Assert
            List<TaskRecord<Long>> reminders = pendenz.readTasks(new TaskQuery(null, Set.of("remind")));
            assertThat(reminders).singleElement().extracting(TaskRecord::getLane).isEqualTo("tenant-a");
        }
    }

    @Test
    void enqueue_onTheContextWithALambda_followUpHasWhatTheLambdaSetsAndInheritsTheRest() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(WELCOME_TYPE, (ctx, p) -> ctx.enqueue(REMIND_TYPE, new Greeting(p.name()), o -> o.priority(4)))
                .register(REMIND_TYPE, (ctx, p) -> {})
                .build()) {
            pendenz.enqueue(WELCOME_TYPE, new Greeting("Ada"), EnqueueOptions.<Long>builder().lane("tenant-a").build());

            // Act
            pendenz.runPending();

            // Assert
            TaskRecord<Long> reminder = pendenz.readTasks(new TaskQuery(null, Set.of("remind"))).get(0);
            assertThat(reminder.getPriority()).isEqualTo(4);
            assertThat(reminder.getLane()).isEqualTo("tenant-a");
        }
    }
}
