# The names of properties, parameters and constants

- Status: accepted
- Date: 2026-12-19

## Context

ADR 0070 decides how types and functions are named and leaves out
the rest: "How properties, parameters and constants are named is the
subject of another decision." It renames only the properties that
hold a renamed type.

A parameter name is public API in Kotlin: a caller writes
`cancel(id, reason = "duplicate")`, and an implementation of a store
interface that names its parameters differently gets a warning. A
property name is the name of a getter in Java.

The names in the main sources show these forms side by side.

- **Yes and no.** `isFinished`, `isFinal`, `isNew` and `isRunning`
  beside `usable`, `replaced`, `replaceWaiting`, `paused` and
  `enabled`. From Java the first group reads `isNew()`, the second
  `getReplaced()`.
- **Points in time and lengths of time.** Most points in time end in
  `At` or `Until` (`runAt`, `createdAt`, `lockedUntil`), most lengths
  in `Interval` or `Timeout` (`pollInterval`, `lockTimeout`). Beside
  them: `RetryLaterException.at`, `ResourceUnavailableException.until`,
  `ScheduleState.next`, `Retention.Delete.after`, which is a length
  of time, and `WorkerOptions.refusedWriteRetry`, which is one too.
- **Numbers.** `CycleEvent.tasks` and `CycleEvent.held` are counts,
  `CyclePlan.tasks` is where the tasks come from, and
  `InMemoryTaskStore.tasks()` returns tasks.
- **A preposition or a question word alone.** `OperatorMove.from` and
  `to`, the parameters `until`, `at`, `before`, `after` and `except`,
  the local variables `who` and `why`, and `all`, the list of column
  names of a mapping.
- **Abbreviations.** `tx` for the transaction in every function of
  the store interfaces, `rs` for a result set, and in the classes
  that write SQL text `c`, `t`, `ct`, `cc`, `lt`, `bt`, `rt`, `st`,
  `fn` and `pg`.

### Read from the code before the decision

On 2026-12-19, at commit `6294f9c`, over the main sources of the
eight published modules. Counted twice, by the script of this draft
and by that of its review; both match declarations by pattern and do
not parse Kotlin. Where they differed the figure of the review is
given, since it also finds the declarations without a modifier in
types that are not public. Nothing here is measured at runtime.

- 1569 declarations of a property outside a function body, a
  constructor parameter with `val` among them: 643 public, 237
  internal, 689 private, by the visibility of the type around them.
- 33 of them are `Boolean`, under 23 names; 6 of the names begin
  with `is`. Of the 21 public ones, under 15 names, 4 do.
- 65 are `Instant`, under 22 names; 64 are `Duration`, under 41
  names.
- 903 parameters of public functions that are not overrides, under
  162 names. `tx` is the second most frequent with 75, all in the
  seven store interfaces, after `type` with 76.
- Names of one or two letters among properties and local variables:
  `c` 22 times, `t` 18, `ct` 5, `cc` 4, `at` 5, `to` 3, `s` 2, and
  one each of `f`, `fn`, `i`, `lt`, `bt`, `rt`, `st`, `tx`, `pg`,
  `ch`. Among the parameters of lambdas: `rs` 40 times, `tx` 47,
  `n` 2, and `_` 25 times.
- 155 names in upper case in 179 declarations. 77 of the
  declarations are public; 23 of these are names of metrics and tags
  in `PendenzMetrics`.
- Type parameters: `ID` 129 times, `P` 104, `T` 40, `R` 19, and no
  other.
- The seven types that hold the statements of a store (`TaskSql`,
  `CycleSql` and five more) have 78 public properties, one per
  statement, counted from the getters in the API dump. 18 of them
  have the name of a store function that ADR 0070 renames.
- The eight mappings (`TaskColumns` and seven more) declare 44
  different words for columns.

## Decision

A property, a parameter or a constant is named by a noun phrase that
says what the value is to a reader who sees the name alone. A name
says of what kind the value is where the kind is yes or no, a point
in time, a length of time or a count. The names that do not fit are
changed together with those of ADR 0070, in one pass over each
package.

The tables below hold the names that two reviews and the scripts
found; they are not complete. The first step of the implementation
reads every public property, parameter and constant against the
rules and puts the full list of old and new names before the
maintainer; nothing public is renamed before that list is accepted.

### The rules hold for every visibility

Public, internal and private names and local variables follow the
same rules. Four short forms stay for local use: `it` in a lambda of
one line, `e` for the exception of a `catch`, `i` for an index, and
`_` for a value that is not used.

### A name that carries a column is not changed here

The mappings give every column a word the queue knows it by: `runAt`,
`lockedUntil`, `createdBy`, `paused`, `enabled`, `every`, `per`. A
property or a parameter that carries the value of such a column, or
that names the column in a mapping, keeps the word of the column.
The word is also the setter of the mapping's builder and the word of
the guide and of the SQL recipes. It is changed only together with
the default name of its column, and that is a decision about the
schema (principle 8), not about the code.

The exception goes by the value, not by the word:
`PendenzMetrics.watchBacklog(every)` takes the interval of a poll,
not the value of the column `every`, and follows the rules below.
The rules are for every name that carries no column, and for the
word of a column that is new.

A name that carries the value of a column under another word follows
the rules too, and takes the word of the column where that fits
them: the parameter `until` of `Resources.block` becomes
`blockedUntil`. `RetryLaterException.at` carries the value that is
written to `run_at`; `runAt` is not a form of the rules, so it
becomes `nextRunTime`.

### The words in a name

- **They answer "of what".** `archiveTable`, not `table`;
  `columnNames`, not `all`; `fromStatus` and `toStatus`, not `from`
  and `to`.
- **No preposition and no question word alone**: `from`, `to`, `at`,
  `until`, `after`, `before`, `except`, `all`, `who`, `why`, `what`,
  `where`.
