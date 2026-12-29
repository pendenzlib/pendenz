package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.cycle.CycleEvent;
import io.github.pendenzlib.cycle.CycleOptions;
import io.github.pendenzlib.cycle.CycleQuery;
import io.github.pendenzlib.cycle.CycleResource;
import io.github.pendenzlib.cycle.CycleStatus;
import io.github.pendenzlib.cycle.CycleTaskDefinition;
import io.github.pendenzlib.TaskQuery;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.TaskRecord;
import io.github.pendenzlib.listener.QueueOperation;
import io.github.pendenzlib.listener.TaskListener;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import io.github.pendenzlib.cycle.CycleRecord;
import io.github.pendenzlib.resource.TaskResourceAssignment;

/** A cycle from Java: start from a list, run, pause, resume, finish. */
class CyclesFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);

    @Test
    void start_listOfPayloads_runsThemAndMaintenanceFinishesTheCycle() {
        // Arrange
        List<String> greeted = new CopyOnWriteArrayList<>();
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, (ctx, p) -> greeted.add(p.name()))
                .build()) {
            List<Greeting> guests = List.of(new Greeting("Ada"), new Greeting("Bob"));
            Long id = pendenz.cycles().start(GREET_TYPE, CycleTaskDefinition.of(guests), CycleOptions.<Long>builder().description("welcome mails").build());

            // Act
            pendenz.runPending();
            pendenz.runMaintenance();

            // Assert
            assertThat(greeted).containsExactlyInAnyOrder("Ada", "Bob");
            assertThat(pendenz.cycles().readProgress(id)).containsEntry(TaskStatus.SUCCEEDED, 2);
            assertThat(pendenz.cycles().find(id).orElseThrow().getStatus()).isEqualTo(CycleStatus.FINISHED);
        }
    }

    @Test
    void handler_taskOfACycle_contextNamesTheIdOfTheCycle() {
        // Arrange
        List<Long> seen = new CopyOnWriteArrayList<>();
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, (ctx, p) -> seen.add(ctx.getCycleId()))
                .build()) {
            Long id = pendenz.cycles().start(GREET_TYPE, CycleTaskDefinition.of(List.of(new Greeting("Ada"))));

            // Act
            pendenz.runPending();

            // Assert
            assertThat(seen).containsExactly(id);
        }
    }

    @Test
    void cycleEvent_builtInTheTestOfAListener_theListenerHandlesIt() {
        // Arrange
        List<String> heard = new CopyOnWriteArrayList<>();
        TaskListener<Long> listener = new TaskListener<>() {
            @Override
            public void onCycleStarted(CycleEvent<Long> event) {
                heard.add(event.getTaskType() + " started with " + event.getTaskCount() + " tasks by " + event.getActor());
            }
        };
        CycleEvent<Long> event =
                new CycleEvent<>(7L, "greet", QueueOperation.START_CYCLE, null, CycleStatus.ACTIVE, "ada", 3, 0);

        // Act
        listener.onCycleStarted(event);

        // Assert
        assertThat(heard).containsExactly("greet started with 3 tasks by ada");
    }

    @Test
    void start_withIdResourceAndCorrelation_cycleAndTasksCarryThem() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {
            CycleOptions<Long> options = CycleOptions.<Long>builder()
                    .id(4711L)
                    .resource(CycleResource.fixed("mail-server"))
                    .correlationId("autumn-mailing").build();

            // Act
            Long id = pendenz.cycles().start(GREET_TYPE, CycleTaskDefinition.of(List.of(new Greeting("Dan"))), options);

            // Assert
            assertThat(id).isEqualTo(4711L);
            TaskRecord<Long> task = pendenz.readTasks(new TaskQuery(null, Set.of(), Set.of(), "autumn-mailing")).get(0);
            assertThat(task.getResource()).isEqualTo("mail-server");
        }
    }

    @Test
    void start_typeWithAFixedResourceAndNoneForTheCycle_taskHasNoResource() {
        TaskType<Greeting> type = GREET_TYPE.toBuilder().resource(TaskResourceAssignment.fixed("mail-server")).build();
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(type, (ctx, p) -> {}).build()) {
            CycleOptions<Long> options = CycleOptions.<Long>builder().resource(CycleResource.none()).build();

            pendenz.cycles().start(type, CycleTaskDefinition.of(List.of(new Greeting("Dan"))), options);

            assertThat(pendenz.readTasks().get(0).getResource()).isNull();
        }
    }

    @Test
    void cancel_activeCycle_cancelsItsWaitingTasks() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {
            Long id = pendenz.cycles().start(GREET_TYPE, CycleTaskDefinition.of(List.of(new Greeting("Eve"))));

            // Act
            boolean cancelled = pendenz.cycles().cancel(id);

            // Assert
            assertThat(cancelled).isTrue();
            assertThat(pendenz.cycles().readProgress(id)).containsEntry(TaskStatus.CANCELLED, 1);
        }
    }

    @Test
    void pause_activeCycle_setsItsWaitingTasksAside() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {
            Long id = pendenz.cycles().start(GREET_TYPE, CycleTaskDefinition.of(List.of(new Greeting("Cleo"))));

            boolean paused = pendenz.cycles().pause(id);

            // Assert
            assertThat(paused).isTrue();
            assertThat(pendenz.cycles().readProgress(id)).containsEntry(TaskStatus.ON_HOLD, 1);
        }
    }

    @Test
    void resume_pausedCycle_itsTasksAreDueAgain() {
        // Arrange
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {
            Long id = pendenz.cycles().start(GREET_TYPE, CycleTaskDefinition.of(List.of(new Greeting("Cleo"))));
            pendenz.cycles().pause(id);

            boolean resumed = pendenz.cycles().resume(id);

            // Assert
            assertThat(resumed).isTrue();
            assertThat(pendenz.cycles().readProgress(id)).containsEntry(TaskStatus.PENDING, 1);
        }
    }

    @Test
    void start_everyAttributeThroughTheBuilder_cycleAndTasksHaveEachOfThem() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {
            // Arrange
            CycleOptions<Long> options = CycleOptions.<Long>builder()
                    .description("autumn mailing")
                    .createdBy("marketing")
                    .priority(2)
                    .id(900L)
                    .resource(CycleResource.fixed("mail-server"))
                    .correlationId("autumn-2026")
                    .build();

            // Act
            Long id = pendenz.cycles().start(GREET_TYPE, CycleTaskDefinition.of(List.of(new Greeting("Eve"))), options);

            // Assert
            CycleRecord<Long> cycle = pendenz.cycles().find(id).orElseThrow();
            assertThat(cycle.getId()).isEqualTo(900L);
            assertThat(cycle.getDescription()).isEqualTo("autumn mailing");
            assertThat(cycle.getCreatedBy()).isEqualTo("marketing");
            TaskRecord<Long> task = pendenz.readTasks().get(0);
            assertThat(task.getPriority()).isEqualTo(2);
            assertThat(task.getResource()).isEqualTo("mail-server");
            assertThat(task.getCorrelationId()).isEqualTo("autumn-2026");
        }
    }

    @Test
    void read_builderWithTypeStatusAndCreator_returnsOnlyTheCycleThatMatchesAll() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, (ctx, p) -> {})
                .build()) {
            // Arrange
            CycleTaskDefinition<Greeting> guests = CycleTaskDefinition.of(List.of(new Greeting("Ada")));
            CycleOptions<Long> byOps = CycleOptions.<Long>builder().createdBy("ops").build();
            Long wanted = pendenz.cycles().start(GREET_TYPE, guests, byOps);
            Long paused = pendenz.cycles().start(GREET_TYPE, guests, byOps);
            pendenz.cycles().pause(paused);
            pendenz.cycles().start(GREET_TYPE, guests);
            CycleQuery query = CycleQuery.builder()
                    .types("greet")
                    .statuses(CycleStatus.ACTIVE)
                    .createdBy("ops")
                    .limit(20)
                    .build();

            // Act
            List<CycleRecord<Long>> found = pendenz.cycles().read(query);

            // Assert
            assertThat(found).extracting(CycleRecord::getId).containsExactly(wanted);
        }
    }

    @Test
    void read_withoutQuery_returnsBothCyclesNewestFirst() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, (ctx, p) -> {})
                .build()) {
            // Arrange
            CycleTaskDefinition<Greeting> guests = CycleTaskDefinition.of(List.of(new Greeting("Ada")));
            Long older = pendenz.cycles().start(GREET_TYPE, guests);
            Long newer = pendenz.cycles().start(GREET_TYPE, guests);

            // Act
            List<CycleRecord<Long>> found = pendenz.cycles().read();

            // Assert
            assertThat(found).extracting(CycleRecord::getId).containsExactly(newer, older);
        }
    }

    @Test
    void read_pageAfterTheNewerCycle_returnsTheOlder() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, (ctx, p) -> {})
                .build()) {
            // Arrange
            CycleTaskDefinition<Greeting> guests = CycleTaskDefinition.of(List.of(new Greeting("Ada")));
            Long older = pendenz.cycles().start(GREET_TYPE, guests);
            Long newer = pendenz.cycles().start(GREET_TYPE, guests);
            CycleRecord<Long> last = pendenz.cycles().find(newer).orElseThrow();
            CycleQuery nextPage = CycleQuery.builder().limit(1).build().continueAfter(last);

            // Act
            List<CycleRecord<Long>> found = pendenz.cycles().read(nextPage);

            // Assert
            assertThat(found).extracting(CycleRecord::getId).containsExactly(older);
        }
    }
}
