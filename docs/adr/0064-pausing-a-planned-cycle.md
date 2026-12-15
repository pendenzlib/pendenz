# Pausing a planned cycle

- Status: accepted
- Date: 2026-12-14

## Context

A planned cycle starts when its conditions hold (ADR 0057): its
`starts_at` is null or has come, and its `starts_after` is null or
names a cycle that has ended. The pass for cycles reads them in two
statements that share one predicate, `dueCycles` and `lockDueCycle` of
`CycleSql`. Nothing else is asked: a planned cycle without conditions
is due with the next pass.

An application that builds a sequence of cycles before any of it runs,
for example on a screen where somebody puts three runs in order and
then confirms, has no way to say "not yet":

- **`cycles.pause` refuses a planned cycle.** `CycleStatusTransitions`
  allows `PLANNED -> ACTIVE` and `PLANNED -> CANCELLED`; ADR 0057 says
  a planned cycle "cannot be paused".
- **Planning and a second call leave a window.** A cycle planned
  without conditions can be started by a pass before a further call
  for it, in a transaction of its own, arrives.
- **The documented way uses the start time as a placeholder.**
  `docs/concepts.md` shows it: the first cycle is planned with a start
  time far ahead, `9999-01-01`, the others behind it, and
  `cycles.replan(first)` without conditions releases it. The page
  names two costs: a query or a screen that sorts by `starts_at`
  reads the placeholder as a time; and since `replan` gives the whole
  plan, a chain that is to start at a time of its own cannot hold
  that time in the row while it waits for the release.

Read from the code: the predicate of the two statements, the
transitions, and that `Cycles.pause` and `Cycles.resume` read the
cycle without a lock and then change its status with a statement
guarded by the status it must have.

### Measured before the decision

2026-12-14, PostgreSQL 17 through the test helper, a throwaway test
that is not kept. A cycle table from `PostgresDdl.createCycleTable`
with the column of this draft added, one planned row. One connection
holds the row with `SELECT ... FOR UPDATE SKIP LOCKED`, as the start
of a planned cycle does, for 700 ms, sets the status `ACTIVE` and
ends; a second connection runs one statement meanwhile, in a
transaction of its own under `READ COMMITTED`. Three runs of each
case, all alike:

| Statement of the second connection | The first ends with | Returns | Rows changed |
|---|---|---|---|
| set the mark `WHERE status = 'PLANNED'` and not marked | commit | after the commit, 701 to 707 ms | 0 |
| the same | rollback | after the rollback, 701 ms | 1 |
| today's pause, `SET status = 'PAUSED' WHERE status IN ('ACTIVE')` | commit | at once, 7 to 12 ms | 0 |

A statement whose condition the row meets as the second connection
sees it waits for the row and reads it again; one whose condition it
does not meet does not wait.

Not measured: the same under `REPEATABLE READ`; `lockDueCycle` against
a pause that commits between its snapshot and its lock; the plan of
`dueCycles` with many paused rows; what `ADD COLUMN` and the view cost
on a large table. They are reasoned where the text uses them.

## Decision

A planned cycle carries a mark, `paused`, in a column of the cycle
table. The pass does not start a cycle that has it. `cycles.plan` can
set the mark with the row, `cycles.pause` sets it on a planned cycle
and `cycles.resume` removes it; the conditions of the plan stay what
they are.

```kotlin
val first = pendenz.cycles.plan(importOrders) { paused = true; startsAt = monday }
val second = pendenz.cycles.plan(sendInvoice) { startsAfter = first }
val third = pendenz.cycles.plan(sendReminder) { startsAfter = second }
pendenz.cycles.resume(first)    // due when Monday has come
```

```sql
SELECT id, task_type, status, paused, starts_at, starts_after
FROM billing_cycle WHERE status = 'PLANNED';
--  43 | import-orders | PLANNED | t | 2027-01-04 00:00:00+00 |
--  44 | send-invoice  | PLANNED | f |                        | 43
--  45 | send-reminder | PLANNED | f |                        | 44
```

### The mark is a column

