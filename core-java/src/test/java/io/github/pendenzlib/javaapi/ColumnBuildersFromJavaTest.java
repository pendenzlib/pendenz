package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.cycle.CycleOptions;
import io.github.pendenzlib.cycle.CycleStatus;
import io.github.pendenzlib.cycle.CycleTasks;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.schema.CycleColumns;
import io.github.pendenzlib.schema.CycleTable;
import io.github.pendenzlib.schema.IdType;
import io.github.pendenzlib.schema.PostgresDdl;
import io.github.pendenzlib.schema.TaskColumns;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.testing.PostgresDatabase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Column mappings built from Java with the builders, naming only the columns that differ. */
class ColumnBuildersFromJavaTest {

    static final TaskType<Greeting> GREET = new TaskType<>("greet", GreetingCodec.INSTANCE);

    @RegisterExtension
    static final PostgresDatabase db = new PostgresDatabase();

    @Test
    void builders_threeTaskAndThreeCycleColumnsRenamed_cycleRunsOnTheRenamedColumns() {
        // Arrange
        TaskColumns taskColumns =
                TaskColumns.builder().id("job_id").type("kind").status("state").build();
        CycleColumns cycleColumns =
                CycleColumns.builder().id("run_id").status("state").paused("not_yet").build();
        TaskTable<Long> tasks = new TaskTable<>(IdType.BIGINT, db.uniqueName("job"), taskColumns);
        CycleTable<Long> cycles = new CycleTable<>(IdType.BIGINT, db.uniqueName("run"), cycleColumns);
        db.sql(PostgresDdl.createTable(tasks));
        db.sql(PostgresDdl.createCycleTable(cycles));
        try (PendenzJava<Long> pendenz = PendenzJava.builder(tasks)
                .dataSource(db.getDataSource())
                .enableCycles(cycles)
                .register(GREET, (context, greeting) -> {})
                .build()) {
            Long cycle = pendenz.cycles().start(
                    GREET, CycleTasks.of(List.of(new Greeting("Ada"))), new CycleOptions<>());

            // Act
            pendenz.runPending();
            pendenz.runMaintenance();

            // Assert
            assertThat(db.string("SELECT state FROM \"" + tasks.getName() + "\" WHERE kind = 'greet'"))
                    .isEqualTo(TaskStatus.SUCCEEDED.name());
            assertThat(db.string("SELECT state FROM \"" + cycles.getName() + "\" WHERE run_id = " + cycle))
                    .isEqualTo(CycleStatus.FINISHED.name());
        }
    }
}
