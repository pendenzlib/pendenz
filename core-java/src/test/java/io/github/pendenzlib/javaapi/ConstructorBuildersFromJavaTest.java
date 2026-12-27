package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.github.pendenzlib.TaskContext;
import io.github.pendenzlib.TaskRecord;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.connection.DataSourceConnectionProvider;
import io.github.pendenzlib.cycle.CycleRecord;
import io.github.pendenzlib.cycle.CycleStatus;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.schema.ExecutionTimeoutTable;
import io.github.pendenzlib.schema.PostgresDdlGenerator;
import io.github.pendenzlib.schema.ResourceRateTable;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.store.jdbc.JdbcTaskStore;
import io.github.pendenzlib.testing.PostgresDatabase;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** The builders of the types whose constructors have eight or more parameters (ADR 0083), from Java. */
class ConstructorBuildersFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);
    static final Instant NINE = Instant.parse("2026-12-27T09:00:00Z");

    @RegisterExtension
    static final PostgresDatabase db = new PostgresDatabase();

    @Test
    void jdbcTaskStore_onlyATimeoutTable_theQueueWritesTheTimeoutThereAndRunsATask() {
        // Arrange
        TaskTable<Long> table = db.createTable();
        ExecutionTimeoutTable timeouts = new ExecutionTimeoutTable(table.getName() + "_timeout");
        db.sql(PostgresDdlGenerator.createExecutionTimeoutTable(timeouts));
        JdbcTaskStore<Long> store = JdbcTaskStore.builder(
                        table,
                        new DataSourceConnectionProvider(db.getDataSource()),
                        GREET_TYPE.getPayloadMapping().getColumns())
                .timeoutTable(timeouts)
                .build();
        try (PendenzJava<Long> pendenz = PendenzJava.builder(table)
                .store(store)
                .register(GREET_TYPE, (ctx, greeting) -> {})
                .build()) {

            // Act
            pendenz.setExecutionTimeout(GREET_TYPE, Duration.ofMinutes(30));
            long id = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));
            pendenz.runPending();

            // Assert
            assertThat(db.count("SELECT count(*) FROM \"" + timeouts.getName() + "\"")).isEqualTo(1);
            assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.SUCCEEDED);
        }
    }

    @Test
    void jdbcTaskStore_rateTableWithoutALimitTable_isRefusedWithTheMessageOfTheConstructor() {
        // Arrange
        JdbcTaskStore.Builder<Long> builder = JdbcTaskStore.builder(
                        db.createTable(),
                        new DataSourceConnectionProvider(db.getDataSource()),
                        GREET_TYPE.getPayloadMapping().getColumns())
                .rateTable(new ResourceRateTable());

        // Act and assert
        assertThatIllegalArgumentException()
                .isThrownBy(builder::build)
                .withMessageContaining("give a limitTable with the rateTable");
    }

    @Test
    void taskContext_onlyAResource_hasTheFirstAttemptAndTheClaimTimeInTheRest() {
        // Act
        TaskContext<Long> task = TaskContext.builder(7L, "greet", NINE).resource("mail-server").build();

        // Assert
        assertThat(task.getId()).isEqualTo(7L);
        assertThat(task.getType()).isEqualTo("greet");
        assertThat(task.getResource()).isEqualTo("mail-server");
        assertThat(task.getAttempt()).isEqualTo(1);
        assertThat(task.getPriority()).isZero();
        assertThat(task.getClaimedAt()).isEqualTo(NINE);
        assertThat(task.getDueAt()).isEqualTo(NINE);
        assertThat(task.getCreatedAt()).isEqualTo(NINE);
        assertThat(task)
                .extracting("createdBy", "lane", "parentId", "correlationId", "deadline")
                .containsOnlyNulls();
    }

    @Test
    void taskContext_everyValueSet_hasEachInItsProperty() {
        // Act
        TaskContext<Long> task = TaskContext.builder(7L, "greet", NINE)
                .attempt(3)
                .createdBy("shop")
                .lane("customer:4")
                .priority(5)
                .resource("mail-server")
                .parentId(6L)
                .correlationId("order-12")
                .dueAt(NINE.minusSeconds(2))
                .createdAt(NINE.minusSeconds(3))
                .deadline(NINE.plusSeconds(60))
                .build();

        // Assert
        assertThat(task)
                .extracting(
                        "attempt", "createdBy", "lane", "priority", "resource", "parentId", "correlationId", "dueAt",
                        "createdAt", "deadline")
                .containsExactly(
                        3, "shop", "customer:4", 5, "mail-server", 6L, "order-12", NINE.minusSeconds(2),
                        NINE.minusSeconds(3), NINE.plusSeconds(60));
    }

    @Test
    void taskRecord_onlyAnError_hasTheValuesOfANewRowInTheRest() {
        // Act
        TaskRecord<Long> task = TaskRecord.builder(7L, "greet", TaskStatus.FAILED, NINE)
                .lastError("mail server down")
                .build();

        // Assert
        assertThat(task.getStatus()).isEqualTo(TaskStatus.FAILED);
        assertThat(task.getLastError()).isEqualTo("mail server down");
        assertThat(task.getCreatedAt()).isEqualTo(NINE);
        assertThat(task.getRunAt()).isEqualTo(NINE);
        assertThat(task.getAttempts()).isZero();
        assertThat(task.getVersion()).isZero();
        assertThat(task.getPriority()).isZero();
        assertThat(task.getPayloadVersion()).isEqualTo(1);
        assertThat(task.getPayload()).isEmpty();
        assertThat(task.getProvenance()).isEmpty();
        assertThat(task)
                .extracting(
                        "lockedBy", "lockedUntil", "idempotencyKey", "createdBy", "finishedAt", "lane", "resource",
                        "resumedBy", "resumedAt", "parentId", "correlationId", "result", "preview", "statusReason")
                .containsOnlyNulls();
    }

    @Test
    void cycleRecord_onlyADescription_hasTheValuesOfANewRowInTheRest() {
        // Act
        CycleRecord<Long> cycle = CycleRecord.builder(3L, "greet", CycleStatus.PLANNED, NINE)
                .description("January")
                .build();

        // Assert
        assertThat(cycle.getStatus()).isEqualTo(CycleStatus.PLANNED);
        assertThat(cycle.getDescription()).isEqualTo("January");
        assertThat(cycle.getCreatedAt()).isEqualTo(NINE);
        assertThat(cycle.getVersion()).isZero();
        assertThat(cycle.getPaused()).isFalse();
        assertThat(cycle)
                .extracting(
                        "createdBy", "finishedAt", "startsAt", "predecessorId", "awaitedPredecessorEnd", "startedAt")
                .containsOnlyNulls();
    }
}
