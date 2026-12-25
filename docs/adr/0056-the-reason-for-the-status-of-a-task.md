# The reason for the status of a task

- Status: accepted
- Date: 2026-12-06

## Context

The error column of a task, `last_error` in the generated schema, holds
two kinds of text since ADR 0054:

- what an attempt left: the description of what the handler threw
  (ADR 0049) and the text of a lock that expired;
- what somebody said about the status of the task: the reason of a
  hold, from the rule of the type, an operator, the handler's
  `HandOverException` or the pause of a cycle, the reason of a cancel,
  the reason a handler gave when it deferred the task with
  `RetryLaterException` or `ResourceUnavailableException` (ADR 0035),
  and the reason a validator gave when it refused a result (ADR 0020,
  ADR 0053).

ADR 0054 put the second kind there to add no column. Read from the
code after its implementation, the two kinds meet in one column at
these places:

- **A hold replaces the error of the last attempt.** `PostgresMoves.to`
  writes `last_error = COALESCE(reason, last_error)`. A task that
  failed once, waits `SCHEDULED` for its next attempt and is held by an
  operator or by the pause of its cycle loses the text of the failure.
  ADR 0054 names this among the known limits of pausing.
- **A resume clears the column.** `resume`, `resumeHeld` and
  `resumeCycle` write `last_error = NULL`, since the reason no longer
  applies. A task that is resumed has no error of an earlier attempt
  left, also when the hold did not replace one, as after a hand-over.
- **A replacement that the rule holds** (ADR 0044) writes the reason
  over the error of an earlier attempt.
- **A cancel without a reason keeps the column**, so that a held task
  that is cancelled still says why it was held. The text of a
  `CANCELLED` row is therefore a reason of a cancel, a reason of a
  hold, or the error of an attempt, and the row does not say which.
- **`ErrorText.REASONS` of the MCP module** shows an agent the column
  of every `CANCELLED` task, as "a reason someone gave". For a task
  cancelled without a reason after a failed attempt that is the text
  of the exception, which the rule exists to keep back. The review of
  the diff of ADR 0052 to 0055 found this; it is open.
- **The resume of a cycle and `resumeHeld` select by the text of the
  error column** (`releaseLane`, `resumeLane`).
- **A deferral replaces the error of the last attempt.** `defer`
  writes `deferred until <time>: <reason>` into the error column. A
  task that failed once and is deferred on its next run loses the text
  of the failure. The prefix is the only mark that tells the row of a
  deferred task from the row of a failed attempt (ADR 0055, noted
  during implementation).
- **A refused result replaces the error of an earlier attempt** with
  the validator's reason, and a `FAILED` row says whether its text is
  a reason or an error only through its result column: a row with a
  result was refused (ADR 0053). `ErrorText.REASONS` and the view
  `_failures` both rely on that.

`cancel` with a blank reason replaced the reason of a hold with an
empty text until the same review; it is refused now.

Each of these is handled by a rule of its own or noted as a limit. They
have one cause: one column for two things.

Nothing was measured for this draft. The change adds one nullable text
column and one bound parameter to statements that exist; what it costs
is derived from that, not measured.

## Decision

The reason somebody gave for the status of a task gets a column of its
own, the **status reason**. The error column holds what an attempt
left and nothing else. A hold, a resume, a cancel, a deferral and a
refused result no longer write the error column.

### The column

- `TaskColumns` gains the concept `statusReason`, with the default
  column name `status_reason`. The generated table has it as `text`,
  nullable, as `last_error` is.
- `TaskRecord` gains `statusReason: String?`.
- The column is not null while the task is `ON_HOLD`. It is not null
  while the task is `SCHEDULED` exactly when its handler deferred it,
  while it is `FAILED` exactly when its result was refused, and it may
  be not null while the task is `CANCELLED`. In every other status it
  is null.

### What writes it

