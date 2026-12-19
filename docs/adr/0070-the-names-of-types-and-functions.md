# The names of types and functions

- Status: proposed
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
`ClaimStrategy` and `WakeUp` on that of the worker options. A reader of the last two cannot tell from the
name that `Hold` is a rule that decides whether a task is held and
not a held task, or that `WakeUp` is the way a worker waits.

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
- 36 of the 263 top-level names are one word. Read one by one, 9 of
  them are the word the documentation uses for exactly that thing
  (`Pendenz`, `Backlog`, `Retention`, `Schedule`, `Cycles`,
  `Resources`, `Worker`, `Binder`, `Tool`); the other 27 are in the
  table of the decision.
- 1024 declarations of a function that is not an override: 551
  public, 227 in internal types or internal themselves, 246 private.
- 497 of them begin with a word that is not in a list of 118 verbs
  written for this count: 252 public and 245 not public. The list is
  a filter, not a judgement. Of the 252 public ones, 119 are setters
  of a builder named after their attribute (`lane`, `priority`), 46
  are functions of a companion object (`of`, `builder`, `every`,
  `json`), and 87 are others, most of them functions that return what
  their name says (`backlog`, `schedules`, `limits`, `dueCycles`).
  The 245 that are not public were not read one by one.
- 6 functions outside a companion object are named by a preposition
  alone: `during`, `to`, `from`, `after`, `until`, `since`.
- 22 loggers are named after 21 classes; 9 of these classes are in
  the table of the decision.
- The 274 type names that are not in the table were read as a list,
  the core's with the first sentence of their KDoc. The draft does
  not claim that each of them fits one of the forms below; the
  implementation reports those that fit none.

## Decision

A name says what the type is or what the function does to a reader
who sees the name alone, without the package, the KDoc or the class
around it. Types are named in one of three forms, functions in one of
five; the names that do not fit are changed, the old names are
removed, and a test and the reviews keep new names to the rules.

### The rules hold for every visibility

Public, internal and private names follow the same rules. A public
name is read by an application, an internal one by whoever changes
the library; both read it without its author.

### Types

A type name is a noun phrase in one of three forms.

1. **A thing of the domain**, named as the documentation names it:
   `TaskType`, `Backlog`, `Retention`, `Schedule`, `ResourceLimit`.
   The form is for a type that *is* that thing: its value, its record
   or its declaration. A rule about the thing, a component that works
   on it or a source of it is not the thing and takes the third form.
2. **A thing in a state**, the state first: `ClaimedTask`, `NewTask`,
   `InsertedTask`, `DueCycle`, `FinishedCycle`, `ExpiredLock`. The
   type holds that thing as it is in that state.
3. **A subject and a role**, the role last: `RetryPolicy`,
   `ClaimStrategy`, `TaskStore`, `CyclePlanner`, `PostgresSchemaCheck`.

The words for a role are a closed list. A new one is added to this
ADR with a note.

| Role | The type |
|---|---|
| `Policy`, `Strategy`, `Rule` | decides; an application can replace it |
| `Provider`, `Source` | supplies a value when asked |
| `Handler`, `Listener`, `Interceptor`, `Validator`, `Gate` | is called by the queue at a point of a run |
| `Codec`, `Mapping`, `Mapper`, `Formatter` | turns one form into another |
| `Store`, `Table`, `Columns`, `Sql`, `Clauses`, `Dialect`, `Ddl` | holds or writes rows, or the text that does |
| `Options`, `Builder`, `Request`, `Query`, `Cursor`, `Filter`, `Spec`, `Setting`, `Terms` | what a call or a row asks for |
| `Record`, `Event`, `Result`, `Outcome`, `Verdict`, `Finding`, `State`, `Status`, `Transitions` | what a call or a run reports |
| `Planner`, `Starter`, `Writer`, `Reader`, `Runner`, `Recorder`, `Promoter`, `Seeder`, `Inserter`, `Factory`, `Registrar` | a component named after the one thing it does |
| `Pass`, `Check`, `Detector`, `Guard`, `Limiter`, `Tally`, `Watch` | a component that runs over rows, verifies, refuses, limits, counts or observes |
| `Registry`, `Context`, `Chain`, `Handle`, `Lifecycle` | holds what others look up or call through |
| `Exception` | is thrown |
| `Configuration`, `Properties`, `Customizer`, `Registration`, `Metrics`, `Gauges` | what the framework of an adapter module calls such a type |

