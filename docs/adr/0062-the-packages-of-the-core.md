# The packages of the core

- Status: proposed
- Date: 2026-12-13

## Context

The core has three packages. `io.github.pendenzlib` holds the API and
everything that runs a queue, `schema` the table mappings and the
generators, `store` the store SPI with both of its implementations.

The root package has grown with every feature. A reader of the API
finds the types of a first queue (`Pendenz`, `TaskType`,
`WorkerOptions`) in one list with the types of cycles, of resource
limits, of payload mappings, of claim strategies, and with the
listener. A reader of the sources finds the same in the file list, and
between them the 23 files of the worker, the passes and the planners,
which hold no public type.

ADR 0030 moved `TaskRecord` and `CycleRecord` from `store` to the root
package and rejected a package for the read model: one more import for
every user, for two classes. The root package had fewer types then,
and the argument holds for what every user imports. It does not cover
cycles, which a queue switches on, or the parts an application
replaces.

Version 0.5.0 is published. The maintainer knows of no application
that uses it, so moving a type costs its users one changed import and
costs the project nothing else. That is not so after 1.0.

### Measured before the decision

Counted on 2026-12-13 on `main` at `60df862`, from
`core/api/pendenz-core.api` and the sources, with `grep`.

| Package | Files | Lines | Public top-level types |
|---|---|---|---|
| `io.github.pendenzlib` | 63 | 8 429 | 71 |
| `io.github.pendenzlib.store` | 33 | 5 464 | 29 |
| `io.github.pendenzlib.schema` | 15 | 2 052 | 22 |

- 23 of the 63 files in the root package declare nothing public.
- 25 of the 63 import from `store`, with 79 import lines; `store`
  imports from `schema` with 43 lines.
- `schema` imports from `store` twice (`PostgresMoves` uses
  `OperatorMoves`, `PostgresSchemaCheck` uses `CycleStore`), and
  `store.PostgresDialect` uses `schema.PostgresMoves`: the two
  packages depend on each other.
- `Worker.kt` (599 lines) declares four classes: `Worker`,
  `TaskRegistry`, `Produced` and `Chain`. `TaskContext`, in
  `TaskType.kt`, holds a `Chain`; the planners of cycles need
  `TaskRegistry`.

- The quick start of the README imports four types: `Pendenz` and
  `TaskType` from the root package, `PostgresDdl` and `TaskTable`
  from `schema` (`README.md`, lines 45 to 48).
- 17 classes of the core name a logger after themselves.
- `ErrorDescription.DEFAULT` stores `Throwable.toString()` in
  `last_error`, which begins with the qualified name of the class.
  `docs/guide.md` quotes `io.github.pendenzlib.LockExpiredException`
  as such a text.

Read from the sources, not counted: the 63 files of the root package
fall into nine topics. The largest is the worker with its passes, 17
files and about 2 900 lines; then the facade, the task model, cycles
and recurrences, outcome and retry, recurring tasks, the listener,
payloads and resources.

Sorted by who needs a type, the 71 public types of the root package
are 38 for declaring a task type, enqueuing and writing a handler, 17
for operating a queue from code and 16 for replacing a part. Four of
them are needed by more than one of these: `TaskStatus`,
`CycleRecurrence`, `ResourceLimit` and `ResourceRate`. The sorting is
a judgement, made once, by one reader.

## Decision

The core is divided by feature. The root package keeps what a queue
without any optional feature needs; each feature, each family of
replaceable parts and the worker get a package of their own, in which
the public types of the feature and the code behind them sit together.

### The root package

`io.github.pendenzlib` holds 30 public types:

- the queue: `Pendenz`, `WorkerOptions`, and `WakeUp`, which is an
  option of the worker;
- a task type and its handler: `TaskType`, `TaskContext`,
  `TaskHandler`, `ResultHandler`, `TaskResult`, `ResultValidator`,
  `Verdict`, `Hold`, `Retention`;
