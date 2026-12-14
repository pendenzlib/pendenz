package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.cycle.CyclePlan;
import io.github.pendenzlib.cycle.CycleRecord;
import io.github.pendenzlib.cycle.CycleRecurrence;
import io.github.pendenzlib.cycle.CycleRecurrenceSetting;
import io.github.pendenzlib.cycle.CycleStatus;
import io.github.pendenzlib.cycle.CycleTasks;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Recurring cycles from Java (ADR 0059): the rules, the three calls of the facade and the builder. */
class RecurringCyclesFromJavaTest {

    static final TaskType<Greeting> GREET = new TaskType<>("greet", GreetingCodec.INSTANCE);
    static final List<Greeting> GUESTS = List.of(new Greeting("Ada"), new Greeting("Bob"));
    static final CycleRecurrence EVERY_TWO_HOURS = CycleRecurrence.afterEnd(Duration.ofHours(2));

    private static PendenzJava.Builder<Long> builder() {
        return PendenzJava.builder()
                .inMemory()
                .register(GREET, (ctx, p) -> {})
                .cycleSource(GREET, cycle -> CyclePlan.of(CycleTasks.of(GUESTS)));
    }

    @Test
    void setCycleRecurrence_afterEndOfTwoHours_thePassPlansAndStartsACycleOfTheRecurrence() {
        try (PendenzJava<Long> pendenz = builder().build()) {
            // Arrange
            pendenz.setCycleRecurrence(GREET, EVERY_TWO_HOURS);

            // Act
            pendenz.runMaintenance();

            // Assert
            CycleRecord<Long> cycle = pendenz.findCycle(1L).orElseThrow();
            assertThat(cycle.getStatus()).isEqualTo(CycleStatus.ACTIVE);
            assertThat(cycle.getCreatedBy()).isEqualTo("recurrence:greet");
        }
    }

    @Test
    void setCycleRecurrence_cronWithAZoneSwitchedOff_thePassPlansNothing() {
        try (PendenzJava<Long> pendenz = builder().build()) {
            // Arrange
            pendenz.setCycleRecurrence(GREET, CycleRecurrence.cron("0 3 * * *", ZoneId.of("Europe/Berlin")), false);

            // Act
            pendenz.runMaintenance();

            // Assert
            assertThat(pendenz.findCycle(1L)).isEmpty();
        }
    }

    @Test
    void cycleRecurrences_cronWithoutAZone_listsTheRowWithItsRuleInUtc() {
        try (PendenzJava<Long> pendenz = builder().build()) {
            // Arrange
            pendenz.setCycleRecurrence(GREET, CycleRecurrence.cron("0 3 * * *"));

            // Act
            List<CycleRecurrenceSetting> listed = pendenz.cycleRecurrences();

            // Assert
            assertThat(listed).hasSize(1);
            assertThat(listed.get(0).getType()).isEqualTo("greet");
            assertThat(listed.get(0).recurrence()).isEqualTo(CycleRecurrence.cron("0 3 * * *", ZoneOffset.UTC));
        }
    }

    @Test
    void removeCycleRecurrence_typeWithARow_trueAndTheRowIsGone() {
        try (PendenzJava<Long> pendenz = builder().build()) {
            // Arrange
            pendenz.setCycleRecurrence(GREET, EVERY_TWO_HOURS);

            // Act
            boolean removed = pendenz.removeCycleRecurrence("greet");

            // Assert
            assertThat(removed).isTrue();
            assertThat(pendenz.cycleRecurrences()).isEmpty();
        }
    }

    @Test
    void builder_recurrenceDeclared_theFirstPassInsertsItsRowAndPlans() {
        try (PendenzJava<Long> pendenz =
                builder().cycleRecurrence(GREET, EVERY_TWO_HOURS).build()) {
            // Act
            pendenz.runMaintenance();

            // Assert
            assertThat(pendenz.cycleRecurrences()).hasSize(1);
            assertThat(pendenz.findCycle(1L)).isPresent();
        }
    }

    @Test
    void builder_recurrenceDeclaredSwitchedOff_theFirstPassInsertsItsRowAndPlansNothing() {
        try (PendenzJava<Long> pendenz =
                builder().cycleRecurrence(GREET, EVERY_TWO_HOURS, false).build()) {
            // Act
            pendenz.runMaintenance();

            // Assert
            assertThat(pendenz.cycleRecurrences().get(0).getEnabled()).isFalse();
            assertThat(pendenz.findCycle(1L)).isEmpty();
        }
    }
}