- **No abbreviation.** `transaction`, not `tx`; `resultSet`, not
  `rs`; `columns`, not `c`; `statement`, not `stmt`; `arguments`,
  not `args`. The short words that stay are those a reader knows as
  words: `id`, `sql`, `ddl`, `json`, `uuid`, `key`, `now`.
- **One word for one thing.** The words with a fixed meaning:

| Word | Meaning |
|---|---|
| `type` | a `TaskType`, or its name in a record, an event or a statement; another type says which (`sqlType`, `idType`) |
| `createdBy` | who created the task or the cycle, as stored |
| `actor` | who runs the operation at hand |
| `reason` | the text given for a hold, a cancellation, a deferral |
| `resource` | the name of a resource; on a task type, on the options and on the plan of a cycle, the attribute that says which resource its tasks run against (ADR 0063) |
| `transaction` | a `StoreTransaction` |
| `connection` | a JDBC connection |
| `now` | the time of the queue's clock that the caller read once and passes on |
| `block` | as a parameter, a function the callee runs before it returns, whatever it returns; a property that holds a resource block is `resourceBlock` |
| `action` | a function the callee may run later: `runAfterCommit(action)` |
| `configure` | a function with a builder as its receiver |
| `operation` | a `QueueOperation`; its name as text is `operationName` |
| `request` | what the call at hand takes, where its type ends in `Request` |

A time has three words, each for one thing: the **run time** of a
task is the value of `runAt`; the **fire time** of a schedule is the
time an occurrence is for; the **attempt time** is when a retry
policy lets a failed task run again, which is then written as the
run time of the task. `ScheduleState.next` is the run time of the
open occurrence, which moves with a retry, and not its fire time.

### Names by the kind of value

| Kind | Form | Examples |
|---|---|---|
| yes or no | `is` and what is true; where the name is not public also `has`, `can`, `may` | `isUsable`, `isReplacement`, `isRunning` |
| a point in time | a participle or an adjective with `At`, `Until` or `Before`; a noun that means a point in time; otherwise a noun with `Time` | `createdAt`, `unavailableUntil`, `finishedBefore`; `deadline`; `nextRunTime`, `nextAttemptTime` |
| a length of time | ends in `Interval`, `Timeout`, `Delay`, `Period`, `Tolerance` or `Window`; a time that was measured ends in `Duration` | `pollInterval`, `retentionPeriod`, `runDuration` |
| a number of things | ends in `Count`, `Size` or `Limit`, or begins with `max` or `min` for a bound | `taskCount`, `claimBatchSize`, `maxAttempts` |
| several of a thing | the plural of the thing | `payloadColumns`, `interceptors`, `fromStatuses` |
| the store, the table or the service for a thing | the plural of the thing | `TaskStore.cycles`, `QueueSchema.cycles`, `Pendenz.cycles` |
| a map | the plural of its values, or the value, `By` and the key where the key has to be said | `payloadMigrators`; `countByStatus`, `batchSizeByType` |
| a function | a verb, or `block`, `action` or `configure` | `rewrite`, `block` |
| SQL or DDL text | ends in `Sql` or `Ddl` | `resourceSql`, `querySql` |

Four notes on the table:

- **A public yes or no begins with `is`.** Kotlin gives the getter of
  a property the name of the property only when it begins with
  `is`: `isUsable` is `isUsable()` from Java, `wasReplaced` would be
  `getWasReplaced()`. `has`, `can` and `may` are for names that are
  not public and for functions, as ADR 0070 lists them.
- **A verb in its base form with `At` is not a name for a point in
  time**: `retryAt` and `nextRunAt` read as a call that takes one.
  The column `runAt` has this form and stays as a column.
- **A known word for a number stays**: `parallelism`, `priority`,
  `attempts`, `version`.
- **The 78 properties of the types that hold the statements of a
  store** are neither a noun phrase nor end in `Sql`: each is named
  after what its statement does, read with its type
  (`CycleSql.insertCycle`, `TaskSql.claimFromLane`). The 18 that have
  the name of a store function follow it when ADR 0070 renames it.

### Constants and type parameters

- A constant is a noun phrase in upper case with underscores that
  says of what: `DEFAULT_POLL_INTERVAL`, `MAX_ACTOR_LENGTH`. A default
  begins with `DEFAULT_`, a bound with `MAX_` or `MIN_`.
- A constant says of which kind it is where its value does not: the
  alias of a column or of a table in a statement ends in `_ALIAS`, a
  regular expression in `_PATTERN`, a set of statuses in `_STATUSES`,
  a number of things in `_COUNT`, a prefix in `_PREFIX` with what it
  is the prefix of in front. `MILLIS` and `MICROS` stay as the units
  they are.
- A public constant on the companion object of a type is read with
  the type and need not repeat it: `TaskTable.DEFAULT_NAME`,
  `TaskQuery.MAX_LIMIT`, `CycleStore.PAUSED_REASON`. The 23
  constants of `PendenzMetrics` for the names of metrics and tags
  are of this kind and take no `_METRIC` or `_TAG`.
- An instance kept on the companion object of its type reads with
  the type, as a function that creates the type does:
  `HoldOnEnqueueRule.NEVER`, `AgentErrorTextFilter.NOTHING`.
- Type parameters keep four names with one meaning each: `ID` the
  type of the id of a queue, `P` the payload of a task type, `R` the
  result of a task, `T` anything else. Two functions of `core-java`
  (`blocking`, `interruptedAsThrown`) use `R` for the result of a
  block and take `T`.

### The public properties that change

They carry no column and are not already in ADR 0070.