- **`paused`**, `boolean NOT NULL DEFAULT false`. `CycleColumns.paused`
  with its setter on the builder, mapped like the other columns and
  required by the mapping. `PostgresDdl.createCycleTable` generates
  it; the schema check (ADR 0051) reports a table without it as it
  reports any other missing column.
- **NULL reads as not paused**, as a `starts_after_end` that is NULL
  reads as `FINISHED`. The table is the application's and may have
  the column without `NOT NULL`; every statement asks `paused IS
  TRUE` or `paused IS NOT TRUE`, and `CycleRecord.paused` is false
  for NULL.
- `CycleRecord.paused` returns it. The progress view gets the column
  at its end.
- The status model does not change: a planned cycle that is paused is
  `PLANNED`. The status `PAUSED` stays what it is, a started cycle
  whose waiting tasks are held.
- **The mark is read only while a cycle is `PLANNED`.** The pass
  starts only cycles without it, so a cycle that is `ACTIVE`,
  `PAUSED` or `FINISHED` has none unless somebody wrote the column
  with SQL; such a value has no effect. A planned cycle that is
  cancelled keeps the mark it had.
- The name is that of the operations. `held` is taken: `CycleEvent.held`
  counts the tasks the hold rule of their type held at a start.

### When a planned cycle is due

- The predicate of ADR 0057 and ADR 0061 gets one more condition:
  **the cycle is not paused.** It is part of the one predicate both
  statements use, so the read of the due cycles and the read under the
  lock of the row agree.
- The partial index on the planned cycles is unchanged; paused cycles
  are rows in it, and the pass reads past them as it reads past
  cycles whose time has not come.
- **A paused cycle has not ended.** A cycle planned behind it waits,
  as behind any planned cycle. Pausing the first cycle of a chain so
  holds the chain.

### Planning a paused cycle

- **`PlanOptions.paused: Boolean`**, false by default, as a parameter
  of the constructor and with the property and the setter function on
  the builder (ADR 0063): `cycles.plan(type) { paused = true }`, from
  Java `PlanOptions.<Long>builder().paused(true).build()`.
- The mark is written with the insert of the row. There is no moment
  in which the cycle is planned and not paused.
- A row inserted with SQL takes the mark as any column:
  `INSERT INTO billing_cycle (task_type, status, paused) VALUES
  ('import-orders', 'PLANNED', true)`. An insert that leaves the
  column out plans a cycle that is not paused, as today.
- The listener hears `PLAN_CYCLE` as for any plan. The event does not
  say that the cycle is paused; `cycles.find` does.

### Pausing and resuming a planned cycle

- **`cycles.pause(id, actor)`** on a planned cycle without the mark
  sets it and returns true. On a planned cycle that has it, it changes
  nothing and returns false, as it returns false for a cycle that is
  `PAUSED` already.
- **`cycles.resume(id, actor)`** on a planned cycle with the mark
  removes it and returns true; on one without it returns false. The
  cycle is then due when its conditions hold, at the next pass at the
  earliest.
- **Each tries the planned cycle first and the started one second.**
  A pause runs the statement that sets the mark, guarded by `status =
  'PLANNED'` and by the mark; when that changes no row, it does what
  it does today, the move from `ACTIVE` to `PAUSED` with the hold of
  the waiting tasks. A resume removes the mark the same way and, when
  no row changed, moves `PAUSED` to `ACTIVE`. A cycle goes from
  planned to started and never back, so the second attempt meets
  every cycle the first one missed. The statement increments
  `version`, as every change of a cycle row does.
- **A pause that meets the pass on the same cycle** waits in its
  first statement for the row the start holds (measured). After the
  commit the statement finds the cycle `ACTIVE` and changes nothing,
  and the second pauses it as any active cycle: its waiting tasks are
  `ON_HOLD`. After a rollback the first statement sets the mark. The
  caller gets true in both cases, and never false for a cycle that
  then runs.
- **A resume does not wait for a start.** The cycle that is being
  started has no mark, so the first statement of a resume does not
  meet its row, and the second finds no paused cycle: false, at once.
- The wait of a pause is as long as the start: the query of the
  cycle's source, which nothing of Pendenz bounds (ADR 0057). It holds
  a connection for that time. A `lock_timeout` or a statement timeout
  of the application ends it with the exception of the database,
  while the start goes on.