| Operation | Status reason | Error column |
|---|---|---|
| insert of a task the rule holds | the reason of the rule | null |
| replacement (ADR 0044) the rule holds | the reason of the rule | kept |
| replacement the rule does not hold | null | kept |
| `hold(id, reason)` | the reason | kept |
| `HandOverException(reason)` | the reason | kept |
| pause of a cycle | `cycle paused` | kept |
| `resume`, `resumeHeld`, `resumeCycle` | null | kept |
| `complete` | null | kept |
| `cancel` with a reason | the reason | kept |
| `cancel` without one | kept | kept |
| `restart` | null | kept |
| a deferral | the reason the handler gave | kept |
| promotion of a due task | null | kept |
| a refused result | the validator's reason | null |
| a success | null, as it is | null, as today |
| a failed attempt, with or without a retry | null, as it is | the error |

- A hand-over ends an attempt that has not failed. The error column
  keeps the text of an earlier attempt, if there was one, as a restart
  keeps it today.
- **A deferral** writes the reason as the handler gave it, without
  the prefix and the time of today: the time is the run time of the
  row. `Outcome.Deferred.reason` carries that text. `attempts` is set
  back as today.
- **The promotion clears the column** in the statement that moves the
  task to `PENDING`; it sets one column more and is no further
  statement. A task that runs again therefore has no status reason,
  and neither has a task that is `PENDING` or `RUNNING`.
- **A cancel without a reason keeps the column**, whatever it holds:
  the reason of the hold for a held task, as ADR 0054 decided, and the
  reason of the deferral for a deferred one. The row then says what
  the task waited for when it was cancelled.
- A task that is held while it is deferred gets the reason of the
  hold, and is `SCHEDULED` without a reason after its resume.
- **A refused result** is `FAILED` with the validator's reason in the
  status reason and the result in the result column, as today. The
  error column is cleared, as a success clears it: the handler
  returned, and the attempt left no error. `complete` accepts the
  result and clears the reason, as it clears every status reason;
  `restart` clears it too.
- `finish` writes the error column as today for a failed attempt and
  an expired lock, and leaves the status reason alone: a task it is
  called for is `RUNNING` and has none.
- `NewTask.reason` becomes `NewTask.statusReason`, the name of the
  field in `TaskRecord`, and is written to the new column. It is still
  required exactly when the status is `ON_HOLD`.
- `finish` and `defer` of `TaskSql` bind the status reason as a
  parameter of its own: `finish` the reason of a hand-over or of a
  refused result, or null, beside the error; `defer` the reason, and
  no error.

### What reads it

- `resumeCycle` gives back the tasks of the lane that are `ON_HOLD`
  with the status reason `cycle paused`, and `resumeHeld(cycleId,
  reason, actor)` resumes those with the given reason. Both compare
  the new column where they compare the error column today.
- The view `_failures` groups `FAILED` rows by type, error and status
  reason, where it groups by type and error today, so that refused
  results are listed under the validator's reason.
- The view `_on_hold` gains the column. The generated `_hold` and
  `_cancel` write it, `_resume` clears it; none of them writes the
  error column.
- `PostgresSchemaCheck` reports a missing column as it reports every
  missing column of the mapping (ADR 0051): an error. With a cycle
  table it reports a status reason column too narrow for `cycle
  paused`, 12 characters, as a warning: the pause of a cycle would
  fail at its caller, and a queue that never pauses one is not kept
  from starting. It does not look at the archive table of a
  `Retention.archive`, as today.
- A row that is `ON_HOLD` without a status reason, written by a
  statement of an operator or left by a table of an earlier version,
  is read as it is: `resume` and `complete` take it, `resumeHeld` and
  `resumeCycle` do not find it, and the MCP module shows no reason.
- `OperatorMove.reason` and `onHeld(id, type, reason)` are unchanged.

