# The names of fields and local values

- Status: proposed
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
say what tells the two apart. The rule goes by the name and not by the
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
as a `String` follows. `type` stays:

- in a type that is one task, or that asks for tasks, where it reads as
  the type of the task: `TaskRecord`, `ClaimedTask`, `NewTask`,
  `InMemoryRow`, `TaskContext` and `TaskQuery`;
- in the column mappings (`TaskColumnMapping.type`), whose class names the
  subject and whose value is `task_type`;
- for a parameter of a function declared as a `TaskType`.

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

The setters of the builders keep their names, as ADR 0071 decided. The
other names are not public. They are chosen during the implementation and
recorded here.

### What stays as it is

- Behaviour, statements, the schema and the text of log entries.
- `clock`, `log`, `id`, `now` and `sql`.
- `total`, `limit`, `result` and other nouns a reader may find too short
  are left to the reviews.
- The parameters of lambdas and destructured values are not read by the
  test, for the reason ADR 0071 gives.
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
    `TaskRecord` and in a column mapping: none; a parameter
    `type: String`: one; `type: TaskType<P>`: none.
- `NameList`: a field with and without a declared type gives a line; a
  constant, an override and a local value give none; a changed type is a
  difference.
- The sources of each published module as they are: no finding.
- Run on the sources before the renames, the rules report the names of the
  first section.
- `core-java` reads `getTaskType()` of a `CycleEvent`.
- `apiCheck` differs in the names of the second table and in nothing else.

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

## Open decisions

Each with the proposal this draft follows.

1. A field named by a role alone is a finding (proposed). Alternative: only
   where the class has two fields of that role.
2. The rule does not hold for parameters of functions (proposed).
   Alternative: it does, which adds the 30 and those named `options`,
   `context`, `table` or `schema`.
3. `type` becomes `taskType` in every type that is no task (proposed).
   Alternatives: only in the types of a cycle; everywhere.
4. A participle alone is a finding for local values too (proposed).
   Alternative: only for fields and parameters, which leaves out
   `deleted`.
5. The lists of names hold the fields (proposed). Alternative: a second
   file per module, so that types and functions stay readable alone.
6. The names in the tables are taken as listed, and those that are not
   public are chosen during the implementation (proposed). Alternative: the
   full list is accepted first.