- what a handler reports: `HandlerDecisionException`,
  `HandOverException`, `RetryLaterException`;
- what follows a failed attempt: `RetryPolicy`, `ExponentialBackoff`,
  `NoRetry`, `FailedAttempt`, `LockExpiredException`,
  `OutcomeNotRecordedException`. A retry policy is set on a task
  type, and a queue that sets one needs no further import;
- enqueuing: `EnqueueRequest`, `OnDuplicateKey`;
- reading and the status model: `TaskStatus`,
  `TaskStatusTransitions`, `TaskRecord`, `TaskQuery`, `TaskCursor`,
  `Backlog`, `ExecutionTimeoutSetting`.

### The packages of the features

| Package | Public types | Count |
|---|---|---|
| `payload` | `PayloadCodec`, `KotlinxJsonCodec`, `PayloadMapping`, `JsonPayload`, `ColumnsPayload`, `PayloadColumn`, `PayloadValues`, `SqlType`, `PayloadUpgrade`, `UnsupportedPayloadVersionException` | 10 |
| `schedule` | `Schedule`, `ScheduleState` | 2 |
| `cycle` | `CycleTasks`, `CycleResource`, `CycleSource`, `CyclePlan`, `CycleRecord`, `CycleStatus`, `CycleStatusTransitions`, `PredecessorEnd`, `CycleRecurrence`, `CycleRecurrenceSetting`, `CycleEvent` | 11 |
| `resource` | `TaskResource`, `ResourceLimit`, `ResourceRate`, `ResourceBlock`, `ResourceUnavailableException` | 5 |
| `claim` | `ClaimStrategy`, `FairClaim`, `FifoClaim`, `Claims`, `ClaimRequest` | 5 |
| `listener` | `TaskListener`, `OperatorMove`, `Action`, `TaskInterceptor`, `ErrorDescription`, `CallerDefaults` | 6 |
| `connection` | `ConnectionProvider`, `DataSourceConnectionProvider` | 2 |

All are below `io.github.pendenzlib`. With the root package that is
the 71 types of today. `CycleRecord` leaves the root package, which
revises ADR 0030 for that one type; `TaskRecord` stays.

The internal code of a feature moves with it: `CycleLane`,
`CyclePass`, `CyclePlanner`, `CycleStarter`, `CycleBeingStarted` and
`RecurrencePlanning` to `cycle`, `CronSchedule` and `Occurrences` to
`schedule`, the decisions' internals stay beside their exceptions.

Internal code that several packages use stays in the root package:
`NewTaskSpec`, `SchemaFacts` and `Seeds`, which are there today, and
four declarations that leave the files of the worker:

- `TaskRegistry`, which the planners of cycles read, and `Chain` and
  `Produced`, which `TaskContext` and `TaskInterceptor` hold, each in
  a file of its own;
- `rethrowWhenStopped` (`ForeignCancellation.kt`), which the pass for
  cycles and the planning of recurrences call;
- `Instant.isDue`, which the in-memory store and `NewTaskSpec` call.

`TaskContext` gets a file of its own beside `TaskType`.

### The worker

`io.github.pendenzlib.worker` holds what runs a queue and declares
nothing public: `Worker`, `TaskRunner`, `OutcomeWriter`, `PollClaims`,
`PolledTimeouts`, `Promotion`, `PromotionPass`, `ExpiredLockPass`,
`LockExpiry`, `Maintenance` and `ClockComparison`. What other
packages need of today's `Worker.kt` and `ForeignCancellation.kt` is
in the root package, as listed above.

Kotlin's `internal` reaches across the packages of a module, so the
move changes no visibility and needs no declaration to become public.

### The store

| Package | Holds |
|---|---|
| `store` | the SPI: `TaskStore`, `CycleStore`, the five stores of the optional tables, `StoreTransaction`, and the ten types they exchange (`NewTask`, `ClaimedTask`, `Outcome`, ...), 18 public types |
| `store.jdbc` | `JdbcTaskStore`, `SqlDialect`, `PostgresDialect`, the seven `*Sql` classes, 10 public types, and the internal JDBC stores and `Binder` |
| `store.memory` | `InMemoryTaskStore` and its internal rows and stores |

