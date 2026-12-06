# The status of a task between two attempts

- Status: accepted
- Date: 2026-12-02

## Context

A task whose attempt failed and that has attempts left becomes
`RETRY_PENDING`, with `run_at` at the time the retry policy gave
(ADR 0002). A task its handler deferred (ADR 0035) becomes
`RETRY_PENDING` as well, with `attempts` set back to the value before
the claim.

For the worker the status is `SCHEDULED` under another name. Read from
the code:

- The promotion reads and moves both with the same statements:
  `dueIds` and `promote` bind `status IN (?, ?)` with `SCHEDULED` and
  `RETRY_PENDING`, and the generated `_due_idx` has both in its
  predicate. Once its run time has passed, a task between two attempts
  is `PENDING` like any other.
- The claim, the lock expiry and the heartbeat do not name this
  status; the claim takes `PENDING` rows.

Where the two are told apart today:

| Place | `SCHEDULED` | `RETRY_PENDING` |
|---|---|---|
| A repeat enqueue with `OnDuplicateKey.REPLACE` (ADR 0044) | replaces the task | is ignored |
| The same once the task was promoted to `PENDING` | replaces the task | replaces the task |
| Backlog and the gauge `pendenz.tasks.backlog` | a count of its own | a count of its own |
| The cycle progress view | a column of its own | a column of its own |
| The pause of a cycle, and its resume | held, given back as `SCHEDULED` | held, given back as `SCHEDULED` |
| An operator's quarantine, a cancel, the open occurrences of a schedule | same | same |

Two of these already blur the status:

- A task the pause of a cycle set aside during its backoff comes back
  as `SCHEDULED` with its retry time. ADR 0031 rejected restoring
  `RETRY_PENDING` "for a difference the `attempts` column already
  shows".
- A deferred task is `RETRY_PENDING` although no attempt of it failed.
  ADR 0035 chose the status because it "already means: waits for its
  time to try again".

What the status adds is a count: how many tasks are in a backoff right
now. The worker reports every retry as it happens, through
`onRetryScheduled`, `onDeferred` and the outcomes `retry` and
`deferred` of `pendenz.tasks.execution`.

The statements for an existing table were measured for this ADR, ADR
0053 and ADR 0054 together; ADR 0053 has the numbers, the rename of
2 000 `RETRY_PENDING` rows among them.

### Measurements

2026-12-06, PostgreSQL 17.11 through the test helper, a throwaway test
that is not part of the repository. A table of 400 000 rows with the
indexes generated today, so `_due_idx` has both statuses in its
predicate; 4 000 rows `SCHEDULED`, half of them due; analysed. `dueIds`
as a prepared statement, nine runs each with `EXPLAIN (ANALYZE,
BUFFERS)`, a limit of 100:

| `dueIds` binds | Plan | Median | Range |
|---|---|---|---|
| two statuses, as today | index scan on `_due_idx` | 0.08 ms | 0.07 to 0.30 |
| one status, as this ADR decides | index scan on `_due_idx` | 0.08 ms | 0.07 to 0.11 |

Twelve executions of the one-status form through one
`PreparedStatement` of the driver showed the index scan on `_due_idx`
every time.

Not measured: `promote`, which finds its rows by the primary key
today; a table with an index regenerated for one status; a worker of
this version on a table that still has `RETRY_PENDING` rows.

## Decision

`RETRY_PENDING` is removed. A task that waits for its next attempt is
`SCHEDULED`, with the run time the retry policy or the handler gave.

### What is written

- `finish` writes an `Outcome.Retry` as `SCHEDULED`, with what it
  writes today beside the status: the run time, the error of the
  attempt in `last_error`, no finish time, the lock cleared.
- `defer` writes `SCHEDULED`, with the run time, the reason and
  `attempts` set back, as today.
- `SCHEDULED` means what it says today: the run time lies ahead. That
  a task ran before is read from `attempts`, and why it waits from
  `last_error`: the error of the failed attempt, or the text of the
  deferral with its prefix.

### What reads it

- The promotion takes `SCHEDULED` rows; `dueIds` and `promote` bind
  one status. The generated `_due_idx` has the predicate `status IN
  ('SCHEDULED')`.
- `TaskStatusTransitions`: `RUNNING` may become `SCHEDULED`. Every set
  that names `RETRY_PENDING` today names `SCHEDULED` already.
- The backlog and its gauge count such a task under `SCHEDULED`, and
  the cycle progress view under `scheduled`.