| Today | New | Why |
|---|---|---|
| `OperatorMove.from`, `to` | `fromStatus`, `toStatus` | a preposition alone |
| `CycleEvent.from`, `to` | `fromStatus`, `toStatus` | as above |
| `CycleEvent.tasks`, `held` | `taskCount`, `heldTaskCount` | counts |
| `FinishedCycle.failed` | `failedTaskCount` | a count |
| `Backlog.counts` | `countByStatus` | a map looked up by status |
| `ClaimRequest.batchSizes` | `batchSizeByType` | a map looked up by type |
| `RetryLaterException.at` | `nextRunTime` | a preposition alone; the value is written to `run_at` |
| `ResourceUnavailableException.until` | `unavailableUntil` | as above |
| `Backlog.oldestDue` | `oldestDueAt` | a point in time |
| `ScheduleState.next` | `nextRunTime` | a point in time; the run time of the open occurrence |
| `ScheduleState.latest` | `latestOccurrence` | of what |
| `ScheduleState.lastSuccess` | `lastSucceededOccurrence` | it is an occurrence, not a point in time |
| `Retention.Delete.after`, `Retention.Archive.after` | `retentionPeriod` | a length of time named by a preposition |
| `Retention.Archive.table` | `archiveTable` | of what |
| `WorkerOptions.refusedWriteRetry`, `TaskType.refusedWriteRetry`, their setters | `refusedWriteRetryPeriod` | a length of time |
| `ExecutionTimeoutSetting.usable` | `isUsable` | yes or no |
| `ExecutionTimeoutSetting.byCalendar` | `isCalendarBased` | as above |
| `CycleRecurrenceSetting.everyByCalendar` | `isEveryCalendarBased` | as above |
| `InsertedTask.replaced` | `isReplacement` | as above |
| `NewTask.replaceWaiting` | `isReplacingWaiting` | as above |
| `CycleStore.runsQueries` | `isQueryInsertSupported` | as above |
| `OutcomeNotRecordedException.refused` | `isRefused` | as above; the getter has this name today through `@get:JvmName`, which goes |
| `all` on the eight mappings | `columnNames` | of what |
| `TaskType.payload`, the parameter of `TaskType.builder` | `payloadMapping` | it holds the `PayloadMapping`; `payload` is the payload itself |
| `PayloadColumn.type` | `sqlType` | `type` is the task type |
| `TaskStatusTransitions.restartable`, `completable`, `holdable`, `cancellable` | `restartableStatuses`, `completableStatuses`, `holdableStatuses`, `cancellableStatuses` | sets of statuses |
| `ResourceFilter.full` | `fullResources` | of what |
| `ClaimTerms.resources` | `resourceExclusion` | it holds a `ResourceExclusion` |
| `TaskQuery.olderThan` | `cursor` | a noun phrase, and the word its setter takes today |
| `SqlDialect.databaseTime` | `databaseTimeSql` | SQL text |

`TaskContext.deadline` keeps its name: the noun means a point in
time. `WorkerOptions.parallelism` keeps its name as a known word.

The 18 properties of the types that hold statements, which follow
the store function of ADR 0070:

| Type | Today | New |
|---|---|---|
| `TaskSql` | `heartbeat`, `holdCancelled` | `extendLock`, `extendCancelledTaskLock` |
| `TaskSql` | `dueIds`, `expiredLocks` | `lockDueIds`, `lockTasksWithExpiredLock` |
| `TaskSql` | `dueGroups`, `backlog`, `runningPerResource` | `readDueGroups`, `readBacklog`, `countRunningPerResource` |
| `ResourceRateSql` | `rates`, `startsPerResource` | `readRates`, `countStartsPerResource` |
| `ResourceLimitSql` | `limits` | `readLimits` |
| `ResourceBlockSql` | `blocks`, `activeBlocks` | `readBlocks`, `readActiveBlocks` |
| `ExecutionTimeoutSql` | `timeouts` | `readTimeouts` |
| `CycleRecurrenceSql` | `recurrences`, `typesToPlanFor` | `readRecurrences`, `readTypesToPlanFor` |
| `CycleSql` | `dueCycles`, `newestCycle`, `latestCycleEnd` | `readDueCycles`, `findNewestCycle`, `findLatestCycleEnd` |

### The constants that change

Public, apart from `DEFAULT_WAKE_UP`, which ADR 0070 renames:

| Today | New | Why |
|---|---|---|
| `TaskSql.RUNNING_COUNT`, `BACKLOG_COUNT`, `BACKLOG_OLDEST_DUE`, `MOVED_FROM` | `RUNNING_COUNT_ALIAS`, `BACKLOG_COUNT_ALIAS`, `BACKLOG_OLDEST_DUE_ALIAS`, `MOVED_FROM_ALIAS` | the alias of a column |
| `CycleSql.MOVED_FROM`, `LATEST_END`, `FAILED` | `MOVED_FROM_ALIAS`, `LATEST_END_ALIAS`, `FAILED_COUNT_ALIAS` | as above |
| `CycleRecurrenceSql.EVERY_MILLIS`, `EVERY_MONTHS` | `EVERY_MILLIS_ALIAS`, `EVERY_MONTHS_ALIAS` | as above |
| `ExecutionTimeoutSql.TIMEOUT_MICROS`, `TIMEOUT_MONTHS` | `TIMEOUT_MICROS_ALIAS`, `TIMEOUT_MONTHS_ALIAS` | as above |
| `ResourceRateSql.PER_MILLIS`, `STARTS_COUNT` | `PER_MILLIS_ALIAS`, `STARTS_COUNT_ALIAS` | as above |
| `ExecutionTimeoutSql.MAXIMUM_SECONDS` | `MAX_TIMEOUT_SECONDS` | a bound, of what |
| `WorkerOptions.DEFAULT_REFUSED_WRITE_RETRY` | `DEFAULT_REFUSED_WRITE_RETRY_PERIOD` | follows its property |
| `PostgresOperatorDdl.DEFAULT_STUCK_AFTER` | `DEFAULT_STUCK_TOLERANCE` | a length of time named by a preposition: how long a lock may have been expired before the task counts as stuck |

