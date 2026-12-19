# The names of properties, parameters and constants

- Status: proposed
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
  `to`, the private `who` and `why`, and `all`, the list of column
  names of a mapping.
- **Abbreviations.** `tx` for the transaction in every function of
  the store interfaces, and in the classes that write SQL text `c`,
  `t`, `ct`, `cc`, `lt`, `bt`, `rt`, `st`, `fn` and `pg`.

### Read from the code before the decision

On 2026-12-19, at commit `6294f9c`, by a script over the main sources
of the eight published modules. The script matches declarations by
pattern; it does not parse Kotlin, and it takes a constructor
parameter with `val` for a property. Nothing here is measured at
runtime.

- 1409 declarations of a property outside a function body: 614
  public, 564 private, 231 in internal types or internal themselves.
- 29 of them are declared `Boolean`, under 21 names; 4 of the names
  begin with `is`.
- 61 are declared `Instant`, under 21 names; 60 are declared
  `Duration`, under 38 names.
- 886 parameters of public functions, under 158 names. `tx` is the
  second most frequent with 75, after `type` with 76.
- Names of one or two letters among properties and local variables:
  `c` 22 times, `t` 18, `ct` 5, `cc` 4, `at` 5, `to` 3, `s` 2, and
  one each of `f`, `fn`, `i`, `lt`, `bt`, `rt`, `st`, `tx`, `pg`.
- 155 names in upper case.
- Type parameters: `ID` 138 times, `P` 104, `T` 40, `R` 19.
- 93 public properties of the types that hold SQL text
  (`TaskSql`, `CycleSql` and five more) are named after the function
  of the store they serve: `insertCycle`, `dueCycles`, `setLimit`.

Which of the names are also the name of a column was not counted;
the mappings (`TaskColumns` and seven more) declare them.

## Decision

A property, a parameter or a constant is named by a noun phrase that
says what the value is to a reader who sees the name alone. A name
says of what kind the value is where the kind is yes or no, a point
in time, a length of time or a count. The names that do not fit are
changed together with those of ADR 0070, in one pass over each
package.

### The rules hold for every visibility

Public, internal and private names and local variables follow the
same rules. Three short forms stay for local use: `it` in a lambda of
one line, `e` for the exception of a `catch`, and `i` for an index.

### A name that is a column is not changed here

The mappings give every column a name the queue knows it by: `runAt`,
`lockedUntil`, `createdBy`, `paused`, `enabled`, `every`, `per`. The
same word is the property of the record, the setter of the mapping's
builder, the default name of the column in snake case and the word
of the guide and of the SQL recipes. Such a name is changed only
together with the default name of its column, and that is a decision
about the schema (principle 8), not about the code. The rules below
are for every other name, and for the name of a column that is new.

### The words in a name

- **They answer "of what".** `archiveTable`, not `table`;
  `columnNames`, not `all`; `fromStatus` and `toStatus`, not `from`
  and `to`.
- **No preposition and no question word alone**: `from`, `to`, `at`,
  `until`, `after`, `before`, `who`, `why`.
- **No abbreviation.** `transaction`, not `tx`; `columns`, not `c`;
  `table`, not `t`. The short words that stay are those a reader
  knows as words: `id`, `sql`, `ddl`, `json`, `uuid`, `key`, `now`.
- **One word for one thing.** The words with a fixed meaning:

| Word | Meaning |
|---|---|
| `type` | a `TaskType`, or its name in a record, an event or a statement |
| `createdBy` | who created the task or the cycle, as stored |
| `actor` | who runs the operation at hand |
| `reason` | the text somebody gave for a hold, a cancellation, a deferral |
| `resource` | the name of a resource |
| `transaction` | a `StoreTransaction` |
| `connection` | a JDBC connection |
| `now` | the time of the queue's clock that the caller read once and passes on |
| `block`, `action` | a function to run: `block` returns a value, `action` returns nothing |
| `value` | the one parameter of a setter |

### Names by the kind of value

