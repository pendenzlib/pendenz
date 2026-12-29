# The names of fields and local values

- Status: accepted
- Date: 2026-12-29

## Context

ADR 0071 decided how properties, parameters and constants are named,
for every visibility and for local values. ADR 0082 closed gaps for types
and functions. A reading of a few classes found names that leave open what
they hold:

- `MaintenancePass` has two local values `deleted`. Each is an `Int`, the
  number of rows a statement deleted. The word reads as a yes or no as well
  as a count or the deleted rows.
- The fields `store`, `registry`, `options` and `listener` of the same
  class hold a `TaskStore`, a `TaskRegistry`, `WorkerOptions` and a
  `TaskListener`. A line that uses one shows neither the type nor the
  words the type has in front.
- `PollClaimContext.types` holds the names of task types.
- `CycleEvent.type` is a `String`. It is the name of the task type of the
  cycle; the name fits the kind of the event as well.

Some of these names are against a rule that exists: ADR 0071 ends a count
in `Count`, and `CLAUDE.md` gives a field that holds something that does
something the name of its type, which covers `store`, `registry` and
`listener`. `options` is covered by no rule, and `type` follows one:
ADR 0071 lists it as the word for a task type or its name. The column has
been `task_type` all along (ADR 0073).

Nothing checks the rules that exist, for three reasons read from the code:

1. `NameRules` checks two things about a value: that its name is no
   preposition and that it has three letters or more.
2. It reads no local values.
3. The lists `names/<module>.txt` hold types and functions only, and the
   blind reading of ADR 0082 reads the lines of these lists. A new field
   appears in neither.

### Measured before the decision

On 2026-12-29, on `main` at `7f7fce6c`, by a script that matches
declarations by pattern over the main sources of the eight published
modules. "Field" is a parameter of a primary constructor or a property
outside a function.

| Measured | Count |
|---|---|
| parameters of primary constructors | 1,001 |
| other properties, constants among them | 950 |
| local values declared with `val` or `var` | 811 |
| fields named by a role alone (`store`, `options`; the list is below) | 84 + 19 |
| of these, `store` or `registry` among the constructor parameters | 41 |
| constructor parameters `type` or `types` | 44 |
| fields named by a participle or an adjective alone, without `paused` and `enabled` | 10 + 18 |
| parameters of functions named that way | 35 |
| local values named that way | 117 |

**Reading values blind.** A language model without code, KDoc or this
repository, as ADR 0082 describes it, got 99 lines `Class.value: type`
from 24 classes, in two runs. It marked 31 and 22 as unclear.

| Name | First run | Second run |
|---|---|---|
| `CycleEvent.type` | unclear | unclear |
| `deleted` in `deleteExpiredBlocks` | unclear | unclear |
| `MaintenancePass.store`, shown without its type | unclear | unclear |
| `MaintenancePass.registry`, `options`, `listener`, with their types | clear | clear |
| `PollClaimContext.types`, `Set<String>` | clear | clear |

The reader finds what the type does not settle. It does not find
`registry`, because the line shows the type that a use of the field does
not show. It also marked `MaintenancePass.occurrences`, which holds a
planner, and `unlimitedStore`, whose limit is a time limit.

## Decision

A field says of what it is, not only which role it has. A participle
names no value alone. The name of a task type is `taskType`. A test
checks the three rules, and the lists of names hold the fields.

### A field has a word in front of its role

A field is not named by one of these words alone:

- the last words of a type that does something, `NameRules.DOING_WORDS`:
  `store`, `registry`, `listener`, `runner`, `handler` and the others;
- `options`, `properties`, `config`, `context`, `table` and `schema`.

The words in front come from the type: `taskStore`, `taskRegistry`,
`workerOptions`, `taskListener`. Where a class holds two of one type, they
say what tells the two apart. Where the type is a single word, as in
`job: Job`, or says nothing of the thing, as in `table: String`, they say
whose or of what: `workerJob`, `tableName`. The rule goes by the name and not by the
type, so it also holds for a property whose type is inferred.

It does not hold for parameters of functions, whose type stands in the
same signature, nor for local values. It does not hold for
`PendenzProperties.worker` and `metrics`, which are configuration keys.

### A participle or an adjective alone names no value

This holds for fields, parameters of functions and local values. It is
found by the ending `ed` and by the words `first`, `full`, `held`, `last`,
`latest`, `left`, `longest`, `newest`, `next`, `other`, `rest` and `used`.
The name says instead what kind of value it is:

| Held | Form | Example |
|---|---|---|
| a number | the thing and `Count` | `deletedBlockCount` |
| things | the thing in the plural | `claimedTasks` |
| one thing | the thing | `nextTask` |
| yes or no | `is` | `isReplaced` |

Excepted are `paused` and `enabled`, the words of columns; `succeeded`,
`failed` and `cancelled` of `Retention.ByStatus`, which ADR 0071 kept on
purpose; and `proceed`, a verb that names the function an interceptor
calls.

### The name of a task type is `taskType`

A field that holds a task type or its name is `taskType`, and one that
holds several is `taskTypes`. A parameter of a function that holds the name
as a `String`, or several names, follows. The rule goes by the declared
type: `String`, `TaskType` and a collection of either. A `type: Class<T>`,
as `LazyBean` of the starter has, is no task type and stays. So does
`type`:

- in six types, where it reads as the type of the task: `TaskRecord`,
  `ClaimedTask`, `NewTask`, `InMemoryRow`, `TaskContext` and `TaskQuery`,
  with their builders and the functions `builder(type, ...)` that create
  these. The test holds the list; another type that is about tasks, such as
  `ClaimRequest` or `EnqueueRequest`, is not on it;
- in the column mappings (`TaskColumnMapping.type`), whose class names the
  subject and whose value is `task_type`;
- for a parameter of a function declared as a `TaskType` or a collection of
  them.

This replaces the line for `type` in the table of ADR 0071, and three
renames noted there: `EnqueueGate.allows(type)`,
`UnsupportedPayloadVersionException.type` and `TaskRegistration.type`
become `taskType` again.

The default column names, configuration keys, metrics and the fields of the
MCP tools do not change.

### The lists of names hold the fields

`names/<module>.txt` gets a line per field, with the type where the source
declares it: `MaintenancePass.taskRegistry: TaskRegistry<ID>`. Constants
and overrides are left out. The blind reading of ADR 0082 then covers them
without a further rule, since it reads the lines a change adds.

Local values are not listed. The participle rule and the reviews
cover them.

### Names that change

The reported ones:

| Today | New |
|---|---|
| `MaintenancePass.unlimitedStore`, `store` | `storeWithoutTimeLimit`, `taskStore` |
| `MaintenancePass.registry`, `options`, `listener` | `taskRegistry`, `workerOptions`, `taskListener` |
| `MaintenancePass.occurrences` | `occurrencePlanner` |
| `deleted` in `deleteExpiredBlocks`, `deleteOldResourceStarts` | `deletedBlockCount`, `deletedStartCount` |
| `cleared` in `unlockExpiredCancelled` | `clearedLockCount` |
| `removed`, `total` in `applyRetention`, `removeInBatches` | `removedTaskCount`; `removedRowCount`, `totalRemovedRowCount` |
| `PollClaimContext.store`, `types`, `resources` | `taskStore`, `taskTypes`, `resourceState` |

Public properties and parameters of public constructors:

| Today | New |
|---|---|
| `type` of `CycleEvent`, `CycleRecord`, `NewCycle`, `DueCycle`, `CalledOffCycle`, `FinishedCycle`, `CycleRecurrenceSetting` | `taskType` |
| `type` of `Backlog`, `ClaimGroup`, `EnqueueRequest`, `ExecutionTimeoutSetting`, `OperatorMove`, `PauseSetting`, `ScheduleState`, `UnsupportedPayloadVersionException` | `taskType` |
| `type` of `TaskRegistration` and `ScheduleRegistration` in the starter | `taskType` |
| `CycleQuery.types`, `ClaimRequest.types` | `taskTypes` |
| `EnqueueRequest.options` | `enqueueOptions` |
| `Pendenz.schema` | `queueSchema` |
| `TaskResultConfig.codec`, `validator` | `resultCodec`, `resultValidator` |
| `SchemaFinding.table` | `tableName` |
| `JsonPayloadMapping(codec)`, `JdbcTaskStore(dialect)`, `PendenzMetrics(registry)` | `payloadCodec`, `sqlDialect`, `meterRegistry` |

Parameters `type` or `types` of public functions that hold names, 33
functions, become `taskType` or `taskTypes`:

| Where | Functions |
|---|---|
| `TaskListener` | `onEnqueued`, `onHeld`, `onRetentionApplied` |
| `EnqueueGate`, `WorkerWakeUpStrategy` | `allows`; `await` |
| `ClaimRequest` | `getBatchSizeOf` |
| `Pendenz`, `PendenzJava` | `removeExecutionTimeout` |
| `CycleService`, `CyclesJava` | `removeRecurrence` |
| `PauseService`, `PausesJava` | `resumeType` |
| `CycleRecord` | `builder` |
| `TaskStore` | `claim`, `readDueGroups`, `lockTasksWithExpiredLock`, `deleteFinished` and `archiveFinished` with two overloads each |
| `CycleStore`, `NewCycle` | `readDueCycles`, `deleteFinishedCycles`, `findNewestCycle`, `findLatestCycleEnd`; `started` |
| `CycleRecurrenceStore` | `removeRecurrence`, `readTypesWithoutOpenCycle`, `lockEnabledRecurrence`, `runExclusivePlanning` |
| `ExecutionTimeoutStore` | `setTimeout`, `removeTimeout` |
| `PauseStore` | `pause`, `resume` |

`toString()` prints the name of the property, as ADR 0071 has it. Of the 14
that print `type=`, those of `TaskRecord` and `TaskContext` stay and 12
print `taskType=`.

The setters of the builders keep their names, as ADR 0071 decided. The
other names are not public. They are chosen during the implementation and
recorded here.

### What stays as it is

- Behaviour, statements, the schema and the text of log entries, apart from
  a `toString()` that one prints.
- `clock`, `log`, `id`, `now` and `sql`.
- `total`, `limit`, `result` and other nouns a reader may find too short
  are left to the reviews.
- The parameters of lambdas and destructured values are not read by the
  test, for the reason ADR 0071 gives.
- A name that is wrong in another way is found by no test:
  `MaintenancePass.occurrences`, which holds a planner, and
  `PollClaimContext.resources`, which holds a state, pass every rule above.
  The blind reading marked the first in both runs and the second in one.
- A count declared without its type is found only when it is named by a
  participle.

### Tests

- `NameRulesTest`, cases in `core`:
  - a constructor parameter `store`, a property `store` with an inferred
    type: one finding each; `taskStore`: none; a function parameter
    `store`: none;
  - a local value `deleted`, a parameter `claimed`, a field `next`: one
    finding each; `deletedBlockCount`, `paused`, `proceed`: none;
  - a field `type` in a class that is no task: one finding; in
    `TaskRecord`, in its builder and in a column mapping: none; in
    `ClaimRequest`: one; `type: Class<T>`: none; a parameter `type: String`
    or `types: Set<String>`: one; `type: TaskType<P>`: none.
- `NameList`: a field with and without a declared type gives a line; a
  constant, an override and a local value give none; a changed type is a
  difference.
- The sources of each published module as they are: no finding.
- Run on the sources before the renames, the rules report the names of the
  first section.
- `core-java` reads `getTaskType()` of a `CycleEvent`.
- `apiCheck` differs in the names of the second table and in nothing else;
  parameter names are not in the dump.

## Rejected alternatives

- **Rename what was reported and change no rule.** Not taken: `store` and
  `registry` are 41 constructor parameters, and the rule against them
  exists without a check.
- **The full name of the type for every field.** One rule without a list
  of words. Not taken: `failureLogLimiter: FailureLogLimiter` reads well,
  `beanFactory: ListableBeanFactory` gains nothing from the longer form,
  and `resource: String` has no type to take a name from.
- **The rule for parameters of functions as well.** Not taken: 30
  parameters are named by a word of `DOING_WORDS` alone, and each has its
  type in the signature a few lines above its use.
- **`type` becomes `taskType` everywhere.** One word without exceptions.
  Not taken: `task.type` and `enqueue(type, payload)` are read with the
  word that settles them.
- **`type` stays, and the KDoc explains it.** Not taken: a use of the
  field shows no KDoc.
- **The blind reading alone.** Not taken: it accepted `registry`,
  `options` and `listener` in both runs.
- **Local values in the lists.** Not taken: 811 lines that change with the
  body of a function.

## Consequences

- **An application** changes the public names of the second table: in
  Kotlin the property, in Java the getter, `getType()` to `getTaskType()`.
  Until 1.0 a break is expected; the changelog lists them.
- **A custom store** that fills `NewCycle`, `DueCycle` or `ClaimGroup` by
  named argument renames it.
