package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.PauseSetting;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.connection.DataSourceConnectionProvider;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.schema.PauseTable;
import io.github.pendenzlib.schema.PostgresDdlGenerator;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.store.jdbc.JdbcTaskStore;
import io.github.pendenzlib.testing.PostgresDatabase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** The pause of a queue and of a task type (ADR 0087) from Java: the five operations and the builders. */
class PausesFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);

    @RegisterExtension
    static final PostgresDatabase db = new PostgresDatabase();

    @Test
    void pauseQueue_dueTask_itRunsOnlyAfterResumeQueue() {
        try (PendenzJava<Long> pendenz = inMemory()) {
            // Arrange
            pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));
            boolean paused = pendenz.pauses().pauseQueue("migration", "grace");
            int countWhilePaused = pendenz.runPending();
            boolean resumed = pendenz.pauses().resumeQueue();

            // Act
            int count = pendenz.runPending();

            // Assert
            assertThat(paused).isTrue();
            assertThat(countWhilePaused).isZero();
            assertThat(resumed).isTrue();
            assertThat(count).isEqualTo(1);
        }
    }

    @Test
    void readPauses_typePausedWithoutAnActor_listsTypeAndReason() {
        try (PendenzJava<Long> pendenz = inMemory()) {
            // Arrange
            pendenz.pauses().pauseType(GREET_TYPE, "partner is down");

            // Act
            List<PauseSetting> listed = pendenz.pauses().readPauses();

            // Assert
            assertThat(listed).hasSize(1);
            assertThat(listed.get(0).getTaskType()).isEqualTo("greet");
            assertThat(listed.get(0).getReason()).isEqualTo("partner is down");
            assertThat(listed.get(0).getPausedBy()).isNull();
            assertThat(listed.get(0).isWholeQueue()).isFalse();
        }
    }

    @Test
    void resumeType_pausedType_trueAndThePauseIsGone() {
        try (PendenzJava<Long> pendenz = inMemory()) {
            // Arrange
            pendenz.pauses().pauseType(GREET_TYPE, "partner is down", "grace");

            // Act
            boolean resumed = pendenz.pauses().resumeType("greet");

            // Assert
            assertThat(resumed).isTrue();
            assertThat(pendenz.pauses().readPauses()).isEmpty();
        }
    }

    @Test
    void builder_pausesInATableOfTheApplication_pauseQueueWritesItsRowThere() {
        // Arrange
        TaskTable<Long> table = db.createTable();
        PauseTable pauses = createPauseTable(table);
        try (PendenzJava<Long> pendenz = PendenzJava.builder(table)
                .dataSource(db.getDataSource())
                .enablePauses(pauses)
                .register(GREET_TYPE, (ctx, greeting) -> {})
                .build()) {

            // Act
            pendenz.pauses().pauseQueue("migration");

            // Assert
            assertThat(countWholeQueueRows(pauses)).isEqualTo(1);
        }
    }

    @Test
    void builder_pausesWithoutATable_theQueueUsesTheDefaultTable() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder()
                .dataSource(db.getDataSource())
                .enablePauses()
                .register(GREET_TYPE, (ctx, greeting) -> {})
                .build()) {

            PauseTable table = pendenz.asKotlin().getQueueSchema().getPauses();

            assertThat(table.getName()).isEqualTo("pendenz_pause");
        }
    }

    @Test
    void jdbcTaskStore_onlyAPauseTable_theQueueWritesThePauseThere() {
        // Arrange
        TaskTable<Long> table = db.createTable();
        PauseTable pauses = createPauseTable(table);
        JdbcTaskStore<Long> store = JdbcTaskStore.builder(
                        table,
                        new DataSourceConnectionProvider(db.getDataSource()),
                        GREET_TYPE.getPayloadMapping().getColumns())
                .pauseTable(pauses)
                .build();
        try (PendenzJava<Long> pendenz = PendenzJava.builder(table)
                .store(store)
                .register(GREET_TYPE, (ctx, greeting) -> {})
                .build()) {

            // Act
            pendenz.pauses().pauseQueue("migration");

            // Assert
            assertThat(countWholeQueueRows(pauses)).isEqualTo(1);
        }
    }

    private static PauseTable createPauseTable(TaskTable<Long> table) {
        PauseTable pauses = new PauseTable(table.getName() + "_pause");
        db.sql(PostgresDdlGenerator.createPauseTable(pauses));
        return pauses;
    }

    private static long countWholeQueueRows(PauseTable pauses) {
        return db.count("SELECT count(*) FROM \"" + pauses.getName() + "\" WHERE task_type = '*'");
    }

    private static PendenzJava<Long> inMemory() {
        return PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, greeting) -> {}).build();
    }
}
