# A finished task can run again

- Status: accepted
- Date: 2026-12-02

## Context

ADR 0002 sorts the statuses into three groups by who acts next:
active, waiting for a human, final. Three rules hang on the groups:

- A final status, `SUCCEEDED` or `CANCELLED`, has no outgoing
  transition.
- Retention removes final rows only (ADR 0011, ADR 0045).
- A cycle is `FINISHED` when none of its tasks is active or waiting
  for a human (ADR 0016).

`FAILED` and `REJECTED` are in the group that waits for a human: the
attempts are used up, or the validator refused the result (ADR 0020),
and the library does nothing more until a person restarts the task,
marks it done or cancels it.

That fits work somebody wants done: an invoice that was not sent has
to be sent. It does not fit work the next run does again. An example:
a cycle starts every night with one task per data source and refreshes
that source through an external API. A source whose API does not
answer fails three attempts. Tomorrow's cycle has a task for the same
source. Nobody restarts tonight's task and nobody cancels it; at most
somebody reads the next day why it failed. For such a type, each run
with a failure leaves behind

- its `FAILED` rows, which retention never removes,
- its cycle row, which stays `ACTIVE` and is never removed either,
- and, for a task with an idempotency key, the key, which stays taken
  as long as the row exists (ADR 0009).

What an application can do today is the path ADR 0011 names: cancel
the failed row, by hand, by a job, or by a `TaskListener` that calls
`cancel` in `onFailed`. The row is then `CANCELLED` with the handler's
error in `last_error`.

The other side of the same rule: a task that is `SUCCEEDED` or
`CANCELLED` cannot run again. An application that wants the work once
more enqueues a new task, and for a task with an idempotency key that
is refused until retention has removed the row.

What the code does at the places this ADR changes, read from it:

- `restart` takes a task from `FAILED`, `REJECTED` or `QUARANTINED` to
  `PENDING`, sets `run_at` to the earlier of its value and now, clears
  the finish time and the lock, and keeps `attempts`, `last_error`,
  the result and the approval columns (ADR 0031). The API statement
  locks the row with `FOR UPDATE` and checks the status; the generated
  `_restart` checks the version as well.
- `complete` takes the same three statuses to `SUCCEEDED` and does not
  touch the result: a `REJECTED` task keeps the result the validator
  refused, which is thereby accepted.
- `cancel` takes every status that is not final; `quarantine` takes
  `PENDING`, `SCHEDULED`, `RETRY_PENDING`, `FAILED` and `REJECTED`.
- `finish` writes a rejected result as `REJECTED` with the result in
  the result column, the validator's reason in `last_error` and a
  finish time. A failure has no result.
- A cancelled task whose handler has not returned keeps its lock until
  the handler returns or the lock expires (ADR 0031).
- `deleteFinished` and `archiveFinished` bind two statuses,
  `status IN (?, ?)`; the generated `_retention_idx` has the predicate
  `status IN ('SUCCEEDED', 'CANCELLED')`. The set of final statuses is
  written out in `Maintenance`, `TaskStore`, `JdbcTaskStore` and
  `InMemoryTaskStore`.
- `finishCycles` marks an `ACTIVE` cycle `FINISHED` when no task of its
  lane has a status that is not final. `CycleStatusTransitions` gives
  `FINISHED` and `CANCELLED` no outgoing transition.
- Nothing checks the status of a cycle when a task of it is restarted.
  Today a `FINISHED` cycle holds only `SUCCEEDED` and `CANCELLED`
  tasks, which cannot be restarted.

### Measured before the decision

Against PostgreSQL 17.11 through `PostgresDatabase`, in throwaway
tests that are not committed. The statements were written by hand in
the form this draft describes, on tables with the generated indexes.

**A cycle with failed tasks, today** (2026-12-01). A cycle of 20
tasks; the type has `ExponentialBackoff(maxAttempts = 3)` and
`Retention.delete(1 ms)`; the handler throws for 2 of the 20 tasks on
every attempt. Read 2 s after the last task had left the active
statuses, after about 20 maintenance sweeps, one run per case:

| Case | Task rows left | Cycle row |
|---|---|---|
| Today | 2, both `FAILED` | `ACTIVE`, no finish time |
| A listener cancels in `onFailed` | none | removed |

