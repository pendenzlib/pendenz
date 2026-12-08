# Planned cycles

- Status: proposed
- Date: 2026-12-08

## Context

A cycle (ADR 0016) exists from the moment it starts. `startCycle`
inserts the cycle row as `ACTIVE` and its tasks in one transaction;
before that, nothing in the database says that the run will happen.

Runs over a dataset are planned: the reminders follow the invoice run,
the archive follows the reminders, the next invoice run starts on the
first of the month. The application this draft was written for runs
cycles of different task types one after the other and at set times.
Its operators want to see at any time which runs are planned, and to
call one off.

What an application can do today:

- **A starter task.** A task with a run time, or an occurrence of a
  schedule (ADR 0033), whose handler calls `ctx.startCycle`
  (ADR 0047). The planned run is a row, but in the task table, and
  what it will start is known to its handler: a user interface reads
  the task type or the payload and has to know what they mean.
- **Nothing for "after that cycle".** The sweep marks a cycle
  `FINISHED` (ADR 0053) and changes nothing else. `TaskListener` has
  no event for it. An application polls the cycle table and keeps a
  mark of its own.

A schedule keeps its next occurrence as a row "that operators see,
cancel to skip a run, and approve" (ADR 0047 on ADR 0033). A cycle
has no such row.

Read from the code, 2026-12-08:

- The cycle row holds id, task type, status, description, creation
  time, creator, finish time and version. The priority, the resource,
  the correlation id and the tasks themselves are arguments of
  `startCycle` and are not stored on the row.
- `CycleStatus` has `ACTIVE`, `PAUSED`, `CANCELLED` and `FINISHED`;
  the sweep and the generated SQL take their source states from
  `CycleStatusTransitions`.
- The query of a cycle is a string the application passes at the
  call; Pendenz wraps it in an `INSERT ... SELECT` and stores nothing
  of it.
- A worker runs the sweep every `maintenanceInterval`, one minute by
  default, the first time one interval after its start.

### Measured before the decision

Measured on 2026-12-07 and 2026-12-08 against PostgreSQL 17 through
Testcontainers, with throwaway tests and the statements written by
hand, on tables with the generated indexes, analysed. 2 000 `FINISHED`
cycles of 20 tasks each in the tables; one connection; medians with
the lowest and highest run in brackets, in milliseconds, each with
its commit.

**The read of the planned cycles that are due**, which every sweep
would run, runs 6 to 25. The cycle table got the two columns of this
decision. "Waiting" are 100 `PLANNED` cycles, half with a start time
a day ahead, half after a cycle that is `ACTIVE`.

| Cycle rows | Index on planned cycles | None planned | 100 waiting |
|---|---|---|---|
| 2 000 | no | 0.50 (0.44 to 0.61) | 0.78 (0.70 to 3.91) |
| 100 000 | no | 63.88 (60.93 to 77.16) | 61.84 (59.73 to 72.21) |
| 2 000 | yes | 0.42 (0.32 to 0.48) | 0.66 (0.60 to 0.86) |
| 100 000 | yes | 0.34 (0.31 to 0.49) | 0.42 (0.37 to 0.51) |

Without an index the read is a sequential scan of the cycle table. On
100 000 rows the plan shows 60.4 ms, of which 55.9 ms are the JIT
compilation that the planner's cost estimate sets off. With a partial
index `WHERE status = 'PLANNED'` it reads the planned rows only.

**The start of a planned cycle**: the lock on its row, the `INSERT
... SELECT` of its tasks and the update to `ACTIVE`, by hand on the
one connection, beside `Pendenz.startCycle` of today through the
public API with a connection of its own, so the two columns are not
the same path. Runs 3 to 15, for 100 000 rows 3 to 7.

| Tasks | `startCycle` today | Start of a planned cycle |
|---|---|---|
| 20 | 5.64 (5.10 to 6.30) | 1.91 (1.74 to 2.45) |
| 1 000 | 11.13 (10.88 to 16.73) | 7.37 (7.10 to 8.41) |
| 100 000 | 616.61 (612.18 to 639.43) | 617.95 (613.82 to 631.83) |

