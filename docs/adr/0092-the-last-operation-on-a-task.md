# The last operation on a task

- Status: proposed
- Date: 2026-12-30

## Context

An operator changes a task with `restart`, `complete`, `hold`, `resume`
and `cancel`. Each call takes an actor. Only `resume`, and
`cycles.resumeHeldTasks` for several tasks, write it to the row, in
`resumed_by` and `resumed_at`
([ADR 0054](0054-one-status-for-a-task-that-is-held.md)). The actor of the
other four goes to `TaskListener.onOperatorMove`, after the commit and at
most once ([ADR 0032](0032-listener-events-after-the-commit.md)).
[ADR 0018](0018-approval-and-permissions.md) left it open whether the row
records more: "An audit column [...] is a decision of its own".

What cannot be answered from the table afterwards:

- who cancelled task 42. The row has `CANCELLED`, `finished_at` and
  perhaps a reason;
- whether a `SUCCEEDED` task ran or was completed by hand, and by whom;
- who holds a task that is `ON_HOLD`, when its reason does not say so.

An application without a listener has no record at all. One with a
listener loses the event when the process ends between the commit and the
call.

A trigger of the application does not close the gap. It sees the old and
the new row, and the actor is in neither. The generated functions
`_restart`, `_complete`, `_hold` and `_cancel` take no actor.

### Measured before the decision

On 2026-12-30 at commit `82fb4d9c`, against PostgreSQL 17.11 through the
test helper of ADR 0004, in a throwaway test. The columns and the trigger
are those decided below, added by hand; the library was unchanged, so the
statements that write the columns were written in the test.

Behaviour, each step run once:

| Step | Seen |
|---|---|
| `hold`, `cancel`, `restart` and `complete` with the actor `ada`, `resume` with `bob`, a trigger that copies each updated row | of 9 rows, none contains `ada`, 5 contain `bob` |
| `restart` with an actor of 250 characters | `true` |
| `resume` with the same actor | fails: `value too long for type character varying(200)` |
| `runPending` over three tasks, one of which fails, with the columns and the history trigger in place | works; the history stays empty |
| a cancel that writes the columns | one row in the history |
| two updates in one transaction that write the same time | two rows in the history |
| an update that sets the columns to null | no row in the history |
| `restart` by the library as it is, on a row whose columns name a cancel by `ada` | the row is `PENDING` and still names the cancel by `ada` |
| the history table is dropped, then a cancel that writes the columns | the cancel fails with the error of the trigger |
| a function `_restart` with a third argument that has a default, beside the generated one | a call with two arguments fails: `is not unique`; it works once the old one is dropped |

Cost, on tables of 200,000 rows with the generated indexes:

| | Without the columns | With them | With the history trigger |
|---|---|---|---|
| table, columns null, bytes a row | 130.2 | 130.2 | |
| update of one row by id, median of 500 | 0.39 ms | 0.40 ms | 0.42 ms |
| update of a lane of 1,000 rows, median of 31 | 10.8 ms | 11.0 ms | 13.7 ms |

Single runs of the update of one row took up to 6.3 ms, in all three
tables. A row whose columns say `CANCEL`, `ada` and a time is 22 bytes
larger. Adding the columns took about 1 ms.

Read from the code, not measured: the calls and statements named below,
and that the archive table takes rows by position.

## Decision

The row records the last operation an operator applied to the task: which
one, who, and when. A history of all operations stays with the
application; a recipe shows the trigger that writes one from these
columns.

### The columns

| Concept in `TaskColumnMapping` and `TaskRecord` | Column | Type |
|---|---|---|
| `lastOperation` | `last_operation` | `varchar(32)` |
| `lastOperatedBy` | `last_operated_by` | `text` |
| `lastOperatedAt` | `last_operated_at` | `timestamptz` |

- All three are nullable, and null while no operation was applied.
- `lastOperation` holds the name of a `QueueOperation`. In `TaskRecord`
  it is a `String?`: SQL of the application may write a name of its own,
  and a value outside the enum must not keep the row from being read,
  since every operator call reads it first.
- `lastOperatedBy` is null when the call had no actor and
  `CallerContextProvider` gave none. The operation and the time are
  written all the same, so that the actor of an earlier operation is not
  taken for that of this one.
- `lastOperatedBy` is `text`, unlike `created_by` and `resumed_by` with
  their 200 characters. A call with a longer actor succeeds today and goes
  on doing so.
- The time is the one the call read from the clock of the queue, as for
  `finishedAt`; in SQL it is `now()`.

### What writes them

The statement that moves the task writes all three. There is no second
statement, and a call that moves nothing writes nothing: of two operators
who meet at one row, the columns name the one whose call returned `true`.