The values of the aliases do not change, so no statement does.

Unchanged among the public ones: the eight `DEFAULT_NAME` of the
tables, `JsonPayload.DEFAULT_COLUMN`, `TaskQuery.DEFAULT_LIMIT` and
`MAX_LIMIT`, `CycleStore.PAUSED_REASON`, the other `DEFAULT_...` of
`WorkerOptions`, `PostgresNotify.DEFAULT_LIVENESS_INTERVAL`,
`PendenzMetrics.DEFAULT_BACKLOG_INTERVAL`,
`PendenzAutoConfiguration.WORKER_PHASE`, the instances on a
companion (`NEVER`, `NONE`, `NOTHING`, `EVERYTHING`, `OPEN`,
`POLLING`, `DEFAULT`, `BIGINT`, `UUID`), and the 23 constants of
`PendenzMetrics` that are the names of metrics and tags.

Not public, under the names of today's types. These are the ones
read for this draft; the others are read during the implementation.

| Today | New | What it is |
|---|---|---|
| `LockExpiry.PER_POLL` | `MAX_RECORDED_PER_POLL` | how many expired locks one poll records at most |
| `Promotion.PER_PASS` | `MAX_PROMOTED_PER_PASS` | how many rows one pass promotes at most |
| `Promotion.PASSES_IN_A_ROW` | `MAX_PASSES_IN_A_ROW` | a bound |
| `CHAIN_LIMIT` in `ExpiredLockWriteException` and `PromotionWriteException` | `MAX_CAUSE_DEPTH` | how far a chain of causes is followed, as `HandlerDecisions` names it |
| `RefusedWrite.CHAIN_LIMIT` | `MAX_CHAIN_LENGTH` | the same bound for causes and for the chain of `SQLException.nextException` |
| `ExecutionTimeoutSetting.MINIMUM`, `MAXIMUM` | `MIN_TIMEOUT`, `MAX_TIMEOUT` | bounds, of what |
| `PREFIX` in `RecurrenceMark`, `SuccessorMark`, `ScheduleMark` | `CREATOR_PREFIX` | the prefix of `created_by` |
| `CycleLane.PREFIX` | `LANE_PREFIX` | the prefix of a lane |
| `ScheduleBeans.PREFIX` | `PROPERTY_PREFIX` | the prefix of the configuration keys |
| `Backlog.STATUSES`, `WAITING` | `COUNTED_STATUSES`, `WAITING_STATUSES` | sets of statuses |
| `Occurrences.OPEN` | `OPEN_STATUSES` | as above |
| `InMemoryTaskStore.FINISHABLE` | `FINISHABLE_STATUSES` | as above |
| `ScheduledTask.NAME`, `TaskTools.TOOL_NAME` | `NAME_PATTERN`, `TOOL_NAME_PATTERN` | regular expressions |
| `TaskTools.DEFAULT_LIST`, `MAX_LIST` | `DEFAULT_LIST_LIMIT`, `MAX_LIST_LIMIT` | of what |
| `CronSchedule.FIELDS` | `FIELD_COUNT` | a count |
| `CronSchedule.MINUTES`, `HOURS`, `DAYS_OF_WEEK` | `MINUTES_PER_HOUR`, `HOURS_PER_DAY`, `DAYS_PER_WEEK` | of what; `DAY_OF_WEEK` beside them is a field of the expression |
| `PostgresMoves.ARGS`, `NOW`, `REASON`, `ID`, `VERSION`, `ACTOR` | `ARGUMENTS_ALIAS`, `NOW_ALIAS`, `REASON_ALIAS`, `ID_ALIAS`, `VERSION_ALIAS`, `ACTOR_ALIAS` | names in the generated SQL |
| `PostgresMoves.BOUND_ARGS` | `BOUND_ARGUMENTS_SQL` | SQL text |
| `PostgresOperatorDdl.TASK`, `CYCLE` | `TASK_ALIAS`, `CYCLE_ALIAS` | names in the generated SQL |
| `PostgresOperatorDdl.VARS` | `VARIABLE_BLOCK_LABEL` | the label of a block in a generated function |
| `Catalog.NAME`, `TYPE`, `LENGTH` | `NAME_COLUMN_INDEX`, `TYPE_COLUMN_INDEX`, `LENGTH_COLUMN_INDEX` | positions in a result set |
| `SqlIdentifiers.MAX_BYTES`, `HASH_CHARS` | `MAX_IDENTIFIER_BYTES`, `HASH_LENGTH` | of what |
| `HEARTBEATS`, `HEARTBEAT_THREADS` in `TaskRunner.kt` | `HEARTBEAT_DISPATCHER`, `HEARTBEAT_THREAD_COUNT` | the dispatcher the heartbeats run on, and its size |
| `SWEEP` in `Maintenance.kt`, `RecurrencePlanning.PLANS`, `CyclePass.STARTS`, `Worker.POLL`, `WAIT` | `SWEEP_STEP_NAME`, `PLANNING_STEP_NAME`, `START_STEP_NAME`, `POLL_STEP_NAME`, `WAIT_STEP_NAME` | the name of a step in the log of repeated failures |
| `SchemaFacts.SAMPLE` | `SAMPLE_TIMESTAMP` | of what |

### The public parameters that change