Further rules:

- **An interface an application implements or passes to change the
  behaviour of the queue takes the third form.** `Hold` becomes
  `HoldOnEnqueueRule`, `WakeUp` becomes `WorkerWakeUpStrategy`.
- **The subject answers "of what" and "whose".** A role with a
  subject that leaves the question open is not enough: a
  `ProducedResult` does not say whose result, a `HoldRule` not what
  is held and when. `ValidatedHandlerResult` and `HoldOnEnqueueRule`
  do.
- **A role word is one a reader knows from other libraries of the
  JVM.** `Limiter`, not `Throttle`.
- **No participle, adjective or verb alone**: `Produced`, `Polled`,
  `Recorded`, `Decided`, `Completed`, `Proceed`.
- **No noun of an activity for the component that performs it**:
  `Maintenance`, `Promotion`, `Reporting`, `RecurrencePlanning`. The
  component is named after what it is: `MaintenancePass`,
  `TaskPromoter`, `QueueOperationRunner`, `RecurringCyclePlanner`.
- **A plural names a type that holds several of the thing and nothing
  else**: `QueueTables`, `PayloadValues`, `ReservedCreators`. The
  operations of ADR 0063, `Cycles` and `Resources`, keep their names.
- **A name of one word is a word of the first form.** The words are
  `Pendenz`, `Backlog`, `Retention`, `Schedule`, `Cycles`,
  `Resources`, `Worker`, `Binder` and, in `mcp`, `Tool`.
- **A nested type is read with its outer type**: `Retention.Keep`,
  `TaskType.Builder`, `TaskRunOutcome.Succeeded`. The rules hold for the
  two names together.
- **An implementation on another technology carries the name of its
  interface with the technology in front**: `JdbcCycleStore`,
  `InMemoryCycleRecurrenceStore`, `DataSourceConnectionProvider`.
  The length of such a name is not a fault.
- **A variant of a policy that an application chooses may be named
  after the variant alone, where that is a term outside this
  project**: `ExponentialBackoff`, `NoRetry`, `FifoClaim`,
  `FairClaim`.
- **A file with one top-level type has its name.** A file with
  several has the name of the type the others serve.

### Words of the project in a name

A name may use a word of this project only with the meaning the
documentation gives it. `docs/concepts.md` gets a section that lists
them; these are the ones that appear in names today.

| Word | Meaning |
|---|---|
| attempt | one run of a handler for a task |
| block | a resource closed until a point in time (ADR 0035) |
| claim | a worker taking due tasks under a lock |
| creator | the value of `created_by` |
| decision | what a handler reports by throwing: later, unavailable, hand over (ADR 0035) |
| follow-up | a task a handler enqueues with its outcome (ADR 0019) |
| hold | a task kept in `ON_HOLD` until someone resumes it (ADR 0054) |
| lane | the group of tasks a fair claim takes turns between |
| mark | a reserved prefix in `created_by` by which the queue finds its own rows |
| move | a change of status by an operator, through the API or SQL (ADR 0031) |
| occurrence | a task a schedule created (ADR 0033) |
| operator | whoever acts on a task or a cycle from outside a handler: a person, a user interface, an agent |
| outcome | how an attempt ended, as it is written to the row |
| pass | one run of a component over the rows it is due to look at |
| poll | one round of a worker: promote, record expired locks, claim |
| promotion | the change from `SCHEDULED` to `PENDING` when the run time has come |
| recurrence | the rule by which cycles of a type come again (ADR 0059) |
| run | one call of a handler for a claimed task, whether it counts as an attempt or not |
| successor | a cycle planned behind another by a rule (ADR 0067) |
| verdict | what a validator says about a result |