| Kind | Form | Examples |
|---|---|---|
| yes or no | `is`, `has`, `can`, `was`, `should`, or a verb in the third person | `isUsable`, `wasReplaced`, `runsQueries` |
| a point in time | ends in `At`, `Until`, `Before` or `After` | `retryAt`, `unavailableUntil`, `nextRunAt`, `finishedBefore` |
| a length of time | ends in `Interval`, `Timeout`, `Delay`, `Period`, `Tolerance` or `Window` | `pollInterval`, `retentionPeriod` |
| a count | ends in `Count`, or begins with `max` or `min` for a bound | `taskCount`, `heldCount`, `maxAttempts` |
| several of a thing | the plural of the thing | `payloadColumns`, `interceptors` |
| a map | the value, `By`, the key | `batchSizeByType` |
| a function | a verb, or `block` or `action` | `rewrite`, `block` |
| SQL or DDL text | ends in `Sql` or `Ddl` | `resourceSql` |

The 93 properties of the types that hold the statements of a store
are the exception to the last line: each has the name of the store
function it serves, read with its type (`CycleSql.insertCycle`), and
follows that function when ADR 0070 renames it.

### Constants and type parameters

- A constant is a noun phrase in upper case with underscores that
  says of what: `DEFAULT_POLL_INTERVAL`, `MAX_ACTOR_LENGTH`. A default
  begins with `DEFAULT_`, a bound with `MAX_` or `MIN_`.
- An instance kept on the companion object of its type reads with
  the type, as a function that creates the type does:
  `HoldOnEnqueueRule.NEVER`, `AgentErrorTextFilter.NOTHING`.
- Type parameters keep four names with one meaning each: `ID` the
  type of the id of a queue, `P` the payload of a task type, `R` the
  result of a task, `T` anything else.

### The public properties that change

Not columns, and not already in ADR 0070.

| Today | New | Why |
|---|---|---|
| `OperatorMove.from`, `to` | `fromStatus`, `toStatus` | a preposition alone |
| `CycleEvent.from`, `to` | `fromStatus`, `toStatus` | as above |
| `CycleEvent.tasks`, `held` | `taskCount`, `heldCount` | counts |
| `FinishedCycle.failed` | `failedCount` | a count |
| `RetryLaterException.at` | `retryAt` | a preposition alone |
| `ResourceUnavailableException.until` | `unavailableUntil` | as above |
| `Retention.Delete.after`, `Retention.Archive.after` | `retentionPeriod` | a length of time named by a preposition |
| `Retention.Archive.table` | `archiveTable` | of what |
| `ScheduleState.next` | `nextRunAt` | a point in time |
| `ScheduleState.latest` | `latestOccurrence` | of what |
| `WorkerOptions.refusedWriteRetry`, `TaskType.refusedWriteRetry`, their setters | `refusedWriteRetryPeriod` | a length of time |
| `ExecutionTimeoutSetting.usable` | `isUsable` | yes or no |
| `InsertedTask.replaced` | `wasReplaced` | as above |
| `NewTask.replaceWaiting` | `shouldReplaceWaiting` | as above |
| `all` on the eight mappings | `columnNames` | of what |

### The public parameters that change

| Today | New | Where |
|---|---|---|
| `tx` | `transaction` | 75 parameters of the store interfaces |
| `from`, `to` | `fromStatus`, `toStatus` | the functions of the two status transition objects and of the stores that take two statuses |
| `after` | `retentionPeriod` | `Retention.delete`, `Retention.archive` |
| `table` beside `after` | `archiveTable` | `Retention.archive` |

The other parameters of public functions, 158 names in all, are read
against the rules while the decision is implemented, and the list of
old and new names is added to this ADR under "Noted during
implementation".

### How the rules are kept

- **CLAUDE.md** gets the rules in short under "Code", beside those
  of ADR 0070.
- **`NameRulesTest`** of ADR 0070 gets two checks that can be stated
  exactly: no property and no parameter is named by a preposition or
  a question word of the list above alone, and none has one or two
  letters apart from `id`, `it`, `e` and `i`.