| Today | New | Where |
|---|---|---|
| `tx` | `transaction` | 75 parameters of the seven store interfaces |
| `from`, `to` (one status each) | `fromStatus`, `toStatus` | `targetsFrom`, `sourcesOf` and `isAllowed` of the two status transition objects |
| `from` (several statuses), `to` | `fromStatuses`, `toStatus` | `TaskStore.move`, `CycleStore.updateCycleStatus` |
| `to` in a function type | `toStatus` | `TaskSql.move` |
| `from` (a version) | `fromVersion` | `TaskType.Builder.upgrade` |
| `after` (a length of time), `table` | `retentionPeriod`, `archiveTable` | `Retention.delete`, `Retention.archive` |
| `after` (a point in time) | `referenceTime` | `Schedule.next` |
| `until` | `blockedUntil` | `Resources.block`, `ResourcesJava.block`, `ResourceBlockStore.block`, `TaskListener.onResourceBlocked` |
| `at` | `startedAt` | `NewCycle.started` |
| `before` | `startedBefore` | `ResourceRateStore.deleteStartsBefore` |
| `nextRunAt` | `nextAttemptTime` | `TaskListener.onRetryScheduled` |
| `duration` | `runDuration` | `TaskListener.onSucceeded` |
| `atMost` | `timeout` | `WakeUp.await` |
| `every` (an interval of a poll) | `interval` | `PendenzMetrics.watchBacklog` |
| `stuckAfter` | `stuckTolerance` | `PostgresOperatorDdl.views` |
| `except` | `excludedIds` | `TaskStore.dueIds`, `expiredLocks` |
| `query` (SQL text) | `querySql` | `CycleStore.insertTasksFromQuery`, and the function type of `CycleSql.insertTasksFromQuery` |
| `fixed` | `taskTemplate` | `CycleStore.insertTasksFromQuery`: the values every inserted task gets |
| `last` | `lastTask` | `TaskQuery.after` |
| `count` | `taskCount` | `TaskListener.onRetentionApplied` |
| `resourceOf` | `resolveResource` | `TaskResource.fromPayload`: a function, named by the verb of ADR 0070 |
| `tasks` (a function) | `createTaskDefinition` | `Pendenz.Builder.cycleSource` |
| `options` (a `Consumer` of a builder) | `configure` | two functions of `TaskContext` for Java |
| `ids` | `idType` | two functions of `PendenzMcp` |
| `table` (the task table) | `taskTable` | 15 parameters, beside `cycleTable`, `limitTable` and `blockTable` |
| `type` (a class) | `payloadClass`, `payloadType` | the two `JacksonCodec.of` |
| `block` (with a builder as receiver) | `configure` | eight operations of `Pendenz`, `TaskContext` and `Cycles`; `Pendenz.create` has the word today |
| `e` | `exception` | three functions that are not public |

**A parameter that carries a renamed property or type follows it.**
The named arguments of `TaskType.json(...)`, `TaskType.columns(...)`
and the constructor of `TaskType`: `hold` becomes
`holdOnEnqueueRule`, `onDuplicateKey` `duplicateKeyAction`,
`upgrades` `payloadMigrators`, `refusedWriteRetry`
`refusedWriteRetryPeriod`, and `write` and `read` of
`TaskType.columns` `toColumnValues` and `toPayload`. By type:

| Today | New | Where |
|---|---|---|
| `claims: Claims` | `claimContext` | `ClaimStrategy.claim` |
| `terms: ClaimTerms` | `request` | three functions of `TaskStore`, as `ClaimStrategy.claim` names its `ClaimRequest` |
| `proceed: Proceed` | `chain` | `BlockingTaskInterceptor` |
| `step: PayloadUpgrade` | `migrator` | `TaskType.Builder.upgrade` |
| `result: TaskResult` | `resultConfig` | six functions of `Pendenz.Builder`, `PendenzJava.Builder` and `TaskRegistration`; `result` is what a handler returns |
| `values: PayloadValues` | `row` | `PayloadMapping.read` |
| `columns: TaskColumns`, `CycleColumns` | `columnMapping` | `TaskTable.invoke`, `CycleTable.invoke` |
| `action: Action` | `operation` | three functions that are not public |
| `operation: String` | `operationName` | `CycleBeingStarted.requireNot` |

The parameter of a setter that says the old word of a renamed type
takes the name of its attribute: `defaults` becomes
`callerContextProvider`, `description` `lastErrorFormatter`,
`errorText` `errorTextFilter`, `reasonText` `reasonTextFilter`.
Every property in the tables of both ADRs that is a parameter of a
constructor changes the named argument with it.

Not public, named here so that the two ADRs agree:
`LockExpiry.Decision.nextRunAt`, in the type ADR 0070 names
`NextAttempt`, becomes `attemptTime`, and the two properties
`block: DecidedBlock?` become `resourceBlock`.

The other parameters of public functions, 162 names in all, are read
against the rules while the decision is implemented, and the list of
old and new names is added to this ADR under "Noted during
implementation".

### Names inside text

As in ADR 0070, a name in a string does not follow a rename. These
follow by hand:

- `toString()` of `Retention` (`after=`, `table=`), `FinishedCycle`
  (`failed=`), `CycleEvent` (`tasks=`), `ScheduleState` (`next=`),
  `Backlog` (`counts=`, `oldestDue=`) and `ExecutionTimeoutSetting`
  (`byCalendar=`).
- Four messages that name `refusedWriteRetry`: one in `TaskType`,
  two in `WorkerOptions`, one in `TaskRegistry`.
- The KDoc tags `@property` and `@param` and the links in brackets.

### How the rules are kept

- **CLAUDE.md** gets the rules in short under "Code", beside those
  of ADR 0070.
- **`NameRulesTest`** of ADR 0070 gets two checks. They read the
  properties declared outside a function body and the parameters of
  named functions and of constructors, and nothing else: no local
  variable, no parameter of a lambda or of a function type, no
  destructuring, no type parameter.
  - None is named by one of the twelve words of the rule above
    alone.
  - None has one or two letters, apart from `id`.