**The two alternatives with a task after the cycle** (rejected
below), a sweep in which 100 cycles end: 1.86 ms today; 2.72 ms when
the sweep resumes one waiting task per cycle with a third statement;
143.21 ms when it inserts one task per cycle, each cycle in a
transaction of its own.

Not measured: a sweep that starts many planned cycles at once, which
is the second table once per cycle; the start under concurrent
sweeps; a worker that is stopped while it starts a cycle.

## Decision

A cycle can be inserted as `PLANNED`: a row without tasks that says
when the run is to start, at a time, after another cycle, or both.
The maintenance sweep starts it when that holds: it inserts the tasks
from a source that is registered in code for the cycle's type, and
sets the cycle `ACTIVE`.

```kotlin
Pendenz.create(table) {
    dataSource(dataSource)
    enableCycles(cycleTable)
    register(sendInvoice, SendInvoiceHandler(mail))
    register(sendReminder, SendReminderHandler(mail))
    cycleSource(sendInvoice) { CycleTasks.query(UNSENT_INVOICES) }
    cycleSource(sendReminder) { CycleTasks.query(UNDELIVERED) }
}

val invoices = pendenz.planCycle(sendInvoice, startsAt = firstOfJanuary, description = "January invoices")
val reminders = pendenz.planCycle(sendReminder, startsAfter = invoices, description = "January reminders")
```

```sql
SELECT id, task_type, status, starts_at, starts_after FROM billing_cycle WHERE status = 'PLANNED';
--  43 | send-invoice  | PLANNED | 2027-01-01 00:00:00+00 |
--  44 | send-reminder | PLANNED |                        | 43
```

### A fifth cycle status and two columns

- **`CycleStatus.PLANNED`**: the cycle has no tasks yet.
  `CycleStatusTransitions` gains `PLANNED -> ACTIVE` and `PLANNED ->
  CANCELLED`. A planned cycle is not final, cannot be paused and is
  never finished by the sweep.
- **`starts_at`**, nullable `timestamptz`, and **`starts_after`**,
  nullable, of the id type of the table: `CycleColumns.startsAt` and
  `CycleColumns.startsAfter`, mapped like the other columns and
  required by the mapping.
- A planned cycle is **due** when its `starts_at` is null or not
  after the time of the queue's clock, and its `starts_after` is null
  or names a cycle that is `FINISHED`. Both conditions hold together;
  a cycle with neither is due at once.
- `PostgresDdl.createCycleTable` generates the columns, the status
  check with five values, and a partial index on the id `WHERE status
  = 'PLANNED'`, the first index on the cycle table beside its primary
  key.
- The progress view gets the two columns at its end. A planned cycle
  is a row in it with zero tasks.

### Planning

- **`Pendenz.planCycle(type, startsAt, startsAfter, description,
  createdBy, id)`**, as a suspending function and with a connection
  of the caller, like `startCycle`. It inserts the row and returns
  its id.
- **`TaskContext.planCycle`** with the same parameters without
  `createdBy`, which is inherited. It is written with a `SUCCEEDED`
  outcome, in its transaction, as `ctx.startCycle` is (ADR 0047). A
  recurring task can so keep the next run planned.
- Refused at the call: a type that is not registered, a type without
  a cycle source on this queue, and a `startsAfter` that names no
  cycle or a `CANCELLED` one. The predecessor may be `PLANNED`,
  `ACTIVE`, `PAUSED` or `FINISHED`.
- One cycle may be named by several planned cycles. A planned cycle
  names one.
- A row inserted with SQL is a planned cycle like any other
  (principle 3): `INSERT INTO billing_cycle (task_type, status,
  starts_at) VALUES ('send-invoice', 'PLANNED', ...)`.
- The listener hears `onCycleMoved` with the new `Action.PLAN_CYCLE`,
  no status before and `PLANNED` after, once the insert has
  committed (ADR 0032).

### The source of a cycle's tasks is code

- **`Builder.cycleSource(type, source)`**: `source` is a
  `CycleSource<ID, P>`, a `fun interface` from the planned cycle's
  `CycleRecord` to a `CyclePlan`: the `CycleTasks`, a query or a list
  of payloads, with a priority and a `CycleResource` that default as
  in `startCycle`. A lambda that returns `CycleTasks` alone is
  accepted for the common case.
