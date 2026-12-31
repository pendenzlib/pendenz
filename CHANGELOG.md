# Changelog

All notable changes to Pendenz are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and the project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
Before 1.0, a minor version may break the API; every break is named here.

## [Unreleased]

### Added

- **The pause of a queue and of a task type** (ADR 0087). With
  `Pendenz.Builder.enablePauses()` a row in the table `pendenz_pause`
  keeps every worker from claiming tasks of a type, or of every type with
  `*`, and from starting planned cycles of it; running handlers finish.
  `Pendenz.pauses` has `pauseQueue`, `pauseType`, `resumeQueue`,
  `resumeType` and `readPauses`, `PendenzJava.pauses()` the blocking
  counterparts, and operators write the row with SQL.
  `PostgresDdlGenerator.createPauseTable` generates the table, and the
  schema check covers it. The guide has a recipe that brings a queue to
  rest before a migration. With pauses enabled, the builder refuses a
  task type named `*`. For stores and dialects: `TaskStore.pauses`
  returns null by default, and `SqlDialect.createPauseSql` throws by
  default.
- `TaskStore.readPayload`, `ClaimedTask.isPayloadLeftOut`,
  `TaskSql.readPayload` with its builder method and
  `TaskSql.PAYLOAD_LEFT_OUT_ALIAS` (ADR 0085): how a worker reads a payload
  that the claim left out because of its size.
- `WorkerOptions.transactionTimeout`, with its builder method and
  `pendenz.worker.transaction-timeout` (ADR 0084): how long a worker waits
  in its own transactions for a statement, a lock or an answer of the
  database. The default is a third of the lock timeout, zero turns it
  off. A `ConnectionProvider` finds the limit as `TransactionTimeLimit` in
  the coroutine context; `WorkerOptions.transactionTimeLimit` is the one
  in effect.
- **Builders for long constructors** (ADR 0083): `JdbcTaskStore.builder`,
  `TaskContext.builder`, `TaskRecord.builder` and `CycleRecord.builder`
  take the required values and name each other one with a setter.
  `TaskSql.toBuilder()` and `CycleSql.toBuilder()` replace single
  statements of a dialect. The constructors stay. From Java,
  `new DataSourceConnectionProvider(dataSource)` needs no dispatcher.
- `TaskStore.readIsolationLevel` (ADR 0080) names the isolation level of
  a transaction. The default returns null, and a worker does not check a
  store that names none.
- **The health of a worker** (ADR 0079). `Pendenz.getWorkerStates()`, and
  the same on `PendenzJava`, returns a `WorkerState` per running worker:
  when a poll last succeeded, and for how long one has been open because
  it failed or did not return. With the actuator, the Spring Boot starter
  has a health component `pendenz` that is `DOWN` when the worker ended by
  itself or no poll succeeded for `pendenz.health.poll-tolerance`, one
  minute by default, and one poll interval.
- **The list of cycles** (ADR 0075). `cycles.read(CycleQuery)` returns the
  cycles that match, newest first by creation: filters for types,
  statuses and creator, a limit of 50 by default, and `continueAfter`
  for the next page with a `CycleCursor`. `CycleQuery.builder()` sets
  the filters by name, and the Java facade has the same call.

- **`CycleResource.none()`** (ADR 0074) starts a cycle whose tasks have no
  resource, whatever their type decides, for a query and for a list of
  payloads. It goes where `CycleResource.fixed(name)` goes: the options
  of `cycles.start` and `ctx.startCycle`, and a `CyclePlan`. A Kotlin
  `when` over `CycleResource` needs a branch for `CycleResource.None`.

- **Successor cycles** (ADR 0067). `Pendenz.Builder.cycleAfter(
  predecessor, type)` declares that a cycle of one type follows every
  cycle of another. The transaction that starts a cycle of the
  predecessor type inserts the successor as `PLANNED` behind it,
  created by `successor:` and the name of the predecessor type: for
  `cycles.start`, for a handler's `startCycle` and for the start of a
  planned cycle by the pass. The listener hears the plan in
  `onCycleMoved` after the start. Behind a cancelled predecessor the
  next pass for cycles calls the successor off and reports
  `CANCEL_CYCLE` with the creator as actor; the optional third
  argument `AwaitedPredecessorEnd.ANY` starts it there instead. The schema
  check reports a `created_by` column that is too narrow for the
  creator of a rule as an error, on the task table and on the cycle
  table. The builder of the Java facade has the same method, with
  and without the end.
- **The end of a cycle as an event** (ADR 0068).
  `TaskListener.onCycleFinished` is called once for every cycle the
  pass for cycles marks `FINISHED`, after the commit, with a
  `FinishedCycle`: id, type, the time of the finish and the number of
  tasks that were `FAILED` when the cycle was marked. The listener of
  a pass hears the end of a cycle before the start of a cycle that
  waited for it. A cancel is reported as before, in `onCycleMoved`.
  `pendenz-micrometer` counts the ends in `pendenz.cycles.finished`,
  tagged with the type and with `failures`, `none` or `some`.
- **`TaskContext.cycleId`**: the id of the cycle a task belongs to,
  null for a task outside a cycle. A handler that writes rows which
  refer to the cycle reads it there instead of cutting it out of the
  lane.
- **A cause for the decisions a handler throws**:
  `RetryLaterException`, `ResourceUnavailableException` and
  `HandOverException` take an optional `cause` as their last
  constructor argument, for interceptors and logs of the application.
  The queue records the same outcome and does not store the cause.
- **The constructors of `CycleEvent` and `OperatorMove` are public**,
  so that the test of a listener can build the event it hands over.
- **`PendenzSqlException`** in `pendenz-core-java` (ADR 0066): the
  unchecked exception the blocking methods of the Java facade throw
  for a failure of the database, with the `SQLException` as its
  typed cause and `getSQLState()`.
- **`WorkerOptions.failureLogInterval`** (ADR 0065), one minute by
  default, with its builder method and the starter's property
  `pendenz.worker.failure-log-interval`: how often a step that keeps
  failing writes its log entry. A line at `INFO` says when a step runs
  again after failures that were not logged.
- **A planned cycle can be paused** (ADR 0064). `cycles.plan(type) {
  paused = true }` plans a cycle that the pass does not start until
  `cycles.resume(id)`; `cycles.pause(id)` does the same for a cycle that
  is planned already. The cycle stays `PLANNED` and keeps its start
  time and its predecessor, and the cycles planned behind it wait with
  it. New: `PlanOptions.paused`, `CycleRecord.paused`,
  `CycleColumnMapping.paused`, the column in the progress view.
- **`EnqueueOptions`, `CycleOptions` and `PlanOptions` in the core**
  (ADR 0063): the optional attributes of an enqueue, of a cycle and of
  a plan as values with a constructor of named parameters, `builder()`
  and `toBuilder()`. An instance can be kept and passed to many calls.
- **`CycleService` and `ResourceService`** (ADR 0063), the classes behind
  `Pendenz.cycles` and `Pendenz.resources`, and `CyclesJava` and
  `ResourcesJava` in `pendenz-core-java`.
- `Pendenz.readSchedules()` and `PendenzJava.readSchedules()` read where every
  schedule stands: its newest occurrence, its last success and its next
  run (ADR 0034).
- `pendenz-micrometer`: the gauges `pendenz.schedules.next.run` and
  `pendenz.schedules.last.success` per schedule, refreshed with the
  backlog gauges (ADR 0034).
- `pendenz-spring-boot-starter`: `ScheduleRegistration` beans, and the
  properties `pendenz.schedules.<name>.enabled`, `.cron` and `.zone`
  (ADR 0034).
- Decisions a handler reports by throwing (ADR 0035):
  `RetryLaterException` defers the task without counting the attempt,
  `ResourceUnavailableException` also blocks the resource until a given
  time, `HandOverException` holds the task, `ON_HOLD`, for an operator. Resource
  blocks live in an optional table (`enableResourceBlocks()`,
  `PostgresDdlGenerator.createResourceBlockTable`) and are operated with SQL or
  `resources.block`, `resources.unblock` and `resources.readBlocks`. The
  block covers exactly the resource the handler reports; `%`, `_` and a
  backslash in its name are escaped in the row (ADR 0077). A row written
  with SQL or `resources.block` may be a `LIKE` pattern. A task that
  reports its own resource waits behind the block as `PENDING`, with the
  reason in `status_reason`, and runs again when the block ends or is
  lifted (ADR 0078). The listener
  gains `onDeferred`, `onHandedOver` and `onResourceBlocked`.
- `TaskInterceptor`, registered with `Pendenz.Builder.interceptor`,
  encloses every handler run inside the execution timeout; in
  `pendenz-core-java`, `BlockingTaskInterceptor` does the same on the
  handler's thread for handlers registered through the facade
  (ADR 0036).
- `CallerContextProvider`, registered with `callerContextProvider` on either builder,
  supplies the actor and correlation id of `enqueue`, `cycles.start`
  and the operator and cycle actions when a call leaves them out
  (ADR 0036). An overload of `Pendenz.enqueue` takes the provider to ask,
  for code that hands the call to another thread.
- `pendenz-spring-boot-starter`: `TaskInterceptor`,
  `BlockingTaskInterceptor` and `CallerContextProvider` beans (ADR 0036).
- `Pendenz.queueSchema` reports the task table and the optional cycle,
  resource limit and resource block tables a queue on the database
  store uses; `ResourceLimitColumnMapping` and `ResourceBlockColumnMapping` gain
  `columnNames` (ADR 0037).
- `pendenz-micrometer`: the execution timer records the outcomes
  `deferred` and `handed_over`, and the counter
  `pendenz.resources.blocked` counts resource blocks (ADR 0022, amended
  for ADR 0035).
- `TaskType.executionTimeout` sets how long one run of the type's
  handler may take, shorter or longer than the worker's
  `executionTimeout`, which stays the default for types without one
  (ADR 0039).
- Rate limits per resource (ADR 0040): a rate table with exact names or
  `LIKE` patterns says how many tasks of a resource may be claimed
  within a window, across all workers; every claim of a rate-limited
  task is a row in a start table, which the maintenance sweep cleans
  up. Enabled with `enableResourceRates()` beside
  `enableResourceLimits()`, created with
  `PostgresDdlGenerator.createResourceRateTable` and `createResourceStartTable`,
  operated with SQL or `resources.setRate`, `resources.removeRate` and
  `resources.readRates` on both facades; `TaskResourceAssignment.fixed` and
  `fromPayload` seed a rate with `maxStarts` and `period`.
  `Pendenz.queueSchema` reports both tables, and the Spring starter's schema
  check covers them. `TaskStore.resourceRates` and
  `SqlDialect.createResourceRateSql` have defaults, so custom stores
  and dialects keep compiling.
- `TaskType.builder(name, codec)` and `TaskType.builder(name, payloadMapping)`
  build a task type one aspect at a time, for Java callers without
  named arguments; `toBuilder()` starts from an existing type
  (ADR 0041).
- `TaskColumnMapping.builder()`, `CycleColumnMapping.builder()` and
  `TaskQuery.builder()` build a column mapping and a task query one
  name at a time, for Java callers without named arguments;
  `toBuilder()` starts from an existing one. The query builder's
  `cycle(id)` filters by the lane of a cycle's tasks. The constructors
  are unchanged.
- `TaskContext.createdAt`, when the task was enqueued, and
  `TaskContext.deadline`, when the current run's execution timeout
  ends; the deadline is null where no run is going on (ADR 0042).
- `LastErrorFormatter`, registered with `lastErrorFormatter` on either
  builder or as one bean in the Spring starter, decides the text a
  failed attempt stores in `last_error`; `Throwable.toString()` stays
  the default (ADR 0043).
