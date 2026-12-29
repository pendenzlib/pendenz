# The names of types and functions

- Status: accepted
- Date: 2026-12-19

## Context

ADR 0062 decided the packages of the core and ADR 0063 the names and
the order of the parameters of the operations of a queue. ADR 0062
left out the rest: "Names of types, members and parameters are the
subject of another decision." No document of the repository says how
a type or a function is named. detekt checks the spelling of a name
(`FunctionNaming`, camel case), not its form.

The names in the main sources follow two forms side by side.

- **By role.** `RetryPolicy`, `ClaimStrategy`, `ConnectionProvider`,
  `TaskListener`, `CyclePlanner`, `CycleStarter`, `OutcomeWriter`,
  `InMemoryCycleRecurrenceStore`: a subject and a word that says what
  kind of thing the type is.
- **By a word of the documentation alone.** `Hold`, `WakeUp`, `Chain`,
  `Produced`, `Polled`, `Recorded`, `Maintenance`, `Promotion`,
  `Occurrences`, `Seeds`, `Reporting`. The word is the one the KDoc
  and the guide use in their sentences ("what a handler produced");
  the name leaves out what kind of thing the type is.

Types of the same kind therefore differ in form. Four interfaces that
an application implements to change how the queue behaves are set
on two builders, `RetryPolicy` and `Hold` on that of a task type,
`ClaimStrategy` and `WakeUp` on that of the worker options. The
names `Hold` and `WakeUp` do not say that the first is a rule that
decides whether a task is held, not a held task, and that the second
is the way a worker waits.

Some names say something else than the type does:

- `CycleBeingStarted` is not a cycle. It is a guard, kept per thread,
  that refuses a call which would wait for the start of a planned
  cycle that the same thread is running (ADR 0057).
- `RepeatedFailures` holds no failures. It decides which failures of
  a repeated step are logged (ADR 0065).
- `ScheduledTask` is not a task with the status `SCHEDULED`. It is a
  schedule as the builder registered it (ADR 0033).
- `PostgresMoves` holds the SET clauses that the operator moves write
  (ADR 0031). "Move" is a word of this project for a change of status
  by an operator.

Functions show the same. `CycleBeingStarted.during(store, id, ask)`,
`isAsked(store, id)` and `requireNot(store, id, operation)` are
sentences only together with the name of their class.
`CyclePass.isolated(what) { ... }` runs a step and logs its failure
instead of throwing it. `PostgresMoves.to(status)` returns SQL text.
`PostgresDdl` has `createTable` and `createCycleTable` beside
`indexes` and `cycleProgressView`; all four return DDL text.
`ConnectionProvider` runs a block with `inTransaction`, `TaskStore`
with `transaction`.

### Read from the code before the decision

On 2026-12-19, at commit `6294f9c`, by a script over the main sources
of the eight published modules (`core`, `core-java`,
`serialization-jackson`, `postgres-notify`, `mcp`, `micrometer`,
`spring`, `spring-boot`). The script matches declarations line by
line; it does not parse Kotlin. Nothing here is measured at runtime.

- 331 declarations of a class, interface or object: 263 at the top
  level of a file (154 public, 103 internal, 6 private) and 68 nested.
- 36 of the 263 top-level names are one word. Read one by one, 5 of
  them are the word the documentation uses for exactly that thing
  (`Pendenz`, `Backlog`, `Retention`, `Schedule`, `Worker`); the
  other 31 are in the table of the decision.
- 1024 declarations of a function that is not an override: 551
  public, 227 in internal types or internal themselves, 246 private.
- 497 of them begin with a word that is not in a list of 118 verbs
  written for this count: 252 public and 245 not public. The list is
  a filter, not a judgement, and is not recorded here; the five
  numbers of this item depend on it. Of the 252 public ones, 119 are
  setters of a builder named after their attribute (`lane`,
  `priority`), 46
  are functions of a companion object (`of`, `builder`, `every`,
  `json`), and 87 are others, most of them functions that return what
  their name says (`backlog`, `schedules`, `limits`, `dueCycles`).
  The 245 that are not public were not read one by one.
- 6 functions outside a companion object are named by one of the
  prepositions `during`, `to`, `from`, `after`, `until`, `since`
  alone, and 7 by `of`, in 5 types (`ErrorText`, `ReasonText`,
  `JsonSchema` with three overloads, `CycleLane`, `ExpectedTables`).
- 49 of the 263 top-level names end in a plural. 4 of them are
  `...Options`, 1 `...Properties`, 1 `...Metrics`.
- 22 loggers are named after 21 classes; 11 of these classes are in
  the table of the decision.
- 53 files have the name of a type in the table of the decision.
  Three files with several types have the name of none of them:
  `HandlerDecisions.kt`, `InMemoryRows.kt`, `QueueCycle.kt`.
- Names inside text were searched for by pattern: one class name in
  an annotation, one in `spring.factories`, and the messages listed
  under "Names inside text".
- Every one of the 263 top-level names was put through the table of
  the decision by a script and its last word counted: after the
  changes each ends in a word of one of the two lists below or, six
  objects, in `Utils`, apart from the five names the decision
  excepts.

## Decision

A name says what the type is or what the function does to a reader
who sees the name alone, without the package, the KDoc or the class
around it. The last word of a type name says whether the type does
something or holds something, and comes from a closed list; the words
before it say of what and whose. A function begins with a verb that
says what kind of call it is. The names that do not fit are changed,
the old names are removed, and a test and the reviews keep new names
to the rules.

### The rules hold for every visibility

Public, internal and private names follow the same rules. A public
name is read by an application, an internal one by whoever changes
the library; both read it without its author.

### Types: the last word

A type name is a noun phrase in the singular. Its last word is the
kind of the type, and the kind is one of two.

**A type that does something** ends in a word for what it does:

| Last word | The type |
|---|---|
| `Policy`, `Strategy`, `Rule` | decides; it is set, registered or written as a row |
| `Provider`, `Source`, `Factory`, `Generator` | supplies or builds something when asked |
| `Handler`, `Listener`, `Interceptor`, `Validator`, `Gate`, `Filter`, `Job` | is called by the queue at a point of a run |
| `Codec`, `Mapper`, `Formatter`, `Migrator`, `Quoter`, `Binder` | turns one form into another |
| `Store`, `Dialect`, `Registry`, `Buffer` | holds rows or entries and answers for them |
| `Planner`, `Starter`, `Writer`, `Reader`, `Runner`, `Recorder`, `Promoter`, `Seeder`, `Inserter`, `Extender`, `Registrar` | performs the one step it is named after |
| `Pass`, `Check`, `Detector`, `Guard`, `Limiter`, `Tracker`, `Monitor` | runs over rows, verifies, recognises, refuses, limits, keeps count or observes |
| `Service`, `Chain`, `Handle`, `Lifecycle`, `Worker` | is called through |
| `Configuration`, `Customizer`, `Analyzer`, `Metrics`, `Indicator` | what the framework of an adapter module calls such a type |

**A type that holds something** ends in the thing it holds or in a
word for what the value is for:

| Last word | The type |
|---|---|
| `Task`, `Cycle`, `Lock`, `Run`, `Attempt`, `Occurrence`, `Recurrence`, `Schedule`, `Backlog`, `Retention`, `Transaction` | is that thing of the domain, with its state in front where it has one: `ClaimedTask`, `DueCycle`, `ExpiredLock`, `EndedRun` |
| `Resource`, `Block`, `Limit`, `Rate`, `Move`, `Plan`, `Group`, `End`, `Operation`, `Action`, `Type`, `Status`, `State`, `Exclusion`, `Width` | is one value of the domain |
| `Options`, `Request`, `Query`, `Cursor`, `Setting`, `Input`, `Registration`, `Definition`, `Assignment`, `Config`, `Properties` | what a call, a row or a declaration asks for |
| `Record`, `Event`, `Result`, `Outcome`, `Verdict`, `Finding`, `Reply`, `Error`, `Exception` | what a call or a run reports |
| `Table`, `Column`, `Row`, `Mapping`, `Schema`, `Sql` | names or text of the database |
| `Context`, `Pair`, `Bean` | what is handed to a callback, or two or one of something kept together |

**A type that only groups functions and constants about a thing**,
an `object` without state that is neither of the two, ends in
`Utils`, as `StringUtils` does in Spring: `TaskStatusTransitionUtils`.
Where such an object does one job, it takes the word for that job
from the first list instead: `SqlIdentifierQuoter`,
`ProvenanceJsonCodec`, `ReservedCreatorCheck`.

The words of the third line of the second list are told apart so:

| Last word | What it holds |
|---|---|
| `Options` | the optional arguments of a call or of a component, built by a builder |
| `Request` | what one call of a store or of a strategy takes |
| `Query` | which rows to read |
| `Cursor` | where the next page begins |
| `Setting` | a row an operator can change while the queue runs |
| `Input` | the values handed to a check |
| `Registration` | what was registered on a builder, with the instance |
| `Definition` | what a declaration says is to be created |
| `Assignment` | which thing is given to which |
| `Config` | the parts set together for one feature of a task type |
| `Properties` | the bound configuration of the starter |