### Functions

1. **A function that changes something begins with a verb in the
   imperative** and names what it acts on, unless that is its
   receiver: `enqueue`, `claimFromGroup`, `insertCycle`,
   `requireRegistered`, `runPending`.
2. **A function that answers yes or no** begins with `is`, `has`,
   `can` or `may`, or is a verb in the third person: `isDue`,
   `hasState`, `mayRun`, `keepsLock`, `allows`.
3. **A function that returns something and changes nothing may be
   named after what it returns**, as a noun phrase that names the
   whole of it: `backlog()`, `schedules()`, `dueCycles(tx)`,
   `nextAttemptAt(attempt)`. A participle or adjective alone is not
   such a phrase: `archived()` becomes `archivedTasks()`.
4. **A function that runs a block under a condition may be named
   after the condition**, when the name says the whole of it:
   `inTransaction { }`, `afterCommit { }`. `during` and `isolated`
   do not.
5. **Fixed forms**: a setter of a builder has the name of its
   attribute (`lane(...)`); a function of a companion object that
   creates the type reads with the type (`Schedule.every`,
   `HoldOnEnqueueRule.always`, `CycleTasks.of`); a conversion begins with `to`
   or `as`; a callback of a listener begins with `on`.

Further rules:

- **The name is understood without the name of its class.**
  `CycleStartReentryGuard.requireNotStarting(...)`, not
  `CycleBeingStarted.requireNot(...)`.
- **No preposition alone outside a companion object**: `during`,
  `to`, `from`, `after`, `until`, `since`.
- **The same word for the same thing.** The verbs with a fixed
  meaning:

| Verb | Meaning |
|---|---|
| `find` | reads one thing; null when it is absent |
| `require` | throws `IllegalArgumentException` or `IllegalStateException` when a condition does not hold |
| `insert`, `update`, `delete`, `lock`, `read` | one statement of a store; `lock` takes a row lock |
| `set`, `remove` | a row of a table that holds a setting at runtime |
| `create` | returns DDL text |
| `seed` | writes a row only where the table has none |
| `enable` | turns on an optional table on the builder |
| `register` | adds a handler, a schedule or a tool before the queue is built |
| `run` | executes a handler, a pass or a block and returns when it has ended |
| `start`, `stop` | begin and end something that goes on running |
| `in...`, `after...` | run a block under the named condition |

### The types that change

57 of the 331 declarations: 11 public, 46 not public. Each proposal
is read from the KDoc of the type and was asked the two questions of
the rule above: of what, and whose.

Public:

| Today | New | Module | What it is |
|---|---|---|---|
| `Hold` | `HoldOnEnqueueRule` | core | decides whether a task is held when it is enqueued |
| `WakeUp` | `WorkerWakeUpStrategy` | core | how a worker waits after a poll that found nothing |
| `CallerDefaults` | `CallerContextProvider` | core | supplies the actor and the correlation id of the caller when a call leaves them out |
| `ErrorDescription` | `LastErrorFormatter` | core | turns an exception into the text of `last_error` |
| `Claims` | `ClaimContext` | core | what a `ClaimStrategy` can call during one claim |
| `Action` | `QueueOperation` | core | the operation of ADR 0063 that an `OperatorMove` or a `CycleEvent` reports |
| `Verdict` | `ResultVerdict` | core | what a `ResultValidator` says about a result |
| `Outcome` | `TaskRunOutcome` | core | how one run of a claimed task ended, as a store writes it |
| `Proceed` | `InterceptorChain` | core-java | runs the next interceptor or the handler |
| `ErrorText` | `AgentErrorTextFilter` | mcp | what an agent reads of `lastError` |
| `ReasonText` | `AgentReasonTextFilter` | mcp | what an agent reads of the status reason |

Not public:

