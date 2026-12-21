package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.cycle.CycleOptions;
import io.github.pendenzlib.cycle.CycleStatus;
import io.github.pendenzlib.cycle.CycleTaskDefinition;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.schema.CycleColumnMapping;
import io.github.pendenzlib.schema.CycleTable;
import io.github.pendenzlib.schema.IdType;
import io.github.pendenzlib.schema.PostgresDdlGenerator;
import io.github.pendenzlib.schema.TaskColumnMapping;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.testing.PostgresDatabase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Column mappings built from Java with the builders, naming only the columns that differ. */
class ColumnBuildersFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);

    @RegisterExtension
    static final PostgresDatabase db = new PostgresDatabase();

    @Test
    void builders_threeTaskAndThreeCycleColumnsRenamed_cycleRunsOnTheRenamedColumns() {
        // Arrange
        TaskColumnMapping taskColumns =
                TaskColumnMapping.builder().id("job_id").type("kind").status("state").build();
        CycleColumnMapping cycleColumns =
                CycleColumnMapping.builder().id("run_id").status("state").paused("not_yet").build();
        TaskTable<Long> tasks = new TaskTable<>(IdType.BIGINT, db.uniqueName("job"), taskColumns);
        CycleTable<Long> cycles = new CycleTable<>(IdType.BIGINT, db.uniqueName("run"), cycleColumns);
        db.sql(PostgresDdlGenerator.createTable(tasks));
        db.sql(PostgresDdlGenerator.createCycleTable(cycles));
        try (PendenzJava<Long> pendenz = PendenzJava.builder(tasks)
                .dataSource(db.getDataSource())
                .enableCycles(cycles)
                .register(GREET_TYPE, (context, greeting) -> {})
                .build()) {
            Long cycle = pendenz.cycles().start(
                    GREET_TYPE, CycleTaskDefinition.of(List.of(new Greeting("Ada"))), new CycleOptions<>());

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