- A deferred task is told from a task that waits for its next attempt
  by the column: `SCHEDULED` with a status reason was deferred,
  `SCHEDULED` with `attempts` above 0 and none waits after a failure.
  A refused result is told from a failed handler the same way:
  `FAILED` with a status reason was refused.

### The MCP module

- `get_task` and the answer of an enqueue tool show the status reason
  as `reason`, through a rule of its own:

  ```kotlin
  public fun interface ReasonText {
      /** The reason the agent sees for [task], or null to show none. */
      public fun of(task: TaskRecord<*>): String?
  }
  ```

  with `ReasonText.EVERYTHING`, the default, which shows the column as
  it is, and `ReasonText.NOTHING`. `PendenzMcp.Builder` gains
  `reasonText(...)`. An application that keeps the reason of a
  hand-over from the agent and shows the others writes the rule over
  the status of the task.
- `ErrorText` decides about `lastError` only, and the error column
  holds no reason any more. `ErrorText.REASONS` is replaced by
  `ErrorText.NOTHING`, the default: no text of the error column
  reaches the agent unless the application sets
  `ErrorText.EVERYTHING` or a rule of its own. What somebody said
  about a task, the validator's reason included, is in `reason`.

### What stays as it is

- The reason of a hold is required, a blank one is refused, and the
  rule of a type may not return `cycle paused` (ADR 0054). The pause
  still knows its tasks by that text.
- `Outcome.Rejected` in the store seam, `onRejected` in the listener
  and the outcome `rejected` in `pendenz-micrometer`. A refused result
  is still `FAILED` with its result (ADR 0053).
- `onDeferred(task, runAt, reason)` and the log entry of a deferral.
- A resource block (ADR 0035) and its reason in the block table.
- `resumedBy` and `resumedAt`.
- The listener and the meters of `pendenz-micrometer`.
- The core has no column for the kind of a hold; ADR 0054 rejected
  one, and this ADR does not add it. The status reason is text.
- The length of a reason is not limited by the library. A column the
  application made narrower than a reason refuses the write. For an
  enqueue, a hold and a cancel that is an error at the caller, as with
  the error column today. For a hand-over, a deferral and a refused
  result it is a refused write of the outcome (ADR 0048): the worker
  repeats the write for `refusedWriteRetry` and then records a failed
  attempt, whose text goes to the error column.

### Tests

Unit tests of the model: none; the status model does not change.

In-memory store, through the public API:

- a task that failed once and waits for its next attempt is held and
  resumed: `last_error` holds the error of the attempt before, during
  and after, `statusReason` the reason while it is held and null
  after;
- the same through the pause and the resume of its cycle;
- a hand-over after a failed attempt: both texts are in the row;
- a task that failed once and is deferred on its next run:
  `statusReason` holds the handler's reason without a prefix,
  `last_error` the error of the first attempt; once due and promoted,
  `statusReason` is null and the error is still there;
- a task deferred on its first run: `SCHEDULED`, `attempts` 0, a
  status reason and no error;
- a result the validator refuses, on the first run and after a failed
  attempt: `FAILED` with the result, `statusReason` the validator's
  reason, `last_error` null in both cases;
  `complete` and `restart` of it leave `statusReason` null; a
  restarted run that throws ends `FAILED` with the error and no
  reason;
- a deferred task that is cancelled without a reason keeps the reason
  of the deferral; one that is held and resumed is `SCHEDULED` without
  a reason;
- `cancel` with a reason on a task with an error: the reason in
  `statusReason`, the error unchanged; without a reason: `statusReason`
  null for a waiting task, the reason of the hold for a held one;
- `restart` of a task cancelled with a reason, and `complete` of a
  held task: `statusReason` null;
- a replacement the rule holds, of a task with an error: the reason in
  `statusReason`, the error kept; a replacement the rule does not
  hold, of a task that was resumed: `statusReason` null.

Store contract, for both stores: every operation in the table above
leaves the two columns as the table says; `resumeLane` and
`releaseLane` take only the tasks with the given reason; `promote`
clears the reason of a deferred task and leaves a task that is not due
as it is.

