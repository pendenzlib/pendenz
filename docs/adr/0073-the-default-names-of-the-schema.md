# The default names of the schema

- Status: accepted
- Date: 2026-12-22

## Context

An application maps the concepts of the queue onto its own tables and
columns (principle 2). Where it maps nothing, the queue uses default
names: `pendenz_task`, `run_at`, `locked_until`. The DDL the library
generates uses them too, and so do the generated views and functions
(principle 3), the guide and the SQL recipes. From 1.0 on these names
are a versioned public API (principle 8).

ADR 0071 kept every name that carries a column. Its section "A name
that carries a column is not changed here" leaves a column word to "a
decision about the schema (principle 8), not about the code". Its
decision 2 named the alternative "the columns follow the rules, and
their default names with them", which was not taken. This ADR takes
it for four columns, and so changes decision 2 of ADR 0071 for the
words `startsAfter`, `startsAfterEnd`, `every` and `per`. It also
renames the type `PredecessorEnd`, which ADR 0070 kept.

The words of the code follow the column:
`CycleColumnMapping.startsAfter`, `PlanOptions.startsAfter`,
`CycleRecurrence.afterEnd(every)`, `ResourceRate.per`. A column word
that breaks the rules of ADR 0071 therefore keeps a name in the code
that breaks them too.

ADR 0072 decides the names of keys, meters and tools; this ADR the
names in the schema.

### Read from the code before the decision

Read on 2026-12-22 at `876c52b`.

**Tables and columns.** Eight tables have a default name, each
`pendenz_` and a noun in the singular: `pendenz_task`, `pendenz_cycle`,
`pendenz_resource_limit`, `pendenz_resource_block`,
`pendenz_resource_rate`, `pendenz_resource_start`,
`pendenz_cycle_recurrence`, `pendenz_execution_timeout`. Their column
mappings have 57 default column names: 25 on the task table, 13 on
the cycle table, 2, 4, 3, 2, 6 and 2 on the others. In v0.5.0 were the
task, cycle and resource limit tables, with 24 columns on the task
table (`approved_by` and `approved_at` among them, which ADR 0054
replaced by `resumed_by`, `resumed_at` and `status_reason`), 8 on the
cycle table and 2 on the limit table. The other five tables and the
cycle columns of the plan (`starts_at`, `starts_after`,
`starts_after_end`, `started_at`, `paused`) are new in 0.6.

**Generated objects.** Named after the task table: the views
`_failures`, `_stuck` and `_on_hold`; the functions `_restart`,
`_complete`, `_hold`, `_resume` and `_cancel`; the trigger and its
function `_notify`; nine indexes ending in `_idx`. Named after the
cycle table: the view `_progress`, the function `_cancel` and the
index `_planned_idx`; after the start table, `_started_idx`. The
notification channel is `pendenz_` and the table name. In v0.5.0 the
generated SQL had the functions `_approve`, `_decline`,
`_quarantine` and the view `_needs_human`, which 0.6 has already
removed (ADR 0054).

**Columns of the views** that are computed:

| View | Columns the view computes |
|---|---|
| `_failures` | `tasks`, `first_failed`, `last_failed` |
| `_stuck` | `expired_for` |
| `_progress` | `tasks`, one count per status (`pending`, `scheduled`, `on_hold`, `running`, `succeeded`, `failed`, `cancelled`), `oldest_pending`, `newest_finished` |

These columns were in v0.5.0, with one difference: v0.5.0 had ten
statuses, so its `_progress` had `awaiting_approval`, `retry_pending`,
`rejected` and `quarantined`, and no `on_hold`. Version 0.6 has
already changed the columns of `_progress` and the grouping of
`_failures`, which now has `status_reason`.

**What breaks the rules of ADR 0071.**

- `starts_after` holds the id of the cycle a planned cycle waits for.
  It stands beside `starts_at`, which holds a time, and reads as one.
  `starts_after_end` holds the name of a `PredecessorEnd`: which end
  of that cycle lets the planned one start, `FINISHED` or `ANY`
  (finished or cancelled). Neither the column nor the type says that
  the value is a condition the cycle waits for.