- **The reviews** keep the rest: the names of local variables and of
  the parameters of lambdas, the forms by the kind of value, and the
  words with a fixed meaning. The skills `adr-draft`,
  `adr-implement`, `implementation-review` and `name-review` ask the
  questions of this decision with those of ADR 0070: of what, which
  kind of value, which word of the table.

### What stays as it is

- Behaviour, as in ADR 0070. The texts of messages and of
  `toString()` change where they contain a name.
- Every name that carries a column, and with it the default names of
  the columns, the generated views and functions and the SQL
  recipes. Among the public properties these are, against the forms
  above: `paused` (four times) and `enabled`; `runAt` (seven times),
  `startsAt` (four) and `anchor` (two); `every` (two) and `per`;
  `TaskRecord.attempts`.
- The property names of `PendenzProperties`: they are the keys of
  the configuration (`schemaCheck` is `pendenz.schema-check`). The
  key `pendenz.worker.refused-write-retry` keeps its name, though
  the option it sets becomes `refusedWriteRetryPeriod`; the names of
  keys are left to a decision about the names outside the code.
- The attributes of the options types that ADR 0063 named (`lane`,
  `priority`, `idempotencyKey`, `correlationId`, `runAt`,
  `resource`).
- The name of the parameter of a setter of a builder, apart from
  the four that say the old word of a renamed type. 27 of the public
  ones are named `value`, 38 `column`, the others after their
  attribute; a caller does not write it.
- The 60 properties of the types that hold statements which have no
  store function of their name or whose store function keeps its
  name (`claimFromLane`, `findIdByKey`, `insertCycle`).
- `now`, `id`, `type`, `actor`, `reason`: short, and each with one
  meaning in the table.
- Packages. ADR 0062 named them.

### Tests

- `NameRulesTest`:
  - the sources as they are: no finding;
  - a sample with a property `from`: one finding; `fromStatus`: none;
  - a sample with a parameter `tx` of a function: one finding; `id`:
    none;
  - a sample with a parameter `tx` of a lambda, a lambda with `it`,
    a `catch (e: ...)`, a destructuring `val (from, to)` and a type
    parameter `P`: none;
  - a sample with a parameter `tx` inside the function type of a
    parameter: none;
  - a sample with a parameter `to` of a constructor without `val`:
    one finding.
- `apiCheck` differs from the dump after ADR 0070 in the getters of
  the two tables of properties, in the setters
  `refusedWriteRetryPeriod` of two builders, in the 16 public
  constants, in the four fields of the sets of statuses, and in
  nothing else; parameter names are not in the
  dump.
- A test in Java under `core-java` reads `isUsable()` and
  `getNextRunTime()` of `ScheduleState` and of
  `RetryLaterException`, as proof of the getter names; a test of a
  store written in Java reads `isReplacement()`. The tests in Java
  that read `getNext()`, `getTasks()`, `getFailed()` and
  `getUsable()` today follow.
- The tests of every module pass with no change but the names, the
  line breaks the longer names need. Four assertions look for
  `refusedWriteRetry` in a message (`WorkerOptionsTest` twice,
  `TaskTypeTest`, `PendenzAutoConfigurationTest`); they would still
  pass and are tightened to the new name.

## Rejected alternatives

- **Leave parameters and properties to the review of each change.**
  No rules to keep. Not taken: the forms above came about under
  reviews, and a reviewer has no list to hold a name against.
- **Rename the columns with the rest**, so that one rule holds for
  every name. Not taken here: the default name of a column is in the
  tables of applications and in their SQL; that needs its own
  decision with a way to keep an existing table.
- **`was` and `should` for a public yes or no** (`wasReplaced`,
  `shouldReplaceWaiting`). They say the tense. Not taken: the getter
  is `getWasReplaced()` from Java, and an annotation
  `@get:JvmName` on each cannot be put on a property of an interface
  and gives a getter that is no bean property.
- **Keep `tx`.** It is short and stands in 75 signatures. Not taken:
  it is the one abbreviation among the names of public parameters,
  and the rule against abbreviations would begin with an exception.
- **Marks for the type of a value** (`runAtInstant`,
  `pollDuration`). Not taken: the type says that already; the ending
  says what the point or the length is for.
- **A check of `NameRulesTest` over local variables and the
  parameters of lambdas.** Not taken: a pattern over lines does not
  tell a parameter of a lambda from other text reliably, and the
  check would need its own list of exceptions (`it`, `e`, `i`, `_`).

## Consequences

- **An application in Kotlin** that passes one of the renamed
  parameters by name changes the name; among them are the named
  arguments of `TaskType.json` and `TaskType.columns` and of the
  constructors of `OperatorMove`, `CycleEvent`, `FinishedCycle`,
  `RetryLaterException`, `Retention.Delete`. **An application in
  Java** changes the getters of the tables: `getAt()` becomes
  `getNextRunTime()`, `getUsable()` becomes `isUsable()`.
- **A custom store** renames the parameters it overrides, `tx` in
  every function, or keeps them and gets a warning of the compiler
  for each; where the
  application treats warnings as errors that is a build failure.
  Derived from the rules of the language, not compiled. The same
  holds for a **listener** that overrides `onRetryScheduled`,
  `onResourceBlocked` or `onSucceeded`, a custom **wake-up
  strategy** and a custom **schedule**.
- **A custom store that overrides `runsQueries`** fails to compile
  in Kotlin until it is renamed. In Java without `@Override` it
  compiles, its `getRunsQueries()` is no longer called, and the
  queue takes the default `true`: a handler that starts a cycle from
  a query then fails in the store, not at its call. Derived, not
  tried; the changelog says so.
- **A custom dialect** renames the 18 named arguments of the
  statement types and the 13 alias constants.