PostgreSQL: the row the API leaves and the row the generated function
leaves are equal for `_hold`, `_resume` and `_cancel` (the test of
ADR 0031); the view `_on_hold` shows the reason; the view `_failures`
lists two refused results with the same reason as one row and apart
from a failed handler; the schema check
reports a table without the column as an error, and with a cycle table
a column of `varchar(11)` as a warning and one of `varchar(12)` not at
all; a mapping that names the column differently works end to end; a
type with `Retention.archive` and an archive table that has the column
archives a held task that was cancelled, with its reason; a hand-over
whose reason the column refuses ends as a failed attempt with the text
of ADR 0048 in the error column.

MCP: `get_task` of a task cancelled without a reason after a failed
attempt shows no `lastError` and no `reason` with the default; with a
reason it shows `reason`; a held task and a deferred task show
`reason`; a refused result shows the validator's reason as `reason`
and no `lastError`; a failed handler shows neither with the defaults
and its error with `ErrorText.EVERYTHING`;
`ReasonText.NOTHING` shows none, in `get_task` and in the answer of an
enqueue tool; a rule that hides the reason of held tasks shows the
reason of a cancelled one.

Java: `TaskRecord.getStatusReason()` read in a test written in Java.

## Rejected alternatives

- **Leave it and close the finding in the MCP module:** `REASONS`
  shows no text of a `CANCELLED` task. The agent then does not learn
  the reason an operator gave with a cancel, and the other places
  where a hold or a resume removes the error of an attempt stay.
- **A cancel without a reason clears the error column** unless the
  task was held. Every text of a `CANCELLED` row is then a reason. The
  operator loses the error of the last attempt of a task that was
  cancelled, and the column still means two things.
- **A column for the kind of a hold** beside the text. ADR 0054
  rejected it for the minimum schema; it would not separate the two
  texts either.
- **A mark in the text**, a prefix for reasons as the deferral has
  one. Every reader of the schema would have to know it, a rule or an
  operator could write a text that starts with it, and a hold would
  still replace the error.
- **Leave the text of a deferral in the error column**, as the first
  version of this draft did, because ADR 0055 reads why a task waits
  from there and the promotion would not have to clear anything. The
  error column would still hold two kinds of text, and a deferral
  would still replace the error of an earlier attempt.
- **Leave the validator's reason in the error column**, as what the
  last attempt left. It is a text application code gives on purpose,
  like the reason of a hand-over, and it would be the one reason left
  in the error column; the MCP module would keep its rule for "a
  `FAILED` task with a result".
- **Show the agent every status reason, without a rule.** The reason
  of a hand-over is written by the handler for the person who takes
  the task over; an application can keep it from the agent today with
  its `ErrorText` and could not any more.
- **Keep the reason in the provenance column**, which is JSON. It is
  written by the handler (ADR 0020) and would need a reserved key, and
  the resume of a cycle would compare a JSON path.

## Consequences

- One column more in the minimum schema (principle 8). A table
  created by an earlier version, or by this branch before this ADR,
  needs `ALTER TABLE ... ADD COLUMN status_reason text` before a queue
  of this version starts on it; the schema check fails the start
  otherwise. An application that already has a column of that name for
  something else maps the concept to another name.
- **An archive table needs the column too, at the same position.**
  `archiveFinished` copies the rows with `INSERT INTO ... SELECT *`,
  by position (read from `PostgresDialect`). With the column added to
  the task table alone, the queue starts, since the schema check does
  not read the archive table, and every sweep of a type with
  `Retention.archive` fails: one entry at ERROR with its stack trace
  per type and sweep, no row lost, and finished rows that stay. The
  guide's statements add the column to both tables.
