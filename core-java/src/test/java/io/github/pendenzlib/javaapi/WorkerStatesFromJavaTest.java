package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.WorkerOptions;
import io.github.pendenzlib.WorkerState;
import io.github.pendenzlib.WorkerWakeUpStrategy;
import io.github.pendenzlib.claim.ClaimContext;
import io.github.pendenzlib.claim.ClaimRequest;
import io.github.pendenzlib.claim.ClaimStrategy;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.resource.TaskResourceAssignment;
import io.github.pendenzlib.schema.PostgresDdlGenerator;
import io.github.pendenzlib.schema.ResourceLimitTable;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.store.ClaimedTask;
import io.github.pendenzlib.testing.PostgresDatabase;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import javax.sql.DataSource;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlinx.coroutines.BuildersKt;
import kotlinx.coroutines.CoroutineStart;
import kotlinx.coroutines.GlobalScope;
import kotlinx.coroutines.Job;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.LoggerFactory;

/** What the workers of a facade say about their polls, and the log of one that ended by itself (ADR 0079). */
class WorkerStatesFromJavaTest {

    @RegisterExtension
    static final PostgresDatabase db = new PostgresDatabase();

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);
    static final Duration TEN_SECONDS = Duration.ofSeconds(10);

    private final Logger logger = (Logger) LoggerFactory.getLogger(PendenzJava.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    /** Ends the worker, which outlives every exception and no error. */
    static final class ClaimStrategyWithoutItsLibrary implements ClaimStrategy {
        @Override
        public <ID> List<ClaimedTask<ID>> claim(ClaimContext<ID> claimContext, ClaimRequest request) {
            throw new NoClassDefFoundError("com/example/Weights");
        }
    }

    /** A provider whose own timeout cancels every call while it is cancelling, which is no stop of the worker. */
    static final class CancelledConnectionProvider implements BlockingConnectionProvider {
        private final DataSource dataSource;
        final AtomicInteger cancelledCount = new AtomicInteger();
        volatile boolean isCancelling;

        CancelledConnectionProvider(DataSource dataSource) {
            this.dataSource = dataSource;
        }

        @Override
        public <T> T runInTransaction(Function<Connection, T> block) {
            if (isCancelling) {
                cancelledCount.incrementAndGet();
                throw new CancellationException("no connection within a second");
            }
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                T result = block.apply(connection);
                connection.commit();
                return result;
            } catch (SQLException exception) {
                throw new IllegalStateException(exception);
            }
        }
    }

    /** Starts a coroutine beside the wait, in the context of the worker, and that coroutine throws. */
    static final class WakeUpStrategyWithAFailingCoroutine implements WorkerWakeUpStrategy {
        @Override
        public Object await(Set<String> types, Duration atMost, Continuation<? super Unit> continuation) {
            CoroutineContext context = continuation.getContext().minusKey(Job.Key);
            BuildersKt.launch(GlobalScope.INSTANCE, context, CoroutineStart.DEFAULT, (scope, done) -> {
                throw new IllegalStateException("the broker is gone");
            });
            return WorkerWakeUpStrategy.POLLING.await(types, atMost, continuation);
        }
    }

    @BeforeEach
    void readTheLog() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void leaveTheLog() {
        logger.detachAppender(appender);
    }

    private static PendenzJava<Long> queue() {
        return PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build();
    }

    @Test
    void getWorkerStates_runningWorker_successfulPollAndNoneOpen() {
        // Arrange
        try (PendenzJava<Long> pendenz = queue()) {

            // Act
            pendenz.startWorker(WorkerOptions.builder().pollInterval(Duration.ofHours(1)).build());

            // Assert
            await().atMost(TEN_SECONDS).untilAsserted(() -> {
                List<WorkerState> states = pendenz.getWorkerStates();
                assertThat(states).hasSize(1);
                assertThat(states.get(0).getLastPollSucceededAt()).isNotNull();
                assertThat(states.get(0).getOpenPollDuration()).isZero();
            });
        }
    }

    @Test
    void startWorker_workerEndsByAnError_oneEntryAtErrorWithTheException() {
        // Arrange
        try (PendenzJava<Long> pendenz = queue()) {

            // Act
            WorkerHandle worker = pendenz.startWorker(WorkerOptions.builder()
                    .claimStrategy(new ClaimStrategyWithoutItsLibrary())
                    .build());

            // Assert
            await().atMost(TEN_SECONDS).untilAsserted(() -> assertThat(appender.list)
                    .singleElement()
                    .satisfies(entry -> {
                        assertThat(entry.getLevel()).isEqualTo(Level.ERROR);
                        assertThat(entry.getThrowableProxy().getClassName())
                                .isEqualTo(NoClassDefFoundError.class.getName());
                    }));
            assertThat(worker.isRunning()).isFalse();
            assertThat(pendenz.getWorkerStates()).isEmpty();
        }
    }

    @Test
    void startWorker_connectionProviderCancelledAtTheStart_workerGoesOnAndTheTaskRunsLater() {
        // Arrange
        TaskType<Greeting> limitedType = GREET_TYPE.toBuilder()
                .resource(TaskResourceAssignment.fixed("mail-server", 4))
                .build();
        TaskTable<Long> table = db.createTable("java_start");
        ResourceLimitTable limitTable = new ResourceLimitTable(table.getName() + "_limit");
        db.sql(PostgresDdlGenerator.createResourceLimitTable(limitTable));
        CancelledConnectionProvider provider = new CancelledConnectionProvider(db.getDataSource());
        CountDownLatch greeted = new CountDownLatch(1);
        try (PendenzJava<Long> pendenz = PendenzJava.builder(table)
                .connectionProvider(provider)
                .enableResourceLimits(limitTable)
                .register(limitedType, (ctx, p) -> greeted.countDown())
                .build()) {
            pendenz.enqueue(limitedType, new Greeting("Ada"));
            provider.isCancelling = true;

            // Act
            WorkerHandle worker = pendenz.startWorker(
                    WorkerOptions.builder().pollInterval(Duration.ofMillis(20)).build());

            // Assert
            await().atMost(TEN_SECONDS).untilAsserted(() -> assertThat(provider.cancelledCount).hasValueGreaterThan(1));
            assertThat(worker.isRunning()).isTrue();
            provider.isCancelling = false;
            await().atMost(TEN_SECONDS).untilAsserted(() -> assertThat(greeted.getCount()).isZero());
            assertThat(appender.list).isEmpty();
        }
    }

    @Test
    void startWorker_coroutineOfTheWakeUpStrategyFails_oneEntryAtErrorAndTheWorkerGoesOn() {
        // Arrange
        try (PendenzJava<Long> pendenz = queue()) {

            // Act
            WorkerHandle worker = pendenz.startWorker(WorkerOptions.builder()
                    .pollInterval(Duration.ofHours(1))
                    .wakeUpStrategy(new WakeUpStrategyWithAFailingCoroutine())
                    .build());

            // Assert
            await().atMost(TEN_SECONDS).untilAsserted(() -> assertThat(appender.list)
                    .singleElement()
                    .satisfies(entry -> {
                        assertThat(entry.getLevel()).isEqualTo(Level.ERROR);
                        assertThat(entry.getThrowableProxy().getMessage()).isEqualTo("the broker is gone");
                    }));
            assertThat(worker.isRunning()).isTrue();
        }
    }

    @Test
    void stop_runningWorker_nothingLogged() {
        // Arrange
        try (PendenzJava<Long> pendenz = queue()) {
            WorkerHandle worker = pendenz.startWorker();

            // Act
            worker.stop();

            // Assert
            assertThat(appender.list).isEmpty();
        }
    }

    @Test
    void close_runningWorker_nothingLogged() {
        // Arrange
        PendenzJava<Long> pendenz = queue();
        pendenz.startWorker();

        // Act
        pendenz.close();

        // Assert
        assertThat(appender.list).isEmpty();
    }
}