- `every` on the recurrence table holds a length of time, the time
  between the end of one cycle and the start of the next, or with an
  `anchor` between two starts. `per` on the rate table holds the
  length of time in which at most `max_starts` runs may start. Both
  are a preposition or a quantifier alone; a length of time ends in a
  word such as `interval` or `period`.
- In the views, `tasks` is a count, `first_failed`, `last_failed`,
  `oldest_pending` and `newest_finished` are points in time,
  `expired_for` is a length of time named by a preposition, and the
  seven status columns are counts.

### Measured before the decision

On 2026-12-22, PostgreSQL 17 (`postgres:17-alpine` in Docker, psql):
a table with columns named `interval` and `period`, of type
`interval`, takes `CREATE TABLE`, `INSERT`, `SELECT interval FROM r`,
`WHERE interval > interval '1 hour'`, `ORDER BY interval` and
`UPDATE r SET interval = ...` without quotes. `interval` is a keyword
of PostgreSQL that may name a column; the generated SQL quotes every
column anyway. `window` is a reserved keyword
(`pg_get_keywords()`); `CREATE TABLE r (window interval)` fails with
a syntax error, `rate_window` is taken.

On the same day and version, a view over a table whose column
`starts_after` is renamed to `predecessor_id`: the view goes on
working and keeps its own column name (`predecessor_id AS
starts_after`). `CREATE OR REPLACE VIEW` with the new column names
fails with "cannot change name of view column". `ALTER VIEW ... RENAME
COLUMN` takes the new name, and `CREATE OR REPLACE VIEW` then passes.

## Decision

A default name in the schema follows the word rules of ADR 0071, in
lower case with underscores. Four columns and the computed columns of
three views change; the tables, the other columns and the generated
objects keep their names.

### The rules for a name in the schema

- A table is `pendenz_` and a noun in the singular, as today.
- A column has the word of its concept in snake_case: `run_at` for
  `runAt`. Its form follows the kind of its value as ADR 0071 gives
  it, with two differences:
  - a yes or no is an adjective or a participle without `is_`
    (`paused`, `enabled`), since a column has no Java getter, which
    was the reason for `is` in ADR 0071;
  - the id of another row is the name of that row and `_id`
    (`parent_id`).
- A count ends in `_count`, begins with `max_`, or is a known word for
  a number, as ADR 0071 has it: `attempts`, `priority`, `version`.
- A computed column of a view follows the same forms.
- A view is named after its table and the rows it shows, a function
  after its table and a verb, as today.

### The names that change

| Table or view | Old | New | Rule |
|---|---|---|---|
| cycle | `starts_after` | `predecessor_id` | the id of another row |
| cycle | `starts_after_end` | `awaited_predecessor_end` | what the cycle waits for |
| cycle recurrence | `every` | `interval` | a length of time |
| resource rate | `per` | `period` | a length of time |
| `_failures`, `_progress` | `tasks` | `task_count` | a count |
| `_failures` | `first_failed`, `last_failed` | `first_failed_at`, `last_failed_at` | a point in time |
| `_stuck` | `expired_for` | `lock_overdue_duration` | a time that was measured, and of what |
| `_progress` | `pending` and the six other status counts | `pending_count` and so on | a count |
| `_progress` | `oldest_pending` | `oldest_due_at` | a point in time; near to `Backlog.oldestDueAt`, see below |
| `_progress` | `newest_finished` | `last_finished_at` | a point in time |

The four columns are new in 0.6; the columns of the views were in
v0.5.0, except `on_hold`. `_progress` also shows `starts_after` and
`starts_after_end` of the cycle table, which change with the table.

`oldest_due_at` is the run time of the `PENDING` task of the cycle
that has waited longest. `Backlog.oldestDueAt` also counts a
`SCHEDULED` task whose run time has passed and that no poll has
promoted yet. The two differ until the next poll promotes the task,
and for longer where no worker polls. The view keeps what it computes;
its KDoc and the recipe name the difference.

The words of the code follow the columns, as ADR 0071 requires:

- `startsAfter` becomes `predecessorId` and `startsAfterEnd` becomes
  `awaitedPredecessorEnd`: the properties of `CycleColumnMapping`,
  `PlanOptions` and their builders with the setters, of `CycleRecord`
  and `NewCycle`, and the parameters of `CycleService.replan`, of
  `CyclesJava` and of `CycleStore.replanCycle`. `CycleService.plan`
  takes `PlanOptions`.
