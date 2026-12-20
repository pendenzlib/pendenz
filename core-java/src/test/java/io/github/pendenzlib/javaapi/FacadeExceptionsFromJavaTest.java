package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import io.github.pendenzlib.EnqueueRequest;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.WorkerOptions;
import io.github.pendenzlib.cycle.CycleTaskDefinition;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.javaapi.testing.SpinningExecutor;
import io.github.pendenzlib.schema.IdType;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.testing.PostgresDatabase;
import java.io.IOException;
import java.lang.reflect.UndeclaredThrowableException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * What the facade throws (ADR 0066). The catch clauses are part of the proof: a catch for SQLException around a
 * single call compiles only where the method declares it, and one for RuntimeException catches only what is
 * unchecked.
 */
class FacadeExceptionsFromJavaTest {

    @RegisterExtension
    static final PostgresDatabase db = new PostgresDatabase();

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);

    static final String UNDEFINED_TABLE = "42P01";

    /** A queue whose tables do not exist, so that every statement is refused by the database. */
    private static PendenzJava<Long> queueWithoutTables() {
        return PendenzJava.builder(new TaskTable<>(IdType.BIGINT, db.uniqueName("missing")))
                .dataSource(db.getDataSource())
                .enableCycles()
                .enableResourceLimits()
                .register(GREET_TYPE, (ctx, greeting) -> {})
                .build();
    }

    /** A queue whose connection provider fails with [failure] before any statement. */
    private static PendenzJava<Long> queueWhoseProviderThrows(Exception failure) {
        return PendenzJava.builder(new TaskTable<>(IdType.BIGINT))
                .connectionProvider(new BlockingConnectionProvider() {
                    @Override
                    public <T> T runInTransaction(Function<Connection, T> block) throws Exception {
                        throw failure;
                    }
                })
                .register(GREET_TYPE, (ctx, greeting) -> {})
                .build();
    }

    private static Connection closedConnection() throws SQLException {
        Connection connection = db.getDataSource().getConnection();
        connection.close();
        return connection;
    }

    @Nested
    class BlockingMethods {
        @Test
        void enqueue_tableDoesNotExist_runtimeExceptionCarryingTheDriversException() {
            try (PendenzJava<Long> pendenz = queueWithoutTables()) {
                RuntimeException caught = null;

                try {
                    pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));
                } catch (RuntimeException e) {
                    caught = e;
                }

                // Assert
                assertThat(caught).isInstanceOf(PendenzSqlException.class);
                PendenzSqlException failure = (PendenzSqlException) caught;
                SQLException cause = failure.getCause();
                assertThat(cause.getClass().getName()).isEqualTo("org.postgresql.util.PSQLException");
                assertThat(failure.getSQLState()).isEqualTo(UNDEFINED_TABLE);
                assertThat(failure).hasMessage(cause.getMessage());
            }
        }

        @Test
        void findRunPendingCyclesAndResources_tableDoesNotExist_eachThrowsPendenzSqlException() {
            try (PendenzJava<Long> pendenz = queueWithoutTables()) {
                // Act
                Throwable find = catchThrowable(() -> pendenz.find(4711L));
                Throwable runPending = catchThrowable(pendenz::runPending);
                Throwable cycle = catchThrowable(() -> pendenz.cycles().find(4711L));
                Throwable limits = catchThrowable(() -> pendenz.resources().readLimits());

                // Assert
                assertThat(List.of(find, runPending, cycle, limits))
                        .allSatisfy(thrown -> assertThat(thrown)
                                .isInstanceOf(PendenzSqlException.class)
                                .extracting(e -> ((PendenzSqlException) e).getSQLState())
                                .isEqualTo(UNDEFINED_TABLE));
            }
        }

        @Test
        void enqueue_providerThrowsIOException_undeclaredThrowableExceptionWithItAsCause() {
            IOException unreachable = new IOException("the vault for the database password is unreachable");
            try (PendenzJava<Long> pendenz = queueWhoseProviderThrows(unreachable)) {

                Throwable thrown = catchThrowable(() -> pendenz.enqueue(GREET_TYPE, new Greeting("Ada")));

                // Assert
                assertThat(thrown).isInstanceOf(UndeclaredThrowableException.class).hasCause(unreachable);
                assertThat(thrown).hasMessageContaining("the vault for the database password is unreachable");
            }
        }

        @Test
        void enqueue_providerThrowsSqlTransientExceptionWithoutState_causeKeepsItsTypeAndStateIsNull() {
            SQLTransientException busy = new SQLTransientException("the pool has no connection left");
            try (PendenzJava<Long> pendenz = queueWhoseProviderThrows(busy)) {

                Throwable thrown = catchThrowable(() -> pendenz.enqueue(GREET_TYPE, new Greeting("Ada")));

                // Assert
                assertThat(thrown).isInstanceOf(PendenzSqlException.class).hasCause(busy);
                assertThat(((PendenzSqlException) thrown).getSQLState()).isNull();
            }
        }

        @Test
        void enqueue_providerWrapsAnSqlExceptionInAnUncheckedOne_thatExceptionItself() {
            IllegalStateException wrapped =
                    new IllegalStateException("could not open a transaction", new SQLException("connection refused", "08001"));
            try (PendenzJava<Long> pendenz = queueWhoseProviderThrows(wrapped)) {

                Throwable thrown = catchThrowable(() -> pendenz.enqueue(GREET_TYPE, new Greeting("Ada")));

                assertThat(thrown).isSameAs(wrapped);
            }
        }

        @Test
        void cyclesFind_cyclesNotEnabled_theIllegalStateExceptionItself() {
            try (PendenzJava<Long> pendenz = PendenzJava.builder(new TaskTable<>(IdType.BIGINT))
                    .dataSource(db.getDataSource())
                    .build()) {

                Throwable thrown = catchThrowable(() -> pendenz.cycles().find(4711L));

                assertThat(thrown).isExactlyInstanceOf(IllegalStateException.class).hasMessageContaining("enableCycles");
            }
        }
    }

    @Nested
    class CallersConnection {
        @Test
        void enqueue_connectionIsClosed_sqlExceptionCaughtByItsType() throws SQLException {
            try (PendenzJava<Long> pendenz = queueWithoutTables()) {
                Connection closed = closedConnection();
                SQLException caught = null;

                try {
                    pendenz.enqueue(closed, GREET_TYPE, new Greeting("Ada"));
                } catch (SQLException e) {
                    caught = e;
                }

                assertThat((Throwable) caught).hasMessageContaining("closed");
            }
        }

        @Test
        void enqueueAll_connectionIsClosed_sqlExceptionCaughtByItsType() throws SQLException {
            try (PendenzJava<Long> pendenz = queueWithoutTables()) {
                Connection closed = closedConnection();
                List<EnqueueRequest<Long, ?>> requests = List.of(new EnqueueRequest<>(GREET_TYPE, new Greeting("Ada")));
                SQLException caught = null;

                try {
                    pendenz.enqueueAll(closed, requests);
                } catch (SQLException e) {
                    caught = e;
                }

                assertThat((Throwable) caught).hasMessageContaining("closed");
            }
        }

        @Test
        void cyclesStart_connectionIsClosed_sqlExceptionCaughtByItsType() throws SQLException {
            try (PendenzJava<Long> pendenz = queueWithoutTables()) {
                Connection closed = closedConnection();
                SQLException caught = null;

                try {
                    pendenz.cycles().start(closed, GREET_TYPE, CycleTaskDefinition.of(List.of(new Greeting("Ada"))));
                } catch (SQLException e) {
                    caught = e;
                }

                assertThat((Throwable) caught).hasMessageContaining("closed");
            }
        }
    }

    @Nested
    class Interrupt {
        @Test
        void find_threadIsInterrupted_undeclaredThrowableExceptionAndTheThreadStaysInterrupted() {
            // On PostgreSQL: the call has to wait for the database, and only a call that waits meets the interrupt.
            try (PendenzJava<Long> pendenz = PendenzJava.builder(db.createTable("interrupted"))
                    .dataSource(db.getDataSource())
                    .build()) {
                Thread.currentThread().interrupt();

                Throwable thrown = catchThrowable(() -> pendenz.find(4711L));
                // Reads the flag and clears it, so that the close of the queue below can wait.
                boolean stillInterrupted = Thread.interrupted();

                // Assert
                assertThat(thrown).isInstanceOf(UndeclaredThrowableException.class);
                assertThat(thrown.getCause()).isInstanceOf(InterruptedException.class);
                assertThat(stillInterrupted).isTrue();
            }
        }

        @Test
        void close_threadIsInterruptedWithAWorkerStarted_throwsAndTheWorkerStops() {
            // Arrange
            PendenzJava<Long> pendenz = PendenzJava.builder(new TaskTable<>(IdType.BIGINT)).inMemory().build();
            WorkerHandle worker = pendenz.startWorker();
            Thread.currentThread().interrupt();

            // Act
            Throwable thrown = catchThrowable(pendenz::close);
            boolean stillInterrupted = Thread.interrupted();

            // Assert
            assertThat(thrown).isInstanceOf(UndeclaredThrowableException.class);
            assertThat(thrown.getCause()).isInstanceOf(InterruptedException.class);
            assertThat(stillInterrupted).isTrue();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(worker.isRunning()).isFalse());
        }

        @Test
        void stop_threadIsInterrupted_throwsAndTheWorkerStops() {
            // Arrange
            try (PendenzJava<Long> pendenz = PendenzJava.builder(new TaskTable<>(IdType.BIGINT)).inMemory().build()) {
                WorkerHandle worker = pendenz.startWorker();
                Thread.currentThread().interrupt();

                // Act
                Throwable thrown = catchThrowable(worker::stop);
                boolean stillInterrupted = Thread.interrupted();

                // Assert
                assertThat(thrown).isInstanceOf(UndeclaredThrowableException.class);
                assertThat(stillInterrupted).isTrue();
                await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(worker.isRunning()).isFalse());
            }
        }

        @Test
        void stop_workerHasStoppedAndThreadIsInterrupted_throwsAndTheThreadStaysInterrupted() {
            // Arrange
            try (PendenzJava<Long> pendenz = PendenzJava.builder(new TaskTable<>(IdType.BIGINT)).inMemory().build()) {
                WorkerHandle worker = pendenz.startWorker();
                worker.stop();
                Thread.currentThread().interrupt();

                // Act
                Throwable thrown = catchThrowable(worker::stop);
                boolean stillInterrupted = Thread.interrupted();

                // Assert
                assertThat(thrown).isInstanceOf(UndeclaredThrowableException.class);
                assertThat(thrown.getCause()).isInstanceOf(InterruptedException.class);
                assertThat(stillInterrupted).isTrue();
            }
        }

        @Test
        void close_workersHaveStoppedAndThreadIsInterrupted_throwsAndTheThreadStaysInterrupted() {
            // Arrange
            PendenzJava<Long> pendenz = PendenzJava.builder(new TaskTable<>(IdType.BIGINT)).inMemory().build();
            pendenz.startWorker().stop();
            Thread.currentThread().interrupt();

            // Act
            Throwable thrown = catchThrowable(pendenz::close);
            boolean stillInterrupted = Thread.interrupted();

            // Assert
            assertThat(thrown).isInstanceOf(UndeclaredThrowableException.class);
            assertThat(thrown.getCause()).isInstanceOf(InterruptedException.class);
            assertThat(stillInterrupted).isTrue();
        }
    }

    @Nested
    class InsideAHandler {
        @Test
        void runPending_handlerTimesOutInsideACallOfTheFacade_taskRecordsTheTimeout() {
            // Arrange
            AtomicReference<PendenzJava<Long>> queue = new AtomicReference<>();
            try (PendenzJava<Long> pendenz = PendenzJava.builder(db.createTable("handler_calls_facade"))
                    .dataSource(db.getDataSource())
                    .register(GREET_TYPE, (ctx, greeting) -> {
                        while (true) {
                            queue.get().find(4711L);
                        }
                    })
                    .build()) {
                queue.set(pendenz);
                Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));

                // Act
                pendenz.runPending(WorkerOptions.builder().executionTimeout(Duration.ofMillis(300)).build());

                // Assert
                assertThat(pendenz.find(id).orElseThrow().getLastError()).contains("Timed out");
            }
        }

        @Test
        void runPending_threadInterruptedFromElsewhereInsideACallOfTheFacade_nextHandlerOnItIsNotInterrupted() {
            // Arrange
            AtomicReference<PendenzJava<Long>> queue = new AtomicReference<>();
            AtomicBoolean interruptedAtStart = new AtomicBoolean(true);
            try (SpinningExecutor oneThread = new SpinningExecutor();
                    PendenzJava<Long> pendenz = PendenzJava.builder(db.createTable("handler_interrupted_elsewhere"))
                    .dataSource(db.getDataSource())
                    .handlerExecutor(oneThread)
                    .register(GREET_TYPE, (ctx, greeting) -> {
                        if (greeting.name().equals("Ada")) {
                            // Not the cancellation of the handler: an interrupt the worker knows nothing of
                            Thread.currentThread().interrupt();
                            queue.get().find(4711L);
                        } else {
                            interruptedAtStart.set(Thread.currentThread().isInterrupted());
                        }
                    })
                    .build()) {
                queue.set(pendenz);
                pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));
                pendenz.runPending();
                Long next = pendenz.enqueue(GREET_TYPE, new Greeting("Grace"));

                // Act
                pendenz.runPending();

                // Assert
                assertThat(pendenz.find(next).orElseThrow().getStatus()).isEqualTo(TaskStatus.SUCCEEDED);
                assertThat(interruptedAtStart).isFalse();
            }
        }
    }

    @Nested
    class Async {
        @Test
        void enqueueAsync_tableDoesNotExist_joinAndGetCarryTheSqlExceptionAsBefore() {
            try (PendenzJava<Long> pendenz = queueWithoutTables()) {
                CompletableFuture<Long> future = pendenz.enqueueAsync(GREET_TYPE, new Greeting("Ada"));

                // Act
                Throwable joined = catchThrowable(future::join);
                Throwable got = catchThrowable(future::get);

                // Assert
                assertThat(joined).isInstanceOf(CompletionException.class).hasCauseInstanceOf(SQLException.class);
                assertThat(got).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(SQLException.class);
            }
        }
    }
}