**Retention over three statuses** (2026-12-02). A table of 400 000
rows: 200 000 of the type `refresh-source` (185 000 `SUCCEEDED`, 5 000
`CANCELLED`, 5 000 `FAILED`, 5 000 in the other statuses) and 200 000
`SUCCEEDED` rows of a second type, finish times spread over 30 days,
analysed. The statement is `deleteFinished` with `LIMIT 500`, run
through the JDBC driver as the store does, a new `PreparedStatement`
per call with bound values, 40 times on one connection; the time is
that of the call, median of runs 11 to 40, for a sweep that finds
nothing due:

| Statement | Retention index | Median | Range |
|---|---|---|---|
| `IN (?, ?)`, `SUCCEEDED` and `CANCELLED` (today) | as generated today | 0.51 ms | 0.43 to 0.99 |
| `= ANY (?)`, all three | as generated today | 20.5 ms | 18.3 to 25.0 |
| `= ANY (?)`, all three | over three statuses | 0.45 ms | 0.36 to 0.74 |
| `= ANY (?)`, `FAILED` alone | over three statuses | 0.46 ms | 0.38 to 0.64 |

Dropping the retention index and creating it over three statuses took
190 ms (188 to 202, five runs). With today's index, a statement over
three statuses is not implied by the predicate of the index, and the
planner reads every row of the type; this was read from the plan on
2026-12-01 for the same shape with another third status.

**A restart against retention** (2026-12-02). One `FAILED` row past
its period, two connections, one run per case. The restart is the
`move` statement of today with the three finished statuses and the
lock condition of this draft:

| Case | Result |
|---|---|
| The restart runs first and has not committed | Retention removes nothing; after the commit the row is `PENDING` and retention still removes nothing |
| Retention runs first and has not committed | The restart waits; after the commit it changes no row, and the row is gone |
| The row is `CANCELLED` with a lock | The restart changes no row; after the lock is cleared it changes one |

**A restart in a cycle** (2026-12-02). The restart as this draft
describes it: lock the cycle row, move the task, set a `FINISHED`
cycle to `ACTIVE`. One run per case:

| Case | Result |
|---|---|
| The sweep over an `ACTIVE` cycle with one `FAILED` and one `SUCCEEDED` task, with `FAILED` no longer blocking | The cycle is `FINISHED` |
| Restart of a `FAILED` task in a `FINISHED` cycle | Task `PENDING`, cycle `ACTIVE`; the next sweep leaves it; a sweep after the task succeeded finishes it again |
| Restart holds the cycle row, a cancel of the cycle comes meanwhile | The cancel waits, then cancels the cycle and both of its unfinished tasks, the restarted one included |
| The cancel holds the cycle row, the restart comes meanwhile | The restart waits, finds the cycle `CANCELLED` and changes nothing |
| As before, the restart without the lock on the cycle row | The restart does not wait; the cycle is `CANCELLED` and has a `PENDING` task |

The restart of a task without a cycle took 0.60 ms (0.45 to 4.34), the
restart with the lock and the reopening 1.13 ms (0.91 to 2.62), each
the median of runs 11 to 40 with its commit.

**A restart against the sweep that finishes cycles** (2026-12-06). An
`ACTIVE` cycle with one `FAILED` and one `SUCCEEDED` task, so the next
sweep would finish it. Two connections, three runs per case, the same
result in each:

| Case | Result |
|---|---|
| The restart holds the cycle row; the sweep is `finishCycles` of today with `FAILED` no longer blocking | The sweep waits, and after the commit of the restart it marks the cycle `FINISHED`; its task is `PENDING` |
| As before, the restart also writes the cycle row | The same |
| The restart holds the cycle row; the sweep first locks its candidates with `FOR UPDATE SKIP LOCKED` and finishes only those | The sweep does not wait and finishes nothing; the cycle is `ACTIVE`, and the next sweep leaves it |
| That sweep holds the cycle row and has finished it; the restart comes meanwhile | The restart waits, reads `FINISHED`, reopens the cycle; cycle `ACTIVE`, task `PENDING` |