- **In a transaction the call joins**, through a `ConnectionProvider`
  such as the Spring one, the pause runs under that transaction's
  isolation. Under `REPEATABLE READ` or `SERIALIZABLE` the first
  statement, after its wait, fails with a serialization failure of
  the database instead of changing no row (reasoned, not tried), and
  the caller's transaction is lost with it.
- The pass takes rows with `SKIP LOCKED`, so a pass that meets a
  pause leaves the cycle to its next run and reads the mark then.
- For an active or a paused cycle the two operations do what they do
  today, after one statement that changes no row.
- **The listener** hears `onCycleMoved` with `Action.PAUSE_CYCLE` or
  `Action.RESUME_CYCLE`, `PLANNED` as the status before and after, no
  tasks moved, and the actor of the call or of `CallerDefaults`
  (ADR 0036), once the change has committed (ADR 0032).
  `PendenzMetrics` counts them under the actions it counts today,
  together with the pauses of started cycles.
- The row does not record who paused a cycle, when or why. The
  listener gets the actor; an application that needs it on the row
  has its own columns (principle 2).

### A pause from the source of the cycle that is being started

- ADR 0057 has a guard for calls that need the row of the cycle whose
  source is running: `replan` and `cancel` of it throw an
  `IllegalStateException` on the thread of the start. **`pause` of
  that cycle joins them.** On PostgreSQL the call would wait for the
  row its own start holds and not return. On the in-memory store,
  whose lock the thread of the start can take again, it would set the
  mark and return true, and the start would go on: a cycle that runs
  and whose caller was told it is paused.
- Today such a pause returns false and the cycle starts. With the
  guard the source throws, and the start fails as for any source that
  throws: the cycle stays `PLANNED`, and the pass logs it and tries
  again at every interval.
- `resume` is not guarded. For the cycle that is being started it
  changes nothing on either store and returns false, as today.
- The limits of the guard are those of ADR 0057: it knows the thread
  and the store object. A source that hands the pause to another
  thread and waits for it does not return on PostgreSQL.

### What the other operations do with a paused planned cycle

- **`cycles.replan`** changes the three conditions and leaves the
  mark. A chain is so put in order, moved and given its start time
  while it is paused. **A `replan` without conditions no longer means
  "due at once" for every planned cycle**: for a paused one it
  removes the conditions, returns true, and the cycle waits for
  `resume`.
- **`cycles.cancel`** cancels it as it cancels any planned cycle. A
  cycle planned behind it with `PredecessorEnd.ANY` is then due.
- **`cycles.plan` behind it** is accepted, as behind any planned
  cycle.
- **Retention** never removes a planned cycle, paused or not, and
  keeps the cycle a planned one names (ADR 0057), for as long as the
  pause lasts.
- **A recurrence** (ADR 0059) plans its cycles without the mark. An
  operator who pauses the planned cycle of a recurrence holds the
  series: while the newest cycle of the recurrence is `PLANNED`,
  nothing further is planned. Resumed after its start time has
  passed, the cycle is due at once, and the fire times in between are
  not caught up, as after a downtime. Switching the recurrence off
  with `enabled = false` is the other switch: it plans nothing new
  and lets the cycle that is planned run.

### With SQL

- `UPDATE billing_cycle SET paused = true, version = version + 1
  WHERE id = 43 AND status = 'PLANNED'` pauses a planned cycle, and
  the same with `false` resumes it. `docs/sql-recipes.md` gets both.
  The listener does not hear them, as it does not hear the `UPDATE`
  that moves a plan.
- "Which cycles are planned?" shows the column.
- "Which planned cycles are overdue?" leaves paused cycles out: a
  paused cycle is not late. The recipe measures lateness from the
  start time, the end of the predecessor and the creation of the row,
  none of which a resume changes. **A cycle that was paused past its
  time is so listed from its resume until the next pass starts it**,
  at most one `cycleInterval`; the recipe says so.
- "Which recurrences have no cycle ahead?" counts a paused planned
  cycle as a cycle ahead. A series that somebody paused and forgot is
  in neither of the two recipes; the list of planned cycles shows it.