`Configuration` in the first list is only the class Spring reads
beans from (`@Configuration`); `Config` is never used for it.

A type on the first list that has one function is called through
it; a type that carries a word of the first list in front of a word
of the second holds something: a `CycleSuccessorRule` in the table
below is the row of a rule, and `RetentionRule` is a rule that
`MaintenancePass` applies.

A new last word is added to this ADR with a note. `Schedule` stands
in the second list and has a function: a schedule is the rule it
states, and `CronSchedule` and `IntervalSchedule` follow it. A
`Mapping` says which thing corresponds to which; `PayloadMapping`
also converts by it. A `Context` may offer calls.

Five names are excepted as the entry points of the library and its
facade: `Pendenz`, `PendenzMcp`, `PendenzJava`, `CyclesJava`,
`ResourcesJava`. The last three are left to a decision about the
facade, see "What stays as it is".

### Types: the words in front

- **They answer "of what" and "whose".** A `ProducedResult` does not
  say whose result, a `HoldRule` not what is held and when, a
  `SettingSeeder` not which settings. `ValidatedTaskResult`,
  `HoldOnEnqueueRule` and `RuntimeSettingSeeder` do. The result a
  handler returns for a task is "the result of a task" wherever it
  is named: `TaskResultConfig`, `TaskResultValidator`,
  `TaskResultVerdict`. `Result` as a last word alone is the general
  word for what a call returns: `CycleStartResult`.
- **Every word carries something the reader needs.** A word that only
  says how the value came about is left out: `HandlerDecisionResult`,
  not `MappedHandlerDecision`.
- **The words are known.** `Definition`, not `Spec`; `Limiter`, not
  `Throttle`; `Tracker`, not `Tally`; `Monitor`, not `Watch`. A last
  word for a step (`Promoter`, `Inserter`, `Seeder`, `Extender`) is
  the verb of the step with `-er`. A word of this project that
  stands in front is used only with the meaning the list below gives
  it.
- **Singular.** A type that holds several of a thing is named after
  what the several are together: `QueueSchema` for the tables of a
  queue, `PayloadRow` for the column values of one payload,
  `TaskColumnMapping` for the column names of the task table. The
  plural stays in four last words that other libraries of the JVM
  use in the plural: `Options`, `Properties` and `Metrics` in the
  lists, and `Utils` for an object
  (Spring Boot names the bound configuration `DataSourceProperties`,
  Micrometer its binders `JvmMemoryMetrics`).
- **An implementation carries the whole name of what it implements**,
  with what tells it apart in front: `JdbcCycleStore`,
  `InMemoryCycleRecurrenceStore`, `ExponentialBackoffRetryPolicy`,
  `FifoClaimStrategy`, `JsonPayloadMapping`, `PostgresSqlDialect`,
  `JacksonPayloadCodec`, `PostgresNotifyWorkerWakeUpStrategy`. The
  length of such a name is not a fault. The implementation of this
  decision reads the header of every type against this rule; the
  table below holds those a pattern over the headers found. Excepted
  are the three exceptions a handler throws as a decision
  (`RetryLaterException`, `ResourceUnavailableException`,
  `HandOverException`, which extend `HandlerDecisionException`) and
  `PendenzMetrics`, which is a `TaskListener` and is named after
  what it is used for.
- **A nested type is read with its outer type**: `Retention.Keep`,
  `TaskType.Builder`, `TaskRunOutcome.Succeeded`. The rules hold for
  the two names together.

  Note of 2026-12-27: [ADR 0082](0082-the-names-the-checks-do-not-reach.md)
  replaces this rule. A nested type follows the rules of a top-level
  type, apart from `Builder`, a variant of its outer type and two enums.
- **A file with one top-level type has its name.** A file with
  several has the name of the type the others serve. A type and its
  file are renamed in one commit; detekt's rule
  `MatchingDeclarationName` checks the first half. The new names of
  the three files that have the name of none of their types are
  chosen during the implementation.

  Note of 2026-12-27: [ADR 0082](0082-the-names-the-checks-do-not-reach.md)
  adds that every file holds a type, and that a function without one
  stands in an object ending in `Utils`.

### Words of the project in a name

`docs/concepts.md` gets a section that lists them; these appear in
names.

| Word | Meaning |
|---|---|
| task, queue, resource, schedule, lock, worker, handler, payload | as `docs/concepts.md` defines them today |
| attempt | one run of a handler that counts against the retry policy |
| block | a resource closed until a point in time (ADR 0035); in the name of a type or a function never a block of code. A parameter that is a function to run may be named `block`, as Kotlin does |
| claim | a worker taking due tasks under a lock |
| creator | the value of `created_by` |
| cycle | a group of tasks started together; a circular reference is a "circular dependency" |
| decision | what a handler reports by throwing: later, unavailable, hand over (ADR 0035) |
| follow-up | a task a handler enqueues with its outcome (ADR 0019) |
| hold | a task kept in `ON_HOLD` until it is resumed (ADR 0054); not a lock that is kept |
| lane | the group of tasks a fair claim takes turns between |
| move | a change of status by an operator, through the API or SQL (ADR 0031) |
| occurrence | a task a schedule created (ADR 0033) |
| operator | any caller that acts on a task or a cycle from outside a handler, through the API or SQL: a process of the application, a script, a user interface, an agent |
| outcome | how a run ended, as it is written to the row |
| pass | one run of a component over the rows it is due to look at |
| poll | one round of a worker: promote, record expired locks, claim |
| promotion | the change from `SCHEDULED` to `PENDING` when the run time has come |
| recurrence | the rule by which cycles of a type come again (ADR 0059) |
| result | what a handler returns for a task and the `result` column stores (ADR 0020) |
| run | one call of a handler for a claimed task, whether it counts as an attempt or not |
| runtime setting | a row an operator can change while the queue runs: a limit, a rate, a recurrence, an execution timeout |
| successor | a cycle planned behind another by a rule (ADR 0067) |

### Functions

**A function begins with a verb.** The verb says what kind of call it
is, and the words behind it name what it acts on or returns, unless
that is its receiver.

| Verb | The call |
|---|---|
| `get` | returns what the object already holds or a part of it; no statement |
| `read` | asks the database and returns rows or a value, also one put together from several statements or counts: `readProgress` |
| `find` | asks for one thing; null when it is absent |
| `count` | asks the database how many |
| `measure` | asks the database and compares with a value of its own: `measureClockDifference()` |
| `calculate` | computes from its arguments and touches nothing |
| `resolve` | derives a value from its arguments or from the context of the call |
| `evaluate`, `filter`, `format`, `migrate`, `generate` | the function of a `Rule`, `Filter`, `Formatter`, `Migrator`, `Generator` that has one |
| `create` | builds a new object, or returns SQL or DDL text |
| `insert`, `update`, `delete`, `lock`, `claim`, `extend` | one writing statement of a store; `lock` takes row locks, also where it returns the rows it locked |
| `set`, `remove` | a runtime setting |
| `seed` | writes a row only where the table has none |
| `enable` | turns on an optional table on the builder |
| `register` | adds a handler with its task type before the queue is built: `Pendenz.Builder.register` |
| `require` | throws `IllegalArgumentException` or `IllegalStateException` when a condition does not hold |
| `run` | executes a handler, a pass or a block: `runInTransaction { }` returns when it has ended, `runAfterCommit { }` hands the block over to run at the commit |
| `start`, `stop` | begin and end something that goes on running |
| `is`, `has`, `can`, `may`, or a verb in the third person | answers yes or no: `isDue`, `mayRun`, `keepsLock`, `allows` |

A verb that is not in the table is allowed where it says what the
function does (`enqueue`, `cancel`, `promote`, `search`); the verbs
in the table are not used with another meaning.

Five forms take no verb:

- a function of a builder that sets, adds or switches has the name
  of its attribute: `lane(...)`, `retryPolicy(...)`, `listener(...)`,
  `schedule(...)`, `inMemory()`;
- a function of a companion object that creates the type reads with
  the type: `Schedule.every`, `HoldOnEnqueueRule.always`,
  `CycleTaskDefinition.of`;
- a conversion begins with `to` or `as`, whether it converts its
  receiver (`toRecurrence()`) or, on a `Mapping`, its argument
  (`toPayload(row)`);
- a callback of a listener begins with `on`;
- a function with `@Bean` has the name of its bean:
  `pendenzConnectionProvider`.

Further rules:

- **The name is understood without the name of its class.**
  `CycleStartReentryGuard.requireNotStarting(...)`, not
  `CycleBeingStarted.requireNot(...)`.
- **`read` and `get` are told apart.** `pendenz.backlog()` runs a
  statement with every call; `readBacklog()` says so, `getBacklog()`
  would not. `InMemoryTaskStore.getTasks()` returns what the store
  holds in memory.

### The types that change

120 of the 263 top-level declarations: 48 public, 72 not public. Each
proposal is read from the KDoc of the type.

Public:

