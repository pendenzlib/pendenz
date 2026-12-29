package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.cycle.CycleTaskDefinition;
import io.github.pendenzlib.cycle.FinishedCycle;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.listener.TaskListener;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The end of a cycle from Java (ADR 0068): a listener that overrides the event, and the value built by a test. */
class CycleEndFromJavaTest {

    static final TaskType<Greeting> INVITE_TYPE = new TaskType<>("invite", GreetingCodec.INSTANCE);
    static final List<Greeting> GUESTS = List.of(new Greeting("Ada"), new Greeting("Bob"));

    /** Writes one line per finished cycle, the way a listener of an application reports the end of a run. */
    static final class EndReport implements TaskListener<Long> {
        final List<String> lines = new ArrayList<>();

        @Override
        public void onCycleFinished(FinishedCycle<Long> cycle) {
            lines.add(cycle.getTaskType() + " #" + cycle.getId() + ": " + cycle.getFailedTaskCount() + " failed");
        }
    }

    @Test
    void onCycleFinished_cycleWhoseTasksSucceeded_theListenerHearsItAfterThePass() {
        EndReport report = new EndReport();
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .inMemory()
                .register(INVITE_TYPE, (ctx, p) -> {})
                .listener(report)
                .build()) {
            // Arrange
            Long invitations = pendenz.cycles().start(INVITE_TYPE, CycleTaskDefinition.of(GUESTS));
            pendenz.runPending();

            // Act
            pendenz.runMaintenance();

            // Assert
            assertThat(report.lines).containsExactly("invite #" + invitations + ": 0 failed");
        }
    }

    @Test
    void onCycleFinished_eventBuiltByTheTest_theListenerReadsItsProperties() {
        // Arrange
        EndReport report = new EndReport();
        Instant end = Instant.parse("2026-11-30T18:00:00Z");
        FinishedCycle<Long> november = new FinishedCycle<>(11L, "invite", end, 2);

        // Act
        report.onCycleFinished(november);

        // Assert
        assertThat(report.lines).containsExactly("invite #11: 2 failed");
        assertThat(november.getFinishedAt()).isEqualTo(end);
    }
}
