# The reason for the status of a task

- Status: proposed
- Date: 2026-12-06

## Context

The error column of a task, `last_error` in the generated schema, holds
two kinds of text since ADR 0054:

- what an attempt left: the description of what the handler threw
  (ADR 0049), the validator's reason for a refused result, the text of
  a lock that expired;
- what somebody said about the status of the task: the reason of a
  hold, from the rule of the type, an operator, the handler's
  `HandOverException` or the pause of a cycle, the reason of a cancel,
  and the reason a handler gave when it deferred the task with
  `RetryLaterException` or `ResourceUnavailableException` (ADR 0035).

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
left and nothing else. A hold, a resume, a cancel and a deferral no
longer write the error column.

### The column

- `TaskColumns` gains the concept `statusReason`, with the default
  column name `status_reason`. The generated table has it as `text`,
  nullable, as `last_error` is.
- `TaskRecord` gains `statusReason: String?`.
- The column is not null while the task is `ON_HOLD`. It is not null
  while the task is `SCHEDULED` exactly when its handler deferred it,
  and it may be not null while the task is `CANCELLED`. In every other
  status it is null.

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
- `finish` writes the error column as today, for a failed attempt, a
  refused result and an expired lock, and leaves the status reason
  alone: a task it is called for is `RUNNING` and has none.
- `NewTask.reason` stays and is written to the new column. It is still
  required exactly when the status is `ON_HOLD`.

### What reads it

- `resumeCycle` gives back the tasks of the lane that are `ON_HOLD`
  with the status reason `cycle paused`, and `resumeHeld(cycleId,
  reason, actor)` resumes those with the given reason. Both compare
  the new column where they compare the error column today.
- The view `_on_hold` gains the column. The generated `_hold` and
  `_cancel` write it, `_resume` clears it; none of them writes the
  error column.
- `PostgresSchemaCheck` reports a missing column as it reports every
  missing column of the mapping (ADR 0051): an error.
- `OperatorMove.reason` and `onHeld(id, type, reason)` are unchanged.

- A deferred task is told from a task that waits for its next attempt
  by the column: `SCHEDULED` with a status reason was deferred,
  `SCHEDULED` with `attempts` above 0 and none waits after a failure.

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
- `ErrorText` decides about `lastError` only. `ErrorText.REASONS`, the
  default, shows the error column of a `FAILED` task that kept its
  refused result, which is the validator's reason, and of no other
  task. It no longer shows the column of `CANCELLED` and `ON_HOLD`
  tasks: what somebody said about them is in `reason`.

### What stays as it is

- The reason of a hold is required, a blank one is refused, and the
  rule of a type may not return `cycle paused` (ADR 0054). The pause
  still knows its tasks by that text.
- The validator's reason for a refused result stays in the error
  column. It is what the last attempt left.
- `onDeferred(task, runAt, reason)` and the log entry of a deferral.
- A resource block (ADR 0035) and its reason in the block table.
- `resumedBy` and `resumedAt`.
- The listener and the meters of `pendenz-micrometer`.
- The core has no column for the kind of a hold; ADR 0054 rejected
  one, and this ADR does not add it. The status reason is text.
- The length of a reason is not limited by the library. A column the
  application made narrower than a reason refuses the write at the
  caller, as the error column does today.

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
ADR 0031); the view `_on_hold` shows the reason; the schema check
reports a table without the column; a mapping that names the column
differently works end to end.

MCP: `get_task` of a task cancelled without a reason after a failed
attempt shows no `lastError` and no `reason` with the default; with a
reason it shows `reason`; a held task and a deferred task show
`reason`; `ErrorText` that shows nothing still leaves `reason`;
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
  something else maps the concept to another name. The guide's
  statements for an existing table write the reason of rows that were
  `AWAITING_APPROVAL` and `QUARANTINED` into the new column and leave
  `last_error` as it is.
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
  the version.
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
  field; the statements of `TaskSql` and `CycleSql` that bind a reason
  bind it to the new column; `resume`, `resumeLane` and `releaseLane`
  no longer clear the error column; `defer` writes the new column and
  leaves the error column; `promote` clears the new column.
- Public API: `TaskColumns.statusReason` and `TaskRecord.statusReason`
  are added, and the constructors of both change; `pendenz-mcp` gains
  `ReasonText` and `Builder.reasonText`. The API files of `core`,
  `core-java` and `mcp` change.
- ADR 0054 gets a note: the reason of a hold is no longer in the error
  column. ADR 0035 and ADR 0055 get one: the reason of a deferral is
  in the status reason, and a waiting task reads why from there or,
  after a failed attempt, from the error column. The open finding of
  the review, `ErrorText.REASONS` and cancelled tasks, is closed by
  this ADR.
- Documents: README and concepts (the status table, held tasks), the
  guide (hold and resume, the table for an existing table, "What
  `last_error` says"), the recipes, `agents.md`, the changelog.

## Open decisions

Each with the proposal this draft follows.

1. **Whether the reason gets a column of its own.** A column
   (proposed), or one of the rejected alternatives: close the finding
   in the MCP module alone, or clear the error column on a cancel
   without a reason.
2. **The name.** The concept `statusReason` with the default column
   `status_reason` (proposed), or `reason`, which is shorter and more
   likely to meet a column of the application, or `hold_reason`, which
   does not fit the reason of a cancel or of a deferral.
3. **Whether the reason of a cancel goes there too.** Yes (proposed):
   the row then says why it is cancelled apart from what its last
   attempt left. Or only the reason of a hold, with the cancel writing
   the error column as today; the finding about cancelled tasks then
   needs a fix of its own.
4. **What `complete` and `restart` do with it.** They clear it
   (proposed): the column says why the task is in its present status.
   Or they keep it as history, and the column is then not null in
   statuses where nobody reads it.
5. **A cancel without a reason.** Keeps what the column holds
   (proposed, as ADR 0054 decided for a held task), also the reason of
   a deferral; or keeps the reason of a hold only; or always clears.
6. **The validator's reason for a refused result.** Stays in the error
   column (proposed): it is what the attempt left, and `FAILED` with a
   result tells it apart. Or it moves to the status reason, and
   `FAILED` becomes a third status with one.
7. **The reason of a deferral.** Moves to the status reason
   (proposed, the maintainer's direction of 2026-12-06: no column for
   two things), cleared by the promotion. Or it stays in the error
   column.
8. **The form of a deferral's reason.** The handler's text alone
   (proposed); the time is in `run_at`. Or the text of today with its
   prefix and the time.
9. **What the MCP module shows.** The status reason through a rule of
   its own, `ReasonText` (proposed, the maintainer's direction of
   2026-12-06), or always.
10. **The default of that rule.** Everything in the column (proposed),
    which shows an agent the reason of a deferral, new for it. Or the
    reasons of held and cancelled tasks only, which is what an agent
    sees today.