| Today | New | Module | What it is |
|---|---|---|---|
| `Hold` | `HoldOnEnqueueRule` | core | decides whether a task is held when it is enqueued |
| `WakeUp` | `WorkerWakeUpStrategy` | core | how a worker waits after a poll that found nothing |
| `PostgresNotify` | `PostgresNotifyWorkerWakeUpStrategy` | postgres-notify | the strategy that wakes a worker on `NOTIFY` |
| `CallerDefaults` | `CallerContextProvider` | core | supplies the actor and the correlation id of the caller when a call leaves them out |
| `ErrorDescription` | `LastErrorFormatter` | core | turns an exception into the text of `last_error` |
| `Claims` | `ClaimContext` | core | what a `ClaimStrategy` can call during one claim |
| `FifoClaim` | `FifoClaimStrategy` | core | claims the oldest due tasks |
| `FairClaim` | `FairClaimStrategy` | core | claims in turns between lanes |
| `NoRetry` | `NoRetryPolicy` | core | fails a task at its first failed attempt |
| `ExponentialBackoff` | `ExponentialBackoffRetryPolicy` | core | retries with a growing pause |
| `Action` | `QueueOperation` | core | the operation of ADR 0063 that an `OperatorMove` or a `CycleEvent` reports |
| `TaskResult` | `TaskResultConfig` | core | the codec and the validator for the result of a task |
| `ResultHandler` | `ResultProducingTaskHandler` | core | handles a task and returns its result; an interface of its own, not a subtype of `TaskHandler` |
| `ResultValidator` | `TaskResultValidator` | core | validates the result of a task against its payload |
| `Verdict` | `TaskResultVerdict` | core | what the validator says about the result of a task |
| `Outcome` | `TaskRunOutcome` | core | how one run of a claimed task ended, as a store writes it |
| `OnDuplicateKey` | `DuplicateKeyAction` | core | what an enqueue does when its idempotency key is taken: keep or replace |
| `JsonPayload` | `JsonPayloadMapping` | core | the payload as one JSON column |
| `ColumnsPayload` | `ColumnPayloadMapping` | core | the payload as typed columns |
| `PayloadUpgrade` | `PayloadMigrator` | core | rewrites a stored payload from one version to the next |
| `KotlinxJsonCodec` | `KotlinxJsonPayloadCodec` | core | the `PayloadCodec` on kotlinx-serialization |
| `JacksonCodec` | `JacksonPayloadCodec` | serialization-jackson | the `PayloadCodec` on Jackson |
| `PostgresDialect` | `PostgresSqlDialect` | core | the `SqlDialect` for PostgreSQL |
| `ResourceFilter` | `ResourceExclusion` | core | the resources a claim leaves alone: those at their limit, paused or blocked |
| `JacksonPayloadUpgrade` | `JacksonPayloadMigratorFactory` | serialization-jackson | creates such migrators on Jackson's tree |
| `PayloadValues` | `PayloadRow` | core | the payload columns of one task as read back |
| `Cycles` | `CycleService` | core | the operations on cycles, `pendenz.cycles` |
| `Resources` | `ResourceService` | core | the operations on resources, `pendenz.resources` |
| `CycleTasks` | `CycleTaskDefinition` | core | where the tasks of a cycle come from: a query or payloads |
| `TaskResource` | `TaskResourceAssignment` | core | which resource the tasks of a type run against, with the limit and rate to seed |
| `TaskStatusTransitions` | `TaskStatusTransitionUtils` | core | the legal changes of status of a task |
| `CycleStatusTransitions` | `CycleStatusTransitionUtils` | core | the legal changes of status of a cycle |
| `PostgresDdl` | `PostgresDdlGenerator` | core | generates the DDL of the tables |
| `PostgresOperatorDdl` | `PostgresOperatorDdlGenerator` | core | generates the views and functions for operators |
| `QueueTables` | `QueueSchema` | core | the tables a queue uses |
| `TaskColumns` | `TaskColumnMapping` | core | the column names of the task table |
| `CycleColumns` | `CycleColumnMapping` | core | the column names of the cycle table |
| `CycleRecurrenceColumns` | `CycleRecurrenceColumnMapping` | core | as above, recurrence table |
| `ExecutionTimeoutColumns` | `ExecutionTimeoutColumnMapping` | core | as above, timeout table |
| `ResourceBlockColumns` | `ResourceBlockColumnMapping` | core | as above, block table |
| `ResourceLimitColumns` | `ResourceLimitColumnMapping` | core | as above, limit table |
| `ResourceRateColumns` | `ResourceRateColumnMapping` | core | as above, rate table |
| `ResourceStartColumns` | `ResourceStartColumnMapping` | core | as above, start table |
| `ClaimTerms` | `StoreClaimRequest` | core | who claims, when, and which resources a claim leaves alone |
| `Proceed` | `BlockingTaskInterceptorChain` | core-java | runs the next `BlockingTaskInterceptor` or the handler |
| `ErrorText` | `AgentErrorTextFilter` | mcp | what an agent reads of `lastError` |
| `ReasonText` | `AgentReasonTextFilter` | mcp | what an agent reads of the status reason |
| `JsonSchema` | `JsonSchemaGenerator` | mcp | generates the JSON schema of a payload |

Not public:

| Today | New | Package | What it is |
|---|---|---|---|
| `Chain` | `HandlerFollowUpFactory` | root | builds the follow-ups and cycle starts a handler asks for |
| `NewTaskSpec` | `NewTaskDefinition` | root | the optional parts of an enqueue |
| `Decisions` | `HandlerDecisionMapper` | root | turns a decision a handler threw into an outcome |
| `Decided` | `HandlerDecisionResult` | root | the outcome, block and reason that mapper returns |
| `DecidedBlock` | `RequestedResourceBlock` | root | the resource a decision asks to block |
| `RefusedWrite` | `RefusedWriteDetector` | root | tells a write the database refused from another failure |
| `Produced` | `ValidatedTaskResult` | root | the encoded result of a task with its verdict |
| `RepeatedFailures` | `FailureLogLimiter` | root | limits how often the failure of a repeated step is logged |
| `Events` | `ListenerEventBuffer` | root | holds the listener events of an operation until the commit |
| `Reporting` | `QueueOperationRunner` | root | runs any operation of the queue in a transaction and delivers its events |
| `SchemaFacts` | `SchemaCheckInput` | root | the values a queue will write, for the schema check |
| `Seeds` | `RuntimeSettingSeeder` | root | inserts the declared limits, rates and recurrences where no row is |
| `CycleBeingStarted` | `CycleStartReentryGuard` | cycle | refuses a call that would wait for the cycle start its own thread runs |
| `CycleLane` | `CycleLaneCodec` | cycle | turns the id of a cycle into the name of its lane and back |
| `PlanChange` | `CycleReplanRequest` | cycle | the new plan of a planned cycle and who changes it |
| `CycleStart` | `CycleStartRequest` | cycle | what a start of a cycle takes |
| `StartedCycle` | `CycleStartResult` | cycle | the events a start of a cycle wrote |
| `CycleSuccessor` | `CycleSuccessorRule` | cycle | a rule of `cycleAfter` |
| `DeclaredSuccessor` | `DeclaredCycleSuccessorRule` | cycle | such a rule before the queue is built |
| `CycleSuccessors` | `CycleSuccessorRuleCheck` | cycle | checks the rules when the queue is built |
| `RecurrenceMark` | `RecurrenceCreatorUtils` | cycle | the reserved prefix of `created_by` for cycles of a recurrence, with the functions that build and refuse it |
| `SuccessorMark` | `SuccessorCreatorUtils` | cycle | as above, for successor cycles |
| `ReservedCreators` | `ReservedCreatorCheck` | cycle | refuses a creator the queue reserves |
| `RecurrencePlanning` | `RecurringCyclePlanner` | cycle | keeps one planned cycle ahead per recurrence |
| `InterceptedRun` | `TaskInterceptorRunner` | listener | runs a handler through the task interceptors |
| `Listeners` | `CompositeTaskListener` | listener | calls every registered listener |
| `ScheduledTask` | `RegisteredSchedule` | schedule | a schedule as registered on the builder |
| `ScheduleMark` | `ScheduleCreatorUtils` | schedule | the reserved prefix of `created_by` and of the idempotency key of occurrences |
| `Occurrence` | `InsertedScheduleOccurrence` | schedule | an occurrence of a schedule that was inserted |
| `Occurrences` | `ScheduleOccurrencePlanner` | schedule | keeps one open occurrence ahead per schedule |
| `Every` | `IntervalSchedule` | schedule | the schedule of `Schedule.every` |
| `Daily` | `DailySchedule` | schedule | the schedule of `Schedule.daily` |
| `SqlIdentifiers` | `SqlIdentifierQuoter` | schema | quotes identifiers |
| `PostgresMoves` | `PostgresOperatorMoveSql` | schema | the SET clauses of the operator moves |
| `Catalog` | `PostgresCatalogReader` | schema | reads the columns of a table from the catalog |
| `Width` | `RequiredColumnWidth` | schema | a column that has to take a value of a length |
| `ExpectedTables` | `ExpectedTableFactory` | schema | builds what the schema check expects of each table |
| `QuotedColumns` | `QuotedTaskColumnMapping` | schema | the column names of the task table, quoted |
| `QuotedCycleColumns` | `QuotedCycleColumnMapping` | schema | as above, cycle table |
| `OperatorMoves` | `OperatorMoveUtils` | store | constants and functions for what an operator move may do and writes beside the status |
| `Binder` | `SqlParameterBinder` | store.jdbc | binds the parameters of a statement in order |
| `JdbcTransaction` | `JdbcStoreTransaction` | store.jdbc | the `StoreTransaction` on a JDBC connection |
| `JdbcTaskInserts` | `JdbcTaskInserter` | store.jdbc | inserts one task or a batch |
| `ProvenanceJson` | `ProvenanceJsonCodec` | store.jdbc | writes and reads the provenance column |
| `ClockComparison` | `DatabaseClockReader` | worker | reads the time of the database between two readings of the queue's clock and returns the difference |
| `ClockWatch` | `DatabaseClockMonitor` | worker | compares that difference with the tolerance at the start of a worker and at an interval |
| `LockExpiry` | `ExpiredLockRecorder` | worker | records the expired locks a poll finds |
| `Maintenance` | `MaintenancePass` | worker | the sweep over schedules, retention, expired blocks, old starts and the locks of cancelled tasks, and the loop that repeats it |
| `CancelledLock` | `CancelledTaskLockExtender` | worker | extends the lock of a task cancelled while it runs until the handler has returned, and releases it then |
| `Rule` | `RetentionRule` | worker | removes rows of some finished statuses after a time |
| `Recorded` | `RecordedRunOutcome` | worker | what was written for a run |
| `PollClaims` | `PollClaimContext` | worker | the `ClaimContext` of one poll |
| `PollResources` | `PollResourceState` | worker | what one poll knows about limits, rates and blocks |
| `ResourceTally` | `ResourceLimitTracker` | worker | keeps which resources are at their limit during one poll |
| `RateTally` | `ResourceRateTracker` | worker | keeps which resources have used up their rate during one poll |
| `PolledTimeouts` | `ExecutionTimeoutReader` | worker | reads the execution timeouts for one poll |
| `Polled` | `PollClaimResult` | worker | the tasks one poll claimed, with their timeouts |
| `Promotion` | `TaskPromoter` | worker | moves due `SCHEDULED` tasks to `PENDING` |
| `BlockingRun` | `BlockingTaskInterceptorRunner` | core-java | runs a blocking handler through the task interceptors |
| `Completed` | `CompletedCallResult` | core-java | the value of a blocking call that completed |
| `ShownTexts` | `AgentTextFilterPair` | mcp | the two filters for the texts an agent reads |
| `Tool` | `McpToolDefinition` | mcp | what an agent sees of a tool and what a call does |
| `TaskTools` | `TaskToolFactory` | mcp | builds the tools over the exposed task types |
| `Reply` | `ToolReply` | mcp | the answer of a tool |
| `BacklogGauges` | `BacklogGaugeRegistrar` | micrometer | registers and feeds the backlog gauges |
| `ScheduleGauges` | `ScheduleGaugeRegistrar` | micrometer | as above, per schedule |
| `TransactionPair` | `TransactionManagerCheck` | spring | checks that a transaction manager binds the queue's data source |
| `WorkerCompanion` | `WorkerBackgroundJob` | spring-boot | something that runs in the scope of a worker and ends with it |
| `QueueCycleException` | `CircularQueueDependencyException` | spring-boot | a bean the queue is built from needs the queue |
| `QueueCycleFailureAnalyzer` | `CircularQueueDependencyFailureAnalyzer` | spring-boot | describes that exception at startup |
| `QueueBeans` | `PendenzQueueFactory` | spring-boot | builds the queue from the beans of the application |
| `ScheduleBeans` | `ScheduleBeanRegistrar` | spring-boot | registers the schedule beans on the builder |

