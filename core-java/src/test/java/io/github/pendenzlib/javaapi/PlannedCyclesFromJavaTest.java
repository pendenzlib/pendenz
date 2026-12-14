package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.pendenzlib.cycle.CyclePlan;
import io.github.pendenzlib.cycle.CycleRecord;
import io.github.pendenzlib.cycle.CycleStatus;
import io.github.pendenzlib.cycle.CycleTasks;
import io.github.pendenzlib.cycle.PredecessorEnd;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.WorkerOptions;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Planned cycles from Java (ADR 0057): a source as a lambda, a plan, its change, the pass of a worker. */
class PlannedCyclesFromJavaTest {

    static final TaskType<Greeting> GREET = new TaskType<>("greet", GreetingCodec.INSTANCE);
    static final List<Greeting> GUESTS = List.of(new Greeting("Ada"), new Greeting("Bob"));

    private static PendenzJava<Long> queue() {
        return PendenzJava.builder()
                .inMemory()
                .register(GREET, (ctx, p) -> {})
                .cycleSource(GREET, cycle -> CyclePlan.of(CycleTasks.of(GUESTS)))
                .build();
    }

    @Test
    void planCycle_noConditions_thePassStartsItWithTheTasksOfTheLambda() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Long id = pendenz.planCycle(GREET, PlanOptions.<Long>defaults().description("welcome mails"));
            CycleRecord<Long> planned = pendenz.findCycle(id).orElseThrow();

            // Act
            pendenz.runMaintenance();

            // Assert
            CycleRecord<Long> started = pendenz.findCycle(id).orElseThrow();
            assertThat(planned.getStatus()).isEqualTo(CycleStatus.PLANNED);
            assertThat(planned.getStartedAt()).isNull();
            assertThat(started.getStatus()).isEqualTo(CycleStatus.ACTIVE);
            assertThat(started.getStartedAt()).isNotNull();
            assertThat(pendenz.cycleProgress(id)).containsEntry(TaskStatus.PENDING, 2);
        }
    }

    @Test
    void planCycle_afterACancelledCycleWithFinished_staysPlanned() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Long first = pendenz.startCycle(GREET, CycleTasks.of(GUESTS));
            Long second = pendenz.planCycle(
                    GREET, PlanOptions.<Long>defaults().startsAfter(first, PredecessorEnd.FINISHED));
            pendenz.cancelCycle(first);

            // Act
            pendenz.runMaintenance();

            // Assert
            CycleRecord<Long> cycle = pendenz.findCycle(second).orElseThrow();
            assertThat(cycle.getStatus()).isEqualTo(CycleStatus.PLANNED);
            assertThat(cycle.getStartsAfter()).isEqualTo(first);
            assertThat(cycle.getStartsAfterEnd()).isEqualTo(PredecessorEnd.FINISHED);
        }
    }

    @Test
    void planCycle_afterACancelledCycleWithAny_starts() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Long first = pendenz.startCycle(GREET, CycleTasks.of(GUESTS));
            Long second =
                    pendenz.planCycle(GREET, PlanOptions.<Long>defaults().startsAfter(first, PredecessorEnd.ANY));
            pendenz.cancelCycle(first);

            // Act
            pendenz.runMaintenance();

            // Assert
            assertThat(pendenz.findCycle(second).orElseThrow().getStatus()).isEqualTo(CycleStatus.ACTIVE);
        }
    }

    @Test
    void replanCycle_startTimeAnHourAhead_theCycleStaysPlannedWithThatTime() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Long id = pendenz.planCycle(GREET);
            Instant later = Instant.now().plus(Duration.ofHours(1));

            // Act
            boolean changed = pendenz.replanCycle(id, later, null, null);

            // Assert
            pendenz.runMaintenance();
            CycleRecord<Long> cycle = pendenz.findCycle(id).orElseThrow();
            assertThat(changed).isTrue();
            assertThat(cycle.getStatus()).isEqualTo(CycleStatus.PLANNED);
            assertThat(cycle.getStartsAt()).isEqualTo(later);
        }
    }

    @Test
    void replanCycle_noConditionsForACycleThatWaits_thePassStartsIt() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Instant later = Instant.now().plus(Duration.ofHours(1));
            Long id = pendenz.planCycle(GREET, PlanOptions.<Long>defaults().startsAt(later));

            // Act
            pendenz.replanCycle(id, null, null, null);

            // Assert
            pendenz.runMaintenance();
            assertThat(pendenz.findCycle(id).orElseThrow().getStatus()).isEqualTo(CycleStatus.ACTIVE);
        }
    }

    @Test
    void startWorker_cycleIntervalOf50MsAndNoMaintenance_startsAPlannedCycle() {
        try (PendenzJava<Long> pendenz = queue()) {
            // Arrange
            Long id = pendenz.planCycle(GREET);
            WorkerOptions options = WorkerOptions.builder()
                    .pollInterval(Duration.ofMillis(20))
                    .maintenanceInterval(Duration.ZERO)
                    .cycleInterval(Duration.ofMillis(50))
                    .build();

            // Act
            pendenz.startWorker(options);

            // Assert
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(pendenz.findCycle(id).orElseThrow().getStartedAt()).isNotNull());
        }
    }
}