| Today | New | Package | What it is |
|---|---|---|---|
| `Chain` | `HandlerFollowUpFactory` | root | builds the follow-ups and cycle starts a handler asks for |
| `Decisions` | `HandlerDecisionMapper` | root | turns a decision a handler threw into an outcome |
| `Decided` | `MappedHandlerDecision` | root | the outcome, block and reason a decision was turned into |
| `DecidedBlock` | `RequestedResourceBlock` | root | the resource a decision asks to block |
| `RefusedWrite` | `RefusedWriteDetector` | root | tells a write the database refused from another failure |
| `Produced` | `ValidatedHandlerResult` | root | the encoded result of a handler with its verdict |
| `RepeatedFailures` | `FailureLogLimiter` | root | limits how often the failure of a repeated step is logged |
| `Events` | `PendingListenerEvents` | root | the listener events of an operation, held until the commit |
| `Reporting` | `QueueOperationRunner` | root | runs an operation in a transaction and delivers its events |
| `SchemaFacts` | `SchemaCheckInput` | root | the values a queue will write, for the schema check |
| `Seeds` | `SettingSeeder` | root | inserts declared limits, rates and recurrences where no row is |
| `CycleBeingStarted` | `CycleStartReentryGuard` | cycle | refuses a call that would wait for the cycle start its own thread runs |
| `PlanChange` | `CycleReplanRequest` | cycle | the new plan of a planned cycle and who changes it |
| `CycleStart` | `CycleStartRequest` | cycle | what a start of a cycle takes |
| `StartedCycle` | `CycleStartEvents` | cycle | the events a start of a cycle wrote |
| `CycleSuccessor` | `CycleSuccessorRule` | cycle | a rule of `cycleAfter` |
| `DeclaredSuccessor` | `DeclaredCycleSuccessorRule` | cycle | such a rule before the queue is built |
| `CycleSuccessors` | `CycleSuccessorRuleCheck` | cycle | checks the rules when the queue is built |
| `RecurrencePlanning` | `RecurringCyclePlanner` | cycle | keeps one planned cycle ahead per recurrence |
| `Listeners` | `CompositeTaskListener` | listener | calls every registered listener |
| `ScheduledTask` | `RegisteredSchedule` | schedule | a schedule as registered on the builder |
| `Occurrence` | `InsertedScheduleOccurrence` | schedule | an occurrence of a schedule that was inserted |
| `Occurrences` | `ScheduleOccurrencePlanner` | schedule | keeps one open occurrence ahead per schedule |
| `Every` | `IntervalSchedule` | schedule | the schedule of `Schedule.every` |
| `Daily` | `DailySchedule` | schedule | the schedule of `Schedule.daily` |
| `PostgresMoves` | `PostgresOperatorMoveClauses` | schema | the SET clauses of the operator moves |
| `Catalog` | `PostgresCatalogReader` | schema | reads the columns of a table from the catalog |
| `Width` | `RequiredColumnWidth` | schema | a column that has to take a value of a length |
| `OperatorMoves` | `OperatorMoveRules` | store | what an operator move writes beside the status |
| `JdbcTaskInserts` | `JdbcTaskInserter` | store.jdbc | inserts one task or a batch |
| `ClockComparison` | `DatabaseClockCheck` | worker | compares the clock of a queue with the time of its database |
| `ClockWatch` | `DatabaseClockWatch` | worker | runs that check at the start of a worker and at an interval |
| `LockExpiry` | `ExpiredLockRecorder` | worker | records the expired locks a poll finds |
| `Maintenance` | `MaintenancePass` | worker | one sweep of schedules and retention |
| `Rule` | `RetentionRule` | worker | removes rows of some finished statuses after a time |
| `Recorded` | `RecordedRunOutcome` | worker | what was written for a run |
| `PollClaims` | `PollClaimContext` | worker | the `ClaimContext` of one poll |
| `PolledTimeouts` | `ExecutionTimeoutReader` | worker | reads the execution timeouts for one poll |
| `Polled` | `PollClaimResult` | worker | the tasks one poll claimed, with their timeouts |
| `Promotion` | `TaskPromoter` | worker | moves due `SCHEDULED` tasks to `PENDING` |
| `Completed` | `CompletedBlockResult` | core-java | the value of a block that completed |
| `ShownTexts` | `AgentTextFilters` | mcp | the two filters for the texts an agent reads |
| `Reply` | `ToolReply` | mcp | the answer of a tool |
| `TransactionPair` | `TransactionManagerCheck` | spring | checks that a transaction manager binds the queue's data source |
| `QueueBeans` | `QueueFactory` | spring-boot | builds the queue from the beans of the application |
| `ScheduleBeans` | `ScheduleBeanRegistrar` | spring-boot | registers the schedule beans on the builder |

