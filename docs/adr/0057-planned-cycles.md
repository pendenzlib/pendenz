# Planned cycles

- Status: accepted
- Date: 2026-12-08, accepted 2026-12-11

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

**The read of the planned cycles that are due**, which every pass
for cycles would run, runs 6 to 25. The cycle table got the columns
`starts_at` and `starts_after`; `starts_after_end` was added to the
draft after the measurement and the read was not measured with it.
"Waiting" are 100 `PLANNED` cycles, half with a start time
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

Not measured: a pass that starts many planned cycles at once, which
is the second table once per cycle; the start under concurrent
passes; a worker that is stopped while it starts a cycle; the pass
in a coroutine of its own.

## Decision

A cycle can be inserted as `PLANNED`: a row without tasks that says
when the run is to start, at a time, after another cycle, or both. A
pass of the worker for cycles, with an interval of its own, starts it
when that holds: it inserts the tasks from a source that is
registered in code for the cycle's type, and sets the cycle `ACTIVE`.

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
SELECT id, task_type, status, starts_at, starts_after, starts_after_end
FROM billing_cycle WHERE status = 'PLANNED';
--  43 | send-invoice  | PLANNED | 2027-01-01 00:00:00+00 |    |
--  44 | send-reminder | PLANNED |                        | 43 | FINISHED
```

### A fifth cycle status and four columns

- **`CycleStatus.PLANNED`**: the cycle has no tasks yet.
  `CycleStatusTransitions` gains `PLANNED -> ACTIVE` and `PLANNED ->
  CANCELLED`. A planned cycle is not final, cannot be paused and is
  never finished.
- **`starts_at`**, nullable `timestamptz`; **`starts_after`**,
  nullable, of the id type of the table; **`starts_after_end`**,
  nullable `varchar(32)`. `CycleColumns.startsAt`, `startsAfter` and
  `startsAfterEnd`, mapped like the other columns and required by
  the mapping.
- **`started_at`**, nullable `timestamptz`, `CycleColumns.startedAt`,
  required as well: the time of the queue's clock at which the cycle
  got its tasks. `startCycle` writes it with the row; the pass writes
  it when it starts a planned cycle. It is null while a cycle is
  `PLANNED` and stays null on a planned cycle that is cancelled. A
  pause, a resume and a restart in a finished cycle (ADR 0053) do
  not change it.
- `PostgresDdl.createCycleTable` generates the columns, the status
  check with five values, and a partial index on the id `WHERE status
  = 'PLANNED'`, the first index on the cycle table beside its primary
  key.
- The progress view gets the four columns at its end. A planned
  cycle is a row in it with zero tasks.

### When a planned cycle is due

- Its `starts_at` is null or not after the time of the queue's
  clock, **and** its `starts_after` is null or names a cycle that has
  ended in the way `starts_after_end` asks for.
- **`starts_after_end` is `FINISHED` or `ANY`**, the public enum
  `PredecessorEnd`; null reads as `FINISHED`.
  - `FINISHED`: the predecessor is `FINISHED`. Failed tasks do not
    matter; a cycle with failed tasks is `FINISHED` (ADR 0053). This
    is a chain: the reminders after the invoices.
  - `ANY`: the predecessor is `FINISHED` or `CANCELLED`. This keeps
    two runs from overlapping without making one depend on the
    other.
- A cycle with neither a start time nor a predecessor is due at
  once.
- **Behind a cancelled predecessor**, a cycle that asks for
  `FINISHED` stays `PLANNED` and is not started: nothing runs that
  was planned behind a run somebody stopped, and nothing is cancelled
  that somebody may still want. A recipe lists these cycles; an
  operator cancels them or points them at another cycle.

### Planning

- **`Pendenz.planCycle(type, startsAt, startsAfter, startsAfterEnd,
  description, createdBy, id)`**, as a suspending function and with a
  connection of the caller, like `startCycle`. It inserts the row and
  returns its id. `startsAfterEnd` is `PredecessorEnd.FINISHED`
  unless given, and is refused without a `startsAfter`.
- Refused at the call: a type that is not registered, a type without
  a cycle source on this queue, a `startsAfter` that names no cycle,
  and one that names a `CANCELLED` cycle while `FINISHED` is asked
  for. The predecessor may be `PLANNED`, `ACTIVE`, `PAUSED` or
  `FINISHED`: a cycle is planned behind one that is running as behind
  one that is itself planned.
- One cycle may be named by several planned cycles. A planned cycle
  names one.
- A row inserted with SQL is a planned cycle like any other
  (principle 3): `INSERT INTO billing_cycle (task_type, status,
  starts_at) VALUES ('send-invoice', 'PLANNED', ...)`.
- The listener hears `onCycleMoved` with the new `Action.PLAN_CYCLE`,
  no status before and `PLANNED` after, once the insert has
  committed (ADR 0032).

### Changing a plan

- **`Pendenz.replanCycle(id, startsAt, startsAfter, startsAfterEnd)`**
  returns a `Boolean`, as a suspending function and with a
  connection of the caller. It writes the three conditions of a
  cycle that is `PLANNED` in one statement, guarded by the status,
  and returns false for a cycle that is not `PLANNED` any more or
  does not exist.
- **The call gives the whole plan.** A condition that is left out is
  removed; a call without any makes the cycle due at once, which is
  how a planned cycle is started now.
- It refuses what `planCycle` refuses for a predecessor, and a
  predecessor that is the cycle itself or that waits for it: it
  follows `starts_after` from the new predecessor through the
  planned cycles and throws when it arrives at the cycle.
- A call that meets the pass on the same cycle waits for the row and
  then finds the cycle `ACTIVE`, and returns false.
- Two calls at the same moment that each point one cycle at the
  other can still build a circle: each check reads the state before
  the other's write. The recipe for planned cycles that wait lists
  them.
- The listener hears `onCycleMoved` with the new
  `Action.REPLAN_CYCLE`, `PLANNED` before and after.
- An `UPDATE` of the three columns `WHERE status = 'PLANNED'` stays
  possible and is a documented recipe (principle 3). It runs none of
  the checks and the listener does not hear it.

### The source of a cycle's tasks is code

- **`Builder.cycleSource(type, source)`**: `source` is a
  `CycleSource<ID, P>`, a `fun interface` from the planned cycle's
  `CycleRecord` to a `CyclePlan`: the `CycleTasks`, a query or a list
  of payloads, with a priority and a `CycleResource` that default as
  in `startCycle`. A lambda that returns `CycleTasks` alone is
  accepted for the common case.
- One source per type. The builder refuses a second one, a source
  without `enableCycles` and one for a type that is not registered.
- The function runs when the cycle starts, inside the pass. It reads
  the record, `description` and `createdBy` included, and can choose
  by them.
- The query is not stored in the row: a string in a column that the
  queue runs as SQL would let whoever may write the cycle table run
  any statement with the queue's privileges (principle 7).
- `startCycle` needs no source and is unchanged: its tasks come with
  the call.

### A pass for cycles, with its own interval

- **`WorkerOptions.cycleInterval: Duration?`**, null by default,
  which means `maintenanceInterval`. A worker runs the pass in a
  coroutine of its own beside the claim loop and the maintenance
  sweep, the first time one interval after its start. Zero means no
  pass on this worker; a value given must not be negative.
- The pass does two things in this order: it **finishes** the cycles
  whose tasks are all finished, with the two statements of ADR 0053,
  and it **starts** the planned cycles that are due. A cycle that
  waits for another so starts in the pass that ended it.
- **Finishing moves out of the maintenance sweep.** The sweep keeps
  the schedules, the locks of cancelled tasks, the blocks, the starts
  of rates and retention.
- An application sets how fast its cycles end and start without
  running retention more often. With the default nothing changes for
  it: cycles are finished once a minute, as today.
- `runMaintenance` runs the pass after its sweep, so one call still
  does everything a worker does beside claiming; `runPending` does
  not.

### Starting what is due

- The pass reads the planned cycles that are due **and whose type
  has a source on this queue**, and starts **each in a transaction of
  its own**: it locks the row with `FOR UPDATE SKIP LOCKED` and reads
  its status and its conditions again; asks the source; inserts the
  tasks into the lane `cycle:<id>` as `startCycle` does, with the
  row's `created_by`, the hold rule of the type and no parent; and
  sets the status `ACTIVE`.
- **The predecessor is read, not locked.** A lock would hold a
  restart in the predecessor and its cancel for as long as the
  source's query runs.
- A cycle whose row another transaction holds is left to the next
  pass. Of two queues that run the pass at once, one starts the cycle
  and the other finds it `ACTIVE`.
- A predecessor that a restart set `ACTIVE` again (ADR 0053) before
  the pass reads it is not `FINISHED` any more, and the cycle waits.
  One reopened after that, while the start runs or later, changes
  nothing: the cycle starts as after a predecessor that was reopened
  a moment after the start.
- A source that gives no task leaves an `ACTIVE` cycle without
  tasks, which the next pass finishes; a cycle planned after it then
  starts.
- It writes `started_at` with the status.
- The listener hears `onCycleStarted` after the commit, with
  `PLANNED` as the status the cycle left.

### When a start fails

- A source that throws, a query the database refuses or that runs
  into a statement timeout, and an insert a constraint refuses roll
  the transaction of that cycle back. The cycle stays `PLANNED`; the
  other due cycles of the pass are started.
- **One `ERROR` line per pass**, with the number of cycles that
  could not be started, the id and type of the first and its
  failure. The next pass tries again; a cycle that fails every time
  is retried once per `cycleInterval` until its source is corrected
  or the cycle is cancelled.
- A database that does not answer fails the read of the due cycles;
  the pass logs that and the next one tries again.
- A long query holds the row of its planned cycle and nothing else.
  The pass of that worker finishes and starts no other cycle
  meanwhile. Its claim loop and its maintenance sweep run beside it,
  and the passes of other workers go on.
- **Nothing of Pendenz bounds the query.** The execution timeout
  (ADR 0039) covers handlers, not the pass; a `statement_timeout` of
  the application does, and its expiry is a failed start. ADR 0047
  leaves the query of `ctx.startCycle` under the same limit.
- **A worker that is stopped during a start** leaves the transaction
  to be rolled back. The cycle stays `PLANNED`, and the next pass of
  any worker with the source starts it.
- **The in-memory store cannot run a query** (ADR 0016). A source
  that returns one fails there at every pass, with the line above,
  and the cycle stays `PLANNED`. Tests on that store give the source
  a list of payloads.

### What an operator does with a planned cycle

- **See**: `WHERE status = 'PLANNED'`, or the progress view.
- **Call off**: `cancelCycle` and the generated cancel function of
  the cycle table. They take their source states from
  `CycleStatusTransitions` and so accept `PLANNED`; there are no
  tasks to cancel.
- **Move, point at another cycle or start now**: `replanCycle`, or
  the `UPDATE` of the recipe.

### Retention

- A planned cycle is not final and is never removed.
- `deleteFinishedCycles` leaves a cycle that a `PLANNED` cycle names.
  A planned cycle can so wait for both a predecessor that ended long
  ago and a start time.
- A planned cycle that was cancelled is final, has a finish time and
  no tasks, and goes with the rule of its type as cancelled cycles do
  today.

### What stays as it is

- **A sequence, not a workflow.** One predecessor per cycle; two
  fixed ways a predecessor can have ended, read from its status; no
  condition on its tasks; no wait for several cycles; no branch.
  Pendenz has no workflow engine (CLAUDE.md), and this decision adds
  none.
- **No "only when every task succeeded".** A third value of
  `starts_after_end` could ask for it later without a change of the
  schema. It is left out because retention removes failed tasks
  after their period (ADR 0045): a cycle that waits because of them
  would start by itself once they are gone, and keeping that from
  happening needs a rule of its own.
- **One named cycle, not a type.** "Never while any cycle of that
  type runs" is not expressed by a predecessor.
- **The plan does not say which rows the run will cover.** The source
  reads the data when the cycle starts.
- **Up to one `cycleInterval` late**, one minute by default. A table
  on which no worker runs the pass starts no planned cycle and
  finishes none, unless somebody calls `runMaintenance`.
- The start time is compared with the queue's clock, as every other
  time is (ADR 0027).
- A planned cycle whose type has a source on no running queue stays
  `PLANNED`. An instance with older code skips it and loses nothing.
- `created_at` of a planned cycle is when it was planned.
- The tasks of a planned cycle have no correlation id and no parent.
- **Nothing repeats by itself.** A run that is to come again after
  every end, or every night, is planned again by the application. A
  rule for that which the queue applies itself, changeable while the
  application runs, is a decision of its own that builds on this
  one.
- **A handler cannot plan a cycle on its context.**
  `Pendenz.planCycle` is the one way; `TaskContext.planCycle`,
  written with the outcome as `ctx.startCycle` is, can be added when
  an application needs it.
- Two planned cycles that an `UPDATE` points at each other wait for
  good. `planCycle` cannot create that, because a predecessor has to
  exist, and `replanCycle` refuses it.
- **Nothing is logged for a planned cycle that waits**, also not for
  one whose type has a source on no queue or whose predecessor was
  cancelled: this queue cannot know whether another one has the
  source. The recipes list both.
- **Nothing bounds how many cycles one pass starts.** Cycles that
  are due together are started one after the other.
- A task that runs after a cycle, a report or a notification, is not
  part of this decision.
- `startCycle`, the pause, the resume and the restart in a cycle are
  unchanged, and so is how a cycle is finished; only the coroutine
  that does it and its interval are new.

### Tests

- Through the public API with the in-memory store and
  `runMaintenance`, the source a list of payloads: a cycle planned
  without conditions is `PLANNED` without tasks and, after a pass,
  `ACTIVE` with the tasks of its source, the row's creator and the
  lane of its id; with a start time ahead on a `MutableClock` it
  stays `PLANNED`, and starts after the clock has passed the time;
  planned after an `ACTIVE` cycle it stays, and starts in the pass
  that finishes that cycle; with both conditions it starts only when
  both hold, tried from each side; a second pass starts nothing
  again; the source gets the record of the planned cycle; a source
  without tasks leaves a cycle that the next pass finishes; held by
  the rule of its type, the tasks are `ON_HOLD`.
- Chains, in-memory: three cycles of three types planned behind each
  other run in that order; two cycles planned after the same cycle
  both start; a cycle planned after a `FINISHED` one starts with the
  next pass; one planned after a cycle with a failed task starts.
- The end of the predecessor, in-memory: behind a cancelled cycle, a
  cycle that asks for `FINISHED` stays `PLANNED` over further passes
  and one that asks for `ANY` starts; behind a finished cycle both
  start; a row whose `starts_after_end` is null behaves as
  `FINISHED`.
- Cancelling, in-memory: a planned cycle that is cancelled is
  `CANCELLED` and never starts; `pauseCycle` on a planned cycle
  returns false.
- Refused plans: an unregistered type, a type without a source, a
  predecessor that does not exist, a `CANCELLED` predecessor with
  `FINISHED` asked for, a `startsAfterEnd` without a `startsAfter`;
  each leaves no row. A plan behind a `CANCELLED` cycle with `ANY` is
  taken. The builder refuses a second source for a type, a source
  without cycles and one for an unregistered type.
- Failures, in-memory: a source that throws leaves its cycle
  `PLANNED` and a second due cycle of the same pass `ACTIVE`; after
  the source is corrected the next pass starts the first; a source
  that returns a query leaves its cycle `PLANNED`.
- Changing a plan, in-memory: `replanCycle` with a later start time
  keeps a due cycle `PLANNED`; without conditions it makes a waiting
  cycle start in the next pass; a call with a start time alone
  removes the predecessor; on an `ACTIVE`, a `CANCELLED` and an
  unknown cycle it returns false and changes nothing; it throws for
  a predecessor that does not exist, for the cycle itself and for a
  predecessor that waits for the cycle over a second one.
- The start time, in-memory: `startCycle` leaves a `startedAt` equal
  to the clock; a planned cycle has none, and after its start the
  time of the pass, on a `MutableClock` moved between plan and
  start; a planned cycle that is cancelled has none; a restart in a
  finished cycle keeps it.
- Retention: a `FINISHED` cycle past its period that a planned cycle
  names stays; it goes once that cycle has started and the period has
  passed.
- The listener: one `onCycleMoved` with `PLAN_CYCLE` for the plan,
  one with `REPLAN_CYCLE` for a change and none for a call that
  returned false, one `onCycleStarted` with the number of tasks for
  the start.
- `CycleStatusTransitions`: the parameterised tests over all values
  include `PLANNED`.
- `WorkerOptions`: a negative `cycleInterval` throws
  `IllegalArgumentException`.
- The pass, end-to-end on PostgreSQL: a worker with a `cycleInterval`
  of 100 ms and a `maintenanceInterval` of zero finishes a cycle and
  starts the one planned behind it; a worker with a `cycleInterval`
  of zero and a maintenance sweep does neither; a worker without a
  `cycleInterval` does both at the pace of its maintenance.
- Starting, end-to-end on PostgreSQL: a source that is a query; a
  cycle planned with a plain `INSERT` starts; two queues that run the
  pass at once start a due cycle once; a queue without the source
  leaves it `PLANNED`; a query that fails leaves its cycle `PLANNED`
  and the next due one `ACTIVE`; a predecessor reopened by a restart
  before the pass keeps its successor waiting; a `replanCycle` sent
  while the cycle's start is running returns false; a restart in the
  predecessor and the cancel of the predecessor do not wait for a
  start that is running; a worker stopped while its source's query
  runs leaves the cycle `PLANNED`, and a second worker starts it; a
  retention sweep runs while a start is running.
- Generated SQL, end-to-end: the cancel function cancels a planned
  cycle; the progress view shows a planned cycle with its four
  columns and zero tasks; the generated DDL has the index, and the
  read of the due cycles uses it.
- The schema check: a cycle table without the four columns is
  reported.
- In Java: a queue built through `PendenzJava` with a source as a
  lambda plans a cycle with each `PredecessorEnd`, changes its
  plan, reads `startedAt` and sets a `cycleInterval`.

## Rejected alternatives

- **Leave it at the starter task.** Works today for a start time. The
  plan is then in the task table, what will start is in the handler,
  and "after that cycle" has no form at all.
- **A task that waits for the end of a cycle**, named at
  `startCycle` and stored `ON_HOLD` with the reason `after
  cycle:<id>`, resumed at the end; an earlier form of this draft.
  Cheap, as measured, and it serves any work after a cycle. But the
  row that waits is a task: which cycle it will start is in its
  payload or its handler, the rest of a chain is not in the database
  at all, and `ON_HOLD` would stop meaning that a person acts next.
- **A task after the cycle, declared in code per cycle type** and
  inserted at the end; the first form of this draft. Nothing is in
  the database before the end, and it needs a transaction per cycle
  that ends, measured at 143 ms for 100 cycles.
- **The query in the row.** Planning would need no source in code,
  and an operator could plan any run with SQL. It is the reason
  above: SQL that the queue runs for whoever can write the table.
- **A task that starts the planned cycle**, enqueued when the cycle
  is due, so that the query runs under a handler with a timeout,
  retries and a row that shows a failure. It would be a task of a
  type the application did not register, in the application's table
  (principles 2 and 7).
- **A table of plans beside the cycle table.** The planned run and
  the run would be two rows in two tables with two ids, and "what is
  planned, what runs, what ran" three queries.
- **A foreign key from `starts_after` to the cycle table.** Refuses
  an id that names nothing, also for a plain `INSERT`. Every delete
  of a cycle row by retention would then look for rows that name it,
  and the application owns its constraints (principle 2); it may add
  the key.
- **Start in the maintenance sweep.** No new option and no new
  coroutine. An application that wants its cycles to start within
  seconds would shorten `maintenanceInterval` and run the schedule
  check and retention at that pace as well, and a start with a long
  query would hold the rest of the sweep.
- **Start in the poll.** Within the poll interval, 500 ms by
  default, but one more read in every poll of every worker.
- **A shorter default for the pass**, ten seconds. Cycles would end
  and start sooner without a setting, and every application with
  cycles would run two reads every ten seconds per worker where it
  runs one a minute today.
- **One fixed rule for a cancelled predecessor**: the successor
  always waits, is always cancelled with it, or always starts. Each
  fits one use and not the other: a chain must not go on behind a
  run that was stopped, and two runs that only must not overlap do
  not depend on each other.
- **Change a plan with SQL only**, by a recipe. No function more.
  A user interface in which people build chains would write its own
  `UPDATE` for moving a run, and with it the checks: a predecessor
  that exists, and no circle.
- **A generated SQL function for the change**, beside the one of the
  API, as there is for the cancel. It would give an operator the
  checks in SQL; nothing asks for it yet, and the recipe covers the
  case.
- **No column for the start.** The time is on the tasks, as their
  `created_at`. A list of runs would join the task table for it, and
  a cycle that started without tasks has none.
- **Plan from a handler**, `TaskContext.planCycle`. Would keep a plan
  out of a second transaction when a task makes it. The application
  this draft was written for plans from its user interface and from
  a rule the queue is to apply itself; nothing asks for it yet.

## Consequences

- An application plans runs by time and behind each other; a user
  interface lists past, running and planned runs from one table
  without knowing a payload; operators call a planned run off with
  the cancel they know.
- **Every application with cycles has to change its schema before
  it takes this version**, also one that plans nothing: four
  columns, the status check with `PLANNED`, the index, and the
  regenerated cancel function and progress view, which were
  generated with four status values. The guide gets the statements,
  one of them fills `started_at` of the existing rows from
  `created_at`; a row it is not run for shows no start time.
  On a cycle table without the columns:
  - every read of a cycle row fails, and with it `findCycle` and the
    pause, the resume and the cancel of a cycle, which read the row
    first;
  - the read of the due cycles fails in every pass and is logged at
    `ERROR`, once per `cycleInterval` and worker;
  - an application on the Spring Boot starter does not start: the
    schema check (ADR 0037) reports the missing columns as errors,
    and errors fail the startup.

  A status check that still has four values refuses the first
  planned cycle at its insert and nothing else. ADR 0056 made the
  same kind of break for `status_reason`.
- **A cycle status more.** Code of an application that switches over
  `CycleStatus` gets a fifth case; SQL that lists cycles that are not
  final sees planned ones.
- **Cycles are finished by the pass, not by the maintenance sweep.**
  With the default interval that is the pace of today. A worker with
  a `maintenanceInterval` of zero finishes no cycle today and none
  afterwards, unless it is given a `cycleInterval`; a worker with a
  `cycleInterval` of zero leaves cycles to the other workers.
- Every pass runs the read of today for the cycles to finish,
  0.84 ms in ADR 0053 on 2 000 cycles, and one read more for the due
  ones: 0.34 to 0.66 ms with the index, measured, on 2 000 and on
  100 000 cycle rows. A table that was created before this decision
  and did not get the index reads the whole cycle table, 0.50 ms on
  2 000 rows and 63.88 ms on 100 000.
- The start of a planned cycle costs what the same `startCycle`
  does: 1.91 ms for 20 tasks, 618 ms for 100 000, in the pass of one
  worker.
- A planned cycle starts up to one `cycleInterval` after it is due.
  `started_at` beside `starts_at` shows by how much.
- A cycle that a planned cycle names is kept by retention until that
  cycle has started or was cancelled.
- A start that fails is in the log, once per pass, and in a row that
  stays `PLANNED` past its start time; a recipe lists planned cycles
  that are overdue.
- Public API added: `CycleStatus.PLANNED`, the two transitions,
  `CycleColumns.startsAt`, `startsAfter`, `startsAfterEnd` and
  `startedAt`, `PredecessorEnd`, `Pendenz.planCycle`,
  `Pendenz.replanCycle`, `Builder.cycleSource`, `CycleSource`,
  `CyclePlan`, `Action.PLAN_CYCLE` and `Action.REPLAN_CYCLE`, the
  four values on `CycleRecord`, `WorkerOptions.cycleInterval` with its builder
  method, and the same through `PendenzJava`.
- Public API broken: the constructors of `CycleColumns` and
  `CycleRecord` gain parameters; `CycleStore` gains the read of the
  due cycles, the lock of one, its start and the change of a plan, and
  `NewCycle` the status and the four values; `SqlDialect.cycleStatements` gains
  their statements. A store or a dialect of an application follows.
- The Micrometer module counts the two new actions among the
  operations on cycles. The Spring Boot starter gets a property for the
  interval of the pass beside the one for maintenance.
- Documents: the cycles section of `docs/concepts.md`, the migration
  and the worker options in `docs/guide.md`, `docs/java.md`,
  `docs/spring.md`, `docs/metrics.md`, recipes for the planned
  cycles, the overdue ones, those behind a cancelled cycle and the
  move of a plan in `docs/sql-recipes.md`, notes in ADR 0016,
  ADR 0029 and ADR 0053 for the pass, the changelog with every
  break.

## Decided before the acceptance

Put to the maintainer on 2026-12-08, each with the alternatives the
text names among the rejected ones:

1. What is planned is a cycle, a row with the status `PLANNED`, not a
   task that waits for the end of a cycle.
2. A start time and a predecessor, each optional, both to hold.
3. The tasks come from a source per type in code, a function of the
   planned cycle's record.
4. A pass for cycles with an interval of its own,
   `WorkerOptions.cycleInterval`, that finishes cycles and starts
   due ones; its default is the interval of maintenance. Proposed by
   the maintainer in place of the sweep and the poll.
5. Which end of the predecessor counts is set per planned cycle,
   `FINISHED` by default or `ANY`. Proposed by the maintainer in
   place of one fixed rule; "every task succeeded" is left for
   later.
6. The columns are required by the mapping.
7. A planned cycle without a start time and a predecessor is due at
   once.
8. No `TaskContext.planCycle` in this decision.
9. A plan is changed with `Pendenz.replanCycle`, which runs the
   checks of `planCycle` and refuses a circle; the `UPDATE` stays a
   recipe. No generated SQL function.
10. The row gets `started_at`.
11. The listener hears the plan and its change as `onCycleMoved`
    with `PLAN_CYCLE` and `REPLAN_CYCLE`, and the start as
    `onCycleStarted`.

## Decisions taken with the acceptance (2026-12-11)

None were open: the maintainer decided the eleven points above before
the acceptance and accepted the text as it stands. Left to the
implementation, because only it can show them: how a worker that is
stopped during a start behaves, a pass with many due cycles, and the
read of the due cycles with the columns that were added after the
measurement.

## Noted during implementation

Deviations from the text:

- **A worker that is stopped during a start** still waits for the
  statement that is running: blocking JDBC is not interrupted. The pass
  checks its job between the insert of the tasks and the update of the
  status, and a cancelled pass rolls back there. The cycle stays
  `PLANNED`, as decided; the stop takes as long as the source's query.
- **`replanCycle` reads the cycle before it checks the predecessor.**
  For a cycle that is not `PLANNED` any more it returns false, also
  when the predecessor given would be refused.
- **`replanCycle` has no actor parameter**, as the signature of the
  decision says. The event of the listener carries the actor of
  `CallerDefaults`, if one is registered.
- **The read of the due cycles returns ids and types, not records**,
  and `lockDueCycle` reads each row in the transaction of its start.
  A row that cannot be read, such as one with an unknown value in
  `starts_after_end`, fails its own start and not the whole pass.
- **A queue without a cycle source reads no due cycles**, and a
  queue without `enableCycles` runs no pass. The finishing runs on
  every queue with cycles, as before.
- **`SqlDialect.cycleStatements` keeps its signature.** The four new
  statements are properties of `CycleSql`, whose constructor gained
  them.

Decided without asking:

- `PLANNED` is the first value of `CycleStatus`, in the order of a
  cycle's life.
- No `CHECK` on `starts_after_end`. `CycleRecord.startsAfterEnd` is
  the stored value and may be null; `planCycle` and `replanCycle`
  store `FINISHED` when a predecessor is given without an end, and
  null without a predecessor.
- The status values in the statements of the pass, of `replanCycle`
  and of the retention guard are literals, not bind parameters, so
  the planner can use the partial index. The index is named
  `<table>_planned_idx`, shortened like the other derived names.
- `DueCycle` in the store package; `NewCycle.started(...)` for the
  row of `startCycle`; `CyclePlan.of(tasks)` beside its constructor
  with defaults.
- `Builder.cycleSource` has two overloads: one takes a `CycleSource`,
  the other, hidden from Java with `@JvmSynthetic`, a Kotlin function
  that returns `CycleTasks`. A Java lambda so resolves to the first.
- `CyclePlanner` (the checks of `planCycle` and `replanCycle`) and
  `CyclePass` are internal classes of their own; `Pendenz` had reached
  the size limit of detekt.
- The pass isolates its two parts: a failed finishing is logged and
  the starts still run. A failed start is logged with the other
  failures of its pass in one `ERROR` line.
- The return value of `runMaintenance` is unchanged: the rows
  retention removed. Cycles the pass finished or started are not
  counted in it.
- `WorkerOptions.Builder.cycleInterval(null)` sets the default again.
- From Java, `PlanOptions` carries the optional parts of `planCycle`,
  like `CycleOptions` for `startCycle`; `replanCycle` takes its three
  conditions by position, with `null` for one that is removed.
- `pendenz.worker.cycle-interval` in the Spring Boot starter has no
  default value in the metadata: unset means the maintenance interval.
- The migration statement that fills `started_at` does not raise
  `version`; it changes no status.

Found and not changed:

- **A pass with many due cycles** starts them one after another, each
  in its transaction; no bound per pass was added and no measurement
  with many due cycles was taken. The read of the due cycles was
  checked with 20 planned among 5 000 cycle rows: it uses the index.
- `pendenz-mcp` exposes no cycle operation and was not changed; an
  agent cannot plan a cycle.
- The examples plan no cycle. The catalogue example creates its cycle
  table with the generated DDL in its first migration and so gets the
  new columns on a fresh database only.
- The counter-check: with the start switched off in the pass 41 of the
  237 tests of the change fail; with the due condition switched off
  16; with the stop check, the retention guard and the move of the
  finishing reverted 5; with the guards of `replanCycle`, the default
  end, the circle check, `PLANNED -> CANCELLED` and `started_at` of
  `startCycle` switched off 18.

## Noted in the review of the implementation (2026-12-11)

Found and fixed:

- **A `CancellationException` thrown by a cycle source ended the pass
  of a worker for good.** The pass rethrew every
  `CancellationException`, also one of a timeout or a cancelled lookup
  in the source while the pass itself was active. The loop of the
  worker ended without a line in the log: that worker finished and
  started no cycle any more, and the other due cycles of the pass were
  not started. The pass now rethrows one only when it was cancelled
  itself; any other is a failed start like the decision describes. Two
  tests cover it, one on a worker and one through `runMaintenance`;
  both fail without the fix.
- **`docs/spring.md` did not say how a cycle source is registered** in
  a Spring Boot application: through a `PendenzCustomizer`.
- **The guide's sections on who calls and who may do what** did not
  name `planCycle` and `replanCycle`.
- **A planned cycle whose predecessor's row was deleted with SQL** is
  never due and was in no recipe; the recipes now name it and select
  it.

Found and left:

- **A stop between the commit of a start and its return** can lose the
  `onCycleStarted` event and the line in the log. Read from the code
  at this point; the general review found it too, and it is fixed
  below.
- **No test written in Java** for the `Connection` overloads of
  `planCycle` and `replanCycle`; the overloads without one are tested
  from Java.
- **No starter test registers a cycle source** through a customizer;
  the customizer itself is tested with other builder calls.
- **No plan test for the retention statement** with its new
  `NOT EXISTS`. Measured once on 100 000 cycle rows with 400 planned:
  a hash anti join, 9.7 ms with the index on the planned rows and
  12.6 ms without it.
- **The circle check of `replanCycle`** reads one cycle per link of a
  chain of planned cycles, without a bound.
- **A source that keeps failing** logs one `ERROR` with a stack trace
  per pass and worker, as decided; with a cycle interval of a second
  that is one a second.
- The commits of the change were not each built alone; the full build
  ran at the commit of the core and at the end, the builds of the
  modules for the others.

## Noted in the general review of the diff (2026-12-11)

A review of the diff by readers who knew neither the decision nor the
code followed the review above. It reported seven findings.

Fixed:

- **Retention could remove a predecessor while a plan behind it was
  not committed.** `planCycle` and `replanCycle` read the predecessor
  without a lock, and the retention statement spares only a cycle that
  a committed planned cycle names. A sweep between the read and the
  commit removed the row, and the planned cycle was never due. A plan
  now locks the cycle it names with `FOR KEY SHARE`, the lock a foreign
  key would take, through the new `CycleStore.lockPredecessor`, and
  the retention statement selects its rows `FOR UPDATE SKIP LOCKED`.
  A plan that meets a delete of its predecessor waits and is refused.
  The lock holds off a delete and a `FOR UPDATE` of the predecessor,
  so `cancelCycle` and `pauseCycle` of it, and the restart of one of
  its tasks, wait for a plan in a transaction of the caller until that
  transaction ends; the finishing of the pass skips a locked row and
  takes it in its next run.
- **A `cycleInterval` or `maintenanceInterval` between zero and one
  millisecond** made the pass or the sweep run without a pause. Both
  are now zero or at least 1 ms. For `maintenanceInterval` this
  refuses options that were accepted before.
- **A value in `starts_after_end` that is no `PredecessorEnd`** made
  the row unreadable: its start failed in every pass, as noted under
  "Noted during implementation", and `findCycle` threw as well, so
  the cycle could be neither replanned nor cancelled through the API.
  Such a value now reads as `FINISHED`, as the statement for the due
  cycles treats it. The decision against a `CHECK` stands.
- **A worker stopped while the commit of a start ran lost
  `onCycleStarted`.** The start now runs non-cancellable from its
  transaction to the event; the stop is asked for before the start and
  before the cycle becomes `ACTIVE`, as before. The same window in the
  calls of `Pendenz` that report after their transaction was not
  changed.
- **On the in-memory store a start that failed after tasks were
  inserted left them behind**, because nothing rolls back there; they
  ran, and the next pass inserted all of them again. And **two passes
  at once could start the same planned cycle** there, with its tasks
  inserted twice: the lock of that store lasts for one call. The new
  `CycleStore.startOfPlannedCycle` runs the whole start as one step.
  Its default runs the block, for a store whose transaction rolls
  back; the in-memory store holds its lock over the block, the source
  included, and removes the tasks of a start that failed.

Left:

- **Two `replanCycle` calls at the same moment can build a circle.**
  This is the decision above; the shared lock on the predecessor does
  not change it.

## Noted in the review of the corrections (2026-12-11)

A second general review read the corrections above. It reported four
findings.

Fixed:

- **Retention could still remove a predecessor.** The lock of the plan
  and `SKIP LOCKED` cover a plan that still holds the row when the
  retention statement reaches it. A plan that was committed after the
  statement had begun and before it reached the row was neither
  skipped nor seen: the row was free again, and the `NOT EXISTS` read
  the state from before the plan. Retention of cycles is now two
  statements, as the finishing of cycles is: `lockExpiredCycles`
  locks the candidates, and `deleteFinishedCycles` deletes those of
  them that still have no task and no planned cycle naming them, read
  after the locks. No test reproduces the window; the tests of
  retention run through both statements.
- **The in-memory store held its lock over the cycle source.** A
  source that used the store from another thread waited for the pass
  that waited for it, and the start cannot be cancelled. The store
  now marks the cycle as starting and holds its lock only for single
  calls: a second start of the cycle returns at once, no task of the
  lane is claimed until the start has ended, and the tasks of a failed
  start are removed. `CycleStore.startOfPlannedCycle` returns null
  for a cycle that was left alone.
- **The in-memory store still let retention remove a predecessor**
  between the read of a plan and its write. Its `insertCycle` and
  `replanCycle` now refuse, under the lock of the store, a predecessor
  that does not exist.

Left, as a consequence that is accepted:

- **`planCycle` and `replanCycle` wait for a predecessor whose row is
  held `FOR UPDATE`.** The shared lock a plan takes on its predecessor
  waits where the read before did not. The case that lasts is a
  predecessor that is itself a planned cycle and is being started:
  the start holds its row while the query of its source runs. A plan
  behind that cycle returns when the start has ended, and then finds
  it `ACTIVE`. `cancelCycle`, `pauseCycle` and a restart hold the row
  for one short transaction. In a transaction of the caller the plan
  holds the caller's connection while it waits. Refusing with `NOWAIT`
  was considered and not taken: an error for a plan that is valid a
  moment later costs the caller more than the wait.

## Noted in the third general review (2026-12-11)

A review of the corrections of the section above reported one finding,
which was fixed:

- **On the in-memory store a `replanCycle` during the start of its
  cycle was accepted and then passed over.** Without the lock of the
  store over the start, the call wrote the new plan, returned true and
  was reported, and the start made the cycle `ACTIVE` all the same.
  The store now returns false for a cycle that is marked as starting,
  as the call does on PostgreSQL after waiting for the row. One
  difference stays: when that start then fails, the caller has got
  false for a cycle that is still `PLANNED`, where PostgreSQL would
  have written the plan after the wait.

## Noted in the fourth general review (2026-12-11)

A review of the correction of the section above reported two findings.
Both were fixed, and the difference that section left is gone:

- **The in-memory `replanCycle` could return false for a cycle that
  stayed `PLANNED`**: when the start failed, as noted, and also when
  the start found the cycle not due, because the cycle is marked
  before that is checked. The caller read false as started and its
  plan was dropped. The call now waits for the start to end and then
  decides by the status, as it does on PostgreSQL after waiting for
  the row.
- **The test replanned from inside the cycle source**, a call that on
  PostgreSQL does not return: it waits for the row the start holds,
  and the start waits for the source. The test now replans from a
  second thread, and the KDoc of `CycleSource` says that a source
  must not replan or cancel the cycle it is asked about and wait for
  the answer.

## The in-memory start taken back to one lock (2026-12-11)

A fifth general review reported two more findings on the in-memory
store: a replan that had waited for a failed start wrote with checks
from before the wait, and a source that replanned its own cycle waited
for itself. They were not fixed. The three sections above show a
pattern: since the lock of the in-memory store over a start was
replaced by a mark on the cycle, each review found the next
consequence of a row lock that the mark did not give.

On PostgreSQL one mechanism carries all of it: a transaction holds the
row of the cycle over the whole start. The in-memory store has no
transaction and no row lock, and rebuilding the consequences one by one
does not end. The mark, the claim that skipped a starting lane and the
wait of `replanCycle` are removed. The store holds its lock over the
whole start again, as after the first general review:

- every other call on the store waits at its first access and reads
  the state after the start, so a second pass finds the cycle
  `ACTIVE`, and a `replanCycle` checks and writes against that state;
- the tasks of a failed start are removed;
- `CycleStore.startOfPlannedCycle` returns what its block returns.

The limit that comes with it is stated in the KDoc of
`InMemoryTaskStore` and of `CycleSource`: on the in-memory store a
cycle source must not wait for another thread that uses the same
queue; that thread waits for the lock the start holds. A source that
replans or cancels the cycle it is asked about and waits for the
answer does not return on PostgreSQL; on the in-memory store, called
on the thread of the start, the call goes through and the start goes
on. A guard that refuses such a call on both stores was proposed and
is not decided.

Kept from the sections above: everything on PostgreSQL, and the check
of the in-memory `insertCycle` and `replanCycle` for a predecessor
that does not exist. The in-memory store does not hold a predecessor
between the checks of a plan and its write, as PostgreSQL does with a
lock; a `cancelCycle` of the predecessor between the two is not seen
by the plan.

## A guard for calls from a cycle source (2026-12-11)

Decided by the maintainer after the section above. A rule the decision
did not have:

- **A cycle source must not make a call that needs the row of the
  cycle it is asked about.** The start holds that row while the source
  runs, so `replanCycle` and `cancelCycle` for the cycle, and
  `planCycle` or `replanCycle` of another cycle with it as
  predecessor, wait for the start, which waits for the source. On
  PostgreSQL that never returns; on the in-memory store the call went
  through.
- The pass marks, for its thread, the cycle whose source it asks, and
  these four calls throw `IllegalStateException` on that thread, on
  every store alike. The start fails like one whose source throws: the
  cycle stays `PLANNED` and the pass logs it.
- A cycle behind the one that starts is planned before the start, or
  after it, from `TaskListener.onCycleStarted` for example.
- The guard knows the thread and the store object. A source that
  hands the call to another thread and waits, or that calls a second
  queue on the same table, is not recognised.

## Noted in the review of the lock and the guard (2026-12-11)

A general review of the two sections above reported three findings.

- **A source that runs a pass on its own thread recursed on the
  in-memory store** until the stack overflowed: the lock there is
  reentrant, and the cycle is `PLANNED` until its start ends. Fixed in
  the pass, not in the store: a pass skips a cycle whose source its
  thread is asking, as it skips a locked row on PostgreSQL.
- **A source that waits for another thread that uses the same
  in-memory store does not return.** This is the limit stated above.
  A lock with a time limit that reports it was proposed and not
  taken: it would again rebuild a part of a database lock in that
  store. Whoever breaks the limit gets a wait without an end, not an
  error.
- **The guard can refuse a call the source did not make**: a source
  that blocks its thread with a nested `runBlocking` inside an outer
  one lets other coroutines of the outer one run on it. Not
  reproduced; reachable on the in-memory store, where the start runs
  on the caller's thread. The refused call needs the row of the
  running start in that case too, so the refusal stays. The message
  no longer names the source as the caller, and the KDoc of the guard
  names the case.

Note of 2026-12-12: the pass for cycles also plans, between finishing
and starting, the next cycle of every recurrence
([ADR 0059](0059-recurring-cycles.md)).

Note of 2026-12-13: `ANY` compares the status of the predecessor's
row, and `cancelCycle` sets that status in the transaction that
cancels the tasks. A task that was `RUNNING` is `CANCELLED` from then
on and keeps its lock until its handler returns or the lock expires
(ADR 0031, ADR 0053). The handler is cancelled at its next heartbeat
and goes on to its end when it does not react. The cycle behind it is
due with the next pass, so its tasks can run beside those handlers:
"keeps two runs from overlapping" holds for the rows, not for handlers
that were running at the cancellation. Seen once with a heartbeat of
two seconds: the cycle cancelled at 20:25:30.012, a task of the
successor from 30.861 to 30.920, the cancelled handlers until 31.86.
The KDoc of `cancelCycle` and of `PredecessorEnd.ANY` and the concepts
page say so. Whether the successor should wait for those locks is not
decided here.

Note of 2026-12-13, later: [ADR 0061](0061-the-handlers-of-a-predecessor-that-has-ended.md)
decides the question the note above left open. A predecessor has ended
for the cycle behind it only when, besides its status, none of its
tasks is `CANCELLED` and still has a lock. "When a planned cycle is
due" above describes the status part of the condition.

Note of 2026-12-14: [ADR 0064](0064-pausing-a-planned-cycle.md) lets
`cycles.pause` and `cycles.resume` take a planned cycle. It stays
`PLANNED` and carries a mark, `paused`, that the pass asks besides the
two conditions above. "Cannot be paused" in "A fifth cycle status and
four columns" holds for the status transitions only, and a `replan`
without conditions makes a cycle due at once only when it is not
paused. The guard for
calls from a cycle source covers `pause` of the cycle as well.

Note of 2026-12-14, later: the entry for the starts that failed in a
pass, and those of a part of the pass that fails, are written at most
once per `WorkerOptions.failureLogInterval`
([ADR 0065](0065-the-log-of-a-step-that-keeps-failing.md)). With the
default intervals that is once per pass, as decided here.

Note of 2026-12-18: [ADR 0067](0067-successor-cycles.md) lets a queue
declare that every cycle of one type is followed by a cycle of another.
The start of a cycle then inserts the planned cycle behind it, with the
creator `successor:` and the type of the predecessor. Such a successor
that waits for `FINISHED` behind a cancelled cycle does not stay
`PLANNED` as this ADR decided for a cycle somebody planned: the pass
for cycles cancels it. A cycle planned by a caller waits as before.

Note of 2026-12-22: [ADR 0073](0073-the-default-names-of-the-schema.md) renames the
columns `starts_after` and `starts_after_end` to `predecessor_id` and
`awaited_predecessor_end`, the type `PredecessorEnd` to
`AwaitedPredecessorEnd`, and the names in the code that carry them.

Amended with ADR 0074 (2026-12-23): a start also fails when the source
answers with a query without a resource expression and the type derives
its resource from the payload. The cycle stays `PLANNED` and is tried
again, as for a source that throws.

Note of 2026-12-29: [ADR 0087](0087-the-pause-of-a-queue.md) adds a pause
of a task type and of the whole queue. The pass for cycles starts no
planned cycle of a paused type; the cycle stays `PLANNED`.