- `DuplicateKeyAction.REPLACE` on a task type, set with `duplicateKeyAction`:
  a repeat enqueue with a taken idempotency key replaces the existing
  task while it is `PENDING` or `SCHEDULED`, with payload, run time,
  lane, priority, resource and preview; `KEEP` stays the default
  (ADR 0044).
- `Retention.byStatus(succeeded, failed, cancelled)` gives `SUCCEEDED`,
  `FAILED` and `CANCELLED` rows a rule each; `TaskStore` gains overloads
  of `deleteFinished` and `archiveFinished` with the statuses to remove,
  whose default serves all three statuses together, so custom stores
  keep compiling (ADR 0045, ADR 0053).
- `restart` takes every finished task, `SUCCEEDED`, `FAILED` or
  `CANCELLED`; a held task is resumed, not restarted (ADR 0054). A restart in a `FINISHED`
  cycle makes the cycle `ACTIVE` again in the same transaction; in a
  `CANCELLED` cycle it returns false. The generated `_restart` does the
  same when it is generated with a cycle table (ADR 0053).
- `Pendenz.enqueueAll` and `PendenzJava.enqueueAll` enqueue a list of
  `EnqueueRequest`s in one transaction, of their own or the caller's,
  with the result of single enqueues in order; the JDBC store writes
  them as one batch. A request is a type, a payload and an
  `EnqueueOptions`, and has the id type of the queue as its first type
  parameter: `EnqueueRequest<ID, P>`. The creator of a request comes
  before the `createdBy` of `enqueueAll`, which comes before
  `CallerContextProvider`. Kotlin infers the id type where the request is
  built in the call of `enqueueAll`; a list that is built before names
  it (ADR 0063). `TaskStore.insertAll` defaults to calling `insert`
  per task, so custom stores keep compiling. A handler's follow-ups are
  inserted the same way (ADR 0046).
- `TaskContext.startCycle` starts a cycle from a handler: the worker
  inserts the cycle row and the cycle's tasks in the transaction that
  records the task as `SUCCEEDED`, after the follow-ups, and a query
  runs then. The cycle and its tasks inherit creator and correlation
  id, the tasks name the starting task as their parent and take its
  priority unless one is given. The attributes are set in a block on
  the builder of `CycleOptions`, which starts with that priority, from
  Java in a lambda; a block that sets `createdBy` or `correlationId`
  ends the call with an `IllegalArgumentException` (ADR 0063).
  `CycleStore.isQueryInsertSupported` says whether a
  store can run the query form; it defaults to true, so custom stores
  keep compiling (ADR 0047).

- An outcome that cannot be written is recorded as a failed attempt
  with the error of the write, instead of leaving the task `RUNNING`
  until its lock expires: a follow-up that violates a constraint, a
  cycle query that fails, a text the table refuses. The retry policy
  and the listener receive the new `OutcomeNotRecordedException`, whose
  `isRefused` tells a refusal by the database from any other failure.
  `WorkerOptions.refusedWriteRetryPeriod`, `TaskType.refusedWriteRetryPeriod` and
  `pendenz.worker.refused-write-retry-period` set how long a refused write is
  repeated, 300 ms by default (ADR 0048).
- `TaskListener.onExpiredLockNotRecorded` reports a task whose lock
  expired and whose failed attempt the table does not take; the task
  stays `RUNNING`, and the worker tries again after one lock timeout.
  `pendenz-micrometer` counts these reports in
  `pendenz.tasks.unrecorded`, tagged with the task type (ADR 0049).
- `PostgresSchemaCheck.check(dataSource, pendenz)` returns, as a list
  of `SchemaFinding`, the tables and columns of a queue that are
  missing and the columns too narrow for values the queue will write:
  status names, registered task types, the worker id, what a schedule
  writes, the lane of a cycle, resources and the limits and rates the
  queue seeds, and the text of an expired lock. The payload columns of
  the registered task types are among the columns that must exist. A status of `char(n)` and a time column of `timestamp`
  without time zone are findings too (ADR 0051). The function declares
  the `SQLException` of a catalog that cannot be read, so a Java caller
  catches it or declares it.
- `WorkerOptions.promotionBatchSize` and
  `pendenz.worker.promotion-batch-size` set how many due tasks one poll
  moves to `PENDING`, 10 000 by default (ADR 0050).
- `pendenz-mcp`: `PendenzMcp.Builder.enqueueGate` takes an
  `EnqueueGate` that is asked before every enqueue tool call; while it
  answers false the tool is a tool error and nothing is written
  (ADR 0052).
- `HoldOnEnqueueRule`, the rule of a task type that returns the reason to hold a
  task or null, with `HoldOnEnqueueRule.always(reason)`, `HoldOnEnqueueRule.of` and
  `HoldOnEnqueueRule.NEVER`; `TaskType.holdOnEnqueueRule` on the constructor, the factories and
  the builder (ADR 0054).
- `Pendenz.hold(id, reason)`, `resume(id, actor)` and
  `cycles.resumeHeldTasks(id, reason, actor)`, and a `reason` for `cancel`;
  the same on `PendenzJava` (ADR 0054).
- `TaskListener.onHeld(id, type, reason)`, `QueueOperation.HOLD`, `RESUME` and
  `RESUME_HELD`, `CycleEvent.heldTaskCount`, `TaskRecord.resumedBy` and
  `resumedAt` (ADR 0054).
- Generated SQL: the functions `_hold(id, version, reason)` and
  `_resume(id, version, actor)`, the view `_on_hold`, and the column
  `on_hold_count` of the cycle progress view (ADR 0054).
- `pendenz-micrometer`: the counter `pendenz.tasks.held` counts the
  tasks the rule of their type put on hold (ADR 0054).
- `pendenz-mcp`: the answer of an enqueue that was held carries the
  `reason` (ADR 0054).
- The concept `statusReason` of the task table, by default the column
  `status_reason`: the reason given for the status of a task, why
  it is held, cancelled or deferred, or why its result was refused.
  `TaskColumnMapping.statusReason`, `TaskRecord.statusReason` and, from
  Java, `getStatusReason()` (ADR 0056).
- `pendenz-mcp`: `AgentReasonTextFilter` with `EVERYTHING`, the default, and
  `NOTHING`, set with `PendenzMcp.Builder.reasonTextFilter`. `get_task` and
  the answer of an enqueue tool show the status reason as `reason`
  through it (ADR 0056).
- `pendenz-mcp`: `PendenzMcp.Builder.readableType` names a task type whose
  tasks an agent reads and does not enqueue. `AgentResultFilter`, set with
  `resultFilter`, and `AgentProvenanceFilter`, set with
  `provenanceFilter`, decide what `get_task` shows of the result and the
  provenance (ADR 0090).
- The schema check reports a task table without the status reason
  column as an error and, with a cycle table, a column that cannot
  take `cycle paused` as a warning (ADR 0056).
- Planned cycles (ADR 0057): `Pendenz.cycles.plan` stores a cycle as
  `CycleStatus.PLANNED`, a row without tasks, with a start time, a
  predecessor (`predecessorId`, with `AwaitedPredecessorEnd.FINISHED` or `ANY`),
  or both; `cycles.replan` changes the plan, `cycles.cancel` and the
  generated cancel function call it off. The tasks come from
  `Pendenz.Builder.cycleSource(type, source)`, a `CycleSource` from the
  record of the planned cycle to a `CyclePlan` or, as a lambda, to
  `CycleTaskDefinition`. `CycleRecord` gains `startsAt`, `predecessorId`,
  `awaitedPredecessorEnd` and `startedAt`; `cycles.start` writes `startedAt`
  as well. The listener hears `onCycleMoved` with `QueueOperation.PLAN_CYCLE` and
  `QueueOperation.REPLAN_CYCLE` and `onCycleStarted` for the start.
- `WorkerOptions.cycleInterval`, with its builder method: how often a
  worker runs its pass for cycles, which finishes cycles and starts the
  planned ones that are due. Unset, it is `maintenanceInterval`; zero
  turns the pass off on that worker (ADR 0057).
- `PostgresDdlGenerator.createCycleTable` generates the columns `starts_at`,
  `predecessor_id`, `awaited_predecessor_end` and `started_at` and the index
  `<table>_planned_idx`; the progress view shows the four columns at
  its end; the schema check reports a cycle table without them as
  errors (ADR 0057).
- `pendenz-core-java`: `cycles().plan` with `PlanOptions`,
  `cycles().replan` and `PendenzJava.Builder.cycleSource`
  (ADR 0057).
- `pendenz-micrometer`: `pendenz.cycles.operations` counts
  `operation=plan` and `operation=replan` (ADR 0057).
- `pendenz-spring-boot-starter`: the property
  `pendenz.worker.cycle-interval` (ADR 0057).
- `Pendenz.measureClockDifference()` returns how far the clock of the queue is
  from the time of its database: positive when the clock is ahead,
  negative when it is behind, null for a store that gives no time, as
  the in-memory store does (ADR 0058).
- `WorkerOptions.clockTolerance`, with its builder method: the
  difference beyond which a worker logs a warning. Unset, it is a
  tenth of `lockTimeout` (ADR 0058).