A test class follows the class it names (`<Class>Test`). A test
named after a topic keeps its name: `HoldEndToEndTest`,
`PromotionEndToEndTest`, `CyclesFromJavaTest`; twelve test classes
are of this kind. The nested
`LockExpiry.Decision`, what the retry policy said about an expired
lock, becomes `ExpiredLockRecorder.NextAttempt`: "decision" is the
word for what a handler throws.

### The public properties that follow their type

How properties, parameters and constants are named is the subject of
another decision. One rule is needed here, so that this decision
leaves no name behind that says the old word: **a public property
that holds something that does, a rule, a strategy, a provider, a
formatter, has the name of its type without the words its owner
says already** (`WorkerOptions.wakeUpStrategy`,
`PendenzMcp.Builder.errorTextFilter`), as `retryPolicy`,
`claimStrategy` and `connectionProvider` have today, and so do its
setter on a builder and a constant of the same name. A property that
holds a value is named after what the value stands for and keeps its
name where that is still true: `CyclePlan.tasks`, `TaskType.resource`.

| Today | New | Type |
|---|---|---|
| `OperatorMove.action`, `CycleEvent.action` | `operation` | `QueueOperation` |
| `Pendenz.tables` | `schema` | `QueueSchema` |
| `TaskTable.columns` and the same on the seven other tables | `columnMapping` | `TaskColumnMapping` and its siblings |
| `TaskType.onDuplicateKey`, its setter | `duplicateKeyAction` | `DuplicateKeyAction` |
| `TaskType.hold` | `holdOnEnqueueRule` | `HoldOnEnqueueRule` |
| `WorkerOptions.wakeUp`, `DEFAULT_WAKE_UP` | `wakeUpStrategy`, `DEFAULT_WAKE_UP_STRATEGY` | `WorkerWakeUpStrategy` |
| `Pendenz.callerDefaults` | `callerContextProvider` | `CallerContextProvider` |
| `TaskType.upgrades` | `payloadMigrators` | `PayloadMigrator` |

`Pendenz.cycles` and `Pendenz.resources` keep their names: a call
reads `pendenz.cycles.start(...)`, and the property names what the
service is for. `TaskResultConfig.validator` keeps its name; it says
what it holds. An application then writes
`resource = TaskResourceAssignment.fixed("mail-server", maxRunning = 4)`
and `duplicateKeyAction = DuplicateKeyAction.REPLACE`. The list was
taken by a script from the public properties whose declared type is
in the table of types; `TaskType.upgrades`, a map of them, was found
by the review, and a property whose type is inferred or is a
collection of a renamed type is looked for again during the
implementation.

### The public functions that change

89 functions. The list is taken from the functions the script found
without a verb at their start; whether each asks the database was
read from its KDoc or its body.