- One source per type. The builder refuses a second one, a source
  without `enableCycles` and one for a type that is not registered.
- The function runs when the cycle starts, inside the sweep. It reads
  the record, `description` and `createdBy` included, and can choose
  by them.
- The query is not stored in the row: a string in a column that the
  sweep runs as SQL would let whoever may write the cycle table run
  any statement with the queue's privileges (principle 7).
- `startCycle` needs no source and is unchanged: its tasks come with
  the call.

### The sweep starts what is due

- A new part of the sweep, after the one that finishes cycles, so a
  cycle that waits for another starts in the sweep that ended it.
- It reads the planned cycles that are due **and whose type has a
  source on this queue**, and starts **each in a transaction of its
  own**: it locks the row with `FOR UPDATE SKIP LOCKED` and reads its
  status and its conditions again; asks the source; inserts the tasks
  into the lane `cycle:<id>` as `startCycle` does, with the row's
  `created_by`, the hold rule of the type and no parent; and sets the
  status `ACTIVE`.
- **The predecessor is read, not locked.** A lock would hold a
  restart in the predecessor and its cancel for as long as the
  source's query runs.
- A cycle whose row another transaction holds is left to the next
  sweep. Of two queues that sweep at once, one starts the cycle and
  the other finds it `ACTIVE`.
- A predecessor that a restart set `ACTIVE` again (ADR 0053) before
  the sweep reads it is not `FINISHED` any more, and the cycle waits.
  One reopened after that, while the start runs or later, changes
  nothing: the cycle starts as after a predecessor that was reopened
  a moment after the start.
- A source that gives no task leaves an `ACTIVE` cycle without
  tasks, which the next sweep finishes; a cycle planned after it then
  starts.
- The listener hears `onCycleStarted` after the commit, with
  `PLANNED` as the status the cycle left.
- `runMaintenance` starts due cycles as a worker's sweep does;
  `runPending` does not.

### When a start fails

- A source that throws, a query the database refuses or that runs
  into a statement timeout, and an insert a constraint refuses roll
  the transaction of that cycle back. The cycle stays `PLANNED`; the
  other due cycles of the sweep are started.
- **One `ERROR` line per sweep**, with the number of cycles that
  could not be started, the id and type of the first and its
  failure. The next sweep tries again; a cycle that fails every time
  is retried once per `maintenanceInterval` until its source is
  corrected or the cycle is cancelled.
- A database that does not answer fails the read of the due cycles;
  the sweep logs that as it logs any of its parts and goes on.
- A long query holds the row of its planned cycle and nothing else.
  The sweep of that worker does nothing else meanwhile: the check of
  its schedules, the finishing of other cycles and retention wait
  for it. Its claim loop runs beside it, and the sweeps of other
  workers go on.
- **Nothing of Pendenz bounds the query.** The execution timeout
  (ADR 0039) covers handlers, not the sweep; a `statement_timeout` of
  the application does, and its expiry is a failed start. ADR 0047
  leaves the query of `ctx.startCycle` under the same limit.
- **A worker that is stopped during a start** leaves the transaction
  to be rolled back. The cycle stays `PLANNED`, and the next sweep of
  any worker with the source starts it.
- **The in-memory store cannot run a query** (ADR 0016). A source
  that returns one fails there at every sweep, with the line above,
  and the cycle stays `PLANNED`. Tests on that store give the source
  a list of payloads.

### What an operator does with a planned cycle

- **See**: `WHERE status = 'PLANNED'`, or the progress view.
- **Call off**: `cancelCycle` and the generated cancel function of
  the cycle table. They take their source states from
  `CycleStatusTransitions` and so accept `PLANNED`; there are no
  tasks to cancel.
- **Move or start now**: an `UPDATE` of `starts_at` and
  `starts_after` with the version check, as a documented recipe.
  There is no function of the API for it (open decision 9).

### A predecessor that is cancelled

- A planned cycle whose predecessor is `CANCELLED` **stays
  `PLANNED`** and is not started. Nothing runs that was planned
  behind a run somebody stopped, and nothing is cancelled that
  somebody may still want.