- The parameter `end` of `Pendenz.Builder.cycleAfter` and of
  `PendenzJava.Builder.cycleAfter` becomes `awaitedPredecessorEnd`. The
  list accepted with ADR 0071 has it as `startsAfterEnd`; the code
  still says `end`.
- The type `PredecessorEnd` becomes `AwaitedPredecessorEnd`, the
  name of its column; its values `FINISHED` and `ANY` stay.
- `every` becomes `interval`: `CycleRecurrenceColumnMapping`,
  `CycleRecurrence.AfterEnd`, `CycleRecurrenceSetting` with its
  constructor, and the parameter of `CycleRecurrence.afterEnd`, as
  `atInterval(interval, anchor)` already has it.
  `CycleRecurrenceSetting.isEveryCalendarBased` becomes
  `isIntervalCalendarBased`. `Schedule.every(...)` is a function that
  carries no column and stays.
- `per` becomes `period`: `ResourceRateColumnMapping`, `ResourceRate`,
  and the parameters of `ResourceService.setRate`, of `ResourcesJava`
  and of `TaskResourceAssignment.fixed` and `fromPayload` with the
  constructors of `Fixed` and `FromPayload`.
- The public constants for the result columns of a dialect follow,
  with their values: `CycleRecurrenceSql.EVERY_MILLIS_ALIAS` and
  `EVERY_MONTHS_ALIAS` become `INTERVAL_MILLIS_ALIAS` and
  `INTERVAL_MONTHS_ALIAS`, `ResourceRateSql.PER_MILLIS_ALIAS` becomes
  `PERIOD_MILLIS_ALIAS`.
- Names that are not public follow too, among them
  `CycleSuccessorRule.end` and `CyclePlanner.resolveStartsAfterEnd`,
  and so do messages, `toString()` and KDoc.

The list was made by a search for the four words and the type; the
implementation repeats it.

### An application with the old names

An application that created its tables with the defaults of a
0.6 snapshot keeps them working in one of two ways:

- it maps the old name, for example
  `CycleColumnMapping.builder().predecessorId("starts_after")`
  (principle 2); this also lets instances of the old and the new
  version run side by side; or
- it renames the column, `ALTER TABLE pendenz_cycle RENAME COLUMN
  starts_after TO predecessor_id`.

The schema check (ADR 0051) reports a mapped column that is missing
as an error and names it. With the Spring starter, and
`pendenz.schema-check` left on, the startup fails with that message.
Without the starter an application learns of it from its own call of
`PostgresSchemaCheck.check`. An application that does not call it meets
the error of the database at the first statement that names the
column. For `period` that is every poll of a worker with resource
rates, which reads the rates before it claims (read in `Worker`, not
run).

A view is created by the application from the generated DDL. A view
created before keeps its old columns, also after the column of the
table is renamed. To get the new names the application drops the view
and creates it again, or renames its columns with `ALTER VIEW ...
RENAME COLUMN`, which keeps what depends on the view. A query that
reads the old columns breaks then, not before. No check reports it.

### What stays as it is

- The default names of the eight tables.
- The other 53 columns. Among them, against the forms:
  - `run_at` and `starts_at`: a verb with `_at`, which ADR 0071 does
    not allow for a name in the code. `run_at` is the most used column
    of the queue, in every recipe and in the options of ADR 0063, and
    ADR 0071 defines "run time" as its value; `starts_at` is its
    counterpart on the cycle.
  - `task_type`, not `type`: the column of the task table, the cycle
    table, the recurrence table and the timeout table, and the word an
    application reads in its own schema.
  - `attempts`, a count without `_count`: ADR 0071 keeps it as a known
    word for a number, and v0.5.0 had it on every task table.
- The names of the views, functions, trigger and indexes, and the
  names of the functions' parameters (`task_id`, `expected_version`,
  `reason`, `actor`, `cycle_id`). `_idx` is an abbreviation; it is
  PostgreSQL's own ending for an index name, which nobody calls.
- The channel of the notifications (ADR 0028).
- The status names (principle 8).
- Behaviour. No statement changes what it does; only the names it
  reads and writes.

### Tests

The tests go through PostgreSQL with the default mappings and compare
no SQL text.