In the first two cases the sweep judges the tasks by the snapshot its
statement took before it waited. The sweep in two statements, on 2 000
cycles of which 20 are `ACTIVE` with 20 tasks each and nothing to
finish, took 0.84 ms (0.67 to 5.14) against 0.65 ms (0.55 to 1.31) for
the one statement of today, each with its commit, the median of runs
11 to 40.

**An existing table** (2026-12-02), on the 400 000 rows above, five
runs. The numbers are for the statuses of this ADR, of ADR 0054 and
of ADR 0055 together, which is how they were measured:

| Statement | Median | Range |
|---|---|---|
| One `UPDATE` that renames the status of 4 000 rows | 30.3 ms | 28.3 to 37.1 |
| `DROP CONSTRAINT` of the status `CHECK` | 1.1 ms | 1.0 to 2.8 |
| `ADD CONSTRAINT` with the new list (three runs) | 41.3 ms | 37.0 to 43.2 |
| the same with `NOT VALID` (two runs) | 0.8 ms | 0.7 to 0.8 |
| `VALIDATE CONSTRAINT` afterwards (two runs) | 44.3 ms | 37.9 to 44.3 |

Read from the code, not measured: everything in the list at the end
of the context, and that every place that writes `FAILED` goes through
`finish`, which writes the result column with every outcome. Derived,
not measured: the listener that cancels is delivered at most once
(ADR 0032), so a process that ends between the commit of `FAILED` and
the call leaves the row `FAILED`. Not run, because it does not exist
yet: the worker and the stores with the changes of this draft.

## Decision

A task that has ended, `SUCCEEDED`, `FAILED` or `CANCELLED`, is
**finished**: retention may remove it, a cycle is finished with it,
and as long as the row exists it can be restarted. `FAILED` moves into
this group, `REJECTED` becomes `FAILED`, and the group loses the rule
that nothing leads out of it.

### The groups

| Group | Statuses | Rule |
|---|---|---|
| active | `SCHEDULED`, `PENDING`, `RUNNING`, `RETRY_PENDING` | the worker acts |
| waiting for a human | `AWAITING_APPROVAL`, `QUARANTINED` | nothing happens until somebody decides |
| finished | `SUCCEEDED`, `FAILED`, `CANCELLED` | the run has ended; retention applies; a restart is possible |

In `TaskStatus.Kind`, `FINAL` becomes `FINISHED`, and `isFinal`
becomes `isFinished`. ADR 0054 and ADR 0055 are about the first two
rows; this ADR decides the third.

`FAILED` keeps its meaning for a reader of the row: the attempts are
used up or the result was refused. What changes is what follows from
it.

### A rejected result is a failure

The status `REJECTED` is removed. A result the validator refuses is
written as `FAILED`, with what `REJECTED` rows hold today: the result
in the result column, the validator's reason in `last_error`, the
finish time. The retry policy is still not asked, and follow-ups are
still dropped (ADR 0020).

- A `FAILED` row with a result is a refused result; one without is a
  failure of the handler, of the lock or of the write.
- `Outcome.Rejected` stays in the store seam and `onRejected` stays in
  the listener; `pendenz-micrometer` keeps the outcome `rejected`. Who
  reacts to a refused result does not have to read the row.
- `complete` accepts the result, as today: the row becomes `SUCCEEDED`
  and keeps it.

### Leaving a finished status

| Operation | From | To | Condition |
|---|---|---|---|
| `restart` | `SUCCEEDED`, `FAILED`, `CANCELLED` (and `QUARANTINED`, as today) | `PENDING` | a `CANCELLED` row has no lock |
| `complete` | `FAILED` (and `QUARANTINED`, as today) | `SUCCEEDED` | |

- **The restart writes what it writes today** (ADR 0031): `PENDING`,
  `run_at` the earlier of its value and now, finish time and lock
  cleared, the version raised. `attempts`, `last_error`, the result
  and the provenance stay until the next outcome overwrites them. A
  task whose attempts were used up therefore has one attempt after a
  restart, as today.
- **A cancelled task that still has a lock is not restarted.** Its
  handler has not returned (ADR 0031), and a restart would let a
  second handler of the same task run beside it. The restart returns
  false; it succeeds once the worker or the maintenance sweep has
  cleared the lock.