- **A renamed public constant** breaks the source that names it.
  Compiled Java code keeps working for a `const`, whose value is
  copied into the caller, and fails to link for the two `@JvmField`
  values (`DEFAULT_REFUSED_WRITE_RETRY`, `DEFAULT_STUCK_AFTER`).
  Derived, not tried.
- **JSON that an application writes from these objects** by
  reflection changes its keys: `next` becomes `nextRunTime`, `from`
  becomes `fromStatus`; `usable` stays `usable`. The library writes
  none of them itself.
- **One pass, one break.** The decision is implemented together with
  ADR 0070, so that a file is changed once and the changelog has one
  table of old and new names.
- **Lines get longer.** `transaction` for `tx` moves 34 lines of the
  main sources and 18 of the tests past 120 characters (counted by a
  script); they are wrapped.
- **Documents**: `README.md`, the guide, `docs/concepts.md`,
  `docs/spring.md`, the Java page, the recipes where they name a
  property, the examples and the changelog follow.
- Nothing gets slower or larger.

## Decisions taken with the acceptance (2026-12-19)

The maintainer took the proposal of each; the alternatives named
were not taken.

1. The rules hold for every visibility and for local variables, with
   `it`, `e`, `i` and `_` (taken). Alternative: public names
   only.
2. A name that carries the value of a column is not changed, and the
   exception goes by the value, not by the word (taken).
   Alternatives: by the word, so that `watchBacklog(every)` stays;
   or the columns follow the rules, and their default names with
   them.
3. A public yes or no begins with `is` (taken). Alternatives:
   `was` and `should` too, with the getters `getWasReplaced()` in
   Java; the adjective alone stays allowed (`usable`, `paused`).
4. A point in time and a length of time end in one of the listed
   words, and a point in time named by a noun ends in `Time`, not in
   `At`: `nextRunTime`, `nextAttemptTime` (taken). Alternatives: `At`
   for every point in time (`retryAt`, `nextRunAt`); no fixed
   endings.
5. `tx` becomes `transaction` (taken). Alternative: `tx` stays as
   the one abbreviation.
6. `from` and `to` of an event become `fromStatus` and `toStatus`
   (taken). Alternative: `previousStatus` and `status`.
7. The properties of the types that hold statements keep the name of
   what their statement does, and 18 follow their store function
   (taken). Alternative: each ends in `Sql`.
8. `NameRulesTest` checks the two exact forms on declared properties
   and on the parameters of functions (taken). Alternative: the
   reviews alone.
9. The tables are not complete. The implementation begins with the
   full list of public names against the rules, which the maintainer
   accepts before anything public is renamed; the names that are not
   public are chosen during the implementation and listed afterwards
   (taken). Alternative: further reviews of this draft until one
   finds no name.
10. A constant says its kind by `_ALIAS`, `_PATTERN`, `_STATUSES`,
    `_COUNT` or `_PREFIX`, and 13 public constants of the types that
    hold SQL text get `_ALIAS`; the 23 constants of `PendenzMetrics`
    stay (taken). Alternatives: the public constants stay, and
    the rule holds for new ones; the 23 get `_METRIC` and `_TAG`.
11. A function with a builder as its receiver is named `configure`,
    and `block` is a function the callee runs before it returns
    (taken). Alternative: both are `block`, as ADR 0063 says "a
    block", and `Pendenz.create(configure)` changes instead.
12. The key `pendenz.worker.refused-write-retry` keeps its name
    while the option becomes `refusedWriteRetryPeriod` (taken).
    Alternative: the key follows, which changes the configuration of
    applications.
13. A schedule has a fire time, a retry an attempt time, a task a
    run time: `calculateNextFireTime` on `Schedule`,
    `nextAttemptTime` in `onRetryScheduled`, `nextRunTime` on
    `ScheduleState` and on `RetryLaterException` (taken).
    Alternatives: one word, `nextRunTime`, for all; `runAt` on the
    exception, the word `onDeferred` has for the same value.
14. The store, the table or the service for a thing is named by the
    plural of the thing: `TaskStore.cycles`, `Pendenz.cycles`
    (taken). Alternative: the name of the type, `cycleStore`,
    which renames six properties of the store interface.
15. The parameter of a setter stays as it is, apart from the four
    that say the old word of a renamed type (taken). Alternative:
    every setter takes `value`, or every setter the name of its
    attribute.

## Noted during implementation

### The list of public names (2026-12-19)

The first step read every public property outside the types that hold
statements and the column mappings (566) and the names of the 903
parameters of public functions (162 names) against the rules. The
maintainer accepted the tables of this ADR and of ADR 0070 with these
additions:

| Today | New | Where |
|---|---|---|
| `QueueTables.task` | `tasks` | the seven other tables of the schema are named in the plural |
| `values: Map<String, Any?>` | `columnValues` | `PayloadUpgrade.upgrade`, `TaskType.decode` |
| `cycle: CycleEvent` | `event` | `TaskListener.onCycleStarted`, `onCycleMoved` |
| `end: PredecessorEnd` | `startsAfterEnd` | `Pendenz.Builder.cycleAfter` and its mirror; the value is written to the column `starts_after_end` of the planned successor, and `PlanOptions` has the word |
| `beans: ListableBeanFactory` | `beanFactory` | two `@Bean` functions of the starter |
| `time: LocalTime` | `timeOfDay` | `Schedule.daily`; `Time` names a point in time |
| `taskType: String` | `type` | `EnqueueGate.allows` |
| `UnsupportedPayloadVersionException.taskType` | `type` | the fixed word for the name of a task type |
| `TaskRegistration.typeName` | `type` | as above |

Kept on purpose: `Retention.ByStatus.succeeded`, `failed` and
`cancelled`, read in the call `Retention.byStatus(succeeded = ...)`;
`TaskType.preview`, the word of the column and of the setter; the
parameter `error` of the callbacks beside `FailedAttempt.cause`.

