# Builders for long constructors

- Status: proposed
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
| `TaskRecord` | 26 | a store |
| `CycleSql` | 25 | a dialect |
| `NewTask` | 17 | the library; a store receives it |
| `ClaimedTask` | 15 | a store |
| `TaskContext` | 13 | the library; a test of an application |
| `CycleRecord` | 13 | a store |
| `JdbcTaskStore` | 11 | the library; an application with a dialect of its own |
| `NewCycle` | 11 | the library; a store receives it |
| `CycleEvent` | 8 | the library; a test of a listener |
| `QueueSchema` | 8 | the library |

Three of them are inconvenient for a caller outside the library:

- **`JdbcTaskStore`.** `docs/concepts.md` names
  `JdbcTaskStore(..., dialect = ...)` as the way to a dialect of one's
  own. Eight parameters are optional. `@JvmOverloads` leaves them out from
  the end only, so a Java caller who wants the `timeoutTable` passes
  `null` for every table in front of it.
- **`TaskContext`.** A test of a `RetryPolicy` builds one. The Java test
  of this repository writes `new TaskContext<>(1L, "greet", 1, null,
  null, 0, "mail-server", null, null, failedAt, failedAt, failedAt)`.
- **`TaskSql` and `CycleSql`.** A dialect that changes one statement of
  `PostgresSqlDialect` has to pass all 30 or 25. Two tests of this
  repository do so, each with a private function `with` that lists every
  statement.

## Decision

A public constructor with eight or more parameters that code outside
the library is meant to call has a builder. Four types get one, and a
test holds the rule.

### The rule

- The bound is detekt's, eight parameters.
- "Meant to call" is a constructor that the documentation shows, that a
  test of an application needs, or that a dialect calls.
- A type that only the library or a store creates has none. A store
  fills every field from a row, and a field left out by mistake is an
  error of the compiler with the constructor and a silent default with
  a builder.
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
- `CycleEvent` and `QueueSchema`: a test of a listener passes eight
  values, of which one or two are null.
- Internal types. Kotlin callers name the arguments.

### Tests

- In Java: a `JdbcTaskStore` with a `timeoutTable` and nothing else set
  works on a queue; a `rateTable` without a `limitTable` is refused with
  the message of the constructor.
- In Java: the `RetryPolicy` test builds its `TaskContext` with a
  resource and nothing else set.
- A dialect that replaces one statement through `toBuilder()`: the store
  runs that one, and the others are those of `PostgresSqlDialect`. The
  two private functions `with` are removed.
- A test over the sources, beside `NameRulesTest`: a public class with a
  public constructor of eight parameters and no `Builder` is a finding,
  with seven none. The seven types that stay without one are listed in
  the test with the caller as the reason.

## Rejected alternatives

- **A builder for every constructor above the bound.** One rule without
  a list. Not taken: `TaskRecord` and `ClaimedTask` lose the check of the
  compiler for a missing field.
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

- Public API is added, none is broken: four classes `Builder`, two
  functions `builder` and two `toBuilder`, in `core.api`.
- A new optional parameter of one of the four types needs a setter as
  well, and a new statement of a dialect one in `TaskSql.Builder`.
- `TaskSql.Builder` has 30 setters and `CycleSql.Builder` 25.
- A `TaskContext` from the builder has equal times unless they are set, so
  a policy that reads the wait of a task sees zero.
- A new public class above the bound fails the build until it has a
  builder or a line with its reason.
- `docs/java.md`, `docs/concepts.md` and `CHANGELOG.md` change.

## Open decisions

Each with the proposal this draft follows.

1. The bound is eight parameters (proposed). Alternative: seven, which
   adds three types counted by hand: `CycleRecurrenceSetting`,
   `ResourceRateSql` and `OperatorMove`.
2. `TaskSql` and `CycleSql` get `toBuilder()` (proposed). Alternative:
   nothing, since the interface of a dialect may still break before 1.0;
   the two tests keep their functions.
3. `TaskContext.builder` takes `claimedAt` as required (proposed).
   Alternative: the current time as a default, which makes a test depend
   on the clock.
4. Types that a store creates get no builder (proposed). Alternative:
   `TaskRecord` and `ClaimedTask` too, for a store written in Java.
