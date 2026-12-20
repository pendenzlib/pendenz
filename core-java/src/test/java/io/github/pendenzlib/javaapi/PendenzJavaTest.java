package io.github.pendenzlib.javaapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.pendenzlib.EnqueueOptions;
import io.github.pendenzlib.ExponentialBackoffRetryPolicy;
import io.github.pendenzlib.javaapi.GreetingCodec.Greeting;
import io.github.pendenzlib.javaapi.testing.DeadWorkerStore;
import io.github.pendenzlib.Retention;
import io.github.pendenzlib.TaskContext;
import io.github.pendenzlib.listener.TaskListener;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.WorkerOptions;
import io.github.pendenzlib.schema.IdType;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.testing.MutableClock;
import io.github.pendenzlib.TaskRecord;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Written in Java on purpose: these tests fail to compile if the facade stops being pleasant to
 * call from Java. They run against the in-memory store; the queue itself is covered in Kotlin.
 */
class PendenzJavaTest {

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", GreetingCodec.INSTANCE);

    @Nested
    class Enqueue {
        @Test
        void enqueue_defaultTable_returnsALongIdAndFindReadsItBack() {
            // Arrange
            try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {

                Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"));

                // Assert
                Optional<TaskRecord<Long>> record = pendenz.find(id);
                assertThat(record).isPresent();
                assertThat(record.get().getStatus()).isEqualTo(TaskStatus.PENDING);
                assertThat(record.get().getPayload().get("payload").toString()).contains("Ada");
            }
        }

        @Test
        void enqueue_uuidTableWithOptions_storesKeyCreatorAndChosenId() {
            // Arrange
            TaskTable<UUID> table = new TaskTable<>(IdType.UUID, "greeting_task");
            UUID chosen = UUID.fromString("7d3f0a5e-2c1b-4e8a-9f6d-0b1c2d3e4f50");
            try (PendenzJava<UUID> pendenz = PendenzJava.builder(table).inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {
                EnqueueOptions<UUID> options =
                        EnqueueOptions.<UUID>builder().id(chosen).idempotencyKey("ticket-4711").createdBy("ada").build();

                UUID id = pendenz.enqueue(GREET_TYPE, new Greeting("Bob"), options);

                // Assert
                assertThat(id).isEqualTo(chosen);
                TaskRecord<UUID> record = pendenz.find(chosen).orElseThrow();
                assertThat(record.getIdempotencyKey()).isEqualTo("ticket-4711");
                assertThat(record.getCreatedBy()).isEqualTo("ada");
            }
        }

        @Test
        void enqueue_optionsWithResourceAndCorrelation_storesBoth() {
            try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {
                EnqueueOptions<Long> options =
                        EnqueueOptions.<Long>builder().resource("mail-server").correlationId("order-77").build();

                Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Dan"), options);

                // Assert
                TaskRecord<Long> record = pendenz.find(id).orElseThrow();
                assertThat(record.getResource()).isEqualTo("mail-server");
                assertThat(record.getCorrelationId()).isEqualTo("order-77");
            }
        }

        @Test
        void enqueueAsync_defaultTable_completesWithTheId() throws Exception {
            try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build()) {

                Long id = pendenz.enqueueAsync(GREET_TYPE, new Greeting("Cleo")).get();

                assertThat(pendenz.findAsync(id).get()).isPresent();
            }
        }
    }