- A recipe lists these cycles: `PLANNED` with a `starts_after` that
  names a `CANCELLED` cycle or none. The operator cancels them or
  points them at another cycle.

### Retention

- A planned cycle is not final and is never removed.
- `deleteFinishedCycles` leaves a cycle that a `PLANNED` cycle names.
  A planned cycle can so wait for both a predecessor that ended long
  ago and a start time.
- A planned cycle that was cancelled is final, has a finish time and
  no tasks, and goes with the rule of its type as cancelled cycles do
  today.

### What stays as it is

- **A sequence, not a workflow.** One predecessor per cycle; no
  condition on how the predecessor ended; no wait for several cycles;
  no branch. A predecessor with failed tasks is `FINISHED` (ADR 0053)
  and its successor starts. Pendenz has no workflow engine
  (CLAUDE.md), and this decision adds none.
- **The plan does not say which rows the run will cover.** The source
  reads the data when the cycle starts.
- **Up to one `maintenanceInterval` late.** The sweep starts cycles,
  not the poll. A table whose workers all run with a
  `maintenanceInterval` of zero starts none unless somebody calls
  `runMaintenance`.
- The start time is compared with the queue's clock, as every other
  time is (ADR 0027).
- A planned cycle whose type has a source on no running queue stays
  `PLANNED`. An instance with older code skips it and loses nothing.
- The row has no column for when the cycle started. `created_at` is
  when it was planned; the tasks carry the time of the start.
- The tasks of a planned cycle have no correlation id and no parent.
- Nothing repeats by itself. An application that wants a run every
  night plans the next one, from a recurring task or from the handler
  of the last.
- Two planned cycles that an `UPDATE` points at each other wait for
  good; `planCycle` cannot create that, because a predecessor has to
  exist.
- **Nothing is logged for a planned cycle that waits**, also not for
  one whose type has a source on no queue or whose predecessor was
  cancelled: this queue cannot know whether another one has the
  source. The recipes list both.
- **Nothing bounds how many cycles one sweep starts.** Cycles that
  are due together are started one after the other.
- **A task that plans a cycle and runs twice plans two.** An operator
  who restarts a finished task (ADR 0053) whose handler called
  `ctx.planCycle` gets a second planned cycle. A handler that must
  not, passes the `id`: the second insert then fails at the primary
  key, and the attempt with it.
- A task that runs after a cycle, a report or a notification, is not
  part of this decision.
- `startCycle`, the pause, the resume, the finishing sweep and the
  restart in a cycle are unchanged.

### Tests

- Through the public API with the in-memory store and
  `runMaintenance`, the source a list of payloads: a cycle planned
  without conditions is `PLANNED` without tasks and, after a sweep,
  `ACTIVE` with the tasks of its source, the row's creator and the
  lane of its id; with a start time ahead on a `MutableClock` it
  stays `PLANNED`, and starts after the clock has passed the time;
  planned after an `ACTIVE` cycle it stays, and starts in the sweep
  that finishes that cycle; with both conditions it starts only when
  both hold, tried from each side; a second sweep starts nothing
  again; the source gets the record of the planned cycle; a source
  without tasks leaves a cycle that the next sweep finishes; held by
  the rule of its type, the tasks are `ON_HOLD`.
- Chains, in-memory: three cycles of three types planned behind each
  other run in that order; two cycles planned after the same cycle
  both start; a cycle planned after a `FINISHED` one starts with the
  next sweep.
- Cancelling, in-memory: a planned cycle that is cancelled is
  `CANCELLED` and never starts; a cycle planned after a cancelled one
  stays `PLANNED` over further sweeps; `pauseCycle` on a planned
  cycle returns false.
- Refused plans: an unregistered type, a type without a source, a
  predecessor that does not exist, a predecessor that is
  `CANCELLED`; each leaves no row. The builder refuses a second
  source for a type, a source without cycles and one for an
  unregistered type.
- Failures, in-memory: a source that throws leaves its cycle
  `PLANNED` and a second due cycle of the same sweep `ACTIVE`; after
  the source is corrected the next sweep starts the first; a source
  that returns a query leaves its cycle `PLANNED`.
- From a handler: `ctx.planCycle` leaves the planned cycle after
  `SUCCEEDED` and none after a failure, with the creator of the task.