- **A task that was declined can be restarted.** `decline` writes
  `CANCELLED`, and a restart moves the row to `PENDING` without asking
  the approval rule of the type and without an approval. The same
  holds for a task cancelled while it awaited approval. An application
  that holds tasks for approval decides who may call `restart` as it
  decides who may approve (ADR 0052).
- **`cancel` and `quarantine` no longer take a `FAILED` task.** Both
  stop a task that would otherwise run or wait; a finished task does
  neither. `cancellable` is every status that is not finished.
- **Restarting a `SUCCEEDED` task runs its handler again**, with
  everything a success writes: the result is replaced, and follow-ups
  (ADR 0019) and cycle starts (ADR 0047) of the handler are written
  again. A follow-up with an idempotency key meets its earlier row and
  is not inserted twice; one without is.
- **An occurrence of a schedule** that is restarted runs beside the
  open occurrence of its series, as a restarted failed occurrence does
  today (ADR 0033, noted during implementation).

The generated functions `_restart`, `_complete`, `_quarantine` and
`_cancel` take the same statuses and the same condition, from
`TaskStatusTransitions`.

### Retention

- `Retention.delete` and `Retention.archive` cover all three finished
  statuses.
- `Retention.byStatus(succeeded, failed, cancelled)` has three parts,
  each required. A rule per status names every finished status.
- `deleteFinished` and `archiveFinished` of the dialect bind the
  statuses as one array, `status = ANY (?)`, in place of the two
  values of today: all three for `delete` and `archive`, one for each
  part of a `ByStatus`. The sweep stays one statement per rule.
- `_retention_idx` has the predicate `status IN ('SUCCEEDED',
  'FAILED', 'CANCELLED')`.
- The default stays `Retention.keep()`: a type without a rule keeps
  its failed rows, as today.
- A row that retention removed cannot be restarted, and its
  idempotency key is free (ADR 0009). When retention and a restart
  meet the same row, the one that locks it first wins, as measured.
- Finished cycles of the type go after the shortest of the periods,
  once no task of theirs is left (ADR 0045).

The finished statuses are named in one place, `TaskStatus.Kind`, and
the four written-out copies go.

### Cycles

- **A cycle is `FINISHED` when every task of it is finished.** A
  `FAILED` task no longer keeps it `ACTIVE`. How a run ended is read
  from the progress view, which keeps its count per status.
- **A restart in a `FINISHED` cycle sets the cycle `ACTIVE` again**,
  in the transaction of the restart, and clears its finish time.
  `CycleStatusTransitions` gains `FINISHED -> ACTIVE`. The sweep marks
  the cycle `FINISHED` again when the task has ended.
- **A restart in a `CANCELLED` cycle is refused.** It returns false
  and changes nothing. A cancelled cycle stays one whose tasks do not
  run.
- **The restart locks the cycle row first**, then moves the task. The
  cancel of a cycle locks the cycle row and then its tasks; with the
  same order the two cannot pass each other, as measured: without the
  lock, a cancelled cycle was left with a `PENDING` task.
- **The sweep locks the cycles it may finish before it looks at their
  tasks.** `finishCycles` becomes two statements in one transaction:
  the first locks the `ACTIVE` cycle rows with `FOR UPDATE SKIP
  LOCKED` and returns their ids, the second finishes those of them
  that have no unfinished task. The lock of the restart alone does not
  keep the sweep of today from finishing the cycle, as measured. A
  cycle whose row another transaction holds is left to the next
  sweep. Without an `ACTIVE` cycle the sweep runs the first statement
  only.
- A restart in a `PAUSED` cycle runs the task, as approving a single
  task of a paused cycle does today (ADR 0018).
- `resumeCycle` still takes a `PAUSED` cycle only; it does not reopen
  a finished one.
- No cycle event is fired for the reopening. The restart is reported
  as the operator move it is.

A restart of a task without a cycle lane runs the statement of today
and reads no cycle. The generated `_restart` does the same as the API
when the functions were generated with a cycle table.

### What follows for readers of the schema

- The view `_needs_human` lists the tasks that wait for a human and
  no longer `FAILED` ones. `_failures` lists `FAILED` rows as today,
  refused results among them, grouped by their text.
- The backlog counts the statuses that are not finished, so `FAILED`
  leaves it, and with it the gauge `pendenz.tasks.backlog` with the
  status `FAILED`. Failures are counted by `pendenz.tasks.execution`
  with the outcomes `failed` and `rejected`, as today.