| Call | `lastOperation` |
|---|---|
| `restart`, `complete`, `hold`, `resume`, `cancel` | `RESTART`, `COMPLETE`, `HOLD`, `RESUME`, `CANCEL` |
| `cycles.resumeHeldTasks` | `RESUME_HELD` |
| `cycles.pause`, `cycles.resume`, `cycles.cancel`, for each task they move | `PAUSE_CYCLE`, `RESUME_CYCLE`, `CANCEL_CYCLE` |

The cycle calls are included because they move tasks. Otherwise a task
held by one operator and cancelled with its cycle by another would be
`CANCELLED` and name the hold.

A replacement by a repeat enqueue
([ADR 0044](0044-repeat-enqueue-replaces-a-waiting-task.md)) sets all three
to null, as it does with `resumedBy` and `resumedAt`: the operation was
applied to the task with the old payload.

The worker writes none of them: not at the claim, the heartbeat, the
promotion, an outcome or a hand-over. A task that was restarted and then
succeeded names the restart.

### Generated functions and views

- `_restart`, `_complete`, `_hold`, `_cancel` and the `_cancel` of the
  cycle table take a last argument `actor text DEFAULT NULL`. A call
  without it works as before and records a null actor. `_resume` keeps its
  required actor.
- All of them write the three columns, with the names in the table above.
- The view `_on_hold` has the three columns at its end.

### Recipes

- The recipes in `docs/sql-recipes.md` that do what one of these calls
  does set the three columns. A statement that leaves them out moves the
  task and leaves the earlier operation in the row. The page says so.
- A new recipe, "Keep a history of operations", has a table of the
  application, a trigger function and this trigger:

  ```sql
  CREATE TRIGGER pendenz_task_history
  AFTER UPDATE OF last_operated_at ON pendenz_task
  FOR EACH ROW WHEN (NEW.last_operation IS NOT NULL)
  EXECUTE FUNCTION pendenz_task_record_operation();
  ```

  PostgreSQL fires it when the statement names the column, whether or not
  the value changes. Statements of the worker do not name it. The function
  can read the status before and after, the reason and the three columns.
- The recipe says that the history is written in the transaction of the
  operation. When the insert fails, so does the operation, at its caller.
- The library generates neither the table nor the trigger. What a history
  holds and how long it is kept is the application's.

### The store and the dialect

- `TaskStore.move` gets the parameters `operation: QueueOperation` and
  `actor: String?`. The methods of `CycleStore` for the pause, the resume
  and the cancel of a lane get `actor: String?`; their operation is fixed.
  `TaskStore.resume` and `resumeLane` have the actor already.
- The statements in `TaskSql` and `CycleSql` bind the additional values.
- `PostgresSchemaCheck` reports a missing column as an error, as for every
  column of the mapping; a `last_operation` too narrow for the 12
  characters of `CANCEL_CYCLE` as a warning, since only an operation
  fails on it; and `last_operated_at` that is no `timestamptz` as it does
  for the other times.
- The in-memory store writes and clears the same three values at the same
  calls. It has no triggers, so a history is a matter of PostgreSQL.

### What stays as it is

- `resumedBy` and `resumedAt`. They answer who released a held task, also
  after a later cancel or restart has overwritten the last operation.
- The listener: which events there are, what they carry and when.
- The status model. No operation is allowed or refused because of the
  columns, and the library does not read them for a decision.
- The cycle table. Who paused or cancelled a cycle that has no tasks to
  move is not recorded.
- Pauses, limits, rates and blocks of a queue or a resource record no
  actor.
- `list_tasks` and `get_task` of `pendenz-mcp` do not show the columns
  ([ADR 0090](0090-what-an-agent-reads-of-a-task.md)).
- There is no index on the columns and no filter in `TaskQuery`.
- The actor is what the caller says. The library does not check it
  ([ADR 0052](0052-permissions-belong-to-the-application.md)).

### Tests

In the contract test of the task store, against both stores:

- each of the five operations with an actor: the row names operation,
  actor and time;
- an operation without an actor after one with an actor: the new
  operation, a null actor, the new time;
- a call that returns `false`: the three values are those from before;
- a restarted task that is claimed and finished, one that is deferred and
  promoted, and one handed over: still the restart;
- a repeat enqueue that replaces a held and resumed task: all three null;
- a resume, then a cancel by someone else: `resumedBy` names the first,
  `lastOperatedBy` the second.

For cycles, against both stores:

- pause, resume and cancel of a cycle: each task that moved names the call
  and its actor; a task that was finished before keeps its values;
- `resumeHeldTasks`: `RESUME_HELD` for the tasks with the reason, nothing
  for the others.