A test class follows the class it names (`<Class>Test`). The
properties `OperatorMove.action` and `CycleEvent.action` keep their
name; names of properties are not the subject of this decision.

### The public functions that change

| Today | New | Why |
|---|---|---|
| `Claims.fromGroup(group, limit)` | `ClaimContext.claimFromGroup` | it claims; `TaskStore` names the same step `claimFromGroup` |
| `Claims.oldest(limit)` | `ClaimContext.claimOldest` | it claims |
| `TaskQuery.after(last)` | `TaskQuery.pageAfter` | a preposition alone |
| `InMemoryTaskStore.archived()` | `archivedTasks()` | a participle alone |
| `Schedule.next(after)` | `Schedule.nextFireTime` | an adjective alone; `RetryPolicy` has `nextAttemptAt` |
| `TaskStore.transaction { }` | `TaskStore.inTransaction` | `ConnectionProvider` names the same form `inTransaction` |
| `TaskStore.readTransaction { }` | `TaskStore.inReadTransaction` | as above |
| `TaskStore.heartbeat(...)` | `TaskStore.extendLock` | it moves the lock deadline of a running task |
| `TaskContext.provenance(key, value)` | `TaskContext.addProvenance` | it attaches a pair |
| `ErrorDescription.describe(...)` | `LastErrorFormatter.format` | the verb of the new role |
| `ErrorText.of(task)`, `ReasonText.of(task)` | `textFor(task)` | a preposition alone outside a companion |
| `PostgresDdl.indexes` | `createIndexes` | returns DDL, as `createTable` does |
| `PostgresDdl.cycleProgressView` | `createCycleProgressView` | as above |
| `PostgresDdl.notifyTrigger` | `createNotifyTrigger` | as above |
| `PostgresOperatorDdl.views` | `createViews` | as above |
| `PostgresOperatorDdl.functions` | `createFunctions` | as above |
| `TaskType.Builder.hold(...)` | `holdOnEnqueue` | a setter has the name of its attribute, as `retryPolicy` has |
| `WorkerOptions.Builder.wakeUp(...)` | `wakeUpStrategy` | as above, as `claimStrategy` has |
| `Pendenz.Builder.callerDefaults(...)` | `callerContextProvider` | as above, as `connectionProvider` has |
| `Pendenz.Builder.errorDescription(...)` | `lastErrorFormatter` | as above |
| `PendenzMcp.Builder.errorText(...)` | `errorTextFilter` | as above |
| `PendenzMcp.Builder.reasonText(...)` | `reasonTextFilter` | as above |

`core-java` follows where it mirrors one of them. A property of a
public options type that a renamed setter fills follows its setter.

### The functions that are not public

They are renamed by the rules while the decision is implemented,
package by package, each package in a commit of its own. The list of
old and new names is added to this ADR under "Noted during
implementation". Those named in the context become:

| Today | New |
|---|---|
| `CycleBeingStarted.during(store, id, ask)` | `CycleStartReentryGuard.runStart` |
| `CycleBeingStarted.isAsked(store, id)` | `CycleStartReentryGuard.isStarting` |
| `CycleBeingStarted.requireNot(store, id, operation)` | `CycleStartReentryGuard.requireNotStarting` |
| `CyclePass.isolated(what) { }`, `Maintenance.isolated` | `runAndLogFailure` |
| `CyclePlanner.predecessorEnd(...)` | `predecessorEndOrDefault` |
| `PostgresMoves.to(status)` | `PostgresOperatorMoveClauses.moveTo` |