- `ErrorText.REASONS` of the MCP module shows the text of a `FAILED`
  task that has a result, which is the validator's reason, where it
  shows the text of a `REJECTED` task today.

### What stays as it is

- A type without a retention rule, and a task outside a cycle, behave
  as today except for the operations named above.
- The places that write `FAILED` (ADR 0026, 0038, 0048, 0049) and what
  they write.
- `FAILED` is not open for a schedule, and the next occurrence runs
  (ADR 0033).
- A repeat enqueue with the key of a finished task is ignored
  (ADR 0009, ADR 0044). A restart is the way to run it again.
- The retry policy and its signature. It is not asked on a restart.
- `PostgresSchemaCheck`. It reads neither `CHECK` constraints nor
  indexes (ADR 0051).
- A `CHECK` on the status column that still lists `REJECTED` takes
  everything this ADR writes.
- The known limits of pausing a cycle (ADR 0016).

### Tests

Unit tests of the model:

- the finished statuses are `SUCCEEDED`, `FAILED` and `CANCELLED`, for
  every status `isFinished` agrees with its kind;
- `restartable` holds the three finished statuses and `QUARANTINED`;
  `completable` holds `FAILED` and `QUARANTINED`; `cancellable` and
  `quarantinable` hold no finished status;
- `CycleStatusTransitions` allows `FINISHED -> ACTIVE` and nothing
  else out of `FINISHED`, and nothing out of `CANCELLED`.

In-memory store, through the public API with `runPending`:

- `restart` of a succeeded, of a failed and of a cancelled task: each
  is `PENDING` and runs again;
- `restart` of a succeeded task whose handler enqueues a follow-up
  with a key and one without: one row for the first, two for the
  second;
- `cancel` and `quarantine` of a failed task: false, row unchanged;
- a result the validator refuses: `FAILED` with the result and the
  reason, `onRejected` heard once and `onFailed` not; `complete` makes
  it `SUCCEEDED` with the same result;
- retention: a failed row past the period is removed by `delete`;
  with `byStatus` it follows the part for failed rows and not the
  other two;
- a cycle whose handler fails for some tasks: `FINISHED` after the
  sweep; a restart of one failed task: `ACTIVE`, then `FINISHED` again
  after the task ran;
- a restart of a failed task in a cancelled cycle: false, row and
  cycle unchanged.

Store contract, for both stores:

- `move` to `PENDING` from each finished status; from `CANCELLED` with
  a lock it changes nothing;
- `deleteFinished` and `archiveFinished` with all three statuses and
  with each one alone; a waiting row stays in both;
- every operation on a task in every status leaves the status
  unchanged or makes a legal transition (the test of ADR 0031).

PostgreSQL:

- the plan test of ADR 0028 for retention binds the three statuses
  and still reads the retention index;
- the row the API leaves and the row the generated function leaves
  are equal, for `_restart` from each finished status with and without
  a cycle;
- a restart while retention holds the row, and retention while a
  restart holds it, with two connections;
- a restart and a cancel of the cycle with two connections, in both
  orders: never a cancelled cycle with a task that is not finished;
- a restart and the sweep with two connections, in both orders: never
  a finished cycle with a task that is not finished; a cycle whose row
  is held is finished by the sweep after it;
- a declined task: `restart` returns true and the task runs;
- a task cancelled while its handler blocks: `restart` returns false
  until the handler has returned, then true, and the handler ran once
  at a time.

Java, in `core-java`: `Retention.byStatus` with its three parts.
Micrometer: a refused result counts as `rejected`; the backlog gauge
has no series for `FAILED`. MCP: `ErrorText.REASONS` shows the reason
of a refused result and no text of a failed handler.

## Rejected alternatives

- **An eleventh, final status `ABANDONED` and an option on the task
  type** that makes the worker write it in place of `FAILED`. This was
  the first draft for the example in the context. It keeps `FAILED`
  as a status that waits and adds a status, an option, an outcome and
  a listener event for types whose failures nobody decides. An
  abandoned task could not be restarted, also not one whose payload a
  worker of an older version could not read during a deploy.
- **Leave it and document the listener that cancels.** It works, as
  measured, and is delivered at most once, so an application also
  needs a job for what the listener missed. The row is then
  `CANCELLED` with a handler's error.