    @Nested
    class Execution {
        @Test
        void runPending_blockingHandler_returnsAfterItRanAndRecordsSucceeded() {
            // Arrange
            List<String> greeted = new CopyOnWriteArrayList<>();
            try (PendenzJava<Long> pendenz =
                    PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> greeted.add(p.name())).build()) {
                Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Dan"));

                int ran = pendenz.runPending();

                // Assert
                assertThat(ran).isEqualTo(1);
                assertThat(greeted).containsExactly("Dan");
                assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.SUCCEEDED);
            }
        }

        @Test
        void startWorker_blockingHandlerThatThrows_recordsRetryPendingWithTheMessage() {
            // Arrange
            TaskType<Greeting> flakyType =
                    new TaskType<>("flaky", GreetingCodec.INSTANCE, new ExponentialBackoffRetryPolicy(3, Duration.ofMinutes(1)));
            try (PendenzJava<Long> pendenz = PendenzJava.builder()
                    .inMemory()
                    .register(flakyType, (ctx, p) -> {
                        throw new IllegalStateException("mail server down");
                    })
                    .build()) {
                Long id = pendenz.enqueue(flakyType, new Greeting("Eve"));

                // Act
                try (WorkerHandle worker = pendenz.startWorker(WorkerOptions.builder().pollInterval(Duration.ofMillis(20)).build())) {

                    // Assert
                    await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                        TaskRecord<Long> record = pendenz.find(id).orElseThrow();
                        assertThat(record.getStatus()).isEqualTo(TaskStatus.SCHEDULED);
                        assertThat(record.getLastError()).contains("mail server down");
                    });
                    assertThat(worker.isRunning()).isTrue();
                }
            }
        }

        @Test
        void close_blockingHandlerIgnoresInterruption_itsResultIsRecordedNotGivenBack() {
            // Arrange: a handler that sleeps through the interrupt, as blocking code that ignores interrupts does
            PendenzJava<Long> pendenz = PendenzJava.builder()
                    .inMemory()
                    .register(GREET_TYPE, (ctx, p) -> {
                        long until = System.currentTimeMillis() + 400;
                        while (System.currentTimeMillis() < until) {
                            try {
                                Thread.sleep(50);
                            } catch (InterruptedException ignored) {
                                // keeps going on purpose
                            }
                        }
                    })
                    .build();
            Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Gus"));
            pendenz.startWorker(WorkerOptions.builder()
                    .pollInterval(Duration.ofMillis(20))
                    .shutdownTimeout(Duration.ofMillis(50))
                    .build());
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.RUNNING));

            // Act
            pendenz.close();

            // Assert
            assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.SUCCEEDED);
        }

        @Test
        void close_workerRunning_stopsItAndReturns() {
            // Arrange
            PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build();
            WorkerHandle worker = pendenz.startWorker();

            pendenz.close();

            assertThat(worker.isRunning()).isFalse();
        }
    }

    @Nested
    class Hooks {
        /** Implements one hook only: proves the other methods have Java default implementations. */
        static class CountingListener implements TaskListener<Long> {
            final List<Long> succeeded = new CopyOnWriteArrayList<>();

            @Override
            public void onSucceeded(TaskContext<Long> task, Duration runDuration) {
                succeeded.add(task.getId());
            }
        }

        @Test
        void listener_implementsOneHookOnly_isCalledForThatHook() {
            // Arrange
            CountingListener listener = new CountingListener();
            try (PendenzJava<Long> pendenz =
                    PendenzJava.builder().inMemory().listener(listener).register(GREET_TYPE, (ctx, p) -> {}).build()) {
                Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Fay"));

                pendenz.runPending();

                assertThat(listener.succeeded).containsExactly(id);
            }
        }

        @Test
        void listener_expiredLockTheStoreDoesNotTake_hearsTheTaskAndTheStoresException() {
            // Arrange
            List<String> heard = new CopyOnWriteArrayList<>();
            TaskListener<Long> listener = new TaskListener<>() {
                @Override
                public void onExpiredLockNotRecorded(TaskContext<Long> task, Throwable error) {
                    heard.add(task.getId() + ": " + error.getMessage());
                }
            };
            DeadWorkerStore store = new DeadWorkerStore();
            MutableClock clock = new MutableClock();
            try (PendenzJava<Long> pendenz = PendenzJava.builder()
                    .store(store)
                    .clock(clock)
                    .listener(listener)
                    .register(GREET_TYPE, (ctx, p) -> {})
                    .build()) {
                Long id = pendenz.enqueue(GREET_TYPE, new Greeting("Hal"));
                store.claimAndDie(GREET_TYPE.getName(), clock.instant());
                clock.advance(Duration.ofSeconds(1));

                // Act
                pendenz.runPending();

                // Assert
                assertThat(heard).containsExactly(id + ": this row is closed");
            }
        }
    }

    @Nested
    class Options {
        @Test
        void builder_nothingSet_buildsTheDefaultsOfWorkerOptions() {
            WorkerOptions built = WorkerOptions.builder().build();

            assertThat(built).usingRecursiveComparison().isEqualTo(new WorkerOptions());
        }

        @Test
        void toBuilder_parallelismChanged_keepsTheOtherSettings() {
            WorkerOptions base = WorkerOptions.builder().pollInterval(Duration.ofSeconds(2)).build();

            WorkerOptions changed = base.toBuilder().parallelism(8).build();

            // Assert
            assertThat(changed.getParallelism()).isEqualTo(8);
            assertThat(changed.getPollInterval()).isEqualTo(Duration.ofSeconds(2));
        }

        @Test
        void builder_onlyPollIntervalSet_keepsTheDefaultsJavaReadsAsFields() {
            WorkerOptions built = WorkerOptions.builder().pollInterval(Duration.ofSeconds(2)).build();

            // Assert
            assertThat(built.getPollInterval()).isEqualTo(Duration.ofSeconds(2));
            assertThat(built.getHeartbeatInterval()).isEqualTo(WorkerOptions.DEFAULT_HEARTBEAT_INTERVAL);
            assertThat(built.getWakeUpStrategy()).isSameAs(WorkerOptions.DEFAULT_WAKE_UP_STRATEGY);
        }
    }

    @Nested
    class TaskTypes {
        @Test
        void runMaintenance_retentionFromJavaPassed_deletesTheSucceededTask() {
            // Arrange
            TaskType<Greeting> type = new TaskType<>(
                    "greet", GreetingCodec.INSTANCE, new ExponentialBackoffRetryPolicy(), 2, java.util.Map.of(), Retention.delete(Duration.ofDays(7)));
            MutableClock clock = new MutableClock();
            try (PendenzJava<Long> pendenz =
                    PendenzJava.builder().inMemory().clock(clock).register(type, (ctx, p) -> {}).build()) {
                Long id = pendenz.enqueue(type, new Greeting("Gus"));
                pendenz.runPending();
                clock.advance(Duration.ofDays(8));

                int removed = pendenz.runMaintenance();

                // Assert
                assertThat(removed).isEqualTo(1);
                assertThat(pendenz.find(id)).isEmpty();
            }
        }
    }
}
