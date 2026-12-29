# From Java

`pendenz-core-java` puts a facade in front of the queue: blocking methods
and `CompletableFuture` instead of suspend functions, and handlers that are
plain blocking methods. Its tests are written in Java, as proof that the
API reads well from there. The facade `PendenzJava` is in the package
`io.github.pendenzlib.javaapi`; the task types, options and tables are
those of the core, see the
[packages of the guide](guide.md#create-the-table). With Spring Boot the
starter brings the module along, and the application is set up as under
[Spring Boot from Java](spring.md#spring-boot-from-java). Until 0.6 is
on Maven Central, the modules come from a checkout of the repository,
see [Installation](../README.md#installation).

```java
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.jackson.JacksonPayloadCodec;
import io.github.pendenzlib.javaapi.PendenzJava;
import io.github.pendenzlib.javaapi.WorkerHandle;
import io.github.pendenzlib.schema.IdType;
import io.github.pendenzlib.schema.TaskTable;

record SendInvoice(long invoiceId, String customer) {}

TaskType<SendInvoice> sendInvoiceType = new TaskType<>("send-invoice", JacksonPayloadCodec.of(SendInvoice.class));

try (PendenzJava<Long> pendenz = PendenzJava.builder(new TaskTable<>(IdType.BIGINT, "billing_task"))
        .dataSource(dataSource)
        .register(sendInvoiceType, (ctx, payload) -> invoiceService.send(payload.invoiceId()))
        .build()) {
    pendenz.enqueue(sendInvoiceType, new SendInvoice(42L, "Globex"));
    try (WorkerHandle worker = pendenz.startWorker()) {
        // ...
    }
}
```

- A task type that needs more than name and codec is built with
  `TaskType.builder`, which names every aspect it sets and leaves the
  rest at their defaults
  ([ADR 0041](adr/0041-task-type-builder.md)):

  ```java
  TaskType<SendInvoice> sendInvoiceType = TaskType.builder("send-invoice", JacksonPayloadCodec.of(SendInvoice.class))
          .retryPolicy(new ExponentialBackoffRetryPolicy(8, Duration.ofSeconds(30)))
          .resource(TaskResourceAssignment.fixed("mail-server", 4))
          .executionTimeout(Duration.ofMinutes(2))
          .build();
  ```

  `toBuilder()` starts from an existing type, for a variant under
  another name with `name(...)` or to set the other aspects of a type
  made with `TaskType.withColumnPayload`, below. The 4 is a
  [limit](concepts.md#resource-limits) on how many tasks of the resource
  run at once, across all workers. It needs `enableResourceLimits()` on
  the builder of the queue and the limit table; without the call
  `build()` refuses the type.
- A table whose columns have other names is mapped with
  `TaskColumnMapping.builder()` and `CycleColumnMapping.builder()`, which name the
  columns that differ and leave the rest at the defaults:

  ```java
  TaskColumnMapping columnMapping = TaskColumnMapping.builder().id("job_id").type("kind").status("state").build();
  TaskTable<Long> jobs = new TaskTable<>(IdType.BIGINT, "billing_job", columnMapping);
  ```

  The constructors take every column by position, in the order of the
  KDoc. `toBuilder()` starts from an existing mapping.
- The types with a long constructor that an application calls have a
  builder ([ADR 0083](adr/0083-builders-for-long-constructors.md)):
  `JdbcTaskStore.builder(taskTable, connectionProvider, payloadColumns)`
  for a store with a dialect or tables of its own, and
  `TaskContext.builder`, `TaskRecord.builder` and `CycleRecord.builder`
  for tests. What is not set has the value of a first attempt or of a new
  row:

  ```java
  TaskContext<Long> task = TaskContext.builder(1L, "send-invoice", failedAt).resource("mail-server").build();
  Instant next = retryPolicy.calculateNextAttemptTime(new FailedAttempt(task, failedAt, new IOException("down")));
  ```

  A dialect that changes single statements of another one starts from
  them: `sql.toBuilder().readBacklog(statement).build()` on `TaskSql` and
  `CycleSql`.
- `TaskQuery.builder()` names each filter of a task list; the
  constructor takes them by position, and `createdBy`, `correlationId`
  and `lane` are all strings there:

  ```java
  TaskQuery failed = TaskQuery.builder().types("send-invoice").statuses(TaskStatus.FAILED).limit(100).build();
  TaskQuery ofTheCycle = TaskQuery.builder().cycle(cycleId).build();
  ```

  `cycle(id)` filters by the lane the cycle's tasks share, so no caller
  puts `cycle:` and the id together. `toBuilder()` starts from an
  existing query. `CycleQuery.builder()` does the same for the list of
  cycles (ADR 0075):

  ```java
  CycleQuery paused = CycleQuery.builder().types("send-invoice").statuses(CycleStatus.PAUSED).build();
  List<CycleRecord<Long>> cycles = pendenz.cycles().read(paused);
  ```
- A payload spread over typed columns needs no serialization library;
  two lambdas map it to the columns and back
  ([`guide.md`](guide.md)):

  ```java
  TaskType<SendInvoice> sendInvoiceType = TaskType.withColumnPayload(
          "send-invoice",
          List.of(new PayloadColumn("invoice_id", SqlType.BIGINT), new PayloadColumn("customer", SqlType.TEXT)),
          p -> Map.of("invoice_id", p.invoiceId(), "customer", p.customer()),
          v -> new SendInvoice(v.getLong("invoice_id"), v.getString("customer")));
  ```

  `TaskType.builder` takes a codec, not columns. A type with columns
  gets its retry policy, its resource and the rest through
  `toBuilder()`; in the chain the compiler needs the type of the first
  lambda's parameter:

  ```java
  TaskType<SendInvoice> sendInvoiceType = TaskType.withColumnPayload(
                  "send-invoice",
                  List.of(new PayloadColumn("invoice_id", SqlType.BIGINT), new PayloadColumn("customer", SqlType.TEXT)),
                  (SendInvoice p) -> Map.of("invoice_id", p.invoiceId(), "customer", p.customer()),
                  v -> new SendInvoice(v.getLong("invoice_id"), v.getString("customer")))
          .toBuilder()
          .retryPolicy(new ExponentialBackoffRetryPolicy(4, Duration.ofSeconds(30)))
          .resource(TaskResourceAssignment.fixed("mail-server", 2))
          .build();
  ```

  The [guide](guide.md#declare-a-task-type) lists the types of a column
  with their accessors.
- `JacksonPayloadCodec` comes from `pendenz-serialization-jackson`, for teams
  without kotlinx-serialization; payload upgrades work through it too,
  with `JacksonPayloadMigratorFactory.json` for objects and `.node` for any
  document. It refuses an `ObjectMapper` with default typing, and payload
  classes should not use `@JsonTypeInfo(use = CLASS)`: other writers of
  the table could name any class to instantiate.
- By default handlers run on `Dispatchers.IO`, so blocking inside them
  is expected; `handlerExecutor(...)` on the builder replaces it.
  A cancelled task interrupts the handler's thread.
- `enqueue(connection, type, payload)` enqueues inside the caller's
  transaction; `connectionProvider(...)` on the builder hands the queue
  connections from a transaction manager, such as Spring's, see
  [`spring.md`](spring.md).
- `enqueueAll(requests)` enqueues a list in one transaction and returns
  the ids in order; an optional second argument names the creator. A request is a type, a payload and
  optionally the options of a single enqueue:
  `new EnqueueRequest<>(sendInvoiceType, invoice, options)`. A creator in
  the options of a request comes before the one of the call.
- A test without a database builds the queue with `inMemory()` and calls
  `runPending()`, which runs what is due on the calling thread. The
  builder refuses the `enable...()` calls there; see the
  [guide](guide.md#test-without-a-database):

  ```java
  try (PendenzJava<Long> pendenz = PendenzJava.builder()
          .inMemory()
          .register(sendInvoiceType, (ctx, payload) -> sent.add(payload.customer()))
          .build()) {
      long id = pendenz.enqueue(sendInvoiceType, new SendInvoice(42L, "Globex"));
      pendenz.runPending();
      assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.SUCCEEDED);
  }
  ```

  A retry or a task with a later run time runs once the clock of the
  queue has reached it. The clock is a class of the test that moves when
  the test says so:

  ```java
  class MutableClock extends Clock {
      private Instant now = Instant.parse("2027-01-04T09:00:00Z");

      void advance(Duration duration) {
          now = now.plus(duration);
      }

      @Override
      public Instant instant() {
          return now;
      }

      @Override
      public ZoneId getZone() {
          return ZoneOffset.UTC;
      }

      @Override
      public Clock withZone(ZoneId zone) {
          return this;
      }
  }

  MutableClock clock = new MutableClock();
  try (PendenzJava<Long> pendenz = PendenzJava.builder()
          .inMemory()
          .clock(clock)
          .register(sendInvoiceType, (ctx, payload) -> {
              throw new IOException("mail server is down");
          })
          .build()) {
      long id = pendenz.enqueue(sendInvoiceType, new SendInvoice(42L, "Globex"));
      pendenz.runPending();
      clock.advance(Duration.ofMinutes(1));
      pendenz.runPending();
      assertThat(pendenz.find(id).orElseThrow().getAttempts()).isEqualTo(2);
  }
  ```

  What such a test does not show is in the guide under
  [what needs the database](guide.md#what-needs-the-database).
- `PendenzJava.wrap(pendenz)` puts the facade in front of a queue built
  with the Kotlin builder; `asKotlin()` goes the other way.
- `*Async` methods return a `CompletableFuture` and run on another
  thread, so they never join the caller's transaction. Closing the facade
  stops its workers and lets `*Async` calls already under way finish;
  afterwards it refuses new ones.
- `EnqueueOptions` and `CycleOptions` carry the optional parts of an
  enqueue and of a cycle. They are the classes of the core, in
  `io.github.pendenzlib` and `io.github.pendenzlib.cycle`, built with
  `EnqueueOptions.<Long>builder().lane("tenant-a").priority(3).build()`.
  Options are immutable, so a shared base can be refined per call:
  `base.toBuilder().lane("tenant-a").build()` leaves `base` as it was
  ([ADR 0063](adr/0063-the-operations-of-a-queue.md)).
- A cycle is planned with `cycles().plan(type, options)`, whose
  `PlanOptions` carry the start time, the predecessor and its
  `AwaitedPredecessorEnd`, the description, the creator and the id:
  `PlanOptions.<Long>builder().predecessorId(invoices).awaitedPredecessorEnd(AwaitedPredecessorEnd.ANY).build()`. `cycles().replan(id, startsAt,
  predecessorId, awaitedPredecessorEnd)` gives the whole plan, with `null` for a
  condition that is removed. `PlanOptions.<Long>builder().paused(true)`
  plans a cycle that no pass starts until `cycles().resume(id)`, and
  `cycles().pause(id)` does the same for a cycle that is planned already
  ([ADR 0064](adr/0064-pausing-a-planned-cycle.md)). The tasks of planned cycles come from a
  lambda on the builder:
  `cycleSource(SEND_INVOICE_TYPE, cycle -> CyclePlan.of(CycleTaskDefinition.query(UNSENT)))`
  ([ADR 0057](adr/0057-planned-cycles.md)). The lambda returns a
  `CyclePlan`, not the `CycleTaskDefinition` itself; its constructor also
  takes a priority and a resource,
  `new CyclePlan<>(CycleTaskDefinition.query(UNSENT), 0, CycleResource.none())`.
- `cancel`, `pause` and `resume` of `cycles()` take the id and the actor:
  `cycles().cancel(id, "carla")`. On a
  task, `cancel(id, reason, actor)` takes the reason first.
- Cycles of a type recur with `cycles().setRecurrence(IMPORT_ORDERS_TYPE,
  CycleRecurrence.afterEnd(Duration.ofHours(2)))` or
  `CycleRecurrence.cron("0 3 * * *", ZoneId.of("Europe/Berlin"))` or
  `CycleRecurrence.atInterval(Duration.ofDays(14), firstMonday)`; a
  third argument `false` writes the rule switched off.
  `cycles().removeRecurrence("import-orders")` deletes the row,
  `cycles().readRecurrences()` lists the rows. The builder has
  `enableRecurringCycles()` and `cycleRecurrence(type, recurrence)`,
  which inserts a row where the type has none
  ([ADR 0059](adr/0059-recurring-cycles.md),
  [ADR 0069](adr/0069-recurring-cycles-at-a-fixed-interval.md)).
- A cycle of one type follows every cycle of another with
  `cycleAfter(SCAN_TYPE, TRENDS_TYPE)` on the builder; a third argument
  `AwaitedPredecessorEnd.ANY` starts the successor behind a cancelled
  predecessor as well, where the rule without it has the pass call the
  successor off ([ADR 0067](adr/0067-successor-cycles.md)).
- The execution timeout of a type changes at runtime with
  `setExecutionTimeout(IMPORT_ORDERS_TYPE, Duration.ofMinutes(45))`;
  `removeExecutionTimeout("import-orders")` returns to the value from
  code, `readExecutionTimeouts()` lists the rows. The builder has
  `enableExecutionTimeouts()`
  ([ADR 0060](adr/0060-the-execution-timeout-of-a-task-type-at-runtime.md)).
- `pauses().pauseQueue("migration", "ada")` and
  `pauses().pauseType(IMPORT_ORDERS_TYPE, "partner is down")` keep every
  worker from claiming until `resumeQueue()` and
  `resumeType("import-orders")`; `readPauses()` lists the rows. The
  builder has `enablePauses()`
  ([ADR 0087](adr/0087-the-pause-of-a-queue.md)).
- A handler enqueues follow-ups with `ctx.enqueue(type, payload)`; the
  follow-up inherits the handler's lane, priority, creator and
  correlation. A lambda on the builder of the options sets what
  differs: `ctx.enqueue(REMIND_TYPE, reminder, o -> o.runAt(inAWeek))`. The
  builder starts with the inherited lane and priority; `o.lane(null)`
  leaves the lane. Setting `id`, `createdBy` or `correlationId` there
  throws an `IllegalArgumentException`.
- A handler starts a cycle with `ctx.startCycle(type, tasks)`, written
  with the task's outcome; description, priority, id and resource are
  set in a lambda:
  `ctx.startCycle(SEND_INVOICE_TYPE, tasks, o -> o.description("October"))`.
- A handler defers its task, blocks its resource or hands the task
  over to an operator by throwing `RetryLaterException`, `ResourceUnavailableException`
  or `HandOverException`, unchecked like any other exception; see
  [`concepts.md`](concepts.md#decisions-a-handler-reports).
- The blocking methods of the facade throw no checked exception
  ([ADR 0066](adr/0066-the-exceptions-of-the-java-facade.md)). A
  failure of the database arrives as `PendenzSqlException`, unchecked:
  `getCause()` returns the `SQLException` of the driver and
  `getSQLState()` its SQL state. Any other checked exception arrives as
  `UndeclaredThrowableException` with the original as its cause. A
  thread that is interrupted while a call waits gets that exception
  with an `InterruptedException` as the cause and stays interrupted;
  `close()` on such a thread tells the workers to stop and throws
  without waiting for them. Inside a handler, an interrupt that meets
  a call of the facade ends the handler as any interrupt does: a
  timeout is recorded as a timeout.
- The overloads that take the caller's `Connection`, of `enqueue`,
  `enqueueAll` and of `start`, `plan` and `replan` in `cycles()`,
  declare `throws SQLException`
  and throw it as it is, like the JDBC calls around them.
- The future of an `*Async` method fails with the exception as the
  core threw it: `join()` throws `CompletionException` and `get()`
  `ExecutionException`, each with the `SQLException` as its cause.
- A transaction manager written in Java implements
  `BlockingConnectionProvider` and goes to the builder's
  `connectionProvider(...)`; the queue calls it on the caller's thread.
  It opens its transactions at `READ COMMITTED`, see
  [`guide.md`](guide.md#the-isolation-level-of-the-transactions), and
  limits itself how long they wait for the database: the
  `transactionTimeout` of the worker does not reach it, see
  [`guide.md`](guide.md#when-the-database-does-not-answer).
  A checked exception it throws reaches the caller of the facade as
  described above.
- `handlerExecutor(...)` on the builder takes an `Executor` and applies to every handler,
  whether registered before or after it.
- `interceptor(BlockingTaskInterceptor)` on the builder encloses every
  handler registered through the facade, on the handler's own thread, so
  a thread-local it sets is visible to the handler. It calls
  `proceed.proceed()` exactly once; the first registered is the
  outermost. A `TaskInterceptor`, whose `intercept` is a Kotlin
  `suspend` function and so comes from Kotlin code such as a library,
  goes to the same builder method; it encloses every handler and the
  blocking interceptors, and is the way a coroutine context element
  reaches the handler's thread. See
  [`guide.md`](guide.md#around-every-handler).

  ```java
  PendenzJava<Long> pendenz = PendenzJava.builder()
          .dataSource(dataSource)
          .interceptor((ctx, proceed) -> {
              MDC.put("task.id", String.valueOf(ctx.getId()));
              try {
                  proceed.proceed();
              } finally {
                  MDC.remove("task.id");
              }
          })
          .build();
  ```
- `callerContextProvider(CallerContextProvider)` on the builder supplies
  actor and correlation id where a call leaves them out; a Java class
  overrides `resolveActor()`, `resolveCorrelationId()` or both.
  `enqueueAsync` reads them on the calling thread before it hands the
  write on. See
  [`guide.md`](guide.md#who-calls).
- `find(id)` returns an `Optional<TaskRecord<ID>>`, `readTasks(query)` a
  list of `TaskRecord`s. `getLastError()`
  is what the last failed attempt left; `getStatusReason()` is the
  reason given for the status: why the task is held, cancelled or
  deferred, why its handler reported its resource as unavailable, or why
  a validator refused its result
  ([ADR 0056](adr/0056-the-reason-for-the-status-of-a-task.md)).
- `lastErrorFormatter(LastErrorFormatter)` on the builder decides what a
  failed attempt stores in `last_error`; a lambda
  `(context, error) -> ...` returns the text. See
  [`guide.md`](guide.md#what-last_error-says).
- `PostgresSchemaCheck.check(dataSource, pendenz.asKotlin())` returns
  the tables and columns that are missing or too narrow for what the
  queue will write, as a `List<SchemaFinding>`; each has
  `getSeverity()`, `getTable()`, `getColumn()` and `getMessage()`. It
  declares `throws SQLException` for a catalog that cannot be read. See
  [`guide.md`](guide.md#check-the-schema-against-the-queue).
- `measureClockDifference()` returns how far the clock of the queue is from
  the time of its database as an `Optional<Duration>`, positive when
  the clock is ahead and empty for the in-memory store. See
  [`guide.md`](guide.md#the-clocks-of-several-instances).