- **`FAILED` final without a restart.** The smallest rule. A failure
  that somebody does want to repair could then only be enqueued anew,
  and for a task with a key not before retention removed the row.
- **Restart from `FAILED` only**, with `SUCCEEDED` and `CANCELLED`
  final as today. One status of the group would then have a rule of
  its own, and a cancelled or succeeded task with a key still could
  not run again.
- **Keep `REJECTED`** as a status that waits. A cycle of a type with a
  validator would then stay `ACTIVE` on a refused result, which is the
  situation of the context under another name. ADR 0002 rejected the
  merge because a retry does not help with a refused result; the
  retry policy is still not asked.
- **The maintenance sweep reopens a cycle** that has a task which is
  not finished, as it finishes one. No change to the restart and to
  the generated function. The cycle would be `FINISHED` with a running
  task for up to one maintenance interval, and every sweep would probe
  every finished cycle, whose number grows without a retention rule.
- **The restarted task runs in a cycle that stays `FINISHED`.** No new
  transition. Pause and cancel take only an `ACTIVE` or `PAUSED`
  cycle, so the task could not be reached through its cycle.
- **A second execution of today's retention statement** for `FAILED`,
  so that a table with today's index keeps its plan. It costs one more
  statement per type and sweep for good, to spare an existing table
  one statement that took 190 ms.
- **The restart asks the approval rule of the type again**, so that a
  declined task waits for approval once more. The rule is code of the
  application, which the generated `_restart` cannot call; the API and
  the function would then write different rows, which ADR 0031 ended.
- **Leave the sweep as it is** and name a finished cycle with a
  running task as a known limit. The window is small: a restart that
  commits while the sweep's statement runs, in a cycle whose tasks are
  all finished. Until the task has ended, pause and cancel would not
  take the cycle. The lock costs one statement per sweep.
- **Clearing `attempts`, the error and the result on a restart.** The
  row would look new while it runs. `attempts` then no longer says how
  often the task ran, and ADR 0031 decided what a restart writes.

## Consequences

- **`Retention.delete` and `Retention.archive` remove failed rows.**
  An application that has such a rule and reads its failed rows later
  than the period loses them with this version. It names the period
  for failed rows with `Retention.byStatus`, with `keep()` for the
  behaviour of today.
- A cycle with failed tasks is `FINISHED`. Who recognised a run with
  failures by its cycle staying `ACTIVE` reads the count `failed` of
  the progress view.
- `cancel` and `quarantine` return false for a failed task. The
  recipes "bulk cancel" for failed rows and "put a task aside for
  investigation" change; the first is no longer needed for retention.
  A `TaskListener` that cancels in `onFailed`, the path ADR 0011
  names, gets false and no exception; with a retention rule it is no
  longer needed.
- `restart` is a way to run a task that was declined. An application
  that offers `restart` to its users without a check of its own
  offers a way around the approval. The guide says so where it shows
  the checks of ADR 0052.
- A restart of a succeeded task repeats what its handler does,
  follow-ups without a key included. Handlers are written for more
  than one run already, since an attempt can be repeated.
- An existing table needs, before workers of this version start:
  the `REJECTED` rows renamed to `FAILED`, since `TaskStatus` no
  longer reads the old name; the retention index built anew, 190 ms
  for 400 000 rows, without which each sweep reads every row of each
  type with a rule, 20 ms for 200 000 rows; and the views and
  functions dropped and generated anew, since they are created
  without `OR REPLACE`. The changelog and the guide give the
  statements. Workers of the earlier version are stopped first: one
  that still runs writes `REJECTED`.
- An operator finds a refused result under `FAILED`, in `_failures`
  and with `result IS NOT NULL`, and no failed task in `_needs_human`
  or in the backlog. A dashboard on the backlog gauge with the status
  `FAILED` loses its series.
- A Kotlin `when` over `TaskStatus` or over `TaskStatus.Kind` stops
  compiling. Status names are stable from 1.0 on (principle 8); this
  change comes before.