- Retention: a `FINISHED` cycle past its period that a planned cycle
  names stays; it goes once that cycle has started and the period has
  passed.
- The listener: one `onCycleMoved` with `PLAN_CYCLE` for the plan,
  one `onCycleStarted` with the number of tasks for the start.
- `CycleStatusTransitions`: the parameterised tests over all values
  include `PLANNED`.
- End-to-end on PostgreSQL: a source that is a query; a cycle planned
  with a plain `INSERT` starts; two queues that sweep at once start a
  due cycle once; a queue without the source leaves it `PLANNED`; a
  query that fails leaves its cycle `PLANNED` and the next due one
  `ACTIVE`; a predecessor reopened by a restart before the sweep
  keeps its successor waiting; a restart in the predecessor and the
  cancel of the predecessor do not wait for a start that is running;
  a worker stopped while its source's query runs leaves the cycle
  `PLANNED`, and a second worker starts it; the generated cancel
  function cancels
  a planned cycle; the progress view shows a planned cycle with its
  two columns and zero tasks; the generated DDL has the index, and
  the read of the due cycles uses it.
- The schema check: a cycle table without the two columns is
  reported.
- In Java: a queue built through `PendenzJava` with a source as a
  lambda plans a cycle, and a blocking handler plans one.

## Rejected alternatives

- **Leave it at the starter task.** Works today for a start time. The
  plan is then in the task table, what will start is in the handler,
  and "after that cycle" has no form at all.
- **A task that waits for the end of a cycle**, named at
  `startCycle` and stored `ON_HOLD` with the reason `after
  cycle:<id>`, resumed by the sweep; an earlier form of this draft.
  Cheap, as measured, and it serves any work after a cycle. But the
  row that waits is a task: which cycle it will start is in its
  payload or its handler, the rest of a chain is not in the database
  at all, and `ON_HOLD` would stop meaning that a person acts next.
- **A task after the cycle, declared in code per cycle type** and
  inserted by the sweep at the end; the first form of this draft.
  Nothing is in the database before the end, and the sweep needs a
  transaction per cycle, measured at 143 ms for 100 cycles.
- **The query in the row.** Planning would need no source in code,
  and an operator could plan any run with SQL. It is the reason
  above: SQL that the queue runs for whoever can write the table.
- **A task that starts the planned cycle**, enqueued by the sweep
  when the cycle is due, so that the query runs under a handler with
  a timeout, retries and a row that shows a failure. It would be a
  task of a type the application did not register, in the
  application's table (principles 2 and 7).
- **A table of plans beside the cycle table.** The planned run and
  the run would be two rows in two tables with two ids, and "what is
  planned, what runs, what ran" three queries.
- **A foreign key from `starts_after` to the cycle table.** Refuses
  an id that names nothing, also for a plain `INSERT`. Every delete
  of a cycle row by retention would then look for rows that name it,
  and the application owns its constraints (principle 2); it may add
  the key.
- **Start by the poll instead of the sweep**, for starts within the
  poll interval. One more read in every poll of every worker, every
  500 ms, for runs that are planned by the hour.
- **Cancel the successors with the predecessor**, or start them
  anyway. Both guess what the operator who cancelled wanted; this is
  open decision 5.

## Consequences

- An application plans runs by time and behind each other; a user
  interface lists past, running and planned runs from one table
  without knowing a payload; operators call a planned run off with
  the cancel they know.
- **Every application with cycles has to change its schema before
  it takes this version**, also one that plans nothing: two columns,
  the status check with `PLANNED`, the index, and the regenerated
  cancel function and progress view, which were generated with four
  status values. The guide gets the statements. On a cycle table
  without the two columns:
  - every read of a cycle row fails, and with it `findCycle` and the
    pause, the resume and the cancel of a cycle, which read the row
    first;
  - the read of the due cycles fails in every sweep and is logged at
    `ERROR`, once per `maintenanceInterval` and worker;
  - an application on the Spring Boot starter does not start: the
    schema check (ADR 0037) reports the missing columns as errors,
    and errors fail the startup.

  A status check that still has four values refuses the first
  planned cycle at its insert and nothing else. ADR 0056 made the
  same kind of break for `status_reason`.
