# The default names of the schema

- Status: proposed
- Date: 2026-12-22

## Context

An application maps the concepts of the queue onto its own tables and
columns (principle 2). Where it maps nothing, the queue uses default
names: `pendenz_task`, `run_at`, `locked_until`. The DDL the library
generates uses them too, and so do the generated views and functions
(principle 3), the guide and the SQL recipes. From 1.0 on these names
are a versioned public API (principle 8).

ADR 0071 kept every name that carries a column and left the column
words to "a decision about the schema (principle 8), not about the
code" (decision 2 of its acceptance). The words of the code follow the
column: `CycleColumnMapping.startsAfter`, `PlanOptions.startsAfter`,
`CycleRecurrence.afterEnd(every)`, `ResourceRate.per`. A column word
that breaks the rules of ADR 0071 therefore keeps a name in the code
that breaks them too.

ADR 0072 proposes the names of keys, meters and tools; this ADR the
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

**Columns of the views**, all of them in v0.5.0:

| View | Columns the view computes |
|---|---|
| `_failures` | `tasks`, `first_failed`, `last_failed` |
| `_stuck` | `expired_for` |
| `_progress` | `tasks`, one count per status (`pending`, `scheduled`, `on_hold`, `running`, `succeeded`, `failed`, `cancelled`), `oldest_pending`, `newest_finished` |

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
- A computed column of a view follows the same forms; a count ends
  in `_count`.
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
| `_progress` | `oldest_pending` | `oldest_due_at` | a point in time; the word the backlog gauge uses (`oldestDueAt`) |
| `_progress` | `newest_finished` | `last_finished_at` | a point in time |

The four columns are new in 0.6; the columns of the views were in
v0.5.0.

The words of the code follow the columns, as ADR 0071 requires:

- `CycleColumnMapping.startsAfter` and `startsAfterEnd` become
  `predecessorId` and `awaitedPredecessorEnd`, with their builder setters;
  so do the properties of `CycleRecord`, `PlanOptions` and its
  builder, `NewCycle`, and the parameters of `CycleService.plan`
  and `replan`, of `CyclesJava` and of `CycleStore.replanCycle`.
- The type `PredecessorEnd` becomes `AwaitedPredecessorEnd`, the
  name of its column; its values `FINISHED` and `ANY` stay. This
  renames a type that ADR 0070 kept, by the rule of ADR 0070 that the
  words in front say of what.
- `CycleRecurrenceColumnMapping.every` becomes `interval`;
  `CycleRecurrence.AfterEnd.every` and `CycleRecurrenceSetting.every`
  become `interval`, and `CycleRecurrence.afterEnd(every)` takes
  `interval`, as `atInterval(interval, anchor)` already does.
- `ResourceRateColumnMapping.per` and `ResourceRate.per` become
  `period`, and so does the parameter of `ResourceService.setRate` and of
  `ResourcesJava`.

### An application with the old names

An application that created its tables with the defaults of a
0.6 snapshot keeps them working in one of two ways:

- it maps the old name, for example
  `CycleColumnMapping.builder().predecessorId("starts_after")`
  (principle 2); or
- it renames the column, `ALTER TABLE pendenz_cycle RENAME COLUMN
  starts_after TO predecessor_id`.

The schema check (ADR 0051) reports a mapped column that is missing,
with severity error, so an application that does neither fails its
startup with the Spring starter, and on its own call of
`PostgresSchemaCheck.check` gets the findings, naming the column.

A view is created by the application from the generated DDL. A view
created before keeps its old columns until the application drops and
creates it again; a query that reads the old columns breaks then, not
before. No check reports it.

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
  - `attempts`, `lane`, `priority`, `version`, `name` (of a resource),
    `max_running`, `max_starts`, `anchor`, `cron`, `zone`.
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
- core: the views can be read by their new columns: `task_count` and
  `first_failed_at` of `_failures` after a task failed,
  `lock_overdue_duration` of `_stuck` for a task with an expired lock,
  `task_count`, `pending_count` and `last_finished_at` of `_progress`
  for a cycle with one finished and one pending task.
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
  what reads well in a call (`plan(startsAfter = monday)`), and the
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
- **Rename only the columns that are new in 0.6.** No break against
  v0.5.0. The view columns would keep forms the rules do not allow,
  and from 1.0 on they could only change with a major version.

## Consequences

- An application on a 0.6 snapshot with the defaults renames or maps
  four columns; the schema check names each of them at startup. An
  application on v0.5.0 is not affected by the columns, which it does
  not have.
- An application that reads the views by their computed columns, in
  SQL, a report or a dashboard, changes those queries when it creates
  the views again. That holds for v0.5.0 too.
- An operator who calls the generated functions sees no change.
- A custom store that implements `CycleStore` changes the names of two
  parameters of `replanCycle`; Kotlin callers that name them change
  too.
- Public API: the properties, setters and parameters listed above in
  `core` and `core-java` (`apiCheck`).
- Documents: the guide, `docs/sql-recipes.md`, `docs/concepts.md`
  and `docs/java.md` where they name the columns, the view columns or
  `PredecessorEnd`; the KDoc of the
  mappings; the changelog. ADR 0057, ADR 0059, ADR 0067 and ADR 0069
  get a note that names this ADR.

## Open decisions

Each with the proposal this draft follows.

1. `starts_after` and `starts_after_end` become `predecessor_id` and
   `awaited_predecessor_end`, the type `PredecessorEnd` becomes
   `AwaitedPredecessorEnd`, and the words of the code follow
   (proposed). Alternatives: `predecessor_end_rule` with the type
   `PredecessorEndRule`; `predecessor_end`, which does not say that
   the value is a condition; the columns change and the code keeps
   `startsAfter`; all stay, as the maintainer chose for the parameter
   on 2026-12-19.
2. `every` becomes `interval`, and `AfterEnd`, `CycleRecurrenceSetting`
   and `afterEnd(...)` take the word (proposed). Alternatives: `delay`
   for the rule after the end and `interval` for the fixed interval,
   which needs two columns or one column under two words; `every`
   stays.
3. `per` becomes `period` (proposed). Alternatives: `rate_window`,
   closer to the KDoc ("the length of the window"), where `window`
   alone is a reserved word of PostgreSQL and would need quotes in
   every query written by hand; `per` stays.
4. Every count in a view ends in `_count`, the seven status counts
   included (proposed). Alternatives: only `tasks` becomes
   `task_count` and the status columns keep the status names; all
   stay.
5. The points in time of the views take `_at`, and `oldest_pending`
   becomes `oldest_due_at` (proposed). Alternatives:
   `oldest_pending_run_time`; they stay.
6. `expired_for` becomes `lock_overdue_duration` (proposed).
   Alternatives: `expired_duration`, which reads as a duration that
   has expired; `expired_for` stays, which reads well in a result
   (`00:07:12`) but names no lock and has a preposition.
7. `run_at` and `starts_at` stay (proposed). Alternative: `run_time`
   and `start_time`.
8. A yes or no column is an adjective without `is_` (proposed).
   Alternative: `is_paused` and `is_enabled`.
9. The names of the generated objects stay, `_idx` included
   (proposed). Alternative: `_index`.