- A custom `TaskStore` removes failed rows in its retention methods
  without statuses, refuses a move out of `CANCELLED` while the row
  has a lock, and writes `Outcome.Rejected` as `FAILED`. A custom
  `CycleStore` gains the lock of a cycle row and locks the cycles it
  finishes before it reads their tasks. A custom dialect binds one
  array in `deleteFinished` and `archiveFinished`, and has two
  statements for `finishCycles`.
- The sweep runs one more statement when a cycle is `ACTIVE`, 0.2 ms
  in the measurement. A cycle whose row a long transaction of the
  application holds is not finished until that transaction has ended.
- Changed public API: `TaskStatus.REJECTED` removed;
  `TaskStatus.Kind` and `isFinal` renamed; the sets of
  `TaskStatusTransitions`; `CycleStatusTransitions`;
  `Retention.byStatus` and `Retention.ByStatus` with three parts, so a
  call with two stops compiling; `SqlDialect.deleteFinished` and
  `archiveFinished`; `CycleSql.finishCycles`, and what `CycleStore`
  documents for it. The API files of `core` and `core-java` change.
- ADR 0002, 0011, 0016, 0020, 0031 and 0045 get a note that points
  here.
- Documents: the README and the concepts page (the status table and
  "ten states"), the guide ("When a handler fails", "Retention",
  "Create the table" with the statements for an existing table,
  "Leaving Pendenz"), the SQL recipes, `metrics.md`, `agents.md`, the
  catalog and demo examples, the changelog.

## Decisions taken with the acceptance (2026-12-06)

All as proposed.

1. `FAILED` is finished: retention applies, a cycle finishes with it,
   and a restart stays possible.
2. All three finished statuses can be restarted.
3. `REJECTED` is removed; a refused result is `FAILED` with its result.
4. `cancel` and `quarantine` refuse a failed task.
5. `complete` takes a `FAILED` task, as today, and no `CANCELLED` one.
6. A restart resets nothing more than today.
7. A restart in a `FINISHED` cycle reopens the cycle in the same
   transaction, with a lock on the cycle row.
8. A restart in a `CANCELLED` cycle is refused.
9. `delete` and `archive` cover failed rows, and `byStatus` requires a
   part for them.
10. Retention reaches failed rows with one statement that binds the
    statuses as an array, and the index covers three statuses.
11. The backlog counts what is not finished.
12. The names are `Kind.FINISHED` and `isFinished`.
13. The sweep locks the cycles it may finish in a statement of its
    own.
14. A task that was declined can be restarted; the application decides
    who may restart.

## Noted during implementation

- The finished statuses are named once, as the internal set
  `FINISHED_STATUSES` beside `TaskStatus`, computed from the kind.
  Maintenance, both stores, the default methods of `TaskStore` and the
  generated retention index read it.
- `CycleStatus.isFinal` keeps its name. It covers `CANCELLED` and
  `FINISHED` and decides whether the cycle row has a finish time; the
  ADR renames the property of `TaskStatus` only.
- The lock of a cycle row is `CycleStore.lockCycle(tx, lane)`. It takes
  the lane of the task, not the id of the cycle, because the facade has
  the lane and the store has the id type that reads the id out of it.
  It returns null for a lane that is no cycle's, for text after the
  prefix that is no id, and for a cycle that no longer exists; the
  restart then runs as outside a cycle.
- `CycleSql` has two new statements, `lockCycle` and
  `lockFinishableCycles`, and `finishCycles` binds the ids the second
  returned. The JDBC store runs both sweep statements in the
  transaction `finishCycles` is called in.
- The rule for a cancelled row with a lock is part of every move, in
  `OperatorMoves.movable` and `PostgresMoves.movable`, not of the
  restart alone. No other move leads out of `CANCELLED`, so it changes
  nothing else, and the generated functions get it from the same place.
- `resumeCycle` names `PAUSED` as its only source. It read the sources
  from `CycleStatusTransitions` before, which now has `FINISHED` among
  the sources of `ACTIVE`.
- The cancel of a cycle no longer touches failed tasks of the cycle,
  since `cancellable` holds no finished status. A cancelled cycle can
  therefore have `FAILED` tasks beside its `CANCELLED` ones. The ADR
  does not name this; it follows from decision 4.
- The generated `_restart` reads the lane of the task before it locks
  the cycle row, and uses the variables `restart_lane` and
  `restart_cycle`. A mapping with a column of one of these names would
  make the function ambiguous; the parameters `task_id`,
  `expected_version` and `reason` of the functions have the same limit
  already.