`schema` keeps its 22 types, its name and `PostgresMoves`: the
generated functions of `PostgresOperatorDdl` and the statements of
`PostgresDialect` share that text, and `store.jdbc` may import from
`schema`. What `schema` imports from the store today, `OperatorMoves`
and `CycleStore`, is in `store`, not in an implementation.

### Directions

- Nothing imports from `worker` except the root package.
- `store` imports from neither `store.jdbc`, `store.memory` nor
  `worker`.
- `schema` imports from neither `store.jdbc`, `store.memory` nor
  `worker`.
- The packages of the features import from neither `store.jdbc` nor
  `store.memory`.

A test reads the sources of the core and fails on an import against
these rules and on a `public` declaration in `worker`. Explicit API
mode makes the second a search for a keyword. An exception the
implementation finds necessary is listed in the test with its reason,
and in this ADR under "Noted during implementation".

Tried on 2026-12-13 with a script that assigns each file of today
to its proposed package and looks for the names it declares in the
files of the others. With the placement above it found no reference
against a rule. Before, it had found the four declarations now kept
in the root package, and `PostgresMoves` used from `schema`. The
script compares names, so a declaration with a common name
(`payload`, `query`, `instant`) matches where it is not meant; those
matches were read one by one. That no further reference exists is
shown by the test, once the move is made.

### Tests follow their packages

A test class sits in the package of what it tests, an end-to-end test
in the package of its feature. The 66 test files of the root test
package are sorted the same way in the same change.

### How the move is made

- One commit per package, each with a green build: sources with
  `git mv`, imports, the API dump, the modules and examples that
  import the type, KDoc links and the documentation.
- No behaviour changes in these commits, and no signature beyond its
  package.
- No `typealias` and no deprecated copy stays behind in the old
  package.
- The changelog lists the moved types under "Changed", as a table of
  old and new package.

### What stays as it is

- Every signature, apart from the package of its types. Names of
  types, members and parameters are the subject of another decision.
- The tables, their columns and the generated SQL. What the default
  `ErrorDescription` writes into `last_error` changes with the
  package of an exception, see the consequences.
- The modules: `core-java` (`javaapi`), `spring`, `spring-boot`
  (`spring.boot`), `mcp`, `micrometer`, `serialization-jackson`
  (`jackson`) and `postgres-notify` (`notify`) keep their packages and
  change their imports.
- `Pendenz.kt` with its 1 350 lines and its nested `Builder`.
- `TaskStore` and its sub-stores, the dialect, and which of their
  types are public. `ClaimStrategy` in `claim` goes on importing
  `ClaimGroup` and `ClaimedTask` from `store`.
- The core stays one module. A package is no boundary the compiler
  enforces; the test is.

### Tests

- structure: a public declaration added to `worker` fails the test;
- structure: an import from `store.jdbc` in `cycle`, and one from
  `worker` in `store`, each fail the test with the file and the line;
- structure: the sources as they are after the move pass;
- every existing test of the core passes with changed imports only;
- the Java tests of `core-java` compile and pass with changed imports
  only;
- `apiCheck`: the dump differs from today's in package names only,
  shown by comparing the two with the packages removed.

## Rejected alternatives

- **Packages by role**: one for declaring and enqueuing, one for
  operating, one for replacing parts. It follows how the documentation
  is read. Not taken: four types of today belong to more than one
  role, and a feature's types would be spread over two or three
  packages, which is the spread this decision removes.
- **An `internal` tree**: every non-public declaration below
  `io.github.pendenzlib.internal`, the public ones where they are. It
  says in the package name what is no API. Not taken: explicit API
  mode already says it at each declaration, and the code of a feature
  would stay apart from its public types.
- **Moving only the internal files**, with an unchanged API. No
  import of any application changes. Not taken: the 71 types of the
  root package stay one list, which is half of what the stock-take
  found.