- The guide's statements for an existing table move the reason, they
  do not copy it: for rows that were `AWAITING_APPROVAL` or
  `QUARANTINED` and for rows that were `REJECTED`, `status_reason`
  takes the text and `last_error` becomes NULL. A row that was
  `QUARANTINED` without a text gets one, since a held task has a
  reason. A `REJECTED` row that is left with its text in `last_error`
  is `FAILED` with a result and no reason, and neither `_failures` nor
  the MCP module shows it as refused.
- A row that waits with `deferred until ...` in `last_error`, written
  by an earlier version, keeps that text until its next outcome; it is
  promoted and runs as every `SCHEDULED` row.
- A payload column named `status_reason` is refused at construction,
  as every payload column named like a queue column is.
- An operator who reads the table finds the reason of a hold and of a
  cancel in `status_reason`, and the error of the last attempt in
  `last_error` whatever happened to the task since. The recipes that
  hold, pause and cancel with SQL write the new column.
- The known limit of ADR 0054, that a task paused or held during its
  backoff loses the text of its last failure, is gone.
- A task that was resumed keeps the error of its last attempt, where
  the column was cleared. A reader that took a null error column of a
  `PENDING` task for "never failed" reads `attempts`.
- The insert statements bind the reason to another column; the moves,
  the replacement, the resume, the deferral and the promotion write
  one column more or another one. No statement is added and none reads
  more rows. Derived, not measured: the promotion runs at every poll
  and now writes two columns and the version where it wrote one and
  the version. It writes a new version of the row either way.
- A reader of the schema that wants to know why a task is `FAILED`
  reads two columns: `last_error` for what the handler threw,
  `status_reason` for what the validator said. The generated view
  `_failures` is created anew; an existing one is dropped first, as
  the guide's statements for an existing table show.
- `complete` of a refused result removes the validator's reason from
  the row, where the error column kept it. The result stays, and
  `onRejected` reported the reason when it was given.
- A refused result has no text in the error column. The error of an
  attempt before it is gone, as after a success, and as today, when
  the validator's reason replaces it.
- An agent finds the validator's reason of a refused result in the
  field `reason` of `get_task`, where it was in `lastError`. A prompt
  or a client that reads `lastError` for it reads `reason`.
- A reader of the schema that looked for `deferred` at the start of
  `last_error` reads `status_reason` of `SCHEDULED` rows. The text no
  longer carries the time; `run_at` does.
- A statement of an operator that moves a deferred task to `PENDING`
  by hand clears the status reason, as the recipes will show; one that
  does not leaves a `PENDING` row with a reason, which the library
  reads without harm and overwrites or clears at the next move.
- An agent sees, under the defaults, the reason of every held,
  cancelled or deferred task it created, and no longer the error
  column of a cancelled task. The reason of a deferral is new for it:
  `ErrorText.REASONS` does not show the text of a `SCHEDULED` task
  today. An application that hid the reason of a hold with an
  `ErrorText` of its own sets a `ReasonText` as well.
- Custom stores and dialects: `TaskStore` reads and writes the new
  field, and `NewTask.reason` is `NewTask.statusReason`; the statements
  of `TaskSql` and `CycleSql` that bind a reason bind it to the new
  column, and `finish` and `defer` bind it as one parameter more;
  `resume`, `resumeLane` and `releaseLane` no longer clear the error
  column; `defer` writes the new column and leaves the error column;
  `promote` clears the new column.
- Public API: `TaskColumns.statusReason` and `TaskRecord.statusReason`
  are added, and the constructors of both change; `pendenz-mcp` gains
  `ReasonText` and `Builder.reasonText`, and `ErrorText.REASONS` is
  replaced by `ErrorText.NOTHING`, which stops code that names it from
  compiling. The API files of `core`, `core-java` and `mcp` change.