- The catalog example no longer quarantines the task of the recalled
  product: a quarantine refuses a failed task. The task stays `FAILED`.
  The demo example keeps failed invoices with `Retention.byStatus`,
  because its operator restarts one and the type archives after two
  seconds.
- The statements for an existing table are in the guide under "A table
  created by an earlier version", and the changelog points there.
- Tests the ADR lists and where they are: the model in
  `TaskStatusTransitionsTest` and `CycleStatusTransitionsTest`; the
  in-memory cases in `OperatorInterventionsTest`, `RetentionTest`,
  `ResultTest` and `CycleTest`; the store contract in
  `TaskStoreContractTest`; PostgreSQL in `RestartEndToEndTest`,
  `IndexUseEndToEndTest` and `PostgresOperatorDdlEndToEndTest`. The
  two-connection tests hold a row with a second JDBC connection and
  wait until `pg_stat_activity` shows the other statement waiting for
  the lock. The order "the sweep holds the cycle, then the restart"
  writes the sweep's update by hand on the held connection, since the
  sweep of the API commits before it returns.
- Counter-check, each new test run against the earlier behaviour:
  with `FAILED` set back to waiting for a human, 27 runs of the tests
  of that step failed, the store contract counted once per store; the
  tests of a young or kept failed row passed, as the other side of the
  bound. With the lock of the cycle row removed from the restart, the
  two tests in which the restart has to wait failed. With a cancelled
  row moved despite its lock, 5 failed. With the reopening removed, 4
  failed.
- Not run against the earlier behaviour: the sweep without its lock
  statement. The two tests that hold the cycle row would wait for that
  row without end, which shows the difference but does not end.
- Found and not changed: `Retention.archive` writes failed rows into
  the archive table as it writes the others; an archive table needs no
  change for them.


## Noted in the review of the implementation (2026-12-06)

Found and fixed:

- The generated `_restart` beside a cycle table cast the text after
  the lane's prefix to the id type of the cycle table and raised an
  error for a lane such as `cycle:october`, which only SQL can write.
  The API restarts such a task as outside a cycle. The function now
  catches the failed cast and does the same; it has a third variable,
  `restart_cycle_id`.
- The first statement of the sweep locked every `ACTIVE` cycle row, on
  every sweep. The decision words it that way; the measurement behind
  it had 20 active cycles. It now locks only the cycles that have no
  unfinished task when it reads them. The second statement decides as
  before, with the tasks read after the lock, so the order of the
  locks and what a restart can rely on are unchanged. Maintainer's
  decision in the review; this deviates from the wording of decision
  13. `lockFinishableCycles` of `CycleSql` binds the task statuses as
  a second array. Not measured with many cycles.
- The KDoc of `Backlog` and `Pendenz.backlog` and the description of
  the gauge `pendenz.tasks.backlog` still said "not final".

Counter-check: the test of the lane without an id and the test that
asks for the row of a cycle with an open task during the sweep both
fail against the code before the fix.

Left as it is:

- The sweep without its lock statement is still not run against the
  tests: the two that hold the cycle row would wait without end.
- A new parameter with a default on `cancel` changes its synthetic
  `$default` signature; the changelog names the change of `cancel`.

Changed with ADR 0056 (2026-12-06): a `FAILED` task whose result was
refused carries the validator's reason in the status reason, not in
the error column; `FAILED` with a status reason is a refused result.

Changed with ADR 0057 (2026-12-11): the two statements that finish
cycles run in the pass for cycles, every `WorkerOptions.cycleInterval`,
not in the maintenance sweep. A planned cycle that waits for a cycle a
restart reopened waits until that cycle is `FINISHED` again, unless its
start has begun.

Note of 2026-12-18: [ADR 0068](0068-the-end-of-a-cycle.md) adds a third
statement to the transaction of `finishCycles`, which reads the cycles
the two have finished with the number of their failed tasks, and the
method returns them where it returned their number.

Note of 2026-12-26: the two statements that finish a cycle need
`READ COMMITTED`, because the second one has to see what was committed
before the first one got the row
([ADR 0080](0080-the-isolation-level-of-a-transaction.md)).