### A repeat enqueue between two attempts

`OnDuplicateKey.REPLACE` replaces a task that is `PENDING` or
`SCHEDULED` (ADR 0044). With this ADR that includes a task in its
backoff, as it includes a task after its backoff today. The
replacement writes what it writes today: payload, run time, lane,
priority, resource and preview are the new ones; `attempts` and
`last_error` stay, so the retry policy goes on counting from the
earlier attempts.

### What stays as it is

- `Outcome.Retry` and `Outcome.Deferred` in the store seam,
  `onRetryScheduled` and `onDeferred` in the listener, and the
  outcomes `retry` and `deferred` in `pendenz-micrometer`.
- The retry policy and what it is asked.
- `run_at` is overwritten by a retry and by a deferral, as today. The
  time a task was first planned for is in no column.
- The pause of a cycle holds a task in its backoff, and the resume
  gives it back as `SCHEDULED` with its run time.
- A `CHECK` on the status column that still lists `RETRY_PENDING`
  takes everything this ADR writes. An existing `_due_idx` with both
  statuses in its predicate still serves the promotion (measured,
  above).

### Tests

Unit tests of the model: `RUNNING` may become `SCHEDULED`; the rules
that hold for all statuses hold for the remaining ones.

In-memory store, with a controlled clock:

- a handler that throws with attempts left: `SCHEDULED` with the run
  time of the policy, `attempts` 1, the error stored, `onRetryScheduled`
  heard once; at the run time it is promoted and runs again;
- a handler that throws `RetryLaterException` on its first run:
  `SCHEDULED` with the given time and `attempts` 0;
- a type with `REPLACE`: a repeat enqueue during the backoff replaces
  payload and run time and keeps `attempts` and `last_error`; the
  next failure is counted from the earlier attempts;
- a type with `KEEP`: the repeat is ignored;
- the backlog counts a task in its backoff under `SCHEDULED`.

Store contract, for both stores: `finish` with `Outcome.Retry` and
`defer` leave `SCHEDULED`; a promotion takes the row once it is due.

PostgreSQL: a retry and a deferral are promoted at their run time;
the plan tests of ADR 0028 bind one status and `dueIds` still walks
`_due_idx`; the cycle progress view has no column for the removed
status.

## Rejected alternatives

- **Keep the status.** Nothing changes for readers of the schema, and
  the number of tasks in a backoff stays a count per status. The
  status keeps its two inexact cases, the deferral and the resume
  after a pause, and the promotion keeps two statuses for one rule.
- **Keep it and make it exact**, with a status of its own for a
  deferral and the status restored after a pause. ADR 0035 rejected
  the first because the status model is part of the schema, and
  ADR 0031 the second because it needs a column for the status before
  the pause.
- **Refuse a replacement while `attempts` is above zero.** It would
  keep the reason ADR 0044 gave: the error and the attempts belong to
  the old payload. It would also refuse a replacement of a `PENDING`
  task that ran before, which is replaced today, and a deferred task
  on its first run has `attempts` 0 and would be replaced anyway.
- **A replacement that clears `attempts` and `last_error`.** The new
  payload would get all attempts of the policy. A caller could then
  keep a failing task alive by enqueueing it again, and ADR 0044
  decided that the task stays the one the first enqueue created.

## Consequences

- A reader of the schema that filtered by `RETRY_PENDING`, a query, a
  dashboard or a user interface, filters by `SCHEDULED` and
  `attempts > 0`. That is true for a task after a failed attempt, and
  also for a task that failed once, was deferred or paused, and waits
  again.
- The backlog has no count of tasks in a backoff, and the gauge
  `pendenz.tasks.backlog` loses the series with the status
  `RETRY_PENDING`. A rate of retries is read from
  `pendenz.tasks.execution` with the outcome `retry`.
- A type with `OnDuplicateKey.REPLACE` has its task replaced during a
  backoff, where the repeat was ignored. The new run time takes the
  place of the retry time: a repeat that asks for "now" ends the
  backoff. A caller that enqueues such a task again and again while
  its handler fails uses up the attempts at its own pace, not at the
  pace of the retry policy, and the task is `FAILED` sooner. A repeat
  after a deferral runs the handler before the time it asked for; a
  resource that is blocked (ADR 0035) stays blocked for the claim.