### How the rules are kept

- **CLAUDE.md** gets the rules for types and functions in short under
  "Code", with a reference to this ADR.
- **A test that reads the sources**, `NameRulesTest`, beside
  `PackageStructureTest` and on the same helper: every top-level type
  name of one word is in the list of this decision, and no function
  outside a companion object is named by a preposition alone. It
  covers the two rules that can be stated exactly. It reads the main
  sources of every published module.
- **The skills of the repository**: `adr-draft` checks the names of
  new public API against the rules before a draft is handed over;
  `adr-implement` checks the names it chooses without asking;
  `implementation-review` gets the criterion "Names" and answers it
  for every type and function the change adds or renames.
- **A skill `name-review`** for a pass over a package or a module:
  it lists every name with the form it has, the names that fit none,
  and a proposal for each. It reports; it renames nothing.

### What stays as it is

- Behaviour. No statement, no table, no column, no status name and no
  value written to a row changes. The questions the review asks of a
  mechanism (a fault of the database, several workers, the in-memory
  store) have no subject here.
- The names of exceptions. `last_error` begins with the qualified
  name of an exception by default (ADR 0062); none is renamed.
- The names of the operations and the order of their parameters
  (ADR 0063), the packages (ADR 0062), the names of metrics, of
  Spring properties and of the tools of the MCP server.
- `PendenzJava`, `CyclesJava`, `ResourcesJava`, `JavaTaskHandler`,
  `JavaResultHandler`, `BlockingTaskInterceptor` and
  `BlockingConnectionProvider`. The facade marks its types in three
  ways, a suffix `Java`, a prefix `Java` and a prefix `Blocking`.
  Which of them is right depends on whether the facade is the
  blocking API or the Java API, which is not a question of names.
- Names of parameters, properties and constants. The rules above are
  for types and functions.
- Older ADRs, which keep the names of their time, as ADR 0063 noted
  for the operations.
- What a name means is still judged by a reader. The test finds two
  forms; that `RepeatedFailures` holds no failures, no test finds.

### Tests

- `NameRulesTest`, in `core`:
  - the sources as they are: no finding;
  - a sample file with a top-level type of one word that is not in
    the list: one finding with the file and the line;
  - a sample with a word of the list: none;
  - a sample with a nested type of one word: none;
  - a sample with a function `during` in a class: one finding; the
    same in a companion object: none; `of` in a companion: none.
- `apiCheck` of `core`, `core-java` and `mcp` differs from today's
  dump in the names of the two tables above and in nothing else.
- The tests of every module pass with no change but the names; no
  assertion changes. The tests in Java under `core-java` compile
  against the new names.
- No test is added for a renamed type: a rename has no behaviour.

## Rejected alternatives

- **Leave the names and say more in the KDoc.** Costs nothing and
  breaks nothing. Not taken: the types have KDoc today, and the
  names are read where the KDoc is not, in a signature, a stack
  trace, a search result, the import list of a file.
- **Rules for public names only.** 11 types instead of 57. Not
  taken: the internal names are the ones a change to the library is
  written against, and 46 of the 57 names are there.
- **Every function begins with a verb, also those that only return.**
  One rule instead of five. Not taken: it turns `pendenz.backlog()`
  into `getBacklog()` and `Schedule.every` into `Schedule.createEvery`
  in 119 setters of builders and 46 functions of companions (read),
  and ADR 0063 decided the short names of the operations.
- **A test over a list of permitted first words of a function.**
  Would make every new first word visible in a diff. Not taken: 497
  of 1024 functions begin with a word outside a list of 118 verbs
  (read), most of them rightly under rules 3 to 5, so the list would
  hold the exceptions and say nothing about a name such as `during`
  once it is on it.
- **Keep the old public names as deprecated type aliases for a
  release.** An application on 0.5.0 would compile with warnings.
  Not taken: 0.6.0 already breaks the packages (ADR 0062) and the
  operations (ADR 0063) without aliases, and an alias does not cover
  a renamed function of an interface an application implements.
