package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.cycle.CycleTaskDefinition;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.WorkerOptions;
import io.github.pendenzlib.schema.CycleTable;
import io.github.pendenzlib.schema.IdType;
import io.github.pendenzlib.schema.PostgresDdlGenerator;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.testing.PostgresDatabase;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** The facade against a real PostgreSQL: the caller's transaction and a worker, from Java. */
class JavaFacadeEndToEndTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);

    @RegisterExtension
    static final PostgresDatabase db = new PostgresDatabase();

    private TaskTable<Long> table;

    @BeforeEach
    void createTable() {
        table = db.createTable();
    }

    @Nested
    class Enqueue {
        @Test
        void enqueue_callersTransactionRolledBack_leavesNoTaskBehind() throws Exception {
            // Arrange
            try (PendenzJava<Long> pendenz = pendenz((ctx, p) -> {})) {
                Long id;

                // Act
                try (Connection connection = db.getDataSource().getConnection()) {
                    connection.setAutoCommit(false);
                    id = pendenz.enqueue(connection, GREET_TYPE, new Greeting("Ada"));
                    connection.rollback();
                }

                // Assert
                assertThat(pendenz.find(id)).isEmpty();
            }
        }

        @Test
        void enqueue_callersTransactionCommitted_taskIsVisible() throws Exception {
            // Arrange
            try (PendenzJava<Long> pendenz = pendenz((ctx, p) -> {})) {
                Long id;

                // Act
                try (Connection connection = db.getDataSource().getConnection()) {
                    connection.setAutoCommit(false);
                    id = pendenz.enqueue(connection, GREET_TYPE, new Greeting("Bob"));
                    connection.commit();
                }

                // Assert
                assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.PENDING);
            }
        }
    }

    @Nested
    class Worker {
        @Test
        void startWorker_pendingTask_runsTheBlockingHandlerAndRecordsSucceeded() {
            // Arrange
            List<String> greeted = new CopyOnWriteArrayList<>();
            try (PendenzJava<Long> pendenz = pendenz((ctx, p) -> greeted.add(p.name()))) {
                Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Cleo"));

                // Act
                WorkerHandle worker =
                        pendenz.startWorker(WorkerOptions.builder().pollInterval(Duration.ofMillis(50)).build());

                // Assert
                try {
                    await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                            assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.SUCCEEDED));
                    assertThat(greeted).containsExactly("Cleo");
                } finally {
                    worker.close();
                }
            }
        }
    }

    @Nested
    class Cycles {
        @Test
        void start_callersTransactionRolledBack_leavesNeitherCycleNorTasks() throws Exception {
            // Arrange
            CycleTable<Long> cycles = new CycleTable<>(IdType.BIGINT, table.getName() + "_cycle");
            db.sql(PostgresDdlGenerator.createCycleTable(cycles));
            try (PendenzJava<Long> pendenz = PendenzJava.builder(table)
                    .dataSource(db.getDataSource())
                    .enableCycles(cycles)
                    .register(GREET_TYPE, (ctx, p) -> {})
                    .build()) {
                Long id;

                // Act
                try (Connection connection = db.getDataSource().getConnection()) {
                    connection.setAutoCommit(false);
                    id = pendenz.cycles()
                            .start(connection, GREET_TYPE, CycleTaskDefinition.of(List.of(new Greeting("Ada"))));
                    connection.rollback();
                }

                // Assert
                assertThat(pendenz.cycles().find(id)).isEmpty();
                assertThat(db.count("SELECT count(*) FROM \"" + table.getName() + "\"")).isZero();
            }
        }
    }

    @Nested
    class ConnectionProviders {
        /** A transaction manager as a Java team writes one, over a plain data source. */
        static final class CountingProvider implements BlockingConnectionProvider {
            final AtomicInteger transactions = new AtomicInteger();

            @Override
            public <T> T runInTransaction(Function<Connection, T> block) throws Exception {
                transactions.incrementAndGet();
                try (Connection connection = db.getDataSource().getConnection()) {
                    connection.setAutoCommit(false);
                    T result = block.apply(connection);
                    connection.commit();
                    return result;
                }
            }
        }

        @Test
        void enqueue_blockingProviderWrittenInJava_storesTheTaskThroughIt() {
            // Arrange
            CountingProvider provider = new CountingProvider();
            try (PendenzJava<Long> pendenz = PendenzJava.builder(table)
                    .connectionProvider(provider)
                    .register(GREET_TYPE, (ctx, p) -> {})
                    .build()) {

                // Act
                Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Bob"));

                // Assert
                assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.PENDING);
                assertThat(provider.transactions.get()).isGreaterThanOrEqualTo(2);
            }
        }

        @Test
        void runPending_blockingProviderAndTransactionTimeout_runsTheTask() {
            // Arrange
            WorkerOptions options =
                    WorkerOptions.builder().transactionTimeout(Duration.ofSeconds(5)).build();
            try (PendenzJava<Long> pendenz = PendenzJava.builder(table)
                    .connectionProvider(new CountingProvider())
                    .register(GREET_TYPE, (ctx, p) -> {})
                    .build()) {
                Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Bob"));

                // Act
                pendenz.runPending(options);

                // Assert
                assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.SUCCEEDED);
            }
        }
    }

    private PendenzJava<Long> pendenz(JavaTaskHandler<Long, Greeting> handler) {
        return PendenzJava.builder(table).dataSource(db.getDataSource()).register(GREET_TYPE, handler).build();
    }
}
