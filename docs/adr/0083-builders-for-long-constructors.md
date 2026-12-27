# Builders for long constructors

- Status: accepted
- Date: 2026-12-27

## Context

Twelve public types have a builder. ADR 0041 gave one to `TaskType`,
because Java has no named arguments; others followed one at a time. No
rule says when a constructor needs one. detekt reports a constructor
with eight or more parameters (`constructorThreshold: 8`), and the
report is suppressed with "one parameter per ..., by design". The
suppression does not say who calls the constructor.

### Measured before the decision

Counted on 2026-12-27, on `main` at `57c41a2`, by a script over the main
sources; the callers were read from the main and test sources.

Eleven public types have a public constructor with eight or more
parameters and no builder:

| Type | Parameters | Called by |
|---|---|---|
| `TaskSql` | 30 | a dialect |
| `TaskRecord` | 26 | a store; a test of an application |
| `CycleSql` | 25 | a dialect |
| `NewTask` | 17 | the library; a store receives it |
| `ClaimedTask` | 15 | a store |
| `TaskContext` | 13 | the library; a test of an application |
| `CycleRecord` | 13 | a store; a test of an application |
| `JdbcTaskStore` | 11 | the library; an application with a dialect of its own |
| `NewCycle` | 11 | the library; a store receives it |
| `CycleEvent` | 8 | the library; a test of a listener |
| `QueueSchema` | 8 | the library |

Six of them are inconvenient for a caller outside the library:

- **`JdbcTaskStore`.** `docs/concepts.md` names
  `JdbcTaskStore(..., dialect = ...)` as the way to a dialect of one's
  own. Eight parameters are optional. `@JvmOverloads` leaves them out from
  the end only, so a Java caller who wants the `timeoutTable` passes
  the dialect and `null` for each of the six tables in front of it.
- **`TaskContext`.** A test of a `RetryPolicy` builds one. The Java test
  of this repository writes `new TaskContext<>(1L, "greet", 1, null,
  null, 0, "mail-server", null, null, failedAt, failedAt, failedAt)`.
- **`TaskRecord` and `CycleRecord`.** They are what `find` and
  `readTasks`, or `cycles.find` and `cycles.read`, return to the
  application. A test of code that shows or judges a task needs one and
  writes 26 values, of which it needs a few. Derived from the API; no test of
  this repository does it.
- **`TaskSql` and `CycleSql`.** A dialect that changes one statement of
  `PostgresSqlDialect` has to pass all 30 or 25. Two tests of this
  repository do so, each with a private function `with` that lists every
  statement.

## Decision

A public constructor with eight or more parameters that code outside
the library is meant to call has a builder, when such a caller would
leave most of the values out. Six types get one, and a test holds the
rule.

### The rule

- The bound is detekt's, eight parameters.
- "Meant to call" is a constructor that the documentation shows, that a
  test of an application needs, or that a dialect calls.
- "Would leave most out" is judged for that caller: a test that needs a
  task with a status and an error leaves out 21 values of a
  `TaskRecord`; a test of a listener gives six or seven of the eight
  values of a `CycleEvent`.
- A type that only the library or a store creates has none.
- A store goes on calling the constructor, also of a type with a builder.
  It fills every field from a row, and the compiler reports a field that
  is missing.
- The form is that of ADR 0041: required values go to `builder(...)`, one
  setter per optional parameter, `build()` calls the constructor, which
  validates. The constructors stay.

### `JdbcTaskStore`

`JdbcTaskStore.builder(taskTable, connectionProvider, payloadColumns)`,
with the setters `dialect`, `cycleTable`, `limitTable`, `blockTable`,
`rateTable`, `startTable`, `recurrenceTable` and `timeoutTable`.

### `TaskContext`

`TaskContext.builder(id, type, claimedAt)`. `attempt` is 1, `priority` is
0, `dueAt` and `createdAt` are `claimedAt`, everything else is null
unless set.

### `TaskRecord` and `CycleRecord`

`TaskRecord.builder(id, type, status, createdAt)` and
`CycleRecord.builder(id, type, status, createdAt)`. What is not set has
the value of a new row: `runAt` is `createdAt`, `attempts`, `version` and
`priority` are 0, `payloadVersion` is 1, `paused` is false, `payload` and
`provenance` are empty, everything else is null. The builder does not
check that the values fit each other: a `SUCCEEDED` task without a
`finishedAt` is built, as with the constructor.

### `TaskSql` and `CycleSql`

`toBuilder()`, with one setter per statement. There is no `builder()`: a
dialect that writes every statement calls the constructor, so that a
statement it does not have is found by the compiler.