Not read in this step: the parameters of public constructors that are
no properties. They are read with the package they are in.


### The implementation

Implemented together with ADR 0070, in the commits that section
"Noted during implementation" there lists.

- **`ScheduleRegistration.typeName` of the starter is `type`**, a
  public name outside the tables, for the reason `TaskRegistration`
  has.
- **`tx` became `transaction` in one commit**, with the package
  `store`: the store interfaces, their implementations, their callers,
  the lambdas that receive a transaction and the tests, so that no
  build had both names.
- **`NameRulesTest` found what the reading by hand left**, all of it
  not public: the constructors of the builders took the object they
  copy as `from` and take `options`, `query` or `columnMapping`; and
  `from`, `to`, `at`, `until`, `after`, `what` and `why` gave way to
  `fromStatuses`, `toStatus`, `nextRunTime`, `startedAt`,
  `setAsideUntil`, `retentionPeriod`, `subject`, `reason`,
  `valueName`, `kindName` and `effectiveSchedule`. It now finds a
  property or a parameter named by a preposition or a question word
  of this ADR alone, and one with fewer than three letters apart from
  `id`. It does not read local values, the parameters of a lambda or
  a `catch`, or a destructuring; `e` for an exception was replaced by
  hand in every `catch`.
- **Constants chosen during the implementation**, by the suffixes and
  prefixes of this ADR: `NAME_PATTERN`, `KEY_SAMPLE_COUNT`,
  `OPEN_STATUSES`, `FINISHABLE_STATUSES`, `GROUP_ORDER`,
  `START_STEP_NAME`, `PLANNING_STEP_NAME`, `SWEEP_STEP_NAME`,
  `POLL_STEP_NAME`, `WAIT_STEP_NAME`, `MAX_CAUSE_DEPTH`,
  `MAX_RECORDED_PER_POLL`, `MAX_PROMOTED_PER_PASS`,
  `MAX_PASSES_IN_A_ROW`, `QUERY_CANCELLED_SQL_STATE`,
  `HEARTBEAT_DISPATCHER`, `HEARTBEAT_THREAD_COUNT`,
  `LIKE_SPECIAL_CHARACTERS`, `HASH_LENGTH`, `MAX_IDENTIFIER_BYTES`,
  `COLUMNS_SQL` with one `..._COLUMN_INDEX` per column,
  `LANE_PREFIX`, `CREATOR_PREFIX`, `PROPERTY_PREFIX`,
  `TOOL_NAME_PATTERN`, `DEFAULT_LIST_LIMIT`, `MAX_LIST_LIMIT`,
  `MAX_COLUMN_LENGTH`.
- **Fields that hold something that does** have the name of its type:
  `failureLogLimiter`, `operationRunner`, `decisionMapper`,
  `expiredLockRecorder`, `promoter`, `timeoutReader`, `clockReader`,
  `limitTracker`, `rateTracker`, `cancelledTaskLockExtender`,
  `backlogGaugeRegistrar`, `scheduleGaugeRegistrar`,
  `scheduleBeanRegistrar`, `dataSourceConnectionProvider`,
  `transactionalDataSource`.
- **Texts that print a property** follow it: the `toString` of
  `Backlog`, `Retention` and `ExecutionTimeoutSetting` prints
  `countByStatus`, `oldestDueAt`, `retentionPeriod`, `archiveTable`
  and `isCalendarBased`.
- **The parameters of public constructors that are no properties**,
  left open by the first step, were read with their package and by
  the test; the builder constructors above were the only findings.

## Noted in the review of the implementation (2026-12-19)

The review read the diff of both ADRs against `main`. It compared the
SQL texts that were rewritten while their variables were renamed (the
arguments of the operator functions, the column lists of the insert,
the claim and the cycles) with the ones before, character by
character, and found them equal; the JSON keys of the MCP tools, the
Spring configuration keys, the metric names and tags and the bean
names of the starter unchanged; the same public classes with the same
number of public members each; and every commit building on its own.
Fixed:

- `OperatorMove.toString` printed `action=`; it prints `operation=`.
- KDoc, comments and three messages still named the caller defaults,
  the error description, `startOfPlannedCycle` and upgrades; they name
  the caller context provider, the last error formatter,
  `runPlannedCycleStart` and migrators.
- The assertion of `PendenzAutoConfigurationTest` on the refused-write
  period looked for `refusedWriteRetry`, which the new text contains
  as well; it looks for `refusedWriteRetryPeriod`.
- A test in Java reads `RetryLaterException.getNextRunTime()`, in a
  `BlockingTaskInterceptor` that caps the run time a handler asks
  for.

Left as it is: the test of a store written in Java that reads
`InsertedTask.isReplacement()`. The section "Tests" assumed such a
store; a `TaskStore` has `suspend` functions and is not written in
Java, and `NewTask` has no overloads for Java. The API file shows the
getter as `isReplacement()`.

Note of 2026-12-22: [ADR 0073](0073-the-default-names-of-the-schema.md) changes decision
2 for four columns: `startsAfter`, `startsAfterEnd`, `every` and `per`
become `predecessorId`, `awaitedPredecessorEnd`, `interval` and
`period`, in the schema and in the code. Three constants of
`PendenzMetrics` follow their new values
([ADR 0072](0072-the-names-of-configuration-keys-metrics-and-tools.md)).

Note of 2026-12-29: [ADR 0088](0088-the-names-of-fields-and-local-values.md) replaces the line for `type` in
the table of words with a fixed meaning: outside six types about one task
the word is `taskType`, also in `EnqueueGate`,
`UnsupportedPayloadVersionException` and `TaskRegistration`. It adds that a
field has a word in front of its role, that a participle names no value
alone, and that the test reads local values.