Against PostgreSQL:

- each generated function with an actor and without one;
- an actor of 250 characters: `restart` succeeds and the row has it whole;
- a value in `last_operation` that is no `QueueOperation`: `find` returns
  it and `restart` works;
- the recipes, run from the page: the row has the values the call writes;
- the recipe for the history: one row for each operation and none for a
  claim, an outcome or a replacement; with the history table dropped, the
  operation fails and the task is unchanged;
- a mapping with other names for the three columns;
- the schema check: a missing column, a narrow one, a time without a zone.

In Java: a `TaskRecord` and a `TaskColumnMapping` built with the three
values.

## Rejected alternatives

- **The recipe with a trigger alone.** It leaves the schema as it is. The
  trigger has no way to learn the actor, as measured.
- **The actor in a session setting for a trigger.** The library would run
  `set_config('pendenz.actor', ..., true)` before each move, and a trigger
  would read it. No column is needed. It costs a statement per operation
  for every application, also those without a trigger, and the row shows
  nothing.
- **A history table of the library.** It would hold every operation. It
  adds a table, a retention for it and a mapping, for every application
  that wants to know the last actor only. The columns and the trigger give
  the same to those who want it.
- **Columns in place of `resumedBy` and `resumedAt`.** One pair less in the
  schema. A cancel or a restart after the release would then remove the
  name of who released the task.
- **Actor and time without the operation.** One column less. `PENDING`
  follows a restart and a resume, `SUCCEEDED` a completion and a run after
  a restart; the status does not tell them apart.
- **The actor in `status_reason`.** No column. ADR 0056 gives that column
  one meaning, `cycles.resume` finds its tasks by its text, and `restart`
  and `complete` clear it.
- **Columns that can be left out of the mapping.** An application that
  needs none of this would have three columns less. No column of the task
  table is optional today; statements, views, functions and the schema
  check would each need a second form.
- **Leave it and document it.** `docs/concepts.md` says today that the
  listener hears the actor at most once. That stays correct, and the
  question who cancelled a task stays without an answer in the table.

## Consequences

- Who applied the last operation can be read in the row, without a
  listener, and a trigger can keep all of them.
- The columns hold one operation. The next one overwrites it, and without
  the trigger the earlier one is gone.
- SQL that moves a task and does not write the columns leaves a wrong
  impression: the row names an operation that did not lead to its status.
  The same holds for instances of an earlier version that run beside the
  new one. `last_operation` and the time make it visible; nothing prevents
  it.
- Every task table needs three more columns before the new version starts;
  the schema check refuses the start without them. The earlier version
  works with the columns in place, as measured. An archive table of
  `Retention.archive` needs them at the same position. Without them the
  sweeps of that type fail and are logged.
- The generated functions are dropped before the new ones are created.
  With both in place a call without the actor fails.
- The actor is personal data in many applications, and it now stays in the
  row for more operations, until retention removes the row, and in the
  archive and in a history after that. The table under "Sensitive data" in
  the guide names the column.
- Three public properties in `TaskColumnMapping` and in `TaskRecord` and
  their builders. `TaskStore`, `CycleStore`, `TaskSql` and `CycleSql`
  change in a way that breaks a store or a dialect of an application.
- Principle 2, "The schema is yours", is under strain: the library asks
  for three columns more, whether the application reads them or not. The
  names are mapped as those of the other columns are.
- Changed with the implementation: `docs/concepts.md`, `docs/guide.md`,
  `docs/sql-recipes.md`, `docs/upgrading.md`, `CHANGELOG.md`, the test
  tables written by hand, and a dated note in ADR 0018.

## Open decisions

Each with the proposal this draft follows.

1. Where the actor is recorded: columns for the last operation and a
   recipe for the history (proposed); a history table of the library; or
   nothing, with the documentation as it is.
2. Which columns: operation, actor and time (proposed); or actor and time.
3. `resumedBy` and `resumedAt` stay beside them (proposed); or the new
   columns replace them.
4. The cycle calls write the columns of the tasks they move (proposed); or
   only the calls for a single task do.
5. A replacement clears the columns (proposed); or keeps them.
6. The actor is `text` (proposed); or `varchar(200)` as `created_by`,
   which refuses longer names that are accepted today.
7. The columns are required (proposed); or can be left out of the mapping.
8. The names `lastOperation`, `lastOperatedBy` and `lastOperatedAt`, after
   `QueueOperation` and `lastError` (proposed); or `lastMove`,
   `lastMovedBy` and `lastMovedAt`, after `OperatorMove`.
9. The view `_on_hold` shows the columns (proposed); or stays as it is.
