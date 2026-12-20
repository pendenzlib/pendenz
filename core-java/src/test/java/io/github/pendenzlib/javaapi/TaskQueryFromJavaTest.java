package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.EnqueueOptions;
import io.github.pendenzlib.cycle.CycleOptions;
import io.github.pendenzlib.cycle.CycleTaskDefinition;
import io.github.pendenzlib.TaskQuery;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.TaskRecord;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Querying tasks from Java, with the overloads a Java caller sees. */
class TaskQueryFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);

    @Test
    void readTasks_filteredByCreatorAndStatus_returnsOnlyThatCreatorsPendingTasks() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, (ctx, p) -> {})
                .build()) {
            // Arrange
            Long own = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"), EnqueueOptions.<Long>builder().createdBy("ticket-agent").build());
            pendenz.enqueue(GREET_TYPE, new Greeting("Grace"), EnqueueOptions.<Long>builder().createdBy("billing-clerk").build());
            TaskQuery query = new TaskQuery("ticket-agent", Set.of(), Set.of(TaskStatus.PENDING));

            // Act
            List<TaskRecord<Long>> found = pendenz.readTasks(query);

            // Assert
            assertThat(found).extracting(TaskRecord::getId).containsExactly(own);
        }
    }

    @Test
    void readTasks_builderWithTypeStatusAndCreator_returnsOnlyThatCreatorsPendingTasks() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, (ctx, p) -> {})
                .build()) {
            // Arrange
            Long own = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"), EnqueueOptions.<Long>builder().createdBy("ticket-agent").build());
            pendenz.enqueue(GREET_TYPE, new Greeting("Grace"), EnqueueOptions.<Long>builder().createdBy("billing-clerk").build());
            TaskQuery query = TaskQuery.builder()
                    .types("greet")
                    .statuses(TaskStatus.PENDING)
                    .createdBy("ticket-agent")
                    .limit(10)
                    .build();

            // Act
            List<TaskRecord<Long>> found = pendenz.readTasks(query);

            // Assert
            assertThat(found).extracting(TaskRecord::getId).containsExactly(own);
        }
    }

    @Test
    void readTasks_builderWithCycle_returnsOnlyTheTasksOfThatCycle() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, (ctx, p) -> {})
                .build()) {
            // Arrange
            List<Greeting> guests = List.of(new Greeting("Ada"), new Greeting("Bob"));
            Long welcome = pendenz.cycles().start(GREET_TYPE, CycleTaskDefinition.of(guests), new CycleOptions<>());
            pendenz.enqueue(GREET_TYPE, new Greeting("Grace"));

            // Act
            List<TaskRecord<Long>> found = pendenz.readTasks(TaskQuery.builder().cycle(welcome).build());

            // Assert
            assertThat(found).hasSize(2).allSatisfy(task -> assertThat(task.getLane()).isEqualTo("cycle:" + welcome));
        }
    }

    @Test
    void readTasks_secondPageAfterTheFirst_returnsTheOlderTask() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, (ctx, p) -> {})
                .build()) {
            // Arrange
            Long older = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));
            pendenz.enqueue(GREET_TYPE, new Greeting("Bob"));
            TaskQuery onePerPage = new TaskQuery(null, Set.of(), Set.of(), null, 1);
            List<TaskRecord<Long>> first = pendenz.readTasks(onePerPage);

            // Act
            List<TaskRecord<Long>> second = pendenz.readTasks(onePerPage.continueAfter(first.get(0)));

            // Assert
            assertThat(second).extracting(TaskRecord::getId).containsExactly(older);
        }
    }
}