```kotlin
override fun createTaskSql(...): TaskSql =
    PostgresSqlDialect.createTaskSql(...).toBuilder().readBacklog(sql).build()
```

### What stays as it is

- Every constructor and its order of parameters.
- `CycleEvent` keeps its constructor alone, which is public for the test
  of a listener: eight values, of which one or two are null.
- `NewTask`, `ClaimedTask`, `NewCycle` and `QueueSchema` are created by
  the library or a store.
- Internal types. Kotlin callers name the arguments.

### Tests

- In Java: a `JdbcTaskStore` with a `timeoutTable` and nothing else set
  works on a queue; a `rateTable` without a `limitTable` is refused with
  the message of the constructor.
- In Java: the `RetryPolicy` test builds its `TaskContext` with a
  resource and nothing else set.
- In Java: a `TaskRecord` and a `CycleRecord` built with the required
  values and one more have that one and the values of a new row in the
  rest.
- A dialect that replaces one statement through `toBuilder()`: the store
  runs that one, and the others are those of `PostgresSqlDialect`. The
  two private functions `with` are removed.
- A test over the sources, beside `NameRulesTest`: a public class with a
  public constructor of eight parameters and no `Builder` is a finding,
  with seven none. The five types that stay without one are listed in
  the test with the caller as the reason.

## Rejected alternatives

- **A builder for every constructor above the bound.** One rule without
  a list. Not taken: for `NewTask`, `ClaimedTask`, `NewCycle` and
  `QueueSchema` no caller outside a store is known, and each builder is a
  second list of the same fields to maintain.
- **Smaller types instead**, for example one object for the six tables of
  `JdbcTaskStore`. It would shorten the constructor for Kotlin as well.
  Not taken: it breaks every caller, and `QueueSchema` would be close to
  a second form of the same thing.
- **A helper for tests in a module of its own.** It would keep the
  builder of `TaskContext` out of the core. Not taken: a module for one
  type.
- **`copy(...)` on `TaskSql`.** Kotlin callers name the one argument. Not
  taken: from Java it takes 30 positions.

## Consequences

- Public API is added, none is broken: six classes `Builder`, four
  functions `builder` and two `toBuilder`, in `core.api`.
- A new parameter of one of the six types needs a setter as
  well, and a new statement of a dialect one in `TaskSql.Builder`.
- `TaskSql.Builder` has 30 setters and `CycleSql.Builder` 25.
- A `TaskContext` from the builder has equal times unless they are set, so
  a policy that reads the wait of a task sees zero.
- A new public class above the bound fails the build until it has a
  builder or a line with its reason.
- `docs/java.md`, `docs/concepts.md` and `CHANGELOG.md` change.

## Decisions taken with the acceptance (2026-12-27)

The maintainer accepted the ADR with all of its proposals.

1. The bound is eight parameters. Not taken: seven, which adds three
   types counted by hand: `CycleRecurrenceSetting`, `ResourceRateSql`
   and `OperatorMove`.
2. `TaskSql` and `CycleSql` get `toBuilder()`. Not taken: nothing, since
   the interface of a dialect may still break before 1.0; the two tests
   keep their functions.
3. `TaskContext.builder` takes `claimedAt` as required. Not taken: the
   current time as a default, which makes a test depend on the clock.
4. `TaskRecord` and `CycleRecord` get a builder. Not taken: none; an
   application writes a helper for its tests, or reads the record from
   the in-memory store.
5. `NewTask`, `ClaimedTask` and `NewCycle` get none. Not taken: they get
   one too, for the test of a store or a claim strategy of an
   application.
6. `CycleEvent` gets none. Not taken: one, so that the rule needs no
   judgement of how many values a caller leaves out.

## Noted during implementation (2026-12-27)

- `DataSourceConnectionProvider` has `@JvmOverloads` on its constructor,
  which this ADR does not name. `JdbcTaskStore.builder` takes a connection
  provider, and Java had to pass the coroutine dispatcher.
- The setters call their parameter `value`, as those of `TaskType.Builder`.
- The rule is in `ConstructorRules`, a test fixture of the core, and every
  published module has a `ConstructorRulesTest`. It reads primary
  constructors; a long secondary one is not found.
- The bound finds six types on the sources before the change, the six this
  ADR names.
- One more test sets every statement of `TaskSql` and `CycleSql` through
  its setter and reads it back, since a setter that writes the wrong one of
  55 strings compiles.
- The names were read blind. The reader marked setters that carry the name
  of the property they set, `startTable`, `blockTable`, `readBacklog`,
  `move` and `finishedCycles`; they keep it.