- core: a cycle planned behind another has the predecessor's id in
  `predecessor_id` and the end it waits for in
  `awaited_predecessor_end`; a recurrence
  `afterEnd` writes `interval`; a rate writes `period`.
- core: the views can be read by their new columns: `task_count`,
  `first_failed_at` and `last_failed_at` of `_failures` after two tasks
  failed at different times; `lock_overdue_duration` of `_stuck` for a
  task whose lock expired longer ago than the tolerance of the view
  (five minutes by default); `task_count`, `pending_count`,
  `oldest_due_at` and `last_finished_at` of `_progress` for a cycle
  with one finished and one pending task, and `predecessor_id` and
  `awaited_predecessor_end` for a planned one.
- core: `oldest_due_at` is NULL for a cycle whose only task is
  `SCHEDULED` with a run time that has passed.
- core-java: `PlannedCyclesFromJavaTest` and
  `SuccessorCyclesFromJavaTest` use the new getters, setters and the
  new type.
- core: the schema check reports a cycle table with the column
  `starts_after` and no `predecessor_id` as a missing column; the same
  table mapped with `predecessorId("starts_after")` has no finding.
- The in-memory store has no columns; its tests change only the names
  of the properties.

## Rejected alternatives

- **Leave the column words and document them.** No application has to
  change anything. The words of the code stay with them:
  `PlanOptions.startsAfter` holds an id beside `startsAt` holding a
  time, and `ResourceRate.per` is the one length of time in the public
  API without an ending of ADR 0071.
- **Change the columns and keep the words of the code.** The code keeps
  what reads well in a call (`PlanOptions(startsAfter = importCycleId)`),
  and the
  column gets a name for the table. It breaks the rule of ADR 0071 that
  a name carrying a column has the word of the column, which keeps the
  mapping, the guide and the recipes in one word.
- **`run_time` for `run_at`.** It would follow the form of ADR 0071.
  It changes the most read column of the queue, its option in
  ADR 0063 and the field `runAt` of the MCP tools, against a release
  that had it, for a word that every document already explains.
- **`is_paused`, `is_enabled`.** It would carry the `is` of ADR 0071
  into the schema. A column has no getter, which was the reason for
  `is`, and the two yes or no columns of the queue, `paused` and
  `enabled`, would change for it.
- **Rename only the columns that are new in 0.6.** The queries on
  `_failures` and `_stuck` would go on working; those on the status
  counts of `_progress` change in 0.6 in any case, since the statuses
  did. The view columns would keep forms the rules do not allow, and
  from 1.0 on they could only change with a major version.

## Consequences

- An application on a 0.6 snapshot with the defaults renames or maps
  four columns. With the starter the schema check names each of them at
  startup; without it, and without a call of the check, the first
  statement on the column fails. Renaming a column stops instances of
  the old version that still run.
- An application on v0.5.0 is not affected by the four columns, which
  it does not have.
- An application that reads the views by their computed columns, in
  SQL, a report or a dashboard, changes those queries when it creates
  the views again. That holds for v0.5.0 too.
- An operator who calls the generated functions sees no change.
- A custom store that implements `CycleStore` no longer compiles until
  it takes the new type in `replanCycle` and the new properties of
  `NewCycle`. A custom dialect changes where it uses one of the three
  constants.
- A caller changes in Kotlin and in Java: the type, the getters and the
  setters have new names, not only the named arguments. All of these
  names are new since v0.5.0.
- Public API: the properties, setters and parameters listed above in
  `core` and `core-java` (`apiCheck`).
- Documents: the guide, `docs/sql-recipes.md`, `docs/concepts.md`
  and `docs/java.md` where they name the columns, the view columns,
  `per` or `PredecessorEnd`; the KDoc; the changelog, whose entries
  under "Unreleased" are rewritten.
- The ADRs that decided a changed name get a note that names this ADR:
  0027 (`expired_for`), 0040 (`per`), 0057, 0059, 0067 and 0069 (the
  cycle and recurrence columns), 0070 and 0071. The others that mention
  one keep the names of their time.

## Decisions taken with the acceptance (2026-12-22)

The maintainer took the proposal of each; the alternatives named
were not taken.