- **A listener, an enqueue gate, a wake-up strategy or a store** of an
  application in Kotlin that overrides one of the 33 functions renames the
  parameter, or keeps it and gets a warning of the compiler, which is a
  build failure where warnings are errors. A caller that passes `type` by
  name renames it. In Java nothing changes. Derived from the language.
- **Text that an application reads from a `toString()`** has `taskType=`
  for 12 types.
- **JSON** that an application writes from these objects by reflection
  changes its key `type`. The library writes none itself.
- **The lists of names** grow from 1,570 lines to at most about 3,500.
  A change that adds a field changes a list, and more branches conflict in
  one.
- **The check for participles goes by the ending.** Another word that ends
  in `ed` is reported and has to be excepted in the test. Among the names
  measured, `proceed` is the only one.
- **Lines get longer** and are wrapped where they pass 120 characters.
- **Documents**: a note at ADR 0071; `CLAUDE.md`, section "Names"; the
  skills `name-review`, `adr-implement` and `implementation-review`; the
  README and the guides follow the public names; `CHANGELOG.md`.

## Decisions taken with the acceptance (2026-12-29)

The maintainer accepted the ADR with all of its proposals.

1. A field named by a role alone is a finding. Not taken: only where the
   class has two fields of that role.
2. The rule does not hold for parameters of functions. Not taken: it does,
   which adds the 30 and those named `options`, `context`, `table` or
   `schema`.
3. `type` becomes `taskType` outside the six listed types, for fields and
   for parameters that hold a name. Not taken: only in the types of a
   cycle; fields only, so that no overridden function changes; everywhere.
4. A participle alone is a finding for local values too. Not taken: only
   for fields and parameters, which leaves out `deleted`.
5. The lists of names hold the fields. Not taken: a second file per module,
   so that types and functions stay readable alone.
6. The names in the tables are taken as listed, and those that are not
   public are chosen during the implementation. Not taken: the full list is
   accepted first.

## Noted during implementation

Deviations and additions:

- The parameter of `equals(other: Any?)` is excepted from the rule for
  participles and adjectives. The standard library names it.
- The rules reported 418 names on the sources before the renames, eight of
  them that parameter of `equals`. All names of the report that led to
  this ADR are among them.
- `unlimitedStore` is `storeWithoutTimeLimit` in every class that holds
  one, not in `MaintenancePass` alone.

Names chosen without asking:

- Values that hold an SQL fragment end in `Sql`, a mapping or list of
  column names in `Columns`: `setPayloadSql`, `statusColumn`,
  `taskColumns`.
- A map says its key: `registrationByTaskType`, `scheduleByCreator`,
  `regexByPattern`.
- The outcome in `OutcomeNotRecordedException` is `intendedOutcome`, the
  failure behind it `databaseFailure`; the status before a move is
  `previousStatus` throughout.

The blind reading of the 1,623 field lines marked 231. Of these

- about 80 internal names were changed, among them the ones whose name
  and type disagreed: `SchemaCheckInput.expiredLockText`, a number, is
  `expiredLockTextLength`, and `JdbcCycleStore.task`, a column mapping,
  is `taskColumns`. A second reading of the changed lines guessed their
  meaning, apart from two that were changed again;
- the public names stay. They are words this project explains in
  `docs/concepts.md` or that an earlier ADR fixed, such as `lane`,
  `preview`, `awaitedPredecessorEnd`, `clockTolerance` and
  `refusedWriteRetryPeriod`, and the names of the statements in `TaskSql`
  and `CycleSql`;
- the other internal names stay because the type or the class settles the
  doubt for a reader of the source, such as `cyclePass: CyclePass`, whose
  type the list cannot show where it is inferred.

Found and not changed:

- The reader was asked for the unclear lines only. A name it guesses wrong
  with confidence is not among the 231.
- `ExpectedTable.statuses`, `times` and `intervals` hold names of columns.
  The longer names take `createExpectedTables` over the length detekt
  allows, and splitting it is another change.
- Local values are read by the test for participles alone. `rows`,
  `result` and similar short names were not reviewed one by one.

## Noted in the review of the implementation (2026-12-29)

- The rule for participles went by the ending `ed` and so refused nouns and
  numbers such as `seed`, `speed` and `hundred`. No name of the sources was
  affected. `feed`, `hundred`, `need`, `seed` and `speed` are excepted; the
  list is `NameRules.NOUNS_IN_ED`.
- `docs/concepts.md` still called the property of `CycleQuery` `types`.
