package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.cycle.CyclePlan;
import io.github.pendenzlib.cycle.CycleRecord;
import io.github.pendenzlib.cycle.CycleStatus;
import io.github.pendenzlib.cycle.CycleTaskDefinition;
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Successor cycles from Java (ADR 0067): the rule on the builder of the facade, with and without an end. */
class SuccessorCyclesFromJavaTest {

    static final TaskType<Greeting> INVITE_TYPE = new TaskType<>("invite", GreetingCodec.INSTANCE);
    static final TaskType<Greeting> REMIND_TYPE = new TaskType<>("remind", GreetingCodec.INSTANCE);
    static final List<Greeting> GUESTS = List.of(new Greeting("Ada"), new Greeting("Bob"));

    private static PendenzJava.Builder<Long> builder() {
        return PendenzJava.builder()
                .inMemory()
                .register(INVITE_TYPE, (ctx, p) -> {})
                .register(REMIND_TYPE, (ctx, p) -> {})
                .cycleSource(REMIND_TYPE, cycle -> CyclePlan.of(CycleTaskDefinition.of(GUESTS)));
    }

    @Test
    void cycleAfter_withoutAnEnd_theStartPlansTheSuccessorAndThePassStartsItAfterThePredecessor() {
        try (PendenzJava<Long> pendenz = builder().cycleAfter(INVITE_TYPE, REMIND_TYPE).build()) {
            // Arrange
            Long invitations = pendenz.cycles().start(INVITE_TYPE, CycleTaskDefinition.of(GUESTS));
            CycleRecord<Long> planned = pendenz.cycles().find(invitations + 1).orElseThrow();
            pendenz.runPending();

            // Act
            pendenz.runMaintenance();

            // Assert
            assertThat(planned.getStatus()).isEqualTo(CycleStatus.PLANNED);
            assertThat(planned.getTaskType()).isEqualTo("remind");
            assertThat(planned.getPredecessorId()).isEqualTo(invitations);
            assertThat(planned.getAwaitedPredecessorEnd()).isEqualTo(AwaitedPredecessorEnd.FINISHED);
            assertThat(planned.getCreatedBy()).isEqualTo("successor:invite");
            assertThat(pendenz.cycles().find(invitations + 1).orElseThrow().getStatus()).isEqualTo(CycleStatus.ACTIVE);
        }
    }

    @Test
    void cycleAfter_withoutAnEndAndPredecessorCancelled_thePassCallsTheSuccessorOff() {
        try (PendenzJava<Long> pendenz = builder().cycleAfter(INVITE_TYPE, REMIND_TYPE).build()) {
            // Arrange
            Long invitations = pendenz.cycles().start(INVITE_TYPE, CycleTaskDefinition.of(GUESTS));
            pendenz.cycles().cancel(invitations);

            pendenz.runMaintenance();

            assertThat(pendenz.cycles().find(invitations + 1).orElseThrow().getStatus())
                    .isEqualTo(CycleStatus.CANCELLED);
        }
    }

    @Test
    void cycleAfter_withAnyAndPredecessorCancelled_thePassStartsTheSuccessor() {
        try (PendenzJava<Long> pendenz = builder().cycleAfter(INVITE_TYPE, REMIND_TYPE, AwaitedPredecessorEnd.ANY).build()) {
            // Arrange
            Long invitations = pendenz.cycles().start(INVITE_TYPE, CycleTaskDefinition.of(GUESTS));
            pendenz.cycles().cancel(invitations);

            pendenz.runMaintenance();

            assertThat(pendenz.cycles().find(invitations + 1).orElseThrow().getStatus())
                    .isEqualTo(CycleStatus.ACTIVE);
        }
    }
}