1. `starts_after` and `starts_after_end` become `predecessor_id` and
   `awaited_predecessor_end`, the type `PredecessorEnd` becomes
   `AwaitedPredecessorEnd`, and the words of the code follow
   (taken). Alternatives: `predecessor_end_rule` with the type
   `PredecessorEndRule`; `predecessor_end`, which does not say that
   the value is a condition; the columns change and the code keeps
   `startsAfter`; all stay, and `end` of `cycleAfter` becomes
   `startsAfterEnd`, as the maintainer chose on 2026-12-19.
2. `every` becomes `interval`, and `AfterEnd`, `CycleRecurrenceSetting`
   and `afterEnd(...)` take the word (taken). Alternatives: `delay`
   for the rule after the end and `interval` for the fixed interval,
   which needs two columns or one column under two words; `every`
   stays.
3. `per` becomes `period` (taken). Alternatives: `rate_window`,
   closer to the KDoc ("the length of the window"), where `window`
   alone is a reserved word of PostgreSQL and would need quotes in
   every query written by hand; `per` stays.
4. Every count in a view ends in `_count`, the seven status counts
   included (taken). Alternatives: only `tasks` becomes
   `task_count` and the status columns keep the status names; all
   stay.
5. The points in time of the views take `_at`, and `oldest_pending`
   becomes `oldest_due_at`, though it leaves out the overdue
   `SCHEDULED` tasks that `Backlog.oldestDueAt` counts (taken).
   Alternatives: the view counts them too, a change of behaviour;
   `oldest_pending_run_time`; they stay.
6. `expired_for` becomes `lock_overdue_duration` (taken).
   Alternatives: `expired_duration`, which reads as a duration that
   has expired; `expired_for` stays, which reads well in a result
   (`00:07:12`) but names no lock and has a preposition.
7. `run_at` and `starts_at` stay (taken). Alternative: `run_time`
   and `start_time`.
8. A yes or no column is an adjective without `is_` (taken).
   Alternative: `is_paused` and `is_enabled`.
9. The names of the generated objects stay, `_idx` included
   (taken). Alternative: `_index`.
10. `attempts` stays as a known word for a number (taken).
    Alternative: `attempt_count`, a rename on every task table and in
    every recipe.
11. The three public `..._ALIAS` constants of the dialect follow the
    word of their column (taken). Alternative: they keep `EVERY`
    and `PER`, which spares a custom dialect the change and leaves two
    words for one value.

## Noted during implementation (2026-12-22)

- Core, `core-java` and `docs/sql-recipes.md` changed in one commit:
  the facade does not compile without the core, and a test runs every
  recipe against the generated schema.
- The parameter `awaitedPredecessorEnd` of `cycleAfter` goes through to
  the internal rule classes, which called it `end`. The messages for a
  wrong rate and a wrong interval name `period` and `interval`.
- `CycleRecurrence.AtInterval` had the property `interval` before; all
  rules with a duration now use the word.
- The recipe for failed tasks, which computes its own column, calls it
  `last_failed_at` like the view.
- The guide has the four `RENAME COLUMN` statements for a table of a
  0.6 snapshot. They, and the guide's `CREATE TABLE` and `ALTER TABLE`
  of the recurrence table, were run once with `psql` on PostgreSQL 17;
  no test runs them.
- The new tests were run against the old column names, with the
  properties under their new names: all seven failed, and with them 35 existing cases that
  name a column.

## Noted in the review of the implementation (2026-12-22)

- The private function `parsePredecessorEnd` of `JdbcCycleStore` had
  kept its name; it is `parseAwaitedPredecessorEnd` now.
- The API files of `core` and `core-java` differ from those before in
  the names of this decision only, compared after the names were
  replaced in the old files.
- A cycle table that maps a column to the name of a computed column of
  `_progress`, such as `last_finished_at`, would have that name twice,
  and PostgreSQL would refuse the view (derived, not run). The names
  before had the same limit.

## Noted in the general review (2026-12-22)

One finding, in the documents. The statement of the guide that adds the
column `anchor` (ADR 0069) had taken the name `interval`, but every
table without `anchor` was generated with `every`: the statement
failed on the tables it is meant for. The guide now renames the column
in front of it and says that the earlier build is stopped first, since
it cannot read the renamed column. The test of the statement began with
a table that no build generated, with `interval` and without `anchor`;
it begins with `every` now.
