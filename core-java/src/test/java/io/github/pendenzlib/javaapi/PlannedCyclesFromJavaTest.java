package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.pendenzlib.cycle.CyclePlan;
import io.github.pendenzlib.cycle.CycleRecord;
import io.github.pendenzlib.cycle.CycleResource;
import io.github.pendenzlib.cycle.CycleStatus;
import io.github.pendenzlib.cycle.CycleTaskDefinition;
import io.github.pendenzlib.cycle.PlanOptions;
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.WorkerOptions;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.resource.TaskResourceAssignment;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import java.time.temporal.ChronoUnit;

/** Planned cycles from Java (ADR 0057): a source as a lambda, a plan, its change, the pass of a worker. */
class PlannedCyclesFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);
    static final List<Greeting> GUESTS = List.of(new Greeting("Ada"), new Greeting("Bob"));

    private static PendenzJava<Long> queue() {
        return PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, (ctx, p) -> {})
                .cycleSource(GREET_TYPE, cycle -> CyclePlan.of(CycleTaskDefinition.of(GUESTS)))
                .build();
    }

    @Test
    void plan_noConditions_thePassStartsItWithTheTasksOfTheLambda() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Long id = pendenz.cycles().plan(GREET_TYPE, PlanOptions.<Long>builder().description("welcome mails").build());
            CycleRecord<Long> planned = pendenz.cycles().find(id).orElseThrow();

            // Act
            pendenz.runMaintenance();

            // Assert
            CycleRecord<Long> started = pendenz.cycles().find(id).orElseThrow();
            assertThat(planned.getStatus()).isEqualTo(CycleStatus.PLANNED);
            assertThat(planned.getStartedAt()).isNull();
            assertThat(started.getStatus()).isEqualTo(CycleStatus.ACTIVE);
            assertThat(started.getStartedAt()).isNotNull();
            assertThat(pendenz.cycles().readProgress(id)).containsEntry(TaskStatus.PENDING, 2);
        }
    }

    @Test
    void plan_typeWithAFixedResourceAndNoneInThePlan_taskHasNoResource() {
        // Arrange
        TaskType<Greeting> type = GREET_TYPE.toBuilder().resource(TaskResourceAssignment.fixed("mail-server")).build();
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(type, (ctx, p) -> {})
                .cycleSource(type, cycle -> new CyclePlan<>(CycleTaskDefinition.of(GUESTS), 0, CycleResource.none()))
                .build()) {
            pendenz.cycles().plan(type);

            // Act
            pendenz.runMaintenance();

            // Assert
            assertThat(pendenz.readTasks()).hasSize(2).allSatisfy(task -> assertThat(task.getResource()).isNull());
        }
    }

    @Test
    void plan_afterACancelledCycleWithFinished_staysPlanned() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Long first = pendenz.cycles().start(GREET_TYPE, CycleTaskDefinition.of(GUESTS));
            Long second = pendenz.cycles().plan(
                    GREET_TYPE, PlanOptions.<Long>builder().predecessorId(first).awaitedPredecessorEnd(AwaitedPredecessorEnd.FINISHED).build());
            pendenz.cycles().cancel(first);

            // Act
            pendenz.runMaintenance();

            // Assert
            CycleRecord<Long> cycle = pendenz.cycles().find(second).orElseThrow();
            assertThat(cycle.getStatus()).isEqualTo(CycleStatus.PLANNED);
            assertThat(cycle.getPredecessorId()).isEqualTo(first);
            assertThat(cycle.getAwaitedPredecessorEnd()).isEqualTo(AwaitedPredecessorEnd.FINISHED);
        }
    }

    @Test
    void plan_afterACancelledCycleWithAny_starts() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Long first = pendenz.cycles().start(GREET_TYPE, CycleTaskDefinition.of(GUESTS));
            Long second =
                    pendenz.cycles().plan(GREET_TYPE, PlanOptions.<Long>builder().predecessorId(first).awaitedPredecessorEnd(AwaitedPredecessorEnd.ANY).build());
            pendenz.cycles().cancel(first);

            // Act
            pendenz.runMaintenance();

            // Assert
            assertThat(pendenz.cycles().find(second).orElseThrow().getStatus()).isEqualTo(CycleStatus.ACTIVE);
        }
    }

    @Test
    void plan_pausedThroughTheBuilder_thePassLeavesItUntilItIsResumed() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Long id = pendenz.cycles().plan(GREET_TYPE, PlanOptions.<Long>builder().paused(true).build());
            pendenz.runMaintenance();
            CycleRecord<Long> paused = pendenz.cycles().find(id).orElseThrow();

            // Act
            boolean resumed = pendenz.cycles().resume(id);
            pendenz.runMaintenance();

            // Assert
            assertThat(paused.getStatus()).isEqualTo(CycleStatus.PLANNED);
            assertThat(paused.getPaused()).isTrue();
            assertThat(resumed).isTrue();
            assertThat(pendenz.cycles().find(id).orElseThrow().getStatus()).isEqualTo(CycleStatus.ACTIVE);
        }
    }

    @Test
    void pause_plannedCycle_staysPlannedWithTheMark() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Instant later = Instant.now().plus(1, ChronoUnit.HOURS);
            Long id = pendenz.cycles().plan(GREET_TYPE, PlanOptions.<Long>builder().startsAt(later).build());

            boolean paused = pendenz.cycles().pause(id, "ada");

            // Assert
            CycleRecord<Long> cycle = pendenz.cycles().find(id).orElseThrow();
            assertThat(paused).isTrue();
            assertThat(cycle.getStatus()).isEqualTo(CycleStatus.PLANNED);
            assertThat(cycle.getPaused()).isTrue();
        }
    }

    @Test
    void replan_startTimeAnHourAhead_theCycleStaysPlannedWithThatTime() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Long id = pendenz.cycles().plan(GREET_TYPE);
            Instant later = Instant.now().plus(Duration.ofHours(1));

            // Act
            boolean changed = pendenz.cycles().replan(id, later, null, null);

            // Assert
            pendenz.runMaintenance();
            CycleRecord<Long> cycle = pendenz.cycles().find(id).orElseThrow();
            assertThat(changed).isTrue();
            assertThat(cycle.getStatus()).isEqualTo(CycleStatus.PLANNED);
            assertThat(cycle.getStartsAt()).isEqualTo(later);
        }
    }

    @Test
    void replan_noConditionsForACycleThatWaits_thePassStartsIt() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Instant later = Instant.now().plus(Duration.ofHours(1));
            Long id = pendenz.cycles().plan(GREET_TYPE, PlanOptions.<Long>builder().startsAt(later).build());

            // Act
            pendenz.cycles().replan(id, null, null, null);

            // Assert
            pendenz.runMaintenance();
            assertThat(pendenz.cycles().find(id).orElseThrow().getStatus()).isEqualTo(CycleStatus.ACTIVE);
        }
    }

    @Test
    void startWorker_cycleIntervalOf50MsAndNoMaintenance_startsAPlannedCycle() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Long id = pendenz.cycles().plan(GREET_TYPE);
            WorkerOptions options = WorkerOptions.builder()
                    .pollInterval(Duration.ofMillis(20))
                    .maintenanceInterval(Duration.ZERO)
                    .cycleInterval(Duration.ofMillis(50))
                    .build();

            // Act
            pendenz.startWorker(options);

            // Assert
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(pendenz.cycles().find(id).orElseThrow().getStartedAt()).isNotNull());
        }
    }

    @Test
    void plan_everyAttributeThroughTheBuilder_theCycleRecordHasEachOfThem() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Long first = pendenz.cycles().start(GREET_TYPE, CycleTaskDefinition.of(GUESTS));
            Instant nextWeek = Instant.now().plus(Duration.ofDays(7)).truncatedTo(ChronoUnit.MILLIS);
            PlanOptions<Long> options = PlanOptions.<Long>builder()
                    .startsAt(nextWeek)
                    .predecessorId(first)
                    .awaitedPredecessorEnd(AwaitedPredecessorEnd.ANY)
                    .description("reminders")
                    .createdBy("marketing")
                    .id(901L)
                    .build();

            // Act
            Long id = pendenz.cycles().plan(GREET_TYPE, options);

            // Assert
            CycleRecord<Long> cycle = pendenz.cycles().find(id).orElseThrow();
            assertThat(cycle.getId()).isEqualTo(901L);
            assertThat(cycle.getStartsAt()).isEqualTo(nextWeek);
            assertThat(cycle.getPredecessorId()).isEqualTo(first);
            assertThat(cycle.getAwaitedPredecessorEnd()).isEqualTo(AwaitedPredecessorEnd.ANY);
            assertThat(cycle.getDescription()).isEqualTo("reminders");
            assertThat(cycle.getCreatedBy()).isEqualTo("marketing");
        }
    }
}