- **A cycle status more.** Code of an application that switches over
  `CycleStatus` gets a fifth case; SQL that lists cycles that are not
  final sees planned ones.
- Every sweep runs one read more: 0.34 to 0.66 ms with the index,
  measured, on 2 000 and on 100 000 cycle rows. A table that was
  created before this decision and did not get the index reads the
  whole cycle table, 0.50 ms on 2 000 rows and 63.88 ms on 100 000.
- The start of a planned cycle costs what the same `startCycle` does:
  1.91 ms for 20 tasks, 618 ms for 100 000, in the sweep of one
  worker.
- A planned cycle starts up to one `maintenanceInterval` after it is
  due.
- A cycle that a planned cycle names is kept by retention until that
  cycle has started or was cancelled.
- A start that fails is in the log, once per sweep, and in a row that
  stays `PLANNED` past its start time; a recipe lists planned cycles
  that are overdue.
- Public API added: `CycleStatus.PLANNED`, the two transitions,
  `CycleColumns.startsAt` and `startsAfter`, `Pendenz.planCycle`,
  `TaskContext.planCycle`, `Builder.cycleSource`, `CycleSource`,
  `CyclePlan`, `Action.PLAN_CYCLE`, `CycleRecord.startsAt` and
  `startsAfter`, and the same through `PendenzJava`.
- Public API broken: the constructors of `CycleColumns` and
  `CycleRecord` gain parameters; `CycleStore` gains the read of the
  due cycles, the lock of one and its start, and `NewCycle` the
  status and the two values; `SqlDialect.cycleStatements` gains their
  statements. A store or a dialect of an application follows.
- The Micrometer module counts the new action among the operations
  on cycles.
- Documents: the cycles section of `docs/concepts.md`, the migration
  and the worker options in `docs/guide.md`, `docs/java.md`,
  `docs/metrics.md`, recipes for the planned cycles, the overdue ones,
  those behind a cancelled cycle and the move of a plan in
  `docs/sql-recipes.md`, notes in ADR 0016 and ADR 0047, the
  changelog with every break.

## Open decisions

Each with the proposal this draft follows.

1. What is planned: a cycle, as a row with the status `PLANNED`
   (proposed); or a task that waits for the end of a cycle and starts
   the next; or nothing in the library.
2. The conditions of a start: a time and a predecessor, each
   optional, both to hold (proposed); or a predecessor only, with
   times left to starter tasks; or a time only.
3. Where the tasks come from: a source per type in code, a function
   of the planned cycle's record (proposed); or fixed `CycleTasks`
   per type; or a query stored in the row.
4. Who starts a due cycle: the sweep, each cycle in a transaction of
   its own (proposed); or the poll, for starts within the poll
   interval.
5. A predecessor that is cancelled: the successor stays `PLANNED`
   for an operator (proposed); or is cancelled with it; or starts as
   after a `FINISHED` one.
6. The two columns: required by the mapping, with a migration for
   every application with cycles (proposed); or optional, and
   planning is off for a table without them.
7. A predecessor that ended with failed tasks: the successor starts
   (proposed); or only when every task of it succeeded, which is a
   first condition on a result.
8. Planning from a handler: `TaskContext.planCycle` is part of this
   decision (proposed); or `Pendenz.planCycle` only.
9. Changing a plan: with SQL, by a recipe (proposed); or a function
   `replanCycle(id, startsAt, startsAfter)` in the API.
10. Listener events: `onCycleMoved` with `PLAN_CYCLE` for the plan
    and `onCycleStarted` for the start (proposed); or no event for
    the plan.
11. A planned cycle without a start time and without a predecessor:
    due at once, started by the next sweep (proposed); or it waits
    until somebody gives it a condition or starts it, as a draft of
    a run that an operator releases.
12. When a planned cycle started: not on its row, `created_at` is
    the time of the plan and the tasks carry the time of the start
    (proposed); or a third column `started_at`, which a list of
    planned and past runs would show.

Twelve open decisions are more than the ten at which a draft is to be
split. `TaskContext.planCycle` (decision 8) could be decided apart;
it stays here because the application this draft was written for
plans its recurring runs with it.