### Stores and dialects

- `NewCycle.paused` carries the mark to `CycleStore.insertCycle`.
- **`CycleStore.pausePlannedCycle(tx, id, paused)`** writes the mark
  of a cycle that is `PLANNED` and has the other value, and returns
  whether a row changed. It is abstract, and `CycleSql` gets its
  statement as a parameter without a default; the insert and the read
  of a cycle get the column.
- **A store or a dialect of an application does not compile until it
  has them.** That is intended. One that compiled unchanged would
  drop the mark at the insert and start paused cycles.
- **The in-memory store** keeps the mark on its rows and asks it in
  its own predicate for due cycles. It has no row lock; it holds its
  one lock over a whole start (ADR 0057, "The in-memory start taken
  back to one lock"), and a pause from another thread waits for it at
  its first call of the store. The order of the two attempts is what
  makes a pause safe there as well: a start between them is met by
  the second.

### A table of an earlier version

- `ALTER TABLE billing_cycle ADD COLUMN paused boolean NOT NULL
  DEFAULT false`, and the progress view is created again. The guide's
  section on tables of an earlier version gets both.
- **Workers of the earlier version are stopped first.** One that
  still runs does not know the column and starts paused cycles,
  without an error.
- A queue of this version on a table without the column fails the
  schema check, and a Spring Boot application with the check does not
  start. Without the check every statement that names the column
  fails: `cycles.start` and `cycles.plan`, the reads, and the pass of
  every worker, which logs it at every interval. This holds for an
  application that pauses nothing as well.

### What stays as it is

- Five cycle statuses and their transitions. `PLANNED -> PAUSED` is
  not added.
- What `pause` and `resume` do with an active and a paused cycle, and
  what they return.
- `replan` gives the whole plan of three conditions. The mark is not
  one of them.
- **`cycles.start` has no such option.** A cycle that is started has
  its tasks; `cycles.pause` after it holds those that wait, and
  workers can claim tasks between the two calls, as today.
- **No function is generated.** The cycle table has `_cancel` and no
  function for a pause today; the `UPDATE` above is the form in SQL.
- No time at which a pause ends by itself. `starts_at` is that time.
- A cycle that is paused stays planned without a bound. Nothing
  reports one that has been paused for long; the list of planned
  cycles shows them.
- `runPending` runs no pass and starts no planned cycle, paused or
  not; `runMaintenance` runs the pass and leaves paused cycles.
- The rule for the handlers of a predecessor (ADR 0061).

### Tests

In the contract test of the stores, against PostgreSQL and the
in-memory store:

- a planned cycle without conditions that is paused is not among the
  due cycles, and `lockDueCycle` returns null for it; resumed, it is
  due;
- a cycle planned behind a paused cycle is not due;
- `pausePlannedCycle` on a planned cycle returns true, the record has
  the mark and a higher version; a second call with the same value
  returns false; on an active cycle it returns false and changes
  nothing;
- `insertCycle` with the mark: the record has it;
- retention leaves a finished cycle that a paused planned cycle
  names.

Through the API, in memory:

- `plan { paused = true }`, then a pass: the cycle is `PLANNED` and
  has no tasks; `resume`, then a pass: it is `ACTIVE` with its tasks;
- the same with the options object, and the listener hears
  `PLAN_CYCLE`;
- a chain of three with the first paused: a pass starts none; after
  `resume` of the first, passes start them in order as each ends;
- `pause` of a planned cycle: true, then false; `resume`: true, then
  false; `resume` of a planned cycle that was never paused: false;
- `replan` of a paused cycle with a start time: the cycle keeps the
  mark and has the time; after `resume` it is due when the time has
  come and not before;
- `replan` of a paused cycle without conditions, then a pass: still
  `PLANNED`;
- `cancel` of a paused cycle: `CANCELLED`, the record keeps the mark,
  and a cycle behind it with `ANY` is due;
- the listener hears `PAUSE_CYCLE` and `RESUME_CYCLE` with `PLANNED`
  before and after and the actor; a call that returns false is not
  heard;
- a recurrence whose planned cycle is paused: passes plan no further
  cycle; resumed after its time, it starts in the next pass, and when
  it has ended one next cycle is planned;
- `pause` from the source of the cycle that is being started: the
  source gets an `IllegalStateException` that names the operation and
  the cycle stays `PLANNED` without the mark; `resume` from there
  returns false and the cycle starts; `pause` of another planned
  cycle from a source sets its mark;
- a pause from a second thread while a start runs, with a source that
  waits: the pause returns true, the cycle is `PAUSED` and its tasks
  are `ON_HOLD`; with a source that throws: `PLANNED` with the mark.

On PostgreSQL, end to end:

- a pause while the start of the cycle holds its row, with a source
  that waits: the pause returns true after the start, the cycle is
  `PAUSED`, its tasks are `ON_HOLD`, and the listener heard a pause
  from `ACTIVE`;
- the same with a source that throws: true, the cycle is `PLANNED`
  with the mark, and the listener heard a pause from `PLANNED`;
- a pass while a transaction holds the row of a planned cycle for a
  pause: the pass returns without it and starts it neither then nor
  after the pause has committed;
- a row inserted with SQL with `paused = true` is not started; the
  `UPDATE` of the recipe resumes it;
- a table whose column allows NULL, with a row where it is NULL: the
  cycle is due, and `pause` sets the mark;
- a row with status `ACTIVE` and `paused = true` written with SQL:
  its tasks run, `pause` and `resume` act as on an active cycle, and
  the pass finishes it;
- a mapping with another name for the column, through plan, pass and
  pause;
- the schema check reports a cycle table without the column;
- the progress view has the column.

In `micrometer`: a pause and a resume of a planned cycle are counted
under `pause` and `resume`.

From Java: `PlanOptions.builder().paused(true)`, `cycles().pause(id)`
and `cycles().resume(id)` on a planned cycle, and the column in the
builder of `CycleColumns`.

## Rejected alternatives

- **`PAUSED` for a planned cycle, told apart by `started_at`.**
  `PLANNED -> PAUSED`, and a resume that returns to `PLANNED` when
  `started_at` is null. No column. Not taken: every rule that names
  planned cycles would have to name these as well, which is `replan`,
  the cycles retention keeps, the walk through the predecessors that
  refuses a circle, and the recurrence's "newest cycle is planned";
  the statement that finishes cycles would have to leave a paused
  cycle without tasks alone; and a paused cycle whose `started_at` is
  null for another reason, a row written with SQL, would be made
  `PLANNED` by a resume and get its tasks a second time.
- **A sixth status.** The row says what it is without a second
  column. Not taken: the same list of rules that name planned cycles
  changes, and an application that branches on `CycleStatus` gets a
  case more.
- **`starts_at = 'infinity'`** as the documented form of the
  placeholder. Not taken: it is the placeholder of today with another
  value, and the start time of a paused chain still cannot be stored.
- **A time instead of a boolean**, `paused_at timestamptz`, null for
  a cycle that is not paused. The row says since when, and a column
  that allows NULL is the normal form. Not taken: the API writes the
  time of the queue's clock and the `UPDATE` of an operator `now()`
  (ADR 0058), `PlanOptions` would take a boolean that the record
  returns as a time, and "paused for how long" is one question for
  which the listener's event has the time already.
- **Separate operations, `cycles.hold` and `cycles.release`.** The
  verbs of a task (ADR 0054). Not taken: a caller that wants a cycle
  to stop would have to know whether it has started, and a hold that
  loses against the pass would return false for a cycle that then
  runs.
- **One attempt, by the status read before.** `pause` reads the
  cycle and runs the statement for the status it found. Not taken:
  the read takes no lock, so a start between the read and the
  statement leaves a pause that changes no row and returns false,
  and the cycle the caller wanted stopped is running.
- **A lock of the cycle's row before the read**, with
  `CycleStore.lockCycle`. It gives the same outcome on PostgreSQL.
  Not taken: the in-memory store has no row lock to hold between two
  calls, and the two attempts need none.
- **Planning and pausing in two calls.** No option in `PlanOptions`.
  Not taken: for calls in transactions of their own the window named
  in the context stays, and `pause` has no form that takes the
  caller's connection.
- **A store method with a default**, as ADR 0059 gave the statements
  of recurrences. Not taken: see "Stores and dialects".
- **Leave it and keep the documented placeholder.** Not taken for the
  two costs the page names.

## Consequences

- An application plans a chain paused, orders it, gives it a start
  time and resumes it; the placeholder leaves `docs/concepts.md`.
- **The cycle table needs a column**, also for an application that
  pauses nothing; see "A table of an earlier version". Workers of the
  earlier version on a table with the column start paused cycles.
- **A store and a dialect of an application break** at compile time.
- `cycles.pause` of a planned cycle can wait for a start that holds
  its row, without a bound of Pendenz, and holds a connection
  meanwhile; in a joined transaction of a stricter isolation it can
  fail that transaction. The caller gets true, false or an exception,
  and never false for a cycle that then runs.
- A pause of a planned cycle can end as the pause of an active one.
  The event of the listener says which: its status before is
  `PLANNED` or `ACTIVE`.
- **A source that pauses the cycle it is asked about** gets an
  exception where it gets false today; that cycle is then never
  started, and the pass logs an `ERROR` at every interval, until the
  source is changed.
- **`replan` without conditions does not start a paused cycle.**
- A paused cycle of a recurrence stops the series until it is resumed
  or cancelled, and no recipe that reports a fault lists it.
- A paused cycle stays without a bound; retention keeps the cycle it
  names for as long.
- A cycle resumed after its time is in the recipe for overdue cycles
  until the next pass.
- For an active or a paused cycle, `pause` and `resume` run one
  statement more than today, which changes no row. The pass compares
  one boolean more per planned cycle (derived).
- Public API: `CycleColumns.paused`, its entry in `CycleColumns.all`
  and its setter on the builder; `CycleRecord.paused`;
  `PlanOptions.paused` with its builder members; `NewCycle.paused`;
  `CycleStore.pausePlannedCycle`; a statement in `CycleSql`. The
  constructors of `CycleColumns`, `CycleRecord`, `PlanOptions`,
  `NewCycle` and `CycleSql` get a parameter, which breaks a caller
  that builds one of them by position. `Cycles.pause`, `Cycles.resume`
  and their counterparts in `CyclesJava` keep their signatures.
- Documents: `docs/concepts.md`, `docs/guide.md` (the section on
  tables of an earlier version; the table of privileges does not
  change, `UPDATE` on the cycle table is needed today),
  `docs/sql-recipes.md`, `docs/java.md`, the changelog, a note in
  ADR 0057, which says a planned cycle cannot be paused and that a
  `replan` without conditions makes a cycle due at once, and the
  KDoc of `CycleStatus.PLANNED`, `Cycles.pause`, `Cycles.resume`,
  `Cycles.replan`, `CycleStore.dueCycles`, `lockDueCycle` and
  `CycleSql`.

## Decisions taken with the acceptance (2026-12-14)

The maintainer took the proposals; each is the first choice named.

1. **Where the pause is stored.** A column beside the status;
   the status `PAUSED` with `started_at` null; a sixth
   status; no storage, the placeholder stays.
2. **The column.** A boolean named `paused`, NULL read as false;
   the name `held` or `on_hold`; a time `paused_at`; a
   reason as text, as a task has (ADR 0056).
3. **The operations.** `cycles.pause` and `cycles.resume` accept a
   planned cycle; `cycles.hold` and `cycles.release` for
   planned cycles only.
4. **A pause that meets the start.** It waits and pauses the started
   cycle, by two attempts in a fixed order; it returns
   false when the cycle is no longer `PLANNED`.
5. **A pause from the cycle's own source.** `pause` throws, `resume`
   returns false; both throw; neither, with the outcomes
   named above.
6. **Planning paused.** `PlanOptions.paused`; two calls.
7. **`replan` and the mark.** It leaves the mark; a
   `replan` resumes the cycle, as the placeholder does today.
8. **The planned cycle of a recurrence.** Pausing it holds the series;
   the recurrence does not count a paused cycle and plans
   the next one beside it.
9. **The column in the mapping.** Required; optional, with
   the operations refused on a table without it.
10. **Stores and dialects.** They break until they have the mark;
    defaults that throw when the mark is used.
11. **The events.** `PAUSE_CYCLE` and `RESUME_CYCLE` with `PLANNED`
    before and after, and a `PLAN_CYCLE` that does not say the cycle
    is paused; two new actions; a field on the event.
12. **What is not added.** No option on `cycles.start` and no
    generated function for the cycle table; either of
    them.

## Noted during implementation (2026-12-14)

Deviations from the text: none.

Decided without asking:

- **Two transactions.** `cycles.pause` and `cycles.resume` run the
  statement for the planned cycle in one transaction and, when it
  changed no row, the move of the status in a second one, each with
  its own report to the listener. With a `ConnectionProvider` that
  joins a transaction of the caller both run in that one.
- **One statement for both directions.**
  `CycleSql.pausePlannedCycle` binds the mark, the id and the mark
  again: `SET paused = ? ... WHERE id = ? AND status = 'PLANNED' AND
  (paused IS TRUE) <> ?`.
- **The event of a pause of a planned cycle** takes the task type
  from a read of the row after the update, in the same transaction.
- **Where the parameters stand.** `paused` is the last parameter of
  the constructors of `CycleColumns`, `CycleRecord`, `NewCycle` and
  `PlanOptions`, with a default only where the others have one
  (`CycleColumns`, `PlanOptions`). In `CycleSql` the statement stands
  after `replanCycle`, in both constructors; the insert binds the
  mark after the start time.
- **The mark outside `PLANNED`** is written by nothing: a start and a
  cancel leave the column as it is.
- The tests of the API are in a class of their own,
  `PlannedCyclePauseTest`; those on PostgreSQL are the group `Pause`
  of `PlannedCycleEndToEndTest`.
- The test `pause - PLANNED cycle - returns false and the cycle stays
  PLANNED` of `PlannedCycleTest` stated the behaviour this ADR
  changes and was removed.

Counter-check, the new tests against the mechanism switched off (the
pass asks no mark on either store, the statement for the planned
cycle is not run, no guard for `pause`): 24 of the new tests failed
in a first run, and the two that meet a start on PostgreSQL in a
second one, in which the statement was skipped and not only its
result. The tests that passed in both runs call the store method or
read the column and do not depend on what was switched off.

Found and not changed:

- The schema check compares the name of the column. It does not
  report a `paused` that is not a boolean or allows NULL; the second
  is read as false by decision.
- `PendenzMetrics` counts a pause of a planned cycle and one of a
  started cycle under the same action, as decided.
- Not tried: a pause in a joined transaction under `REPEATABLE READ`,
  and `lockDueCycle` against a pause that commits between its
  snapshot and its lock. The second is covered as far as the test
  with an uncommitted pause goes: the pass skips the row and finds
  the mark in its next run.

## Noted in the review of the implementation (2026-12-14)

By the author of the implementation, against the criteria of the
project's review. A general review of the diff by readers who know
neither the decision nor the code has not run.

Found and fixed, documents only:

- `docs/metrics.md` did not say under which action a pause of a
  planned cycle is counted.
- The KDoc of `CycleEvent.to` did not name the event with `PLANNED`
  before and after.

Checked and left:

- **Locks.** The statement of a pause changes no key column, so it
  does not wait for the lock a plan takes on the cycle it names as
  predecessor, and a plan behind a cycle does not wait for its pause.
  A pause takes one row lock and no second one: no order of locks
  that two calls could take the other way round.
- **Plans.** `dueCycles` and `lockDueCycle` with the added condition
  keep the partial index on the planned cycles; the plan tests of
  ADR 0028 for the two statements pass unchanged. The statement of a
  pause reads one row by its primary key.
- **Each commit** builds by itself: the two commits after the core
  add tests only.
- **Limits that stay**: the guard knows the thread and the store
  object (ADR 0057); a pause waits as long as a start takes and holds
  a connection meanwhile.

## Noted in the general review (2026-12-15)

The general review of the diff, by a reader who knows neither the
decision nor the code, found nothing in this change.