- An existing table needs its `RETRY_PENDING` rows renamed to
  `SCHEDULED` before workers of this version start. A row left with
  the old name is not promoted and cannot be read, since `TaskStatus`
  no longer has it. Read from the code, not run: `find` and `tasks`
  throw `IllegalArgumentException` when they meet such a row, and so
  do `cycleProgress` for its cycle and the check of a schedule whose
  newest occurrence it is, on every pass. Workers of the earlier
  version are stopped first: one that still runs writes the old name.
- Going back to the earlier version needs no statement: it reads the
  renamed rows as `SCHEDULED` tasks and promotes them at their run
  time.
- The tool `list_tasks` of the MCP module loses the value in its
  status filter; a call that still sends it is refused.
- A Kotlin `when` over `TaskStatus` stops compiling.
- A custom `TaskStore` writes a retry and a deferral as `SCHEDULED`. A
  custom dialect binds one status in `dueIds` and `promote`.
- Removed public API: `TaskStatus.RETRY_PENDING`. Changed:
  `TaskStatusTransitions`, and what `SqlDialect` documents for `dueIds`
  and `promote`. The API file of `core` changes.
- With ADR 0053 and ADR 0054 the status model has seven statuses:
  `SCHEDULED`, `PENDING` and `RUNNING`, `ON_HOLD`, and `SUCCEEDED`,
  `FAILED` and `CANCELLED`. ADR 0002 is then superseded by the three
  together.
- ADR 0002, 0031, 0035 and 0044 get a note that points here.
- Documents: the README and the concepts page (the status table,
  "Decisions a handler reports"), the guide ("When a handler fails",
  "Idempotency", "Indexes the queries expect", "Create the table"),
  the recipes that list waiting statuses, `metrics.md`, the catalog
  and helpdesk examples, the changelog.

## Decisions taken with the acceptance (2026-12-06)

All as proposed.

1. `RETRY_PENDING` is removed; a task between two attempts is
   `SCHEDULED`.
2. A repeat enqueue during a backoff replaces the task and keeps
   `attempts` and `last_error`.
3. The backlog has no count of tasks in a backoff; the listener and the
   execution counter report retries.

## Noted during implementation

No deviation from the text.

Decided without asking:

- `TaskStatusTransitions.holdable` is `SCHEDULED` and `PENDING`. A task
  in its backoff was holdable before, as `RETRY_PENDING`, and stays so
  under its new status.
- `JdbcTaskStore.finish` writes the finish time when the status of the
  outcome is finished, read from `TaskStatus.isFinished`, where it
  compared with `RETRY_PENDING` before.
- The schema check takes the longest status name from `TaskStatus`. It
  now asks for 9 characters, the length of `SCHEDULED` and `CANCELLED`;
  a column of `varchar(10)`, which the check reported before, passes.
- `Occurrences.OPEN` and the set of waiting statuses of the backlog
  lose the removed status and are otherwise unchanged. An occurrence in
  its backoff keeps the series of its schedule waiting, as before.
- The examples `catalog` and `helpdesk` listed the removed status in
  the sets they use to tell running work from finished work; the entry
  is removed.

Tests:

- Run against the main code before this ADR, 37 of 1255 tests of
  `core` fail. Four of the new tests pass there as well, because they
  state what stays: a repeat enqueue with `OnDuplicateKey.KEEP` during
  a backoff is ignored, `dueIds` returns no retry and no deferral
  before its run time, `promote` takes both once they are due, and a
  deferral runs at its time on PostgreSQL.
- The test of the cycle progress view counts the status columns of the
  view and expects seven. It names the number, so a status added later
  changes this test with the view.

Found and not changed:

- The prefix `deferred` in `last_error` is the only mark that tells a
  deferral from a failed attempt in the row; `attempts` is 0 for a task
  deferred on its first run and for a task that never ran.
- No earlier entry of the changelog names `RETRY_PENDING`, so none
  needed a note.

## Noted in the review of the implementation (2026-12-06)

Found and fixed, all in tests:

- The replacement during a backoff was tested through the in-memory
  store only. The store contract now has it for both stores: the
  replaced row keeps `attempts` and `last_error`.
- The test of the backlog in the in-memory mode stood in the group of
  `runPending`; it has a group of its own.
- The PostgreSQL test of a retry asserted the waiting row and the
  finished one. It now asserts the run at the retry's time; the row
  between the attempts is the subject of the store contract.

Changed with ADR 0056 (2026-12-06): a deferred task reads why it waits
from the status reason, which the promotion clears; a task that waits
after a failed attempt reads it from the error column, as decided
here. `SCHEDULED` with a status reason was deferred.