- **A suffix for every type, also for values**: `BacklogValue`,
  `RetentionPolicy`, `ScheduleRule`. Uniform. Not taken: the type
  that is the thing has no role to name, and the suffix would be a
  word without content.

## Consequences

- **An application** that names one of the 11 public types or calls
  one of the 23 public functions changes the name. A lambda passed
  where a renamed interface is expected does not change. The
  changelog lists both tables under "Changed". Which of the names
  0.5.0 had was not checked; the implementation checks against the
  tag and lists only those.
- **A custom store** renames `transaction`, `readTransaction` and
  `heartbeat` and the type `Outcome`. **A custom claim strategy**
  renames `Claims` and two of its calls. **A custom schedule** written
  as a class renames `next`.
- **An operator** sees nine loggers under a new name:
  `ClockWatch`, `Decisions`, `LockExpiry`, `Maintenance`, `PolledTimeouts`,
  `Promotion`, `RecurrencePlanning`, `Seeds` and, in the starter,
  `ScheduleBeans`, each in its package.
  A log configuration for the prefix `io.github.pendenzlib` goes on
  working; one that names one of these classes does not. The
  changelog names the nine.
- **Bean names of the starter** were not checked: whether
  `QueueBeans` or `ScheduleBeans` is registered under a name derived
  from the class is read during the implementation, and a name an
  application can refer to is kept.
- **Nothing gets slower or larger.** The build runs one more test.
- **Documents**: `README.md`, `docs/guide.md`, `docs/concepts.md`
  (with the new section of words), `docs/java.md`, `docs/agents.md`,
  `docs/sql-recipes.md` and the examples follow the names;
  `CLAUDE.md` and four skills change as described; `CHANGELOG.md`
  gets the tables.
- **The public API** of `core`, `core-java` and `mcp` breaks in the
  names listed. No signature changes otherwise.
- **A new role word** needs a change to this ADR. That is intended:
  it is the point at which a new kind of type is looked at.

## Open decisions

Each with the proposal this draft follows.

1. The rules hold for every visibility (proposed). Alternative:
   public names only, and the 46 internal types stay.
2. An interface an application implements takes a role word:
   `HoldOnEnqueueRule`, `WorkerWakeUpStrategy`,
   `CallerContextProvider`, `LastErrorFormatter`,
   `AgentErrorTextFilter`, `AgentReasonTextFilter`, and the setters of
   the builders follow (proposed).
   Alternative: they keep their names as words of the domain.
3. `Action`, `Verdict`, `Outcome` and `Claims` get a subject:
   `QueueOperation`, `ResultVerdict`, `TaskRunOutcome`, `ClaimContext`
   (proposed). Alternative: they join the list of names of one word.
   The draft is least certain about `QueueOperation`: the properties
   that hold it are named `action`, and the enum does not list every
   operation of a queue, only those reported with an actor.
4. A function that returns and changes nothing may be a noun phrase
   (proposed). Alternative: `get`, `find` or `read` in front of each.
5. Every function of `PostgresDdl` and `PostgresOperatorDdl` that
   returns DDL begins with `create` (proposed). Alternative: all of
   them are named after what the DDL creates, and `createTable`
   becomes `table`.
6. The three functions of `TaskStore` are renamed: `inTransaction`,
   `inReadTransaction`, `extendLock` (proposed). Alternative: the
   store interface stays, and `ConnectionProvider` and `TaskStore`
   go on naming the same form differently.
7. The names that are not public and are not in a table of this
   draft are chosen during the implementation and listed in the ADR
   afterwards (proposed). Alternative: the full list is part of the
   draft and decided before.
8. `NameRulesTest` checks the two exact rules (proposed).
   Alternative: no test, the reviews alone.
9. The old names are removed at once (proposed). Alternative:
   deprecated aliases for the public types for one release.
10. The marks of the Java facade (`...Java`, `Java...`,
    `Blocking...`) are left to a decision about the facade
    (proposed). Alternative: one mark is chosen here.