| Today | New | Why |
|---|---|---|
| `ConnectionProvider.inTransaction { }` | `runInTransaction` | it runs the block |
| `ConnectionProvider.inReadTransaction { }` | `runInReadTransaction` | as above |
| `ConnectionProvider.afterCommit { }` | `runAfterCommit` | it runs the block, at once or at the commit of the transaction it joined |
| `TaskStore.transaction { }` | `runInTransaction` | as above; one name for the form |
| `TaskStore.readTransaction { }` | `runInReadTransaction` | as above |
| `TaskStore.afterCommit { }` | `runAfterCommit` | as above |
| `CycleRecurrenceStore.planning(...) { }` | `runPlanning` | it runs the block |
| `CycleStore.startOfPlannedCycle(...) { }` | `runPlannedCycleStart` | as above |
| `TaskStore.heartbeat(...)` | `extendLock` | it moves the lock deadline of a running task |
| `TaskStore.holdCancelled(...)` | `extendCancelledTaskLock` | the same for a task cancelled while it runs; "hold" is the word for `ON_HOLD` |
| `TaskStore.databaseTime(tx)` | `readDatabaseTime` | asks the database |
| `TaskStore.dueIds(...)` | `lockDueIds` | it takes row locks that last for the transaction (`FOR UPDATE SKIP LOCKED`) and returns the ids |
| `TaskStore.expiredLocks(...)` | `lockTasksWithExpiredLock` | as above |
| `TaskStore.dueGroups(...)` | `readDueGroups` | asks the database |
| `TaskStore.backlog(...)` | `readBacklog` | as above |
| `TaskStore.runningPerResource(...)` | `countRunningPerResource` | asks how many |
| `ResourceRateStore.startsPerResource(...)` | `countStartsPerResource` | as above |
| `ResourceRateStore.rates(tx)` | `readRates` | asks the database |
| `ResourceLimitStore.limits(tx)` | `readLimits` | as above |
| `ResourceBlockStore.blocks(tx)` | `readBlocks` | as above |
| `ResourceBlockStore.activeBlocks(...)` | `readActiveBlocks` | as above |
| `ExecutionTimeoutStore.timeouts(tx)` | `readTimeouts` | as above |
| `CycleRecurrenceStore.recurrences(tx)` | `readRecurrences` | as above |
| `CycleRecurrenceStore.typesToPlanFor(...)` | `readTypesToPlanFor` | as above |
| `CycleStore.dueCycles(...)` | `readDueCycles` | as above |
| `CycleStore.newestCycle(...)` | `findNewestCycle` | one thing or null |
| `CycleStore.latestCycleEnd(...)` | `findLatestCycleEnd` | as above |
| `Claims.dueGroups()` | `ClaimContext.readDueGroups` | asks the database |
| `Claims.fromGroup(group, limit)` | `ClaimContext.claimFromGroup` | it claims; `TaskStore` names the same step so |
| `Claims.oldest(limit)` | `ClaimContext.claimOldest` | it claims |
| `ClaimRequest.batchSizeOf(type)` | `getBatchSizeOf` | returns what the request holds |
| `Pendenz.tasks(query)` | `readTasks` | asks the database |
| `Pendenz.backlog()` | `readBacklog` | as above |
| `Pendenz.schedules()` | `readSchedules` | as above |
| `Pendenz.executionTimeouts()` | `readExecutionTimeouts` | as above |
| `Pendenz.clockDifference()` | `measureClockDifference` | asks the database for its time and compares |
| `Cycles.progress(id)` | `CycleService.readProgress` | asks the database |
| `Cycles.recurrences()` | `CycleService.readRecurrences` | as above |
| `Resources.limits()` | `ResourceService.readLimits` | as above |
| `Resources.rates()` | `ResourceService.readRates` | as above |
| `Resources.blocks()` | `ResourceService.readBlocks` | as above |
| `InMemoryTaskStore.tasks()` | `getTasks` | returns what the store holds in memory |
| `InMemoryTaskStore.archived()` | `getArchivedTasks` | as above |
| `TaskStatusTransitions.targetsFrom(from)` | `TaskStatusTransitionUtils.getTargetsFrom` | returns what the object holds |
| `CycleStatusTransitions.targetsFrom(from)` | `CycleStatusTransitionUtils.getTargetsFrom` | as above |
| `CycleStatusTransitions.sourcesOf(to)` | `CycleStatusTransitionUtils.getSourcesOf` | returns a part of what the object holds |
| `Backlog.count(status)` | `getCount` | returns what the backlog holds; `count` asks the database |
| `RetryPolicy.nextAttemptAt(failure)` | `calculateNextAttemptTime` | computes from its argument |
| `Schedule.next(after)` | `calculateNextFireTime` | as above |
| `TaskResource.resourceFor(payload)` | `TaskResourceAssignment.resolveResource` | derives it from its argument |
| `Hold.rule { }` | `HoldOnEnqueueRule.of { }` | the type says `Rule` already |
| `CallerDefaults.actor()` | `CallerContextProvider.resolveActor` | derives it from the context of the call |
| `CallerDefaults.correlationId()` | `CallerContextProvider.resolveCorrelationId` | as above |
| `Hold.reason(createdBy, payload)` | `HoldOnEnqueueRule.evaluate` | the verb of the last word |
| `ErrorDescription.describe(...)` | `LastErrorFormatter.format` | as above |
| `PayloadUpgrade.upgrade(values)` | `PayloadMigrator.migrate` | as above |
| `PayloadMapping.write(payload)` | `toColumnValues` | a conversion; `read` and `write` are the words for the database |
| `PayloadMapping.read(values)` | `toPayload` | as above |
| `ErrorText.of(task), ReasonText.of(task)` | `filter(task)` | as above |
| `JsonSchema.of(...)` | `JsonSchemaGenerator.generate` | as above |
| `JacksonPayloadUpgrade.json(...), node(...)` | `createJsonMigrator, createNodeMigrator` | they build a migrator |
| `CycleRecurrenceSetting.recurrence()` | `toRecurrence` | a conversion |
| `TaskQuery.after(last)` | `continueAfter` | returns the query for the next page |
| `TaskContext.provenance(key, value)` | `addProvenance` | it attaches a pair |
| `PendenzMcp.servlet(...)` | `createServlet` | builds a new object |
| `PostgresDdl.indexes` | `createIndexes` | returns DDL, as `createTable` does |
| `PostgresDdl.cycleProgressView` | `createCycleProgressView` | as above |
| `PostgresDdl.notifyTrigger` | `createNotifyTrigger` | as above |
| `PostgresDdl.notifyChannel` | `resolveNotifyChannel` | derives the name of the channel from the name of the table |
| `PostgresOperatorDdl.views` | `createViews` | returns DDL |
| `PostgresOperatorDdl.functions` | `createFunctions` | as above |
| `SqlDialect.statements(...)` | `createTaskSql` | builds the `TaskSql` of a table |
| `SqlDialect.cycleStatements(...)` | `createCycleSql` | as above, and five more of the form: `createResourceLimitSql`, `createResourceBlockSql`, `createResourceRateSql`, `createCycleRecurrenceSql`, `createExecutionTimeoutSql` |
| `TaskType.Builder.hold(...)` | `holdOnEnqueueRule` | a setter has the name of its attribute, as `retryPolicy` has |
| `WorkerOptions.Builder.wakeUp(...)` | `wakeUpStrategy` | as above, as `claimStrategy` has |
| `Pendenz.Builder.callerDefaults(...)` | `callerContextProvider` | as above, as `connectionProvider` has |
| `Pendenz.Builder.errorDescription(...)` | `lastErrorFormatter` | as above |
| `PendenzMcp.Builder.errorText(...)` | `errorTextFilter` | as above |
| `PendenzMcp.Builder.reasonText(...)` | `reasonTextFilter` | as above |
| `PendenzMcp.Builder.enqueueAllowed(gate)` | `enqueueGate` | as above |
| `TaskType.Builder.upgrade(from, step)` | `payloadMigrator` | as above |
| `TaskType.Builder.upgrades(map)` | `payloadMigrators` | as above |

`core-java` mirrors 13 of them, which are not counted above:
`PendenzJava.readTasks`, `readBacklog`, `readSchedules`,
`readExecutionTimeouts`, `measureClockDifference`;
`CyclesJava.readProgress`, `readRecurrences`;
`ResourcesJava.readLimits`, `readRates`, `readBlocks`;
`BlockingConnectionProvider.runInTransaction`; the setters
`callerContextProvider` and `lastErrorFormatter` of
`PendenzJava.Builder`. `PendenzJava.cycles()` and `resources()`
build a facade with every call and stay with the facade's types,
see "What stays as it is". `SpringConnectionProvider` overrides the
three functions of `ConnectionProvider` under their new names.

The public properties of `TaskSql` and its six siblings that have
the name of a renamed store function (`heartbeat`, `dueIds`,
`backlog` and 15 more) follow it; ADR 0071 lists them, since it
decides the names of properties.
ADR 0063 gave the operations that read their short names (`tasks`,
`backlog`, `schedules`, `progress`, `limits`); this decision changes
them, and ADR 0063 gets a note.

### The functions that are not public

They are renamed by the rules while the decision is implemented,
package by package, each package in a commit of its own. The list of
old and new names is added to this ADR under "Noted during
implementation". Those named in the context become:

| Today | New |
|---|---|
| `CycleBeingStarted.during(store, id, ask)` | `CycleStartReentryGuard.runSourceCall` |
| `CycleBeingStarted.isAsked(store, id)` | `CycleStartReentryGuard.isStarting` |
| `CycleBeingStarted.requireNot(store, id, operation)` | `CycleStartReentryGuard.requireNotStarting` |
| `CyclePass.isolated(what) { }`, `Maintenance.isolated` | `runAndLogFailure` |
| `CyclePlanner.predecessorEnd(startsAfter, startsAfterEnd)` | `resolveStartsAfterEnd` |
| `PostgresMoves.to(status)` | `PostgresOperatorMoveSql.createSetClause` |

### How the rules are kept

- **CLAUDE.md** gets the rules for types and functions in short under
  "Code", with a reference to this ADR.
- **A test that reads the sources**, `NameRulesTest`, in every
  published module, each over its own main sources, so that Gradle
  knows the inputs of each. The helper of `PackageStructureTest`
  and the two lists of last words with the five excepted names move
  to `core/src/testFixtures`. The test finds a top-level type whose
  last word is in neither list and is not `Utils`, a type ending in
  `Utils` that is not an object, and a function outside a companion
  object that is named by a preposition alone, `of` among them. A
  plural is found by the first check, since the lists hold the three
  plurals that stay.
- **What the test is worth.** The two lists hold 106 words for 263
  names, and more than half of the words are the last word of one
  type. A new type therefore nearly always finds a word; the test
  catches a name of one word, a plural and a preposition, and makes
  a new last word a visible change to this ADR. Whether the last
  word is true of the type is judged in the reviews.
- **The skills of the repository**: `adr-draft` checks the names of
  new public API against the rules before a draft is handed over;
  `adr-implement` checks the names it chooses without asking;
  `implementation-review` gets the criterion "Names" and answers it
  for every type and function the change adds or renames: of what,
  whose, which word could be left out, and whether the last word is
  true of the type.
- **A skill `name-review`** for a pass over a package or a module:
  it lists every name with its kind, the names that fail a rule, and
  a proposal for each. It reports; it renames nothing.

### Names inside text

A rename by the compiler or the IDE does not reach a name in a
string. These follow by hand, and the implementation searches every
old name in string literals, resources and Markdown:

- `@ConditionalOnClass(name = ["io.github.pendenzlib.notify.PostgresNotify"])`
  in `PendenzNotifyConfiguration`. Left as it is, the condition is
  false and `pendenz.worker.notify=true` configures nothing; the
  test `notify - switched on with the module present - listens on
  the table's channel` fails then.
- `QueueCycleFailureAnalyzer` in `META-INF/spring.factories`.
- Messages: the findings of the schema check name
  `PostgresDdl.createTable` and its siblings; three messages of
  `SqlDialect` say "override resourceRateStatements in the dialect"
  and the same for two more functions; two messages say "use
  CycleTasks.of(payloads)"; three startup messages of the starter
  print the simple name of a bean type ("found 2 CallerDefaults
  beans").
- `toString()` of `PayloadValues`, `QueueTables` and `ScheduledTask`.
- The description of `pendenz.worker.notify` in
  `spring-configuration-metadata.json`, which names
  `PostgresDdl.notifyTrigger`.
- `"schema, worker.Maintenance"` and
  `"schema, store.jdbc.PostgresDialect"` in `PackageStructureTest`.
- `SqlIdentifiers` in the skill `implementation-review`.

### What stays as it is

- Behaviour. No statement, no table, no column, no status name and no
  value written to a row changes. The texts of messages and of
  `toString()` change where they contain a name. The questions the
  review asks of a mechanism (a fault of the database, several
  workers, the in-memory store) have no subject here.
- The names of the exceptions that can reach a row. `last_error`
  begins with the qualified name of an exception by default (ADR
  0062); none of these is renamed. `QueueCycleException` of the
  starter is thrown at startup only and is renamed.
- The order of the parameters of the operations (ADR 0063), the
  packages (ADR 0062), the names of metrics, of Spring properties and
  of the tools of the MCP server. The tag `action` of the metric for
  operator moves keeps its word, though the property it is read from
  becomes `operation`. Of the names ADR 0063 decided,
  these change: the types `Cycles` and `Resources`, and the
  operations that read, which get their verb. The properties
  `pendenz.cycles` and `pendenz.resources` and the operations that
  write (`start`, `plan`, `pause`, `setLimit`, `block`) stay.
- `PendenzJava`, `CyclesJava`, `ResourcesJava`, `JavaTaskHandler`,
  `JavaResultHandler` with the five extensions `asResultHandler`,
  `BlockingTaskInterceptor` and `BlockingConnectionProvider`. They
  keep the old words `Cycles`, `Resources` and `ResultHandler` until
  that decision, and `PendenzJava.cycles()` and `resources()` keep
  their names with them. `BlockingTaskInterceptorChain` in the table
  takes the mark `Blocking` of the interceptor it belongs to and
  follows that decision too. The facade marks its types in three
  ways, a suffix `Java`, a prefix `Java` and a prefix `Blocking`.
  Which of them is right depends on whether the facade is the
  blocking API or the Java API, which is not a question of names.
- Names of parameters, of constants and of the properties that are
  not in the table above. The rules are for types and functions;
  another decision names the rest.
- Older ADRs, which keep the names of their time, as ADR 0063 noted
  for the operations.
- What a name means is still judged by a reader. The test finds a
  last word that is not on a list; that the last word is true of the
  type, and that the words in front answer "of what", no test finds.

### Tests

- `NameRulesTest`, the cases in `core`, the first also in every other
  module:
  - the sources as they are: no finding;
  - a sample file with a top-level type whose last word is in
    neither list: one finding with the file and the line;
  - a sample for one last word of each list: none;
  - a sample with a plural that is not one of the four: one finding;
  - a sample with a class, not an object, that ends in `Utils`: one
    finding;
  - a sample with a nested type of one word: none;
  - each of the five excepted names: none;
  - a sample with a function `during` in a class: one finding; the
    same in a companion object: none; `of` in a companion: none.
- `apiCheck` of `core`, `core-java`, `serialization-jackson`,
  `postgres-notify`, `mcp`, `spring` (the three functions of
  `SpringConnectionProvider`) and `spring-boot` (eight signatures of
  `TaskRegistration` that take `TaskResult` and `ResultHandler`)
  differs from today's dump in the names of the three tables above
  and of the 13 mirrors in `core-java`, and in nothing else.
- The tests of every module pass with no change but the names and
  the line breaks the longer names need. The assertions on a text
  that contains a name follow it: `PostgresSchemaCheckTest`
  (`"PostgresDdl.createTable"`) and three in
  `PendenzAutoConfigurationTest` (`"PostgresDdl.$ddl"` twice,
  `"CallerDefaults bean 'ledgerDefaults'"`). The tests in Java under
  `core-java` compile against the new names.
- The compatibility check `compatibility/src/kotlin22/Consumer.kt`
  compiles against the new names.
- No test is added for a renamed type: a rename has no behaviour.

## Rejected alternatives

- **Leave the names and say more in the KDoc.** Costs nothing and
  breaks nothing. Not taken: the types have KDoc today, and the
  names are read where the KDoc is not, in a signature, a stack
  trace, a search result, the import list of a file.
- **Rules for public names only.** 48 types instead of 120. Not
  taken: the internal names are the ones a change to the library is
  written against, and 72 of the 120 names are there.
- **A role word only where a name is unclear, short names for the
  known variants**: `ExponentialBackoff`, `FifoClaim`, `JsonPayload`,
  `PostgresDdl` stay. 13 public renames fewer, and shorter names in
  the code an application writes most. Not taken: whether a type
  does something or holds something could then not be read from its
  last word, and each such name would be a judgement again.
- **Plural names for types that hold several things**: `TaskColumns`
  and its seven siblings and `QueueTables` stay. Nine public renames
  fewer. Not
  taken by this draft: one form for all types, and the singular
  names say what the several are together. See open decision 4.
- **A noun phrase for a function that only returns, and the
  condition for one that runs a block**: `backlog()`, `dueCycles(tx)`,
  `inTransaction { }`. Shorter, and what ADR 0063 chose for the
  operations. Not taken: the name does not tell a call that runs a
  statement from one that returns a field, and about 60 of the
  functions in the table above are of this kind.
- **A test over a list of permitted first words of a function.**
  Would make every new verb visible in a diff. Not taken by this
  draft: the five forms without a verb cannot be told from a
  function without one by its name alone, since the setter of a
  builder and a function of a companion are recognised by where they
  stand. The test checks the one form that is exact, a preposition
  alone.

  Note of 2026-12-27: [ADR 0082](0082-the-names-the-checks-do-not-reach.md)
  introduces this list, since the test sees where a function stands.

- **Keep the old public names as deprecated type aliases for a
  release.** An application on 0.5.0 would compile with warnings.
  Not taken: 0.6.0 already breaks the packages (ADR 0062) and the
  operations (ADR 0063) without aliases, and an alias does not cover
  a renamed function of an interface an application implements.

## Consequences

- **An application** changes the name wherever it names one of the
  48 public types or calls one of the 89 public functions. Among
  them are the types of nearly every setup: `TaskColumns`,
  `PostgresDdl`, `PostgresDialect`, `ExponentialBackoff`,
  `TaskResult`, `Cycles`. A
  lambda passed where a renamed interface is expected does not
  change. The changelog lists the three tables under "Changed", and
  the entries of its section for 0.6.0 that name an old name are
  rewritten. Which of the names 0.5.0 had was not checked; the
  implementation checks against the tag and lists only those.
- **Names get longer.** The 48 public names have 13 characters on
  average today and 20 afterwards (counted from the table).
- **A custom store** renames 24 functions of the store interfaces
  and the types `Outcome`, `ClaimTerms` and `ResourceFilter`; a
  custom dialect seven functions, the properties of the `...Sql`
  types that follow a store function, and `PostgresDialect` where it
  delegates to it; a custom `ConnectionProvider` three. **A custom
  claim strategy** renames `Claims`, three of its calls and `ClaimRequest.batchSizeOf`. **A custom schedule** written
  as a class renames `next`, **a payload upgrade** written as a class
  `upgrade`, **a custom payload mapping** `read` and `write`.
- **An implementation in Java without `@Override`** of a function
  that has a default compiles after the rename and is no longer
  called: `afterCommit` then runs at once, `databaseTime` returns
  null. Derived from the rules of the language, not tried. The
  changelog says so beside the store functions.
- **An operator** sees eleven loggers under a new name: `ClockWatch`,
  `Decisions`, `LockExpiry`, `Maintenance`, `PolledTimeouts`,
  `Promotion`, `RecurrencePlanning`, `Seeds`, in the starter
  `ScheduleBeans`, in `mcp` `TaskTools` and in `postgres-notify`
  `PostgresNotify`, each in its package. A
  log configuration for the prefix `io.github.pendenzlib` goes on
  working; one that names one of these classes does not. The
  changelog names the eleven.
- **Bean names of the starter** do not change. Read from the code:
  `QueueBeans` and `ScheduleBeans` are no beans, and every bean has
  the name of its `@Bean` function.
- **Lines get longer.** Putting the new type names into the sources
  as they are moves 100 to 150 lines past 120 characters (counted by
  a script over main and test sources; the functions and properties
  are not in the count); they are wrapped, and a test name that no
  longer fits is shortened.
- **Nothing gets slower or larger.** The build runs one more test.
- **Documents**: `README.md`, `docs/guide.md`, `docs/concepts.md`
  (with the new section of words), `docs/java.md`, `docs/agents.md`,
  `docs/spring.md`, `docs/sql-recipes.md`, the examples and the
  compatibility check follow the names; `CLAUDE.md` and three
  skills change as described and one skill is new; `CHANGELOG.md`
  gets the tables.
- **The public API** of `core`, `core-java`,
  `serialization-jackson`, `postgres-notify`, `mcp`, `spring` and
  `spring-boot` breaks in the names listed. No signature changes
  otherwise.
- **A new last word** needs a change to this ADR and to the list of
  the test. That is intended: it is the point at which a new kind of
  type is looked at.

## Decisions taken with the acceptance (2026-12-19)

The maintainer took the proposal of each; the alternatives named
were not taken.

1. The rules hold for every visibility (taken). Alternative:
   public names only, and the 72 types that are not public stay.
2. The last word of a type name comes from two closed lists, one for
   types that do something and one for types that hold something,
   and `NameRulesTest` checks it (taken). The lists are long
   enough that the test rarely refuses a word; see "What the test is
   worth". Alternatives: shorter lists, with more types renamed to
   fit; the test only for one word, plural and preposition; no
   lists, the reviews alone.
3. A variant and a generator carry the whole name of what they are:
   `ExponentialBackoffRetryPolicy`, `NoRetryPolicy`,
   `FifoClaimStrategy`, `FairClaimStrategy`, `JsonPayloadMapping`,
   `ColumnPayloadMapping`, `PostgresNotifyWorkerWakeUpStrategy`,
   `PostgresDdlGenerator`, `PostgresOperatorDdlGenerator`,
   `JsonSchemaGenerator`, and by the same rule `PostgresSqlDialect`,
   `KotlinxJsonPayloadCodec`, `JacksonPayloadCodec` and
   `JdbcStoreTransaction` (taken). Alternatives: an
   implementation carries the last word and enough in front to tell
   it apart, so that `PostgresDialect`, `JacksonCodec`,
   `KotlinxJsonCodec` and `PostgresNotifyWakeUpStrategy` are right;
   or the first ten keep their short names as an exception.
4. Type names are singular apart from `Options`, `Properties`,
   `Metrics` and `Utils` (taken). Alternative: `Columns` and
   `Tables` stay plural too, and `TaskColumns` and its seven
   siblings and `QueueTables` keep their names.
5. `Cycles` and `Resources` become `CycleService` and
   `ResourceService` (taken). Alternatives: they keep the names
   ADR 0063 gave them; or `CycleOperations` and `ResourceOperations`,
   a plural Spring uses in `JdbcOperations`.
6. The result of a task is named in full wherever it appears:
   `TaskResultConfig`, `TaskResultValidator`, `TaskResultVerdict`; the
   handler that returns one is a `ResultProducingTaskHandler`, beside
   the `TaskHandler` that returns nothing. The participle binds
   "result" to the handler: a `TaskResultHandler` would read as
   something that handles a result, a `ResultTaskHandler` as a
   handler of a "result task" (taken).
   `ResultProducingTaskHandler` is not a subtype of `TaskHandler`;
   the name says what it does, not what it extends. Alternatives:
   `ResultProducingHandler`; or it becomes a subtype, which is a
   change of the API for another decision.
7. Every function begins with a verb, apart from the five forms,
   and `read` and `get` are told apart (taken). This changes the
   short names ADR 0063 gave the reading operations. Alternative: a
   function that returns and changes nothing may be a noun phrase,
   and about 60 public functions keep their names.
8. The functions of the store interfaces, of `SqlDialect` and of
   `ConnectionProvider` are renamed with the rest (taken).
   Alternative: the interfaces an application implements stay, and
   the rule holds for what an application calls.
9. The names that are not public and are not in a table of this
   draft are chosen during the implementation and listed in the ADR
   afterwards, and old names are removed at once (taken).
   Alternatives: the full list is decided before; deprecated aliases
   for the public types for one release.
10. The marks of the Java facade (`...Java`, `Java...`,
    `Blocking...`) are left to a decision about the facade
    (taken). Alternative: one mark is chosen here.
11. `Action` becomes `QueueOperation`, and the properties that hold
    it `operation` (taken). The enum lists only the operations
    reported with an actor. Alternative: `OperatorAction`, and the
    properties keep `action`.
12. `PayloadUpgrade` becomes `PayloadMigrator` with `migrate`
    (taken). Alternatives: `PayloadVersionMigrator`; the word
    "upgrade" stays, as `PayloadUpgrader` with `upgrade`.
13. An object without state that has a constant and functions about
    one thing ends in `Utils`: `RecurrenceCreatorUtils`,
    `OperatorMoveUtils`, beside `TaskStatusTransitionUtils`
    (taken). Alternative: such an object may take a word of the
    second list (`RecurrenceCreatorPrefix`).
14. The locking reads of the task store begin with `lock`:
    `lockDueIds`, `lockTasksWithExpiredLock` (taken). Alternative:
    `read` may lock, and they are `readDueIds` and
    `readExpiredLocks`.
15. `PayloadMapping.read` and `write` become `toPayload` and
    `toColumnValues`, and `Backlog.count` becomes `getCount`, so
    that `read`, `write` and `count` keep one meaning (taken).
    Alternative: the three keep their names as exceptions listed
    here.
16. Names that stay close to another name are accepted:
    `StoreClaimRequest`, what a store takes for a claim, beside
    `ClaimRequest`, what a strategy takes; `RegisteredSchedule` in
    the core beside `ScheduleRegistration` in the starter
    (taken). Alternative: other words for the two, none found by
    this draft. Of the same kind: `ColumnPayloadMapping`, a
    `PayloadMapping`, beside `TaskColumnMapping`, the column names
    of a table; and `WorkerBackgroundJob` beside the `Job` of
    coroutines.
17. A public property that holds something that does has the name
    of its type without the words its owner says already:
    `WorkerOptions.wakeUpStrategy`, `errorTextFilter` (taken).
    Alternative: the whole name of the type, `workerWakeUpStrategy`,
    `agentErrorTextFilter`.
18. A test named after a topic keeps its name, and only
    `<Class>Test` follows its class (taken). Alternative: the
    twelve topic tests that carry an old type name are renamed too.

## Noted during implementation

### Order

One commit per package of the core, then one per module, each with a
green build: `payload`, `serialization-jackson`, `claim`, `resource`,
`listener`, `schedule`, `schema`, `store`, `cycle`, `worker`, the root
package, `core-java`, `postgres-notify`, `micrometer`, `mcp`, `spring`,
`spring-boot`. Names in strings, KDoc, comments, resources and
Markdown followed in the same commits where they were found and in one
commit after them; `compatibility/src/kotlin22/Consumer.kt`, which no
IDE indexes, was searched by hand in each step.

### Deviations from the text

- **`ToolError` in `pendenz-mcp` is `ToolInputException`**, a name
  outside the tables. It is thrown when the input of a tool call
  cannot be used, and `Error` would have named a `java.lang.Error`.
- **The file `QueueCycle.kt` of the starter is
  `CircularQueueDependency.kt`**: it holds
  `CircularQueueDependencyException` and its failure analyzer.
- **`JsonSchema.of<P>()`, the reified form, is
  `JsonSchemaGenerator.generate<P>()`** beside the two functions of
  the table.
- **`NameRulesTest` checks more than the section "How the rules are
  kept" names.** Beside the three checks of this ADR it finds a
  property, or a parameter of a named function or a constructor, that
  is named by a preposition or a question word alone or has fewer than
  three letters, apart from `id` (ADR 0071). Comments, strings and
  character literals are blanked before the source is read, so a
  name in a text is not found. The helper is
  `core/src/testFixtures/.../testing/NameRules.kt`, with
  `KotlinCodeText.kt` for the blanking and `SourceFile.kt`, which
  `PackageRules` uses as well. The build of every published module
  names `src/main/kotlin` as an input of its tests, so that a change
  in a comment or a string runs them again.
- **The changelog names four loggers, not eleven.** The other seven
  classes were added after 0.5.0 and had no name an operator could
  have configured. The rename tables of the changelog likewise list
  only the names that the tag `v0.5.0` had, checked against its API
  files and sources.
- **`PostgresSchemaCheck.createTaskTable`** collapses the width of
  the worker id into a local value, so that the function stays within
  the 60 lines of detekt's `LongMethod` after the longer names.

### Names that are not public, chosen during the implementation

Decision 9. Besides the types of the tables:

- **payload**: `ColumnPayloadMapping` holds `convertToColumnValues`
  and `convertToPayload`.
- **claim**: `FairClaimStrategy.claimRoundRobin`,
  `rotateAfterLastVisited`, `PollState`.
- **resource**: `TaskResourceAssignment.createRate`; the function of
  `fromPayload` is `deriveResource` inside.
- **listener and root**: `QueueOperationRunner.runReported`,
  `runReportedIn`, `resolveActor`, `resolveCorrelationId`;
  `FailureLogLimiter.recordFailure`, `recordSuccess`, `formatLeftOut`;
  `HandlerDecisionMapper.resolveOutcome`, `createDeferral`,
  `resolveResourceBlock`, `findDecision`;
  `HandlerFollowUpFactory.createCycleStart`, `createFollowUp`;
  `ListenerEventBuffer.addCycleMoved`; `TaskContext.addCycleStart`;
  `ClaimedTask.toContext`; `TaskRegistry.resolveExecutionTimeout`,
  `getRegistration`, `resolveRefusedWriteRetryPeriod`,
  `createResultRunner`; `OutcomeNotRecordedException.findReportedFailure`,
  `findSqlExceptions`; `HoldOnEnqueueRule.evaluateChecked`;
  `TaskStatusTransitionUtils.freeze`. The private functions of
  `Pendenz` are `createDefinition`, `createNewTask`, `runOperatorMove`,
  `createRegistry`, `createDefaultWorkerId`.
- **schedule**: `RegisteredSchedule.calculateLongestKeyLength`,
  `createOccurrence`; `ScheduleOccurrencePlanner.ensureOpenOccurrence`,
  `ensureOpenOccurrenceAfterOutcome`, `readState`;
  `CronSchedule.parseField`, `findFirstFireTimeOn`, `parseValue`,
  `parseNumber`.
- **schema**: `SqlIdentifierQuoter.quoteColumn`, `quoteTable`,
  `quoteDerivedName`; `PostgresOperatorMoveSql.createSetClause`,
  `createStatusReasonClause`, `createMovableCondition`,
  `createReleaseClause`, `createFunctionArguments`;
  `PostgresCatalogReader.readColumns`; `ExpectedTable.checkColumns`,
  `findTooNarrowColumns`, `findWrongTypes`;
  `ExpectedTableFactory.createExpectedTables` and one `create...`
  function per table and width; in `PostgresOperatorDdlGenerator`
  the local functions `createArguments`, `formatLiteral`,
  `formatStatusList`, `createMoveUpdate`.
- **store**: `OperatorMoveUtils.isMovable`, `resolveStatusReason`,
  `resolveRunTime`, `resolveReleaseStatus`, `freeze`; the setters of
  `SqlParameterBinder` are `set...`, as `PreparedStatement` names
  them, and `Connection.runQuery`, `ResultSet.getInstant`,
  `readPayload` sit beside them; `JdbcTaskStore.setResourceExclusion`,
  `setClaimRequest`, `readClaimedTasks`, `readId`; `JdbcCycleStore`
  `parseCycleId`, `readCycle`, `parsePredecessorEnd`;
  `JdbcTaskInserter.matchReturnedRows`, `resolveTakenKey`;
  `ConnectionProvider` `restoreAutoCommit`; the in-memory stores
  `runLocked`, `findDueRows`, `findDueIds`, `findWithExpiredLock`,
  `findLimit`, `findRate`, `isBlockedBy`, `toClaimedTask`;
  `createLikeRegex` in `LikePattern.kt`.
- **cycle**: `CycleLaneCodec.encode`, `decode`, `createLaneSql`;
  `createCreator` in the two creator utilities;
  `CycleRecurrence.calculateNextStart`, `truncateToMillis`;
  `CycleService.createStartRequest`, `startInTransaction`,
  `createPlan`, `setPausedMark`; `CycleStatusTransitionUtils.allowedTargets`;
  `CyclePass.createStarter`; `CycleSuccessorRuleCheck.checkRules`;
  `RecurringCyclePlanner.planNextCycle`; `CycleSource.createStartRequest`.
- **worker**: `LockExpiry.Decision` is `ExpiredLockRecorder.NextAttempt`;
  `DatabaseClockReader.measureDifference`, `measureInTransaction`;
  `ExecutionTimeoutReader.filterUsable`, `logUnusableRow`;
  `ExpiredLockRecorder.decideNextAttempt`, `runMarkingFailure`,
  `findFailure`; `MaintenancePass.createRetentionRules`;
  `OutcomeWriter.writeWithRetries`, `createReplacementRun`,
  `insertNextOccurrence`; `PollClaimContext.createClaimRequest`;
  the resource trackers `countClaim`, `createExclusion`, `isAtLimit`,
  `getExhausted`, `isExhausted`, `findRate`;
  `PromotionPass.createRepair`, `runAfterFailedPoll`, `tryPromote`;
  `TaskPromoter.findFailure`; `TaskRunner.startHeartbeat`,
  `evaluateResult`, `evaluateFailure`;
  `CancelledTaskLockExtender.extendWhileRunning`, `extendLock`,
  `releaseLock`; `Worker.stopHandlers`.
- **core-java**: `BlockingTaskInterceptorRunner`, `CompletedCallResult`;
  `runBlockingUnchecked`, `runJdbcCall`, `toUncheckedException`,
  `runBlockingHandler`, `runWithInterruptUnwrapped`.
- **micrometer**: `BacklogGaugeRegistrar.getCountGauge`,
  `getOldestDueAtGauge`, `calculateAgeMillis`;
  `ScheduleGaugeRegistrar` with `ScheduleGaugeState`,
  `calculateMillisUntil`, `calculateMillisSince`; in `PendenzMetrics`
  `record...` for the counters, `getCounter`, `getTimer`.
- **mcp**: `TaskToolFactory.createAll`, `createEnqueueTool`,
  `createPreviewTool`, `toOwnKey`, `requireLengthAtMost`,
  `runRefusable`, `runGuarded`, `parseStatus`, `parseInstant`;
  `AgentTextFilterPair`; in `ToolJson.kt` `toSummaryJson`,
  `toDetailsJson`, `parseOrKeepText`, `getString`, `getInt`,
  `createStringSchema`, `createObjectSchema`; the private functions of
  `JsonSchemaGenerator` are `create...Schema` and `throwUnsupported`;
  `PendenzMcp.createToolSpecification`, `parseSchemaObject`,
  `createDecoder`.
- **spring**: `JpaUtils.getDataSource`; `TransactionManagerCheck`
  `isJpaPresent`, `findBoundDataSource`, `resolveTarget`;
  `SpringConnectionProvider.runJoined`, `unwrapTransactionAwareness`.
- **spring-boot**: `PendenzAutoConfiguration.findTransactionManager`;
  `PendenzQueueFactory.castTableToIdType`, `runExplainingCycles`,
  `findSingle`, `findOfThisIdType`;
  `ScheduleBeanRegistrar.createSchedule`, `formatDisabledSetting`.

Test classes that follow their class: `ExponentialBackoffRetryPolicyTest`,
`FailureLogLimiterTest`, `TaskStatusTransitionUtilsTest`,
`JsonSchemaGeneratorTest`. The test helper `CountingWakeUp` of
`postgres-notify` is `CountingWakeUpStrategy`.

### Kept on purpose

- `ProvenanceJsonCodec.encode` and `decode`, the verbs of a codec;
  `InMemoryRow.settle`, `keepsLock` and `PollClaimResult.nothing`,
  the last a function of a companion object that creates its type.
- `TaskSql.replaceWaiting`, the name of a statement, which is not
  among the 18 of ADR 0071.
- The nested test classes `QueueBeans`, `OperatorMoves` and
  `RefusedWrite`: they name a behaviour area, not a type (decision 18).

### Also changed

`implementation-review` named `SqlIdentifiers` and an `Action` of an
operator move; both follow the names they have had since earlier ADRs,
`SqlIdentifierQuoter` and `QueueOperation`. The new skill is
`name-review`.

## Noted in the review of the implementation (2026-12-19)

The review covered both ADRs; its findings and fixes are recorded in
ADR 0071 under the same heading.

Note of 2026-12-22: [ADR 0073](0073-the-default-names-of-the-schema.md) renames the type
`PredecessorEnd`, which this decision kept, to `AwaitedPredecessorEnd`.
[ADR 0072](0072-the-names-of-configuration-keys-metrics-and-tools.md)
decides the names of metrics, properties and tools.

Note of 2026-12-27:
[ADR 0082](0082-the-names-the-checks-do-not-reach.md) is implemented.
`NameRulesTest` checks nested types, the names of files and the first word
of a function; `NameRules.VERBS` holds the first words. Six verbs join the
table above:

| Verb | The call |
|---|---|
| `acquire` | takes a lock of the database that is no row lock: `acquireClaimLock` |
| `assign` | writes values into objects given: `assignReturnedIds` |
| `escape` | makes a text safe for a syntax: `escapeTrailingBackslash` |
| `notify` | calls listeners: `notifyEach` |
| `sleep` | waits for a time: `sleepUnlessInterrupted` |
| `visit` | walks a graph: `visitSuccessors` |

Note of 2026-12-26: [ADR 0079](0079-the-health-of-a-worker.md) adds
`Indicator` to the last words, for an implementation of Spring Boot's
`HealthIndicator`.

Note of 2026-12-29: [ADR 0087](0087-the-pause-of-a-queue.md) adds
`PausesJava` and `PendenzJava.pauses` to the excepted names of the facade,
beside `ResourcesJava` and `PendenzJava.resources`.