- `TaskStore.readDatabaseTime` and `SqlDialect.databaseTimeSql`, both with a
  default of null: the database's time at the call, `SELECT
  clock_timestamp()` on PostgreSQL. A store or a dialect of an
  application compiles unchanged and is not compared (ADR 0058).
- `pendenz-core-java`: `PendenzJava.measureClockDifference()`, empty for a
  store that gives no time (ADR 0058).
- `pendenz-spring-boot-starter`: the property
  `pendenz.worker.clock-tolerance` (ADR 0058).
- Recurring cycles (ADR 0059): a queue with
  `Builder.enableRecurringCycles()` keeps one planned cycle ahead for
  every task type that has a cycle source and a row in the table
  `pendenz_cycle_recurrence`. The rule of a row is
  `CycleRecurrence.afterEnd(interval)`, so long after the end of the last
  cycle, or `CycleRecurrence.cron(expression, zone)`.
  `CycleRecurrence.atInterval(interval, anchor)` is the third rule
  (ADR 0069): cycles start at the anchor and every interval after it,
  whatever the length of a run, and none before the anchor. The
  intervals of `afterEnd` and `atInterval` are kept in whole
  milliseconds and the anchor in whole microseconds.
  `Pendenz.cycles.setRecurrence`, `removeRecurrence` and
  `readRecurrences` write and read the rows, as SQL does;
  `Builder.cycleRecurrence` declares a row that is inserted where the
  type has none. The cycles carry `recurrence:<type>` as creator and
  wait for the last one with `AwaitedPredecessorEnd.ANY`; the listener hears
  `onCycleMoved` with `QueueOperation.PLAN_CYCLE`. A pass that plans
  writes the row without a change, so that two queues plan one cycle
  under `REPEATABLE READ` as well.
- `CycleRecurrenceTable` with `CycleRecurrenceColumnMapping`,
  `PostgresDdlGenerator.createCycleRecurrenceTable` and
  `QueueSchema.cycleRecurrences`; the schema check reports the table
  when it is missing or lacks a column, and a `created_by` too narrow
  for the creator of a recurrence as a warning (ADR 0059). The table
  has the column `anchor` for the rule at a fixed interval, with a
  check (ADR 0069); the schema check reports it when it is missing, as
  an error, or without a time zone, as a warning. A table created from
  a build after 0.5.0 without the column gets it with `ALTER TABLE
  pendenz_cycle_recurrence ADD COLUMN anchor timestamptz, ADD CHECK
  (anchor IS NULL OR (interval IS NOT NULL AND isfinite(anchor)))`,
  after the instances of that build are stopped and its column `every`
  is renamed to `interval` (ADR 0073), and before the build with the
  column is deployed: without it a queue
  with a declared recurrence throws at the start of a worker and at
  `runPending`.
- `TaskStore.cycleRecurrences` with the interface
  `CycleRecurrenceStore`, `CycleStore.findNewestCycle` and
  `findLatestCycleEnd`, and `SqlDialect.createCycleRecurrenceSql` with
  `CycleRecurrenceSql`, all with defaults: a store or a dialect of an
  application refuses recurring cycles until it has them. `CycleSql`
  takes the statements `findNewestCycle` and `findLatestCycleEnd`, which
  a dialect without recurring cycles gives as null (ADR 0059).
- `pendenz-core-java`: `cycles().setRecurrence`,
  `removeRecurrence`, `readRecurrences`, and
  `PendenzJava.Builder.enableRecurringCycles` and `cycleRecurrence`
  (ADR 0059).
- The execution timeout of a task type at runtime (ADR 0060): a queue
  with `enableExecutionTimeouts()` reads one row per task type from
  `pendenz_execution_timeout` in every poll that claimed a task, and
  the tasks it claimed run under what it read. A row goes before
  `TaskType.executionTimeout` and `WorkerOptions.executionTimeout`,
  shorter or longer; a type without a row keeps the timeout from code.
  `Pendenz.setExecutionTimeout`, `removeExecutionTimeout` and
  `readExecutionTimeouts` write and read the table, which operators change
  with SQL as well. `ExecutionTimeoutTable` with
  `ExecutionTimeoutColumnMapping` maps it,
  `PostgresDdlGenerator.createExecutionTimeoutTable` generates it,
  `QueueSchema.executionTimeouts` reports it and the schema check
  covers it. The in-memory store keeps the timeouts in memory.
- For stores and dialects of an application: `TaskStore.executionTimeouts`
  with `ExecutionTimeoutStore`, and
  `SqlDialect.createExecutionTimeoutSql` with `ExecutionTimeoutSql`,
  both with defaults: a store or a dialect of an application compiles
  unchanged and cannot enable the timeout table until it has them
  (ADR 0060).
- `pendenz-core-java`: `PendenzJava.setExecutionTimeout`,
  `removeExecutionTimeout`, `readExecutionTimeouts`, and
  `PendenzJava.Builder.enableExecutionTimeouts` (ADR 0060).

- **Supported PostgreSQL versions**: the majors the PostgreSQL project
  itself supports, today 15 to 19. The tests run on each of them; for
  0.5.0 they ran on 17.

### Changed

- `CycleResource.fixed` refuses a blank name with an
  `IllegalArgumentException`, as `TaskResourceAssignment.fixed` does.
  Before, the tasks of the cycle got a blank resource.
- `JdbcTaskStore` takes a `pauseTable` and `QueueSchema` a `pauses` as
  their last constructor parameter (ADR 0087). Kotlin code that calls
  these constructors with default values is compiled again.
- **A payload that does not fit into the memory is a failed attempt** (ADR
  0085). Before, the `OutOfMemoryError` rolled the claim back and ended
  every worker that met the task. A claim leaves out a payload of more
  than 100,000 bytes, and the worker reads it in a second transaction
  before the handler, the interceptors and the execution timeout begin.
  Expired locks are read without their payload.
- Breaking for custom stores and dialects (ADR 0085): a `TaskStore`
  implements `readPayload`, also one that wraps another store and forwards
  its calls by hand. `ClaimedTask` takes `isPayloadLeftOut` as its last
  value and `TaskSql` takes `readPayload` after `releaseClaim`. The claim
  statements and `lockTasksWithExpiredLock` return a column
  `payload_left_out`; `false` is right for a dialect that returns every
  payload. A column of that name, of the payload or of the queue, is
  refused.
- **A worker gives up on a transaction of its own that waits too long for
  the database** (ADR 0084), 20 seconds with the defaults, and tries the
  step again. A step whose statement always takes longer, such as a poll
  on a large table without the generated indexes, fails each time until
  `transactionTimeout` is raised or set to zero. Each such transaction
  sets three timeouts in the round trip that sets its isolation level.
  `runPending` and `runMaintenance` limit the same steps. The
  start of a planned cycle, an outcome that starts a cycle and calls of
  the application have no limit.
- With the Spring Boot starter, a read for the backlog gauges has the same
  limit (ADR 0084). On a table whose backlog takes longer to count, the
  gauges keep their last values until `transaction-timeout` is raised.
- A wait for a lock that reached its `lock_timeout`, SQL state `55P03`, no
  longer sets a task aside or halves a promotion, and the write of an
  outcome that ended with it is repeated until the lock is released, as is
  the return of a task by a stopped worker (ADR 0084). The time of these
  waits no longer counts towards the half of the lock timeout for which an
  outcome is repeated after another failure.
- **The supported framework lines** (ADR 0081): Spring Boot 4.1 and later
  for `pendenz-spring-boot-starter`, Spring Framework 7 for
  `pendenz-spring`, which no longer supports 6.2, and Micrometer 1.17 and
  later for `pendenz-micrometer`. The modules are compiled for Kotlin 2.3
  and need kotlinx-serialization 1.11.0 or later; kotlinx-coroutines stays
  at 1.10.2 or later. Spring Boot 4.0 is not refused at startup, but no
  longer tested.
- **The transactions the library opens run at `READ COMMITTED`**
  (ADR 0080), whatever the default of the pool or the database is: with
  `dataSource(...)` and with `SpringConnectionProvider` outside a Spring
  transaction. `DataSourceConnectionProvider` sets the level with one
  statement more per transaction. A provider that wraps it and calls
  `setTransactionIsolation` or `setReadOnly` in the block now gets an
  exception and runs `SET TRANSACTION ISOLATION LEVEL` or
  `SET TRANSACTION READ ONLY` instead. A connection that arrives
  with a transaction open at another level that has read is refused by the
  database. A `ConnectionProvider` of the application keeps its level; a
  worker logs a warning at its start when that is `REPEATABLE READ` or
  `SERIALIZABLE`. A queue at `SERIALIZABLE` can exceed a limit or a rate
  beside one at `READ COMMITTED`, so all queues on a table run at
  `READ COMMITTED`.
- **`/actuator/health` answers 503 while the worker of the starter does
  not work** (ADR 0079), where it answered 200. A fault of a table meets
  the workers of all instances at once. `management.health.pendenz.enabled=false`
  switches the component off.
- **`runWorker` no longer throws when a limit, rate or recurrence declared
  in code cannot be inserted** (ADR 0086). An application that ended its
  process on that exception finds the failure in the log and in
  `getWorkerStates()`. The rows are inserted in the order of their names;
  a process of the version before that starts at the same moment and
  inserts the same new names in another order can end with a deadlock.
- **A worker that ended by itself is logged at `ERROR`** by `PendenzJava`
  and the Spring Boot starter (ADR 0079). The exception went to the
  handler for uncaught exceptions of the thread before.
- **`cancel` takes a reason, before the actor, and the compiler does not
  report a call in the old order** (ADR 0054, ADR 0063):
  `cancel(id, actor = null)` is
  `cancel(id, reason = null, actor = null)`, and
  `PendenzJava.cancel(id, actor)` is
  `PendenzJava.cancel(id, reason, actor)`. A call that passes the
  actor by position goes on compiling and means something else, in
  Kotlin and in Java: `cancel(id, "ops")` now records the text as the
  reason. A call that names the argument, `cancel(id, actor = "ops")`,
  is not affected. The order is now the same for every operation: what
  it acts on, what the action needs, who acts.
- **A long backlog no longer slows the polls** (ADR 0076), with up to 250
  groups of priority, type and lane that have due tasks. Tasks that wait
  for a full or blocked resource still add to the time. The PostgreSQL
  store finds the groups by walking the claim index instead of reading
  every due task. With more groups, and on a table without an index the
  walk can use, it reads them as before; the second case is logged once
  per store at INFO. `TaskSql` has two optional statements at its end,
  `readFirstDueGroups` and `findClaimIndex`; a dialect without them keeps
  working. The generated claim index includes `resource`. An existing
  index keeps working; the new form makes polls faster while many tasks
  wait for a full resource:

  ```sql
  CREATE INDEX CONCURRENTLY pendenz_task_claim_idx_new
      ON pendenz_task (status, task_type, lane, priority, run_at, id) INCLUDE (resource);
  DROP INDEX CONCURRENTLY pendenz_task_claim_idx;
  ALTER INDEX pendenz_task_claim_idx_new RENAME TO pendenz_task_claim_idx;
  ```
- **Names follow ADR 0070, ADR 0071 and ADR 0088**
  ([types and functions](docs/adr/0070-the-names-of-types-and-functions.md),
  [properties, parameters and constants](docs/adr/0071-the-names-of-properties-parameters-and-constants.md),
  [fields and local values](docs/adr/0088-the-names-of-fields-and-local-values.md)).
  A type name ends in a word that says what the type does or holds, a
  function begins with a verb that says what kind of call it is, and a
  property says its kind of value and of what it is. Code that names one of the names
  below changes it; a lambda passed where a renamed interface is
  expected does not change. The tables list the names that 0.5.0 had;
  names added since then are given in their new form in the entries of
  this version.

  Types:

  | 0.5.0 | Now |
  |---|---|
  | `ExponentialBackoff`, `NoRetry` | `ExponentialBackoffRetryPolicy`, `NoRetryPolicy` |
  | `FifoClaim`, `FairClaim`, `Claims`, `ClaimTerms` | `FifoClaimStrategy`, `FairClaimStrategy`, `ClaimContext`, `StoreClaimRequest` |
  | `WakeUp` | `WorkerWakeUpStrategy` |
  | `PostgresNotify` | `PostgresNotifyWorkerWakeUpStrategy` |
  | `Action` | `QueueOperation` |
  | `TaskResult`, `ResultHandler`, `ResultValidator`, `Verdict` | `TaskResultConfig`, `ResultProducingTaskHandler`, `TaskResultValidator`, `TaskResultVerdict` |
  | `Outcome` | `TaskRunOutcome` |
  | `JsonPayload`, `ColumnsPayload`, `PayloadValues` | `JsonPayloadMapping`, `ColumnPayloadMapping`, `PayloadRow` |
  | `PayloadUpgrade`, `JacksonPayloadUpgrade` | `PayloadMigrator`, `JacksonPayloadMigratorFactory` |
  | `KotlinxJsonCodec`, `JacksonCodec` | `KotlinxJsonPayloadCodec`, `JacksonPayloadCodec` |
  | `PostgresDialect` | `PostgresSqlDialect` |
  | `ResourceFilter` | `ResourceExclusion` |
  | `CycleTasks` | `CycleTaskDefinition` |
  | `TaskResource` | `TaskResourceAssignment` |
  | `TaskStatusTransitions`, `CycleStatusTransitions` | `TaskStatusTransitionUtils`, `CycleStatusTransitionUtils` |
  | `PostgresDdl`, `PostgresOperatorDdl` | `PostgresDdlGenerator`, `PostgresOperatorDdlGenerator` |
  | `TaskColumns`, `CycleColumns`, `ResourceLimitColumns` | `TaskColumnMapping`, `CycleColumnMapping`, `ResourceLimitColumnMapping` |
  | `ErrorText` | `AgentErrorTextFilter` |
  | `JsonSchema` | `JsonSchemaGenerator` |

  Functions:

  | 0.5.0 | Now |
  |---|---|
  | `Pendenz.tasks(query)`, `Pendenz.backlog()` | `readTasks`, `readBacklog` |
  | `TaskQuery.after(last)` | `continueAfter(lastTask)` |
  | `TaskContext.provenance(key, value)` | `addProvenance` |
  | `Backlog.count(status)` | `getCount` |
  | `RetryPolicy.nextAttemptAt(failure)` | `calculateNextAttemptTime` |
  | `Schedule.next(after)` | `calculateNextFireTime(referenceTime)` |
  | `TaskResource.resourceFor(payload)` | `TaskResourceAssignment.resolveResource` |
  | `PayloadUpgrade.upgrade(values)` | `PayloadMigrator.migrate` |
  | `PayloadMapping.write(payload)`, `read(values)` | `toColumnValues`, `toPayload` |
  | `JacksonPayloadUpgrade.json(...)`, `node(...)` | `createJsonMigrator`, `createNodeMigrator` |
  | `TaskStatusTransitions.targetsFrom(from)` | `TaskStatusTransitionUtils.getTargetsFrom(fromStatus)` |
  | `CycleStatusTransitions.targetsFrom(from)`, `sourcesOf(to)` | `CycleStatusTransitionUtils.getTargetsFrom(fromStatus)`, `getSourcesOf(toStatus)` |
  | `PostgresDdl.indexes`, `notifyTrigger`, `notifyChannel` | `createIndexes`, `createNotifyTrigger`, `resolveNotifyChannel` |
  | `PostgresDdl.cycleProgressView` | `createCycleProgressView` |
  | `PostgresOperatorDdl.views`, `functions` | `createViews`, `createFunctions` |
  | `WorkerOptions.Builder.wakeUp(...)` | `wakeUpStrategy` |
  | `ErrorText.of(task)` | `AgentErrorTextFilter.filter(task)` |
  | `JsonSchema.of(...)` | `JsonSchemaGenerator.generate` |
  | `PendenzMcp.servlet(...)` | `createServlet` |
  | `PendenzMcp.Builder.errorText(...)` | `errorTextFilter` |
  | `InMemoryTaskStore.tasks()`, `archived()` | `getTasks`, `getArchivedTasks` |

  Properties and constants:

  | 0.5.0 | Now |
  |---|---|
  | `OperatorMove.action`, `from`, `to` | `operation`, `fromStatus`, `toStatus` |
  | `CycleEvent.action`, `from`, `to`, `tasks` | `operation`, `fromStatus`, `toStatus`, `taskCount` |
  | `TaskTable.columns`, `CycleTable.columns`, `ResourceLimitTable.columns` | `columnMapping` |
  | `TaskColumns.all`, `CycleColumns.all` | `columnNames` |
  | `CycleEvent.type`, `CycleRecord.type`, `OperatorMove.type`, `Backlog.type` | `taskType` |
  | `ClaimRequest.types` | `taskTypes` |
  | `TaskRegistration.typeName` (Spring Boot starter) | `taskType` |
  | `TaskResult.codec`, `TaskResult.validator` | `TaskResultConfig.resultCodec`, `resultValidator` |
  | `WorkerOptions.wakeUp`, `WorkerOptions.DEFAULT_WAKE_UP` | `wakeUpStrategy`, `DEFAULT_WAKE_UP_STRATEGY` |
  | `TaskType.upgrades`, `TaskType.payload` | `payloadMigrators`, `payloadMapping` |
  | `Backlog.counts`, `Backlog.oldestDue` | `countByStatus`, `oldestDueAt` |
  | `Retention.Delete.after`, `Retention.Archive.after`, `Retention.Archive.table` | `retentionPeriod`, `retentionPeriod`, `archiveTable` |
  | `PayloadColumn.type` | `sqlType` |
  | `TaskStatusTransitions.restartable`, `completable`, `cancellable` | `restartableStatuses`, `completableStatuses`, `cancellableStatuses` |
  | `TaskQuery.olderThan` | `cursor` |
  | `PostgresOperatorDdl.DEFAULT_STUCK_AFTER` | `DEFAULT_STUCK_TOLERANCE` |

  Named arguments: `Retention.delete(after)` and
  `Retention.archive(after, table)` take `retentionPeriod` and
  `archiveTable`, `PostgresOperatorDdl.views(stuckAfter)` takes
  `stuckTolerance`, `PendenzMetrics.watchBacklog(every)` takes
  `interval`, the two `JacksonCodec.of` take `payloadClass` and `payloadType`, `PendenzMcp.create` takes
  `idType`, and the functions that took the task table as `table` take
  it as `taskTable`. In `TaskListener`, `onRetryScheduled` names its
  time `nextAttemptTime`, `onSucceeded` its duration `runDuration` and
  `onRetentionApplied` its count `taskCount`. A parameter `type` or
  `types` that holds names of task types is `taskType` or `taskTypes`,
  in `TaskListener.onEnqueued`, `onHeld` and `onRetentionApplied` for
  one; an implementation that keeps the old parameter names compiles
  with a warning. `JdbcTaskStore(dialect)` takes `sqlDialect`,
  `JsonPayload(codec)` takes `payloadCodec` and
  `PendenzMetrics(registry)` takes `meterRegistry`.
  `toString()` of the types whose property is now `taskType` prints
  `taskType=`. The type of a task stays `type`: `TaskRecord.type`,
  `TaskContext.type`, `ClaimedTask.type`, `NewTask.type`,
  `TaskQuery.types`.
- **A cycle over a query is refused when its tasks would lose the
  resource of their type** (ADR 0074). A type with
  `TaskResourceAssignment.fromPayload` derives the resource from the
  payload, which a query cycle does not read; until now its tasks were
  inserted without a resource, and no limit, rate or block applied to
  them. `cycles.start` and `ctx.startCycle` now throw an
  `IllegalArgumentException`, which the compiler does not announce. A
  planned cycle, a successor or a recurrence whose `cycleSource` answers
  with such a query stays `PLANNED`, and the pass logs an error until the
  source is changed. Check the sources before the update: successors, and
  cycles planned at regular times, pile up meanwhile, and all that are
  due start in one pass once the source is changed; cancel those that are
  not wanted before that
  ([concepts](docs/concepts.md#successor-cycles)). Give the query the resource,
  `CycleTaskDefinition.query(sql, resource = "'customer:' || q.customer_id")`,
  or start the cycle with `CycleResource.none()`; a `cycleSource` says so
  with a `CyclePlan`. Tasks that such a cycle inserted before the update
  keep their empty resource and run without a limit. SQL gives the
  waiting ones theirs, here for a payload column `customer_id`:

  ```sql
  UPDATE billing_task SET resource = 'customer:' || customer_id, version = version + 1
  WHERE task_type = 'sync-customer' AND resource IS NULL AND status IN ('PENDING', 'SCHEDULED', 'ON_HOLD');
  ```

- **Breaking for a store, a dialect, a connection provider or a claim
  strategy of an application** (ADR 0070, ADR 0071, ADR 0088):

  | 0.5.0 | Now |
  |---|---|
  | `ConnectionProvider.inTransaction`, `inReadTransaction`, `afterCommit` | `runInTransaction`, `runInReadTransaction`, `runAfterCommit` |
  | `TaskStore.transaction`, `readTransaction`, `afterCommit` | `runInTransaction`, `runInReadTransaction`, `runAfterCommit` |
  | `TaskStore.heartbeat`, `holdCancelled` | `extendLock`, `extendCancelledTaskLock` |
  | `TaskStore.expiredLocks`, `dueGroups`, `backlog`, `runningPerResource` | `lockTasksWithExpiredLock`, `readDueGroups`, `readBacklog`, `countRunningPerResource` |
  | `ResourceLimitStore.limits`, `ResourceLimitSql.limits` | `readLimits` |
  | `SqlDialect.statements`, `cycleStatements`, `resourceLimitStatements` | `createTaskSql`, `createCycleSql`, `createResourceLimitSql` |
  | `TaskSql.expiredLocks`, `heartbeat`, `holdCancelled`, `backlog`, `dueGroups`, `runningPerResource` | `lockTasksWithExpiredLock`, `extendLock`, `extendCancelledTaskLock`, `readBacklog`, `readDueGroups`, `countRunningPerResource` |
  | `Claims.dueGroups()`, `fromGroup(group, limit)`, `oldest(limit)` | `ClaimContext.readDueGroups`, `claimFromGroup`, `claimOldest` |
  | `ClaimRequest.batchSizes`, `batchSizeOf(type)` | `batchSizeByType`, `getBatchSizeOf` |
  | `ClaimGroup.type`, `NewCycle.type` | `taskType` |
  | `ClaimTerms.resources`, `ResourceFilter.full` | `StoreClaimRequest.resourceExclusion`, `ResourceExclusion.fullResources` |
  | `TaskSql.RUNNING_COUNT`, `BACKLOG_COUNT`, `BACKLOG_OLDEST_DUE`, `MOVED_FROM`; `CycleSql.MOVED_FROM` | the same with `_ALIAS` |

  The parameter `tx` of the store interfaces is `transaction`; `from`
  and `to` of `TaskStore.move` and `CycleStore.updateCycleStatus` are
  `fromStatuses` and `toStatus`; `query` and `fixed` of
  `CycleStore.insertTasksFromQuery` are `querySql` and `taskTemplate`.
  A store written in Java without `@Override` on `afterCommit` still
  compiles after the rename, and its function is no longer called: the
  default of `runAfterCommit` runs the block at once. This follows
  from the rules of the language and was not tried.
- **The names that did not say what the function does** (ADR 0082). The
  calls of the Kotlin and the Java API that change:

  | 0.5.0 | Now |
  |---|---|
  | `TaskType.json`, `TaskType.columns` | `withJsonPayload`, `withColumnPayload` |
  | `TaskResult.json`, `PayloadUpgrade.json` | `TaskResultConfig.forJson`, `PayloadMigrator.forJson` |
  | `TaskRegistration.blocking` (Spring Boot starter) | `ofBlocking` |
  | `JavaHandlers`, the class for Java | `JavaHandlerUtils` |
  | `PendenzProperties.Worker`, `PendenzProperties.Metrics` (Spring Boot starter) | `WorkerProperties`, `MetricsProperties` |

  A store, a dialect or a connection provider of an application:

  | 0.5.0 | Now |
  |---|---|
  | `TaskStore.adopt` | `wrapConnection` |
  | `TaskStore.release`, `TaskSql.release` | `releaseClaim` |
  | `ResourceLimitStore.lockClaims`, `ResourceLimitSql.lockClaims` | `acquireClaimLock` |
  | `CycleStore.countLane`, `CycleSql.countLane` | `countTasksByStatus` |
  | `CycleStore.releaseLane`, `CycleSql.releaseLane` | `resumeLaneAfterPause` |

  The configuration keys, the meters and the tools keep their names. A
  cycle store written in Java overrides `runExclusiveCycleStart` and
  `runExclusivePlanning`, which have a default, with `@Override`: a
  function with another name compiles and is not called.
- **Two configuration keys, a counter and a tag have a new name**
  ([ADR 0072](docs/adr/0072-the-names-of-configuration-keys-metrics-and-tools.md)):

  | 0.5.0 | Now |
  |---|---|
  | `pendenz.table` | `pendenz.task-table` |
  | `pendenz.worker.notify=true` | `pendenz.worker.wake-up-strategy=notify`; the default is `poll` |
  | counter `pendenz.tasks.operator` | `pendenz.tasks.operations` |
  | tag `action` of `pendenz.tasks.operator` and `pendenz.cycles.operations` | `operation`, with the same values |
  | `PendenzMetrics.OPERATOR`, `ACTION` | `TASK_OPERATIONS`, `OPERATION` |
  | `PendenzProperties.table`, `PendenzProperties.Worker.notify` | `taskTable`, `wakeUpStrategy` |

  The starter does not read the old keys. With `pendenz.table` alone the
  queue uses `pendenz_task`, and the schema check fails the startup when
  that table is missing; with `pendenz.schema-check=false`, or where
  the table exists, nothing reports the key. With
  `pendenz.worker.notify=true` alone the worker polls, without a
  message. The configuration metadata marks both keys as errors for an
  IDE. Spring Boot's properties migrator copies `pendenz.table` to the
  new key and logs `pendenz.worker.notify` as an error. A dashboard or
  an alert on the old counter or tag shows no data.
- **The computed columns of the generated views have a new name**
  ([ADR 0073](docs/adr/0073-the-default-names-of-the-schema.md)):

  | View | 0.5.0 | Now |
  |---|---|---|
  | `_failures`, `_progress` | `tasks` | `task_count` |
  | `_failures` | `first_failed`, `last_failed` | `first_failed_at`, `last_failed_at` |
  | `_stuck` | `expired_for` | `lock_overdue_duration` |
  | `_progress` | a column per status, such as `pending` | the same with `_count`, such as `pending_count` |
  | `_progress` | `oldest_pending`, `newest_finished` | `oldest_due_at`, `last_finished_at` |

  A view that exists keeps its columns until it is dropped and generated
  again; a query on the old names fails from then on. What the columns
  hold is unchanged. No column of a table that 0.5.0 generates is
  renamed by this decision. Tables generated by a build between 0.5.0
  and 0.6.0 have four columns under earlier names; the
  statements are in
  [upgrading](docs/upgrading.md#a-table-created-by-an-earlier-version).
- **Four loggers have a new name**, each with the name of its class:
  `io.github.pendenzlib.LockExpiry` is
  `io.github.pendenzlib.worker.ExpiredLockRecorder`,
  `io.github.pendenzlib.Maintenance` is
  `io.github.pendenzlib.worker.MaintenancePass`,
  `io.github.pendenzlib.mcp.TaskTools` is
  `io.github.pendenzlib.mcp.TaskToolFactory` and
  `io.github.pendenzlib.notify.PostgresNotify` is
  `io.github.pendenzlib.notify.PostgresNotifyWorkerWakeUpStrategy`. A
  log configuration for the prefix `io.github.pendenzlib` is not
  affected.
- **`CycleStore.finishCycles` returns the cycles it finished** as a
  list of `FinishedCycle`, where it returned their number (ADR 0068).
  A `CycleStore` of an application returns the list and is compiled
  again: one that is not ends the worker of a queue with cycles at
  its first pass. `CycleSql` takes the statement `finishedCycles`,
  which reads the finished cycles with the number of their failed
  tasks under the column name `CycleSql.FAILED_COUNT_ALIAS`, and has one
  constructor: the one without `findNewestCycle` and `findLatestCycleEnd` is
  removed, and a dialect gives the two as null.
- **Breaking for a store or a dialect of an application** (ADR 0067):
  `CycleStore` has the new method `callOffSuccessors` without a
  default, which returns a `CalledOffCycle` for every planned cycle it
  cancelled, and `CycleSql` takes the statement `callOffSuccessors`,
  after `deleteFinishedCycles`. A store that is not
  compiled again fails in the pass of a queue with a rule with an
  `AbstractMethodError`.
- **Breaking for a store or a dialect of an application** (ADR 0075):
  `CycleStore` has the new method `searchCycles` without a default, and
  `CycleSql` takes the statement `searchCycles`, a function of the
  query, after `findCycle`. A store that is not compiled again fails
  with an `AbstractMethodError` when the list of cycles is read.
- **`successor:` is a reserved prefix for creators** (ADR 0067), as
  `schedule:` and `recurrence:` are: `enqueue`, `cycles.start` and
  `cycles.plan` refuse a `createdBy` that starts with it with an
  `IllegalArgumentException`. A planned cycle that carries such a
  creator from before, behind a cancelled cycle and not paused, is
  called off by the first pass of a queue with a rule.
- **Nineteen error messages name the next step.** The text that says
  what is wrong stays and the step follows it: a task type that is not
  registered names `register()`, a builder without a data source the
  four calls that give one, a follow-up or a cycle outside a running
  handler the call on the queue, an enqueue in a read-only Spring
  transaction or beside the transaction of another data source what
  to do instead, a dialect without rates, recurring cycles or
  execution timeouts the function to override. The others are about
  payload columns, an upgrade, the zone of a recurrence, the start
  table of the rates, a schedule or a cycle source of another
  instance, a result handler in Java that returns null and a task
  type exposed with `pendenz-mcp`. A test or an alert that compares a
  whole message changes with it.
- **The blocking methods of the Java facade throw no checked
  exception** (ADR 0066), where they threw the `SQLException` of the
  driver and an `InterruptedException` without declaring them. A
  failure of the database is a `PendenzSqlException` with the
  `SQLException` as its cause; any other checked exception is an
  `UndeclaredThrowableException`, and an interrupted thread stays
  interrupted. Code that catches `Exception` around such a call and
  tests for `SQLException`, Kotlin code that catches `SQLException`
  around the facade, and a retry or rollback rule keyed on
  `SQLException` read the cause instead; the compiler reports none of
  them. A `@Transactional` method of Spring that ends with such a
  failure now rolls back; it committed for the checked exception.
- **The methods of the Java facade that take the caller's
  `Connection` declare `throws SQLException`**: `enqueue` and
  `enqueueAll` of `PendenzJava`, `start`, `plan` and `replan` of
  `CyclesJava`. Java code that calls them outside a `try` or a method
  declaring the exception no longer compiles.
- **A step of a worker that keeps failing logs once per minute**
  (ADR 0065), where it logged every failure: the poll, the wait for
  work, each part of the maintenance sweep and of the pass for cycles.
  The entries keep their level, their text and the stack trace, and
  end with the number of failures left out. An alert that counts
  `ERROR` entries per time sees at most one per step and interval,
  where a failing poll gave 120 a minute;
  `WorkerOptions(failureLogInterval = Duration.ZERO)` restores the old
  log.
- **The cycle table needs the column `paused`** (ADR 0064), also in an
  application that pauses nothing: `ALTER TABLE billing_cycle ADD COLUMN
  paused boolean NOT NULL DEFAULT false`, and the progress view is
  created again. Workers of the earlier version are stopped first; one
  that still runs starts paused cycles. The statements are in
  [upgrading](docs/upgrading.md#a-table-created-by-an-earlier-version).
- **`cycles.pause` and `cycles.resume` take a planned cycle**
  (ADR 0064), for which they returned false. A `cycles.pause` that meets
  the start of the cycle waits for it and pauses the started cycle. A
  cycle source that calls `cycles.pause` for the cycle it is asked about
  gets an `IllegalStateException` where it got false; the start of that
  cycle then fails at every pass.
- **`cycles.replan` without conditions does not start a paused cycle**
  (ADR 0064): the mark stays until `cycles.resume`.
- **Stores and dialects** (ADR 0064): `CycleStore.updatePausedMark` is
  abstract and `CycleSql` takes its statement, the insert of a cycle
  binds the mark after the start time, and the statements for the due
  cycles ask it. The constructors of `CycleColumnMapping`, `CycleRecord`,
  `NewCycle` and `CycleSql` have a parameter more.
- **The operations on cycles and on resources are behind two
  properties** (ADR 0063). `Pendenz.cycles` is a `CycleService<ID>`,
  `Pendenz.resources` a `ResourceService`; `PendenzJava` has `cycles()` and
  `resources()`, which return the blocking `CyclesJava` and
  `ResourcesJava`. No old name is kept.

  | Before | Now |
  |---|---|
  | `startCycle` | `cycles.start` |
  | `findCycle`, `cycleProgress` | `cycles.find`, `cycles.readProgress` |
  | `pauseCycle`, `resumeCycle`, `cancelCycle` | `cycles.pause`, `cycles.resume`, `cycles.cancel` |
  | `setResourceLimit`, `removeResourceLimit`, `resourceLimits` | `resources.setLimit`, `resources.removeLimit`, `resources.readLimits` |

  `TaskContext.startCycle` keeps its name. An operation whose table is
  not enabled throws the `IllegalStateException` it threw before. The
  message of the guard against a call from a cycle's own source names
  the operation by its new name, for example `cycles.replan`.
- **The optional attributes of `enqueue`, of a cycle and of a plan are
  set in a block or passed as an options object** (ADR 0063). The named
  parameters are gone: `enqueue(type, payload, runAt = x)` becomes
  `enqueue(type, payload) { runAt = x }` or
  `enqueue(type, payload, EnqueueOptions(runAt = x))`, and
  `cycles.start` changes the same way with `CycleOptions`.
  `enqueue(type, payload)` stays.
  Inside the block a value with the name of an attribute needs care:
  with a local `val lane`, `{ lane = lane }` does not compile and
  `{ this.lane = lane }` is the form; with a property `lane` of the
  surrounding class it compiles without a warning and sets nothing.
  `EnqueueOptions(lane = lane)` reads the value outside the builder in
  both cases.
- **Java uses the options types of the core** (ADR 0063).
  `io.github.pendenzlib.javaapi.EnqueueOptions` and `CycleOptions` are
  removed. `EnqueueOptions.<Long>defaults().lane("a")` becomes
  `EnqueueOptions.<Long>builder().lane("a").build()`, with
  `EnqueueOptions` from `io.github.pendenzlib` and `CycleOptions` from
  `io.github.pendenzlib.cycle`; a base is refined with `toBuilder()`.
- **The follow-ups of a handler take a block** (ADR 0063).
  `ctx.enqueue(type, payload, runAt = x)` becomes
  `ctx.enqueue(type, payload) { runAt = x }`. The builder starts with
  what the follow-up inherits, the lane and the priority, and
  `lane = null` leaves the lane. A block that sets `id`, `createdBy` or
  `correlationId` ends the call with an `IllegalArgumentException`; the
  compiler does not refuse them any more. From Java the attributes are
  set in a lambda, `ctx.enqueue(REMIND, reminder, o -> o.runAt(x))`;
  the positional overloads are removed.
- **The types of the core are sorted into packages by feature**
  (ADR 0062). Every import of a moved type changes, in Kotlin and in
  Java; no name, member or signature changes, and no old name is kept
  as an alias. The root package `io.github.pendenzlib` keeps `Pendenz`,
  `WorkerOptions`, `WorkerWakeUpStrategy`, `TaskType`, the handler types, results,
  `HoldOnEnqueueRule`, `Retention`, the retry policy, the exceptions a handler
  throws, `EnqueueRequest`, `DuplicateKeyAction`, the status model and the
  read model of tasks. Moved, each below `io.github.pendenzlib`:

  | From | To | Types |
  |---|---|---|
  | root | `payload` | `PayloadCodec`, `KotlinxJsonPayloadCodec`, `PayloadMapping`, `JsonPayloadMapping`, `ColumnPayloadMapping`, `PayloadColumn`, `PayloadRow`, `SqlType`, `PayloadMigrator`, `UnsupportedPayloadVersionException` |
  | root | `schedule` | `Schedule`, `ScheduleState` |
  | root | `cycle` | `CycleTaskDefinition`, `CycleResource`, `CycleSource`, `CyclePlan`, `CycleRecord`, `CycleStatus`, `CycleStatusTransitionUtils`, `AwaitedPredecessorEnd`, `CycleRecurrence`, `CycleRecurrenceSetting`, `CycleEvent` |
  | root | `resource` | `TaskResourceAssignment`, `ResourceLimit`, `ResourceRate`, `ResourceBlock` |
  | root | `claim` | `ClaimStrategy`, `FairClaimStrategy`, `FifoClaimStrategy`, `ClaimContext`, `ClaimRequest` |
  | root | `listener` | `TaskListener`, `OperatorMove`, `QueueOperation`, `TaskInterceptor`, `LastErrorFormatter`, `CallerContextProvider` |
  | root | `connection` | `ConnectionProvider`, `DataSourceConnectionProvider` |
  | `store` | `store.jdbc` | `JdbcTaskStore`, `SqlDialect`, `PostgresSqlDialect`, `TaskSql`, `CycleSql`, `CycleRecurrenceSql`, `ExecutionTimeoutSql`, `ResourceLimitSql`, `ResourceRateSql`, `ResourceBlockSql` |
  | `store` | `store.memory` | `InMemoryTaskStore` |

  Two texts change with the packages. The default `LastErrorFormatter`
  writes the qualified class name into `last_error`, so a row that
  failed on a payload version now begins with
  `io.github.pendenzlib.payload.UnsupportedPayloadVersionException`
  where it began with
  `io.github.pendenzlib.UnsupportedPayloadVersionException`; a query
  that filters `last_error` by the old name finds the old rows only.
  And the loggers of the classes that run a queue are named after
  their new packages, for example `io.github.pendenzlib.worker.Worker`;
  a logging configuration for the prefix `io.github.pendenzlib` is not
  affected, one that names a single class is.
- **A planned cycle waits for the handlers of its predecessor**
  (ADR 0061). A cycle with a predecessor is due only when, besides the
  predecessor's status, no task of the predecessor is `CANCELLED` and
  still has a lock: a task cancelled while it ran keeps its lock until
  its handler has returned. Before, the cycle started with the next
  pass after `cycles.cancel`, or after the cancel of a single running
  task had let the cycle finish, beside handlers that were still
  running. The next cycle of a recurrence waits the same way. A
  handler that never returns now keeps the cycles behind it `PLANNED`
  until its worker is stopped or `cycles.replan` removes the
  predecessor; the recipe "Which planned cycles are overdue?" shows
  them in a new column. `readDueCycles` and `lockDueCycle` read the task
  table through `_held_idx`, which `PostgresDdlGenerator.createIndexes` has generated
  since 0.5.0; a task table whose indexes were written by hand needs
  it. A `CycleStore` or `SqlDialect` of an application keeps its own
  condition and compiles unchanged.
- **A worker compares the clock of its queue with the time of the
  database** (ADR 0058): at its start, before the first poll, and then
  every `maintenanceInterval`, with one statement in a transaction of
  its own. A difference beyond `clockTolerance` is one line at `WARN`
  when it begins and one at `INFO` when it ends; the worker runs as
  before. A queue on a fixed or shifted clock against PostgreSQL, as
  tests may run it, logs the warning once per worker; a large
  `clockTolerance` keeps it out of the log.

- **A cycle table needs four columns, `PLANNED` in its status check
  and an index** (ADR 0057), also in an application that plans no
  cycle. Without the columns every read of a cycle row fails, and an
  application on the Spring Boot starter does not start. The generated
  cancel function and progress view are dropped and generated again.
  The statements are in the
  [upgrading](docs/upgrading.md#a-table-created-by-an-earlier-version).
- **Cycles are finished by the pass for cycles, not by the maintenance
  sweep** (ADR 0057). With the defaults the pace is the same. A worker
  with a `maintenanceInterval` of zero finishes no cycle unless it is
  given a `cycleInterval`. `runMaintenance` runs the sweep and then the
  pass.
- **`CycleStatus` has a fifth value, `PLANNED`**, the first of the
  enum; a `when` over the status gets a case, and SQL that lists cycles
  that are not final sees planned ones (ADR 0057).
- **Retention keeps a finished cycle that a planned cycle names**
  until that cycle has started or was cancelled (ADR 0057).
- **`maintenanceInterval` is zero or at least 1 ms** (ADR 0057), like
  the new `cycleInterval`. A positive value below a millisecond, which
  made the sweep run without a pause, is refused when the options are
  built.
- **Constructors and the store seam** (ADR 0057): the constructors of
  `CycleRecord`, `CycleColumnMapping`, `CycleSql` and `WorkerOptions` gain
  parameters, appended after the existing ones. `NewCycle` gains
  `status`, `startsAt`, `predecessorId`, `awaitedPredecessorEnd` and
  `startedAt`; `NewCycle.started(...)` builds what `cycles.start`
  inserts. `CycleStore` gains `readDueCycles`, `lockDueCycle`,
  `startPlannedCycle`, `replanCycle` and `lockPredecessor`, with the
  new class `DueCycle`, and `CycleSql` their five statements and `lockExpiredCycles`, whose
  ids `deleteFinishedCycles` now binds;
  `CycleStore.runExclusiveCycleStart` is new too and has a default for a store with
  transactions; `insertCycle` binds the status
  and the four values. A store or a dialect of an application follows.

- **The status model: a failed task is finished** (ADR 0053). `FAILED`
  joins `SUCCEEDED` and `CANCELLED`: retention removes it, a cycle is
  `FINISHED` with it, the backlog no longer lists it, and `cancel` and
  `hold` return false for it. `restart`
  and `complete` take it as before.
- **`Retention.delete` and `Retention.archive` remove failed rows.** An
  application that reads its failed rows later than the period names a
  rule for them with `Retention.byStatus`, `Retention.keep()` for the
  earlier behaviour (ADR 0053).
- **`TaskStatus.REJECTED` is removed.** A result the validator refuses
  makes the task `FAILED`, with the result in the result column and the
  reason in `status_reason`; `onRejected` and the outcome `rejected` of
  `pendenz-micrometer` stay (ADR 0053).
- **An existing table** needs, before workers of this version start and
  after workers of the earlier version have stopped: its `REJECTED`
  rows renamed to `FAILED`, the retention index created anew over the
  three finished statuses, and the generated views and functions
  dropped and generated again. The statements are in
  [upgrading](docs/upgrading.md#a-table-created-by-an-earlier-version)
  (ADR 0053).
- A cancelled task, also one cancelled while it was held, can be
  restarted and then runs without being held again. An application that
  offers `restart` to its users checks who may call it (ADR 0053,
  ADR 0054).
- A `CANCELLED` task whose handler has not returned is not moved by an
  operator: `restart` returns false while the row has its lock
  (ADR 0053).
- `cycles.cancel` leaves failed tasks of the cycle `FAILED`, where it
  cancelled them before (ADR 0053).
- `pendenz-micrometer`: the gauge `pendenz.tasks.backlog` has no series
  with the status `FAILED` (ADR 0053).
- Breaking for callers: `TaskStatus.Kind.FINAL` is `FINISHED` and
  `TaskStatus.isFinal` is `isFinished`; `Retention.byStatus` and
  `Retention.ByStatus` take three parts, so a call with two stops
  compiling; `TaskStatusTransitionUtils` and `CycleStatusTransitionUtils`
  allow the transitions named above; a `when` over `TaskStatus` or
  `TaskStatus.Kind` stops compiling (ADR 0053).
- Breaking for custom stores and dialects: `deleteFinished` and
  `archiveFinished` bind the statuses to remove as one array, and the
  methods without statuses remove failed rows as well; `move` leaves a
  `CANCELLED` row that has a lock; `TaskRunOutcome.Rejected` is written as
  `FAILED`. `CycleStore` gains `lockCycle`, and `finishCycles` locks the
  cycles it may finish before it reads their tasks; `CycleSql` gains
  `lockCycle` and `lockFinishableCycles`, which binds the cycle
  statuses and the task statuses that keep a cycle from finishing and
  locks the cycles without such a task; `finishCycles` binds the
  locked ids in place of the cycle statuses (ADR 0053).

- A poll promotes due tasks in batches, the longest due first, where it
  promoted everything due in one statement. With more due tasks than
  `promotionBatchSize`, a task of high priority can wait behind tasks
  that are due longer until its batch comes; the polls follow each
  other without waiting (ADR 0050).
- Breaking for custom stores and dialects: `TaskStore.promoteDue` is
  replaced by `lockDueIds` and `promote`, and `TaskSql.promoteDue` by the
  statements `lockDueIds` and `promote`. `TaskStore.lockTasksWithExpiredLock` takes the
  ids to leave out as a fifth parameter, and `TaskSql.lockTasksWithExpiredLock`
  binds them as an array before the limit (ADR 0050).

- `ExponentialBackoffRetryPolicy` gives no next attempt for an outcome the
  database refused to store, whatever its number of attempts; wrap it
  to retry such a task. `last_error` of such a task names the write's
  error instead of an expired lock, and listeners receive an
  `OutcomeNotRecordedException` instead of a `LockExpiredException`.
  When the database refuses the provenance of the handler, the attempt
  is recorded without it (ADR 0048).
- Breaking for code that calls the constructor of `WorkerOptions`:
  after `claimStrategy` it takes `refusedWriteRetryPeriod`,
  `promotionBatchSize`, `cycleInterval`, `clockTolerance`,
  `failureLogInterval` and `transactionTimeout`, in this order. Java code that passes every
  parameter changes its call; Kotlin code with named arguments compiles
  unchanged and is recompiled against this version.
  `WorkerOptions.builder()` is unchanged (ADR 0048, ADR 0050, ADR 0057,
  ADR 0058, ADR 0065, ADR 0084).
- The status model allows `RUNNING` to `ON_HOLD`, for a hand-over by
  the handler; an operator cannot hold a running task (ADR 0035,
  ADR 0054).
- Breaking for custom dialects and stores: `SqlDialect.createTaskSql`
  takes the block table, and dialects implement `createResourceBlockSql`
  and `TaskSql.defer`; with limits or blocks, the claim statements bind
  four arrays instead of three. Custom `TaskStore`s handle
  `TaskRunOutcome.Deferred` and `TaskRunOutcome.HandedOver` in `finish` (ADR 0035),
  and `TaskRunOutcome.Blocked`, which leaves the task `PENDING` with a status
  reason; every claim clears that reason, in a custom dialect the three claim
  statements, and `TaskSql.defer` binds the status `SCHEDULED` or `PENDING`
  (ADR 0078).
- `pendenz-spring-boot-starter`: the schema check at startup also
  fails for a column too narrow for a value the queue will write, where
  such an application started before and failed at its first write of
  that value. It names every finding in one message instead of the
  first missing table, and it reads the table the queue's statements
  resolve instead of every table of that name on the search path.
  `pendenz.schema-check=false` turns it off (ADR 0051).
- `pendenz-spring-boot-starter`: the schema check also covers the cycle,
  resource limit and resource block tables a `PendenzCustomizer` turned
  on, so a missing one fails startup instead of every poll; the message
  names the `PostgresDdlGenerator` function that creates it. The bean method
  `pendenzSchemaCheck` takes the queue instead of the `TaskTable`
  (ADR 0037).
- Breaking for retry policies of your own: `RetryPolicy.calculateNextAttemptTime`
  takes one `FailedAttempt`, which carries the task's `TaskContext`
  beside the attempt, the time and the cause. A lambda
  `{ attempt, failedAt, cause -> ... }` becomes `{ f -> ... }` with
  `f.attempt`, `f.failedAt` and `f.cause`. `NoRetryPolicy` and
  `ExponentialBackoffRetryPolicy` are unchanged in use (ADR 0038).
- Breaking for code that builds a `TaskContext` or `ClaimedTask`, and
  for custom dialects and stores: both take a `createdAt`, and the claim
  statements return the creation column (ADR 0042).
- Breaking for custom stores and dialects: `NewTask` carries
  `isReplacingWaiting`, which a store honours by replacing a waiting row
  that holds the key, and its full constructor takes it; `InsertedTask`
  reports `isReplacement`. `TaskSql.replaceWaiting` is optional; a dialect
  without it fails an enqueue of a replacing type whose key is taken
  (ADR 0044).
- Breaking for custom dialects: `TaskSql.insert` and `insertWithId`
  return the type and idempotency key columns beside the id. A dialect
  that returns the id alone still serves single enqueues; `enqueueAll`
  and follow-ups fail on it (ADR 0046).
- Breaking for custom dialects and cycle stores: the statement of
  `CycleSql.insertTasksFromQuery` writes the parent column and binds
  the parent's id, or null, after the correlation id;
  `CycleStore.insertTasksFromQuery` writes the parent of its fixed task
  (ADR 0047).
- After a final outcome the worker checks a schedule only for a task of
  the schedule's own type. A follow-up of another type that inherited
  `schedule:<name>` as its creator no longer takes the schedule's lock
  or inserts the next occurrence when it ends; the occurrence itself, a
  starting worker and the maintenance sweep do, as before (ADR 0047).
- **The queue no longer checks who may do what** (ADR 0052).
  `Permissions`, `PermissionTable`, `NotPermittedException`,
  `permissions(...)` on both builders and the pickup of a `Permissions`
  bean in the Spring Boot starter are removed, with the values
  `ENQUEUE`, `APPROVE` and `DECLINE` of `Action`. Code that uses them
  stops compiling; the check moves in front of the call, see "Who may
  do what" in the guide.
- **The creator of a task or a cycle may release it** (ADR 0052,
  ADR 0054). `resume` and `cycles.resumeHeldTasks` called with the creator's
  name release the tasks, where `approve` and `approveCycle` threw
  `NotPermittedException`. An application that relies on the four-eyes
  rule compares `createdBy` with the actor before it calls. The
  generated `_resume` has no such condition.
- `pendenz-mcp`: an agent's enqueues are refused through
  `enqueueGate`, no longer through `Permissions` (ADR 0052).
- **The status model: a held task has one status, `ON_HOLD`**
  (ADR 0054). `TaskStatus.AWAITING_APPROVAL` and `QUARANTINED` are
  removed; the column `status_reason` of a held task holds the reason
  (ADR 0056). `TaskStatus.Kind.WAITING_FOR_HUMAN` is `HELD`. Code that
  uses the removed names stops compiling:
  - `Approval` is replaced by `HoldOnEnqueueRule`, whose rule returns a reason in
    place of `true`; `TaskType.approval` is `TaskType.holdOnEnqueueRule`.
  - `approve` is `resume`, `quarantine` is `hold`, `decline` is
    `cancel` with a reason, `approveCycle` is
    `cycles.resumeHeldTasks(id, reason, actor)`, on `Pendenz` and
    `PendenzJava`.
  - `TaskListener.onAwaitingApproval`, `onApproved`, `onDeclined` and
    `onCycleApproved` are removed; `onHeld` reports a task held at the
    enqueue, `onOperatorMove` a resume, a hold and a cancel,
    `onCycleMoved` a `resumeHeldTasks`. `Action.QUARANTINE` and
    `APPROVE_CYCLE` are removed, `CycleEvent.awaitingApproval` is
    `heldTaskCount`.
  - `TaskRecord.approvedBy` and `approvedAt` are `resumedBy` and
    `resumedAt`, as are the concepts of `TaskColumnMapping`, whose default
    column names are now `resumed_by` and `resumed_at`.
  - `TaskStatusTransitions.quarantinable` is
    `TaskStatusTransitionUtils.holdableStatuses`.
- Without a compile error (ADR 0054): `restart` returns false for a
  held task, which is resumed; a task its handler handed over and a
  task an operator held keep the series of their schedule waiting,
  where the next occurrence ran before; `HandOverException` writes
  `ON_HOLD`.
- A hold rule that returns a blank reason or `cycle paused` fails the
  enqueue with an `IllegalStateException`; `cancel` refuses a blank
  reason with an `IllegalArgumentException`, as `hold` does (ADR 0054).
- Generated SQL (ADR 0054): `_quarantine`, `_approve`, `_decline` and
  the view `_needs_human` are no longer generated, and `_cancel` takes
  a third argument, the reason, which may be NULL. An existing table
  needs its `AWAITING_APPROVAL` and `QUARANTINED` rows renamed to
  `ON_HOLD`, its `CHECK` on the status replaced, and its columns
  `approved_by` and `approved_at` renamed or mapped; see
  [upgrading](docs/upgrading.md#a-table-created-by-an-earlier-version).
- Stores and dialects (ADR 0054): `NewTask` gains `statusReason`, required
  exactly when the status is `ON_HOLD`; `TaskStore.approve` and
  `approveLane` are replaced by `resume` and
  `resumeLane(lane, reason, actor)`; `CycleStore.quarantineLane` is
  `holdLane`; `TaskSql.approve` and `approveLane` are `resume` and
  `resumeLane`, `CycleSql.quarantineLane` is `holdLane`; the insert
  statements, `insertTasksFromQuery` and `replaceWaiting` bind the
  reason of the hold as one more parameter.
- `pendenz-micrometer`: `pendenz.tasks.approvals` and the tag
  `decision` are removed; the backlog gauge has one series for
  `ON_HOLD`, the operator counter the actions `hold` and `resume`, the
  cycle counter `resume_held` in place of `approve` (ADR 0054).
- **The status model: a task between two attempts is `SCHEDULED`**
  (ADR 0055). `TaskStatus.RETRY_PENDING` is removed; code that names it
  and a Kotlin `when` over `TaskStatus` stop compiling. A failed
  attempt with attempts left and a deferral leave the task `SCHEDULED`
  with its run time; `attempts` says that it ran before, `last_error`
  why it waits. With ADR 0053 and ADR 0054 the model has seven
  statuses.
- Without a compile error (ADR 0055): a type with
  `DuplicateKeyAction.REPLACE` has its task replaced during a backoff,
  where the repeat was ignored; the new run time takes the place of
  the retry time, `attempts` and `last_error` stay. The backlog and the
  gauge `pendenz.tasks.backlog` count such a task under `SCHEDULED`,
  and the series with the status `RETRY_PENDING` is gone. `list_tasks`
  of `pendenz-mcp` refuses the removed value in its status filter.
- Generated SQL (ADR 0055): `_due_idx` has the predicate
  `status IN ('SCHEDULED')`, the generated `CHECK` lists seven
  statuses, and the cycle progress view has no column `retry_pending`.
  An existing table needs its `RETRY_PENDING` rows renamed to
  `SCHEDULED` before workers of this version start; see
  [upgrading](docs/upgrading.md#a-table-created-by-an-earlier-version).
- Stores and dialects (ADR 0055): a `TaskStore` writes
  `TaskRunOutcome.Retry` and `TaskRunOutcome.Deferred` as `SCHEDULED`; `lockDueIds` and
  `promote` of `TaskSql` bind one status, `SCHEDULED`, where `promoteDue` bound two.
- The schema check asks for a status column of 9 characters, the
  length of `SCHEDULED` (ADR 0055).
- **The reason for a status has a column of its own, and `last_error`
  holds only what an attempt left** (ADR 0056).
  - The reason of a hold, by the rule of a type, by an operator, by a
    handler or by the pause of a cycle, the reason of a cancel, the
    reason of a deferral and the validator's reason of a refused result
    are written to `status_reason`. No operator action writes
    `last_error`: a task that is held keeps the error of the attempt
    before, and `resume` keeps it.
  - A refused result is `FAILED` with the reason in `status_reason`
    and no error.
  - A deferral stores the handler's reason alone; the text
    `deferred until <time>:` is no longer written, and `run_at` holds
    the time.
  - `resume`, `cycles.resumeHeldTasks`, `cycles.resume`, `complete`,
    `restart`, the
    promotion of a due task and every outcome of a run that is not a
    deferral, a report of an unavailable resource, a hand-over or a
    refused result clear `status_reason`, and so does the claim
    (ADR 0078).
    `cancel` without a reason leaves it as it is.
  - Code that reads `TaskRecord.lastError` for one of these reasons
    reads `statusReason`; it compiles unchanged and finds null or the
    error of an earlier attempt.
- **An existing table** needs the column before a queue of this
  version starts on it, `ALTER TABLE ... ADD COLUMN status_reason
  text`, and so does the archive table of a type with
  `Retention.archive`, which takes the rows by position. The
  statements, also for moving the reasons of earlier rows, are in
  [upgrading](docs/upgrading.md#a-table-created-by-an-earlier-version)
  (ADR 0056).
- Generated SQL (ADR 0056): the table has `status_reason text`;
  `_hold` and `_cancel` write it, `_resume`, `_restart` and `_complete`
  clear it, and none of them writes `last_error`; the view `_on_hold`
  shows it, and `_failures` groups by type, error and status reason.
  The views are created without `OR REPLACE`: an existing one is
  dropped first.
- Stores and dialects (ADR 0056): the constructors of `TaskColumnMapping` and
  `TaskRecord` take `statusReason` as their last parameter. The insert statements,
  `insertTasksFromQuery`, `replaceWaiting` and `move` write the reason
  to the status reason column; `resume`, `resumeLane` and
  `resumeLaneAfterPause` clear it and leave the error column, and the two lane
  statements compare it; `promote` clears it; `defer` writes it and
  leaves the error column; `finish` binds two parameters more, whether
  the error column keeps its text and the status reason.
- `pendenz-mcp` (ADR 0056): `ErrorText.REASONS`, the default of 0.5.0, is
  replaced by `AgentErrorTextFilter.NOTHING`, the new default, and code that
  names it stops compiling. `get_task` shows the validator's reason of a refused
  result, the reason of a hold and of a cancel as `reason`, where they
  were in `lastError`, and no longer the error column of a cancelled
  task. The reason of a deferral is shown as well. An application that
  hid the reason of a hold with an `ErrorText` of its own sets an
  `AgentReasonTextFilter`.
- The generated view `_stuck` also lists `RUNNING` tasks without
  `locked_until`, with a null `lock_overdue_duration` (ADR 0091). Only SQL
  writes such a row, and no worker takes it up. An existing view lists
  them once it is created again.
- **`pendenz-mcp` shows an agent less of a task** (ADR 0090). `get_task`
  leaves out the result, the provenance and the preview, and `list_tasks`
  the preview, of a task whose type the server names neither with
  `tool(...)` nor with `readableType(...)`, such as a follow-up of
  another type. For the other types `get_task` shows the result only
  while the task is `SUCCEEDED`, so no longer one the validator refused
  unless an operator completes the task, and no provenance.
  `readableType`, `AgentResultFilter.EVERYTHING` and
  `AgentProvenanceFilter.EVERYTHING` bring back what was shown before, for
  the types registered at the queue.
- **`enqueue`, `cycles.start` and `cycles.plan` refuse a `createdBy`
  that starts with `recurrence:`** with an `IllegalArgumentException`, as
  they refuse `schedule:`; the prefix marks the cycles of a recurrence
  (ADR 0059).
- The pass for cycles runs one read more per pass on a queue with
  `enableRecurringCycles()` and a cycle source, over the recurrence
  table and the cycle table, and one transaction per cycle that is
  planned (ADR 0059). `runMaintenance` inserts the declared
  recurrences before that pass; a failure of the insert is logged at
  `ERROR` and the rest of the maintenance runs.
- `JdbcTaskStore` and `QueueSchema` take the recurrence table as a new
  last constructor parameter with a default. Code compiled against the
  earlier constructors with defaults is compiled again (ADR 0059).
- `JdbcTaskStore` and `QueueSchema` take the execution timeout table
  as a further last constructor parameter with a default, with the same
  effect on compiled code (ADR 0060).
- On a queue with `enableExecutionTimeouts()`, a poll that claimed a
  task runs one more statement in its transaction. A timeout table that
  cannot be read fails that poll as a whole: the worker claims nothing
  and logs each poll at `ERROR` until the table can be read (ADR 0060).
- The schema check reports the `interval` columns of the rate table,
  the recurrence table and the execution timeout table as an error
  when they have another type; the statements on these tables fail
  with such a column (ADR 0060).
- `pendenz-mcp` writes a `:` in the name of the actor as `%3A` and a `%`
  as `%25` in the idempotency keys it stores as `mcp:<actor>:<key>`. Two
  actors such as `a` and `a:b` could store the same key, and the task of
  the second was not enqueued. For an actor with one of these characters
  a repeat of a key stored before the update enqueues a second task. An
  actor with so many of them that fewer than 36 characters remain for the
  key is refused when the server is built (ADR 0021).

### Fixed

- **A `CancellationException` that is not the worker's own no longer costs
  a task its lock or its outcome.** A connection provider with a
  `withTimeout` throws one, for example. From the refresh of a lock it
  ended the heartbeat without a log entry, so the lock expired and another
  worker ran the task a second time; for a cancelled task, the resource
  slot was given up while the handler was still running. From the write of
  an outcome, the write was not repeated, nothing was logged, and the task
  ran again after its lock had expired. Such an exception is now handled
  like any other failure of the store.
- **A `RetryPolicy` or a `LastErrorFormatter` that throws a
  `CancellationException`** is treated like one that throws anything else
  (ADR 0038): the policy gives up, and the class name of the error is
  stored. Before, the task stayed `RUNNING`, and once its lock had expired
  every poll failed, for the other task types as well.
- `pendenz-micrometer`: `watchBacklog` goes on after a read that ended with
  a `CancellationException` of the store. Before, the gauges kept their
  last values for good.
- **The in-memory store treats limits with names of equal length as
  PostgreSQL does.** When two rows of one length matched a resource, such
  as `smtp:a` and `smtp:%`, it applied the one that was set first. A limit
  of 0 now wins, then the first by name.
- **A task type whose name contains half of a surrogate pair is refused**
  with an `IllegalArgumentException`. The driver stores the half as `?`,
  so the tasks of the type were never run, and `runPending` ended at them
  while tasks of other types were due.
- **A fault of the database at the start no longer ends a worker**
  (ADR 0086). The insert of the limits and rates declared in code is
  repeated until it succeeds, and the worker claims no task before.
  Declared recurrences are inserted beside the polls. Two workers that
  started at once and inserted the same new names in different orders ended
  with a deadlock in one of them.
- **Declared limits are inserted again when their transaction was rolled
  back** (ADR 0086). With `SpringConnectionProvider`, a `runPending` in a
  transaction of the application that rolled back left the tables empty,
  and later workers of the same queue object ran without the limits. The
  same held for declared recurrences and `runMaintenance`.
- **A connection that goes silent no longer stops a worker for good**
  (ADR 0084). The driver waits without a limit unless `socketTimeout` is
  set: a poll that waited on such a connection claimed nothing more, and
  the worker did not end when it was stopped. A provider written in Java
  sets limits of its own.
- **Handlers that block every thread of `Dispatchers.IO` no longer lose
  their locks.** The Java facade runs handlers there by default, and the
  connection providers ran the heartbeats' writes there too: with 64
  blocked threads no lock was renewed, and another worker ran the tasks
  a second time. `DataSourceConnectionProvider` and
  `SpringConnectionProvider` now have threads of their own unless they
  are given a dispatcher (ADR 0005).
- **Resource limits and rates are no longer exceeded on sessions that
  default to `REPEATABLE READ`** (ADR 0080), where queues with different
  task types on one resource claimed beside each other. On such sessions,
  and on `SERIALIZABLE` ones, the pass for cycles no longer finishes a
  cycle whose task was restarted at the same moment.
- **A `WorkerWakeUpStrategy` that throws late no longer doubles the pause
  between two polls.** The worker waits for the rest of the poll interval,
  where it waited a whole interval after the exception.
- A row of the limit table with a limit of 0, or a row of the rate table,
  whose name ends in a single backslash no longer fails the poll with
  `LIKE pattern must not end with escape character`. The backslash stands
  for itself: `acme\` is the resource `acme\` (ADR 0077).
- An MCP tool call that fails in the database no longer hands the agent
  the message of the driver, which named the table and the constraint,
  quoted the refused row, or named the host and port of the database. The
  agent reads `the call failed on the server; the error is in its log`,
  as for any other failure, and the exception is logged at ERROR.
- An MCP tool call in which the application's code throws an `Error`, such
  as a preview with a forgotten `TODO()`, no longer hands the agent its
  message. It is answered and logged like any other failure (ADR 0090).
- A worker that was stopped after a running task had been cancelled
  and before its next heartbeat left the lock on the cancelled row
  when the stop ended the handler. The row kept its resource slot
  taken (ADR 0031), and since ADR 0061 kept the cycle behind its
  cycle `PLANNED`, until the lock expired and another worker's sweep
  cleared it. The stopping worker now gives up that lock. The same
  holds for a task that was cancelled between its claim and the
  give-back of a worker stopped during that poll.
- A `CancellationException` that the store throws while a worker is
  still running, a timeout of a connection provider for example, no
  longer ends the worker when it comes from the schedule check of the
  start, and no longer ends the maintenance sweeps of that worker for
  good when it comes from a sweep. It is logged like any other failure
  of the sweep.
- The generated operator functions work on a table that has a column
  named like one of their parameters, `task_id`, `expected_version`,
  `actor`, `reason` or `cycle_id`, or like a variable of `_restart`
  beside a cycle table, which were `restart_lane`, `restart_cycle_id`
  and `restart_cycle`. Their first call failed with `column reference
  ... is ambiguous`. The signatures are unchanged.
- A due task whose promotion to `PENDING` the table refuses, by a
  trigger or a unique index over the status for example, no longer
  fails every poll of every worker on the table. After a poll that
  failed at the promotion the worker promotes the batch in halves,
  leaves the rows that refuse out of its batches for one lock timeout
  and polls again; at most 100 rows per pass and 1 000 per worker. A
  promotion of many due tasks no longer runs as one statement into a
  statement timeout (ADR 0050).
- A row whose expired lock cannot be recorded stays set aside for one
  lock timeout from the end of the pass that set it aside. The time
  counted from the start of that pass, so a pass that took longer than
  the lock timeout brought its rows back into the next poll, which
  failed again (ADR 0049).
- An expired lock whose failed attempt the table refuses no longer
  fails every poll of the workers of its type. After a poll that failed
  at an expired lock the worker records the expired locks one by one
  and polls again. A text the table refuses, for example the message of
  a `LockExpiredException` in a `last_error varchar(100)`, is replaced
  by the exception's class name; a row that takes no write at all is
  left `RUNNING` and reported (ADR 0049).
- A retry policy that throws no longer leaves the task `RUNNING` until
  its lock expires, nor fails every poll when it throws for an expired
  lock; the task becomes `FAILED` and the exception is logged
  (ADR 0038).
- The log entry of a hand-over has the reason on one line and at most its
  first 500 characters. A reason with a line break could look like an
  entry of its own, and one of a megabyte was logged whole. The same
  holds for the reason of a deferral, at `DEBUG`, and for the resource in
  the warning of a queue without resource blocks. The row and the
  listener have the reason as given.
- `pendenz-mcp` logs the reason a preview or a hold rule refuses an input
  for in the same form, on one line and at most its first 500
  characters. The reason can quote what the agent sent, which then
  decided over the length and the line breaks of the entry. The agent
  gets the reason as given.
- `pendenz-core` no longer publishes the sources of its test fixtures
  (`test-fixtures-sources.jar`), which are helpers for this repository's
  own tests.

## [0.5.0] - 2026-10-30

The first release. It contains the milestones 0.1 to 0.5 of the roadmap,
which were developed without separate releases. The decisions behind each
feature are recorded in [`docs/adr`](docs/adr).

Requires Java 17 or later. Tested against PostgreSQL 17. The Kotlin modules
are compiled for Kotlin 2.2 and need kotlinx-coroutines 1.10.2 and
kotlinx-serialization 1.9.0 or later (ADR 0024).

### Added

#### Queue (`pendenz-core`)

- Tasks as rows in a table you own: the mapping names the table and its
  columns, `PostgresDdl` writes the DDL for your migration, and the id
  type is `bigint` or `uuid` (ADR 0007).
- A status model with an explicit transition table for tasks and cycles
  (ADR 0002, ADR 0031).
- Enqueue in your own transaction, so the task commits or rolls back with
  the business change, or in a transaction of the queue.
- Workers that claim with `SKIP LOCKED`, keep their lock alive with a
  heartbeat, and record the outcome with a version check, so an operator's
  change made meanwhile wins.
- Retry with exponential backoff, deferred tasks, execution timeouts, and a
  lock deadline in the row, after which a dead worker's task counts as a
  failed attempt (ADR 0026, ADR 0027).
- Graceful shutdown with a deadline: running handlers may finish, the rest
  is released (ADR 0005).
- Idempotency keys, unique per task type (ADR 0009).
- Payload columns with typed SQL columns, or a JSON column through
  kotlinx-serialization; payload versions with upgrades per task type
  (ADR 0010, ADR 0013).
- Retention per task type, deleting or archiving finished tasks (ADR 0011).
- Cycles: one task type over a whole dataset, from a SQL query or a list,
  with progress, pause, resume and cancel (ADR 0016).
- Fair claiming across lanes, priorities as strict tiers, and batch claims
  per task type (ADR 0015).
- Concurrency limits per resource, exact across workers and processes
  (ADR 0017).
- Approval before a task runs, and permissions per actor, action and task
  type (ADR 0018).
- Follow-up tasks written in the transaction of the outcome, with parent
  and correlation id (ADR 0019).
- Results with validation, provenance metadata and a preview for approvers
  (ADR 0020).
- Operator actions on the API (`restart`, `complete`, `quarantine`,
  `cancel`) and as generated SQL functions and views, both writing the same
  row (ADR 0031).
- Queries over tasks by type, status, creator, lane, parent and correlation
  id, paged by keyset; the backlog per task type with the oldest due run
  time.
- Listener hooks for metrics and logs, delivered after the commit
  (ADR 0032).
- Recurring tasks: `Builder.schedule` with `Schedule.every`, `daily` and
  `cron`, one occurrence ahead as an ordinary row (ADR 0033). The
  `schedule:` prefix is reserved in `createdBy` and idempotency keys.
- An in-memory store and `runPending()` for tests without a database
  (ADR 0006).
- A SQL dialect seam for further databases; PostgreSQL is the one shipped
  (ADR 0008).

#### Modules

- `pendenz-core-java`: a Java facade with blocking calls,
  `CompletableFuture` and handlers as plain methods, proven by tests
  written in Java.
- `pendenz-serialization-jackson`: a payload codec and payload upgrades over
  Jackson 3 (ADR 0012).
- `pendenz-postgres-notify`: wakes workers through `LISTEN`/`NOTIFY`
  instead of waiting for the poll interval (ADR 0014).
- `pendenz-mcp`: an MCP server over the task types you expose, so AI agents
  enqueue and follow tasks as tools, over stdio or a servlet (ADR 0021).
- `pendenz-micrometer`: meters from the listener events, and gauges for the
  backlog per type and status (ADR 0022).
- `pendenz-spring`: a connection provider that joins Spring transactions,
  for Spring Framework 6.2 and 7 (ADR 0023).
- `pendenz-spring-boot-starter`: auto-configuration for Spring Boot 4, with
  handlers as beans, a worker in the application lifecycle, startup checks
  and configuration metadata (ADR 0023, ADR 0025).

#### Examples

- A billing demo with Flyway, a flaky handler, an SQL restart and
  retention into an archive.
- A shop on Spring Boot with the starter and a handler bean.
- A helpdesk agent that acts only through MCP tools, with approval and
  refused results.
- A catalogue cycle that classifies products with a local model, under a
  resource limit.

[Unreleased]: https://github.com/pendenzlib/pendenz/compare/v0.5.0...HEAD
[0.5.0]: https://github.com/pendenzlib/pendenz/releases/tag/v0.5.0
