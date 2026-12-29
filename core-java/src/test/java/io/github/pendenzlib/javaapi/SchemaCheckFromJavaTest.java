package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.javaapi.testing.RefusingDataSource;
import io.github.pendenzlib.schema.PostgresSchemaCheck;
import io.github.pendenzlib.schema.SchemaFinding;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.testing.PostgresDatabase;
import java.sql.SQLException;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** The check of a queue's schema (ADR 0051), called from Java on a queue built with the facade. */
class SchemaCheckFromJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);

    @RegisterExtension
    static final PostgresDatabase db = new PostgresDatabase();

    @Test
    void check_lockedByNarrowerThanTheWorkerId_returnsAnErrorNamingTheColumn() throws SQLException {
        // Arrange
        TaskTable<Long> table = db.createTable();
        db.sql("ALTER TABLE \"" + table.getName() + "\" ALTER COLUMN locked_by TYPE varchar(8)");
        try (PendenzJava<Long> pendenz = PendenzJava.builder(table)
                .dataSource(db.getDataSource())
                .workerId("billing-1")
                .register(GREET_TYPE, (context, greeting) -> {})
                .build()) {

            // Act
            List<SchemaFinding> findings = PostgresSchemaCheck.check(db.getDataSource(), pendenz.asKotlin());

            // Assert
            assertThat(findings).hasSize(1);
            SchemaFinding finding = findings.get(0);
            assertThat(finding.getSeverity()).isEqualTo(SchemaFinding.Severity.ERROR);
            assertThat(finding.getTableName()).isEqualTo(table.getName());
            assertThat(finding.getColumn()).isEqualTo("locked_by");
            assertThat(finding.getMessage()).contains("billing-1");
        }
    }

    @Test
    void check_dataSourceGivesNoConnection_sqlExceptionCaughtByItsType() {
        // Arrange
        DataSource refusing = new RefusingDataSource(db.getDataSource());
        SQLException caught = null;
        try (PendenzJava<Long> pendenz = PendenzJava.builder(db.createTable())
                .dataSource(db.getDataSource())
                .register(GREET_TYPE, (context, greeting) -> {})
                .build()) {

            // Act
            try {
                PostgresSchemaCheck.check(refusing, pendenz.asKotlin());
            } catch (SQLException e) {
                caught = e;
            }

            // Assert
            assertThat((Throwable) caught).hasMessageContaining("refused");
        }
    }
}