- ADR 0054 gets a note: the reason of a hold is no longer in the error
  column. ADR 0035 and ADR 0055 get one: the reason of a deferral is
  in the status reason, and a waiting task reads why from there or,
  after a failed attempt, from the error column. ADR 0020 and ADR 0053
  get one: the validator's reason of a refused result is in the status
  reason. The open finding of
  the review, `ErrorText.REASONS` and cancelled tasks, is closed by
  this ADR.
- Documents: README and concepts (the status table, held tasks), the
  guide (hold and resume, the table for an existing table, "What
  `last_error` says"), the recipes, `agents.md`, the changelog.

## Decisions taken with the acceptance (2026-12-06)

All as proposed.

1. The reason somebody gave for the status of a task gets a column of
   its own.
2. The concept is `statusReason`, the default column `status_reason`.
3. The reason of a cancel goes there too.
4. `complete` and `restart` clear it.
5. A cancel without a reason keeps what the column holds.
6. The validator's reason for a refused result moves to the status
   reason.
7. The reason of a deferral moves to the status reason, and the
   promotion clears it.
8. A deferral's reason is the handler's text alone; the time is in the
   run time of the row.
9. The MCP module shows the status reason through a rule of its own,
   `ReasonText`.
10. The default of that rule shows everything in the column.
11. `ErrorText.REASONS` is replaced by `ErrorText.NOTHING`, the
    default.
12. A refused result clears the error column, as a success does.
13. The schema check warns about a status reason column too narrow for
    `cycle paused`, with a cycle table only.

## Noted during implementation

Deviations from the text above:

- `finish` of `TaskSql` binds two parameters more, not one: whether the
  error column keeps its text, true for a hand-over, and the status
  reason. One statement serves every outcome but the deferral, and a
  hand-over is the only one of them that leaves the error column, so
  the statement decides with `CASE WHEN ? THEN last_error ELSE ? END`.
  `defer` binds as many parameters as before; its reason goes to the
  status reason column, and the error column is no longer in its
  `SET` list.
- The API file of `core-java` does not change: the facade hands
  `TaskRecord` through, and `getStatusReason()` is in the API file of
  `core`.
- The answer of an enqueue tool shows `reason` whenever `ReasonText`
  gives one, not only for a task that is `ON_HOLD`: a repeat with a
  taken key answers with the existing task, which may be deferred or
  cancelled with a reason. The note about the hold stays with
  `ON_HOLD`.
- Core, the tests of the Java facade, `pendenz-mcp` and the test of the
  helpdesk example are one commit. With the reasons in a new column
  the tests of the three other modules fail until they read it, and a
  commit of the core alone would not have had a green build.

Decided without asking:

- `statusReason` is the last constructor parameter of `TaskColumns`,
  with the default `status_reason`, and of `TaskRecord`, without a
  default. The generated table has `status_reason text` right after
  `last_error`; the view `_on_hold` lists it before `last_error`,
  which it keeps.
- `OperatorMoves.statusReason(to, given, current)` states what a move
  writes to the column, for the in-memory store; `PostgresMoves`
  writes the same in SQL, for the store and the generated functions.
- `Binder.boolean` is new, internal, for the flag of `finish`.
- In `pendenz-mcp` the two rules travel as one internal class,
  `ShownTexts`: with one parameter more, the constructor of
  `PendenzMcp` reaches the limit detekt sets for constructor
  parameters.
- The finding of the schema check reads `the reason of a paused cycle,
  cycle paused, has 12`.
- Test names and groups: `StatusReasonTest` (in-memory, through the
  API), `StatusReasonEndToEndTest` (PostgreSQL), a group
  `StatusReason` in the store contract, a group `ReasonTexts` in the
  test of `pendenz-mcp`.

Tests, where they differ from the list:

- "Once due and promoted, `statusReason` is null and the error is
  still there" is shown in the store contract with `promoteDue`, for
  both stores. Through the API a promotion cannot be seen apart from
  the run that follows it; the tests there show the run: a deferred
  task that is due and throws has the new error and no reason, one
  that succeeds has neither.
- A reason the column refuses is tested for the hand-over, from both
  sides of the width. The deferral and the refused result with a
  reason that does not fit are not tested; the refused result goes
  through the same statement as the hand-over, the deferral through
  `defer`.
- An `ON_HOLD` row without a reason, written with SQL, is read as it
  is and taken by `resume`; that `resumeHeld` and `resumeCycle` do not
  find it follows from the comparison with the reason and has no test
  of its own.
- Counter-check against the earlier behaviour, emulated in the code as
  it is now, since the tests do not compile against the code before:
  with the in-memory store keeping reason and error in one field, 18
  of 21 tests of `StatusReasonTest`, 13 of 16 of the contract group
  and both new tests of `DuplicateKeyTest` fail. With the moves and
  `finish` on PostgreSQL writing the reason to the error column, 9 of
  16 of the contract group, 4 of 5 of `StatusReasonEndToEndTest`, 4 of
  `PostgresOperatorDdlEndToEndTest` and the mapping test fail; with
  `defer`, `promote` and `replaceWaiting` changed back, 6 more of the
  contract group and the fifth end-to-end test. The tests that pass
  under the emulation state what holds either way: a success leaves
  neither text, a cancel without a reason keeps the reason of a
  deferral. Not run against the earlier behaviour: the tests of the
  schema check and of `pendenz-mcp`.

Found on the way and not changed:

- The examples `demo` and `catalog` print `last_error` of failed
  tasks, which is still where a handler's error is; neither holds a
  task. (Corrected in the code review below: `catalog` refuses
  results, and the reason of a refusal is no longer in `last_error`.)
- `docs/java.md`, `docs/spring.md` and `docs/metrics.md` name
  `last_error` only for the error of a failed attempt and stay as
  they are.

## Noted in the review of the implementation (2026-12-06)

No behaviour was found that differs from the decision. Read for it:
every place that writes the status in both stores and in the generated
functions, among them the paths the decision does not name one by one.
A promotion the database refuses (ADR 0050) writes no status, so the
reason of a deferral stays until the promotion succeeds. The cancel of
a cycle goes through the same clause as a cancel without a reason and
keeps the column. An expired lock and an outcome that could not be
written end as a failed attempt and clear it. A mapping that names one
column for the error and the status reason is refused when it is
built.

Found and fixed:

- The description of the tool `get_task` did not name the reason; an
  agent had no word that the validator's reason is under `reason`.
- The rule added during the implementation, that the answer of an
  enqueue tool shows the reason of a task that is not held, had no
  test. It has one, for a key that belongs to a task cancelled with a
  reason; the test fails when the reason is shown for `ON_HOLD` only.
- The store contract did not state that a task inserted on hold has no
  error.
- The KDoc of `PendenzJava.cancel` named the error column, and
  `docs/java.md` did not name `getStatusReason()`.

Run in the review: the statements of the guide for a table of an
earlier version, word for word, against PostgreSQL on a task table, an
archive table, a cycle table, views and functions as version 0.5.0
generates them, with one row in each status that no longer exists.
Every statement ran. Afterwards the schema check of a queue with
cycles had no finding; the rows read as `FAILED` with the validator's
reason and no error, `ON_HOLD` with `awaiting approval`, with the text
of the quarantine and with `quarantined`, and `SCHEDULED` with the
error of the failed attempt; the three held rows were resumed and ran;
and a type with `Retention.archive` archived all seven rows, the
refused one with its reason. The archive table keeps the column names
`approved_by` and `approved_at`: rows are archived by position, and
the guide's statements rename the columns of the task table only.

Left as it is:

- A task that was held and is cancelled without a reason shows the
  reason of the hold as `reason` to an agent, on a `CANCELLED` task.
  That follows from decisions 5 and 10.
- `TaskRecord.toString()` names the error and not the status reason.
- Not run against the earlier behaviour: the tests of the schema
  check, and the tests of `pendenz-mcp` other than the one above.

## Noted in the code review (2026-12-06)

A review of the diff by readers who knew neither the decision nor the
code. Ten findings; nine were corrected, one is the decision as taken.

Corrected:

- A status reason column mapped to the name `reason` made the
  generated functions `_hold` and `_cancel` fail at their first call
  with `column reference "reason" is ambiguous`: both have a parameter
  of that name, and the shared SET clause named the column
  unqualified. The clause now qualifies the column with the table, and
  the condition of `_hold` reads the reason from the derived table of
  the arguments. `CustomMappingEndToEndTest` has the case; it failed
  before the correction with that message.
- The example `catalog` listed `last_error` of its failed tasks. It
  refuses results, so the cause of those rows was no longer shown. It
  now shows the status reason and, without one, the error.
- The guide's statements for a table of an earlier version did not
  move the reason of a declined task. A statement moves it for rows
  that are `CANCELLED` and never ran; for a task declined after it had
  run, the text in `last_error` cannot be told from an error and
  stays, which the guide says. The statement was run against
  PostgreSQL on one row of each kind: the first was moved, the second
  left.
- `docs/concepts.md` and `docs/guide.md` said that the error of the
  last failed attempt stays until the next attempt. It is replaced by
  the next failed attempt, cleared by a success or a refused result,
  and kept by a hand-over or a deferral.
- Tests: missing `// Act` and `// Assert` labels in `McpEndToEndTest`
  and `// Arrange` in one Java test; a contract test whose Act was in
  its Arrange; groups named after a situation (`StatusReasonTest`,
  `StatusReasonEndToEndTest`); and a statement in
  `MetricsEndToEndTest` that wrote the reason of a hold to
  `last_error`.
- The commit that closed the gaps of the implementation review carried
  four intentions and was split into four.

Left as it is:

- `ReasonText.EVERYTHING` is the default, so a server that hid texts
  with an `ErrorText` shows the reasons of its tasks until it sets a
  `ReasonText`. That is decision 10, and the changelog names it.
- The other parameters of the generated functions, `task_id`,
  `expected_version`, `actor` and `cycle_id`, collide in the same way
  with a column mapped to one of these names. That was so before this
  ADR and is not changed here.

Corrected afterwards, on the maintainer's word (2026-12-06): the
generated functions name their parameters only inside the derived
table of their arguments, where no column of the updated table can be
meant; every column they read is qualified with its table; and the
variables of `_restart` beside a cycle table are read through the
label of their block. `CustomMappingEndToEndTest` calls every function
on tables with the columns `task_id`, `expected_version`, `actor`,
`restart_lane`, `cycle_id` and `restart_cycle`; before the correction
the first call failed with `column reference "restart_lane" is
ambiguous`. The signatures of the functions are unchanged. The
qualified columns are in the clauses the JDBC statements share, whose
text changes with them and whose effect does not.

A review of that correction (2026-12-06) found that the label of the
block, `restart`, made `_restart` fail for a task table of that name
without a schema: `"restart"."lane"` could be the variable or the
column. Run against PostgreSQL, it failed with `column reference
"restart.lane" is ambiguous`; with a schema in the table's name it did
not. The functions now give their tables the aliases `move_task` and
`move_cycle` and read every column through them, and the label is
`move_var`, so no name of the application is a qualifier.
`CustomMappingEndToEndTest` has three tests in place of the one above:
the task functions and the cancel function of the cycle table on
columns named `task_id`, `expected_version`, `actor`, `cycle_id`,
`cycle_status` and `lane`, the second with two open tasks that it
cancels, and `_restart` on tables named `move_var` and `move_task`.
The first two fail against the code before the correction; the third
fails against the correction with its label set to `move_var`.

Amended by ADR 0078 (2026-12-25): a `PENDING` task has a status reason
when its handler reported the task's own resource as unavailable. The
claim clears it, so a `RUNNING` task has none, as before.