- **Several Gradle modules** in place of packages, so that the
  compiler enforces the directions. Not taken: `internal` ends at the
  module, so what the worker shares with the stores would have to
  become public, and the core would no longer be one dependency
  (principle 5).
- **Leaving it**. Nothing breaks, and nothing is wrong with the
  behaviour. Not taken: the cost of a move is at its lowest now and
  rises with every application.

## Consequences

- Every application built against 0.5.0 changes imports: all that use
  a payload mapping, cycles, resources, a claim
  strategy, a listener, an interceptor or a connection provider, and
  all that name `JdbcTaskStore`, `InMemoryTaskStore` or a dialect. A
  queue of JSON task types with default settings imports from the
  root package and from `schema`, as the quick start of the README
  does today.
- The API dump of the core changes in nearly every line; the dumps of
  the modules change where they name a type of the core.
- A Java caller changes the same imports. `PendenzJava` keeps its
  package.
- **The text in `last_error` changes** for the one exception of the
  core that moves and whose name is stored:
  `io.github.pendenzlib.UnsupportedPayloadVersionException: ...`
  becomes
  `io.github.pendenzlib.payload.UnsupportedPayloadVersionException: ...`.
  Rows written before and after the upgrade differ, the view
  `_failures` groups them apart, and a query that filters
  `last_error` by the old name finds the old rows only. An
  application with an `ErrorDescription` of its own decides what it
  writes. The changelog names the text. `LockExpiredException` and
  `OutcomeNotRecordedException` stay in the root package, and their
  texts stay as `docs/guide.md` quotes them.
- **Logger names change** with the classes: `io.github.pendenzlib.Worker`
  becomes `io.github.pendenzlib.worker.Worker`. A logging
  configuration for the prefix `io.github.pendenzlib` goes on working;
  one that names a single class does not.
- `git log --follow` and `git blame -C` are needed to read the history
  of a moved file.
- A new feature gets a package, and the ADR that adds it says which.
- The documentation changes where it shows an import or a qualified
  name; ADR 0030 gets a note.
- This decision does not shorten `Pendenz`, does not change how a
  feature is switched on, and does not reduce the number of files a
  new optional table touches. The stock-take of 2026-12-13 found
  those to weigh more; they need decisions of their own.

## Open decisions

Each with the proposal this draft follows.

1. **The cut.** By feature (proposed); by role; an `internal` tree
   beside an unchanged public layout.
2. **What the root package keeps.** The 30 types listed, the retry
   policy and `WakeUp` among them (proposed); or a package `retry`
   for the six types of the retry policy; or only `Pendenz`,
   `TaskType` and the handler types, with the status model and the
   read model in a package of their own.
3. **Listener and connection.** Two packages, `listener` for what
   is called when something happens to a task and `connection` for
   the connection provider (proposed); or one package `hook` or
   `extension` for both.
4. **A package for two public types.** `schedule` gets one, because
   four files and about 460 lines belong to it (proposed); or it stays
   in the root package, as ADR 0030 argued for the read model.
5. **Where internal code lives.** Beside the public types of its
   feature, with the worker in a package without public types
   (proposed); or everything internal in one tree.
6. **The store.** `store`, `store.jdbc` and `store.memory` (proposed);
   or `store` as it is, with only `PostgresMoves` moved.
7. **Enforcing the directions.** A test of the core that reads the
   sources (proposed); a library for architecture tests, which is a
   new test dependency; or no check.
8. **The tests.** Moved in the same change (proposed); or left flat
   and moved later.
9. **The old names.** Removed at once (proposed); or kept as
   deprecated `typealias` for one release.
10. **The modules.** Keep their packages (proposed); or `core-java`
    mirrors the packages of the core.
11. **An exception whose name is stored.**
    `UnsupportedPayloadVersionException` moves to `payload`, and its
    text in `last_error` changes (proposed); or it stays in the root
    package, so that no stored text changes.