- **The skills** `adr-draft`, `adr-implement`, `implementation-review`
  and `name-review` ask the questions of this decision with those of
  ADR 0070: of what, which kind of value, which word of the table.

### What stays as it is

- Behaviour, as in ADR 0070.
- Every name that is a column, and with it the default names of the
  columns, the generated views and functions and the SQL recipes.
- The property names of `PendenzProperties`: they are the keys of
  the configuration (`schemaCheck` is `pendenz.schema-check`).
- The attributes of the options types that ADR 0063 named (`lane`,
  `priority`, `idempotencyKey`, `correlationId`, `runAt`).
- `now`, `id`, `type`, `actor`, `reason`: short, and each with one
  meaning in the table.
- Packages. ADR 0062 named them.

### Tests

- `NameRulesTest`:
  - the sources as they are: no finding;
  - a sample with a property `from`: one finding; `fromStatus`: none;
  - a sample with a parameter `tx`: one finding; `id`: none;
  - a sample with a lambda parameter `it` and a `catch (e: ...)`:
    none.
- `apiCheck` differs from the dump after ADR 0070 in the getters of
  the first table and in nothing else; parameter names are not in the
  dump.
- A test in Java under `core-java` reads `isUsable()`,
  `wasReplaced()` and `getRetryAt()`, as proof of the getter names.
- The tests of every module pass with no change but the names.

## Rejected alternatives

- **Leave parameters and properties to the review of each change.**
  No rules to keep. Not taken: the forms above came about under
  reviews, and a reviewer has no list to hold a name against.
- **Rename the columns with the rest**, so that one rule holds for
  every name. Not taken here: the default name of a column is in the
  tables of applications and in their SQL; that needs its own
  decision with a way to keep an existing table.
- **`is` for every yes and no, without `was` and `should`.** One
  form. Not taken: `isReplaced` would say the task is replaced, when
  the insert replaced another one.
- **Keep `tx`.** It is short and stands in 75 signatures. Not taken:
  it is the one abbreviation in the public API, and the rule against
  abbreviations would begin with an exception.
- **Hungarian marks for the kind** (`runAtInstant`, `pollDuration`).
  Not taken: the type says that already; the ending says what the
  point or the length is for.

## Consequences

- **An application in Kotlin** that passes one of the renamed
  parameters by name changes the name. **An application in Java**
  changes the getters of the first table: `getAt()` becomes
  `getRetryAt()`, `getUsable()` becomes `isUsable()`.
- **A custom store** renames `tx` in every function it overrides, or
  keeps it and gets a warning of the compiler for each; with warnings
  as errors that is a build failure.
- **One pass, one break.** The decision is implemented together with
  ADR 0070, so that a file is changed once and the changelog has one
  table of old and new names.
- **Names get longer** where a preposition or an abbreviation stood.
- **Documents**: the guide, the Java page, the recipes where they
  name a property, and the changelog follow.
- Nothing gets slower or larger.

## Open decisions

Each with the proposal this draft follows.

1. The rules hold for every visibility and for local variables, with
   `it`, `e` and `i` (proposed). Alternative: public names only.
2. A name that is a column is not changed (proposed). Alternative:
   it follows the rules, and the default name of the column with it.
3. A yes or no begins with `is`, `has`, `can`, `was` or `should`, or
   is a verb in the third person (proposed). Alternative: the
   adjective alone stays allowed (`usable`, `paused`).
4. A point in time and a length of time end in one of the listed
   words (proposed). Alternative: no fixed endings.
5. `tx` becomes `transaction` (proposed). Alternative: `tx` stays as
   the one abbreviation.
6. `from` and `to` of an event become `fromStatus` and `toStatus`
   (proposed). Alternative: `previousStatus` and `status`.
7. The properties of the types that hold SQL text keep the name of
   their store function (proposed). Alternative: each ends in `Sql`.
8. `NameRulesTest` checks the two exact forms (proposed).
   Alternative: the reviews alone.
9. The names that are not public, and the parameters not in the
   table, are chosen during the implementation and listed afterwards
   (proposed). Alternative: the full list is decided before.
