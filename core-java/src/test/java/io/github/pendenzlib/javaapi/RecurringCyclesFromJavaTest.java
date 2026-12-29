package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.cycle.CyclePlan;
import io.github.pendenzlib.cycle.CycleRecord;
import io.github.pendenzlib.cycle.CycleRecurrence;
import io.github.pendenzlib.cycle.CycleRecurrenceSetting;
import io.github.pendenzlib.cycle.CycleStatus;
import io.github.pendenzlib.cycle.CycleTaskDefinition;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Recurring cycles from Java (ADR 0059, ADR 0069): the rules, the three calls of the facade and the builder. */
class RecurringCyclesFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);
    static final List<Greeting> GUESTS = List.of(new Greeting("Ada"), new Greeting("Bob"));
    static final CycleRecurrence EVERY_TWO_HOURS = CycleRecurrence.afterEnd(Duration.ofHours(2));

    static final Instant FIRST_MONDAY = Instant.parse("2027-01-04T03:00:00Z");
    static final CycleRecurrence EVERY_SECOND_MONDAY = CycleRecurrence.atInterval(Duration.ofDays(14), FIRST_MONDAY);

    private static PendenzJava.Builder<Long> builder() {
        return PendenzJava.builder()
                .inMemory()
                .register(GREET_TYPE, (ctx, p) -> {})
                .cycleSource(GREET_TYPE, cycle -> CyclePlan.of(CycleTaskDefinition.of(GUESTS)));
    }

    @Test
    void setRecurrence_afterEndOfTwoHours_thePassPlansAndStartsACycleOfTheRecurrence() {
        try (PendenzJava<Long> pendenz = builder().build()) {
            // Arrange
            pendenz.cycles().setRecurrence(GREET_TYPE, EVERY_TWO_HOURS);

            // Act
            pendenz.runMaintenance();

            // Assert
            CycleRecord<Long> cycle = pendenz.cycles().find(1L).orElseThrow();
            assertThat(cycle.getStatus()).isEqualTo(CycleStatus.ACTIVE);
            assertThat(cycle.getCreatedBy()).isEqualTo("recurrence:greet");
        }
    }

    @Test
    void setRecurrence_cronWithAZoneSwitchedOff_thePassPlansNothing() {
        try (PendenzJava<Long> pendenz = builder().build()) {
            // Arrange
            pendenz.cycles().setRecurrence(GREET_TYPE, CycleRecurrence.cron("0 3 * * *", ZoneId.of("Europe/Berlin")), false);

            // Act
            pendenz.runMaintenance();

            // Assert
            assertThat(pendenz.cycles().find(1L)).isEmpty();
        }
    }

    @Test
    void setRecurrence_atIntervalWithTheAnchorAhead_thePassPlansACycleForTheAnchor() {
        Clock december = Clock.fixed(Instant.parse("2026-12-19T10:00:00Z"), ZoneOffset.UTC);
        try (PendenzJava<Long> pendenz = builder().clock(december).build()) {
            // Arrange
            pendenz.cycles().setRecurrence(GREET_TYPE, EVERY_SECOND_MONDAY);

            // Act
            pendenz.runMaintenance();

            // Assert
            CycleRecord<Long> cycle = pendenz.cycles().find(1L).orElseThrow();
            assertThat(cycle.getStatus()).isEqualTo(CycleStatus.PLANNED);
            assertThat(cycle.getStartsAt()).isEqualTo(FIRST_MONDAY);
        }
    }

    @Test
    void readRecurrences_atInterval_listsTheRowWithItsIntervalAndAnchor() {
        try (PendenzJava<Long> pendenz = builder().build()) {
            // Arrange
            pendenz.cycles().setRecurrence(GREET_TYPE, EVERY_SECOND_MONDAY);

            // Act
            List<CycleRecurrenceSetting> listed = pendenz.cycles().readRecurrences();

            // Assert
            assertThat(listed.get(0).getInterval()).isEqualTo(Duration.ofDays(14));
            assertThat(listed.get(0).getAnchor()).isEqualTo(FIRST_MONDAY);
            assertThat(listed.get(0).toRecurrence()).isEqualTo(EVERY_SECOND_MONDAY);
        }
    }

    @Test
    void readRecurrences_cronWithoutAZone_listsTheRowWithItsRuleInUtc() {
        try (PendenzJava<Long> pendenz = builder().build()) {
            // Arrange
            pendenz.cycles().setRecurrence(GREET_TYPE, CycleRecurrence.cron("0 3 * * *"));

            // Act
            List<CycleRecurrenceSetting> listed = pendenz.cycles().readRecurrences();

            // Assert
            assertThat(listed).hasSize(1);
            assertThat(listed.get(0).getTaskType()).isEqualTo("greet");
            assertThat(listed.get(0).toRecurrence()).isEqualTo(CycleRecurrence.cron("0 3 * * *", ZoneOffset.UTC));
        }
    }

    @Test
    void removeRecurrence_typeWithARow_trueAndTheRowIsGone() {
        try (PendenzJava<Long> pendenz = builder().build()) {
            // Arrange
            pendenz.cycles().setRecurrence(GREET_TYPE, EVERY_TWO_HOURS);

            // Act
            boolean removed = pendenz.cycles().removeRecurrence("greet");

            // Assert
            assertThat(removed).isTrue();
            assertThat(pendenz.cycles().readRecurrences()).isEmpty();
        }
    }

    @Test
    void builder_recurrenceDeclared_theFirstPassInsertsItsRowAndPlans() {
        try (PendenzJava<Long> pendenz =
                builder().cycleRecurrence(GREET_TYPE, EVERY_TWO_HOURS).build()) {
            // Act
            pendenz.runMaintenance();

            // Assert
            assertThat(pendenz.cycles().readRecurrences()).hasSize(1);
            assertThat(pendenz.cycles().find(1L)).isPresent();
        }
    }

    @Test
    void builder_recurrenceDeclaredSwitchedOff_theFirstPassInsertsItsRowAndPlansNothing() {
        try (PendenzJava<Long> pendenz =
                builder().cycleRecurrence(GREET_TYPE, EVERY_TWO_HOURS, false).build()) {
            // Act
            pendenz.runMaintenance();

            // Assert
            assertThat(pendenz.cycles().readRecurrences().get(0).getEnabled()).isFalse();
            assertThat(pendenz.cycles().find(1L)).isEmpty();
        }
    }
}
