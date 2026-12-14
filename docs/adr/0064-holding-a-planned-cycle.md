# Holding a planned cycle

- Status: proposed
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
  without conditions can be started by a pass before any further call
  for it arrives.
- **The documented way uses the start time as a placeholder.**
  `docs/concepts.md` shows it: the first cycle is planned with a start
  time far ahead, `9999-01-01`, the others behind it, and
  `cycles.replan(first)` without conditions releases it. The page
  names what that costs: a query or a screen that sorts by `starts_at`
  reads the placeholder as a time; the recipe "Which planned cycles
  are overdue?" would have to know the placeholder; and since `replan`
  gives the whole plan, a chain that is to start at a time of its own
  cannot hold that time in the row while it waits for the release.

Read from the code, nothing measured: the predicate of the two
statements, the transitions, and that `Cycles.pause` and
`Cycles.resume` read the cycle without a lock and then change its
status with a statement guarded by the status it must have.

## Decision

A planned cycle carries a mark, `held`, in a column of the cycle
table. The pass does not start a held cycle. `cycles.plan` can set the
mark with the row, `cycles.pause` sets it on a planned cycle and
`cycles.resume` removes it; the conditions of the plan stay what they
are.

```kotlin
val first = pendenz.cycles.plan(importOrders) { held = true; startsAt = monday }
val second = pendenz.cycles.plan(sendInvoice) { startsAfter = first }
val third = pendenz.cycles.plan(sendReminder) { startsAfter = second }
pendenz.cycles.resume(first)    // due when Monday has come
```

```sql
SELECT id, task_type, status, held, starts_at, starts_after FROM billing_cycle WHERE status = 'PLANNED';
--  43 | import-orders | PLANNED | t | 2027-01-04 00:00:00+00 |
--  44 | send-invoice  | PLANNED | f |                        | 43
--  45 | send-reminder | PLANNED | f |                        | 44
```

### The mark is a column

- **`held`**, `boolean NOT NULL DEFAULT false`. `CycleColumns.held`,
  mapped like the other columns and required by the mapping.
  `PostgresDdl.createCycleTable` generates it; the schema check
  (ADR 0051) reports a table without it as it reports any other
  missing column.
- `CycleRecord.held` returns it. The progress view gets the column at
  its end.
- The status model does not change: a held cycle is `PLANNED`.
- **The mark is read only while a cycle is `PLANNED`.** The pass
  starts only cycles that are not held, so a cycle that is `ACTIVE`,
  `PAUSED` or `FINISHED` has `held = false` unless somebody wrote the
  column with SQL; such a value has no effect. A held cycle that is
  cancelled keeps the mark.

### When a planned cycle is due

- The predicate of ADR 0057 and ADR 0061 gets one more condition:
  **the cycle is not held.** It is part of the one predicate both
  statements use, so the read of the due cycles and the read under the
  lock of the row agree.
- The partial index on the planned cycles is unchanged; held cycles
  are rows in it.
- **A held cycle is not ended.** A cycle planned behind it waits, as
  behind any planned cycle. Holding the first cycle of a chain so
  holds the chain.

### Planning a held cycle

- **`PlanOptions.held: Boolean`**, false by default, with the property
  and the setter function on the builder (ADR 0063):
  `cycles.plan(type) { held = true }`, from Java
  `PlanOptions.<Long>builder().held(true).build()`.
- The mark is written with the insert of the row. There is no moment
  in which the cycle is planned and not held.
- A row inserted with SQL takes the mark as any column:
  `INSERT INTO billing_cycle (task_type, status, held) VALUES
  ('import-orders', 'PLANNED', true)`. An insert that leaves the
  column out plans a cycle that is not held, as today.
- `cycles.start` has no such option: a cycle that is started has its
  tasks, and `cycles.pause` holds those.

### Pausing and resuming a planned cycle

- **`cycles.pause(id, actor)`** on a planned cycle that is not held
  sets the mark and returns true. On a planned cycle that is held it
  changes nothing and returns false, as it returns false for a cycle
  that is paused already.
- **`cycles.resume(id, actor)`** on a planned cycle that is held
  removes the mark and returns true; on one that is not held it
  returns false. The cycle is then due when its conditions hold, at
  the next pass at the earliest.
- **Each tries the planned cycle first and the started one second.**
  A pause runs the statement that sets the mark, guarded by `status =
  'PLANNED'` and by the mark; when that changes no row, it does what
  it does today, the move from `ACTIVE` to `PAUSED` with the hold of
  the waiting tasks. A resume removes the mark the same way and, when
  no row changed, moves `PAUSED` to `ACTIVE`. A cycle goes from
  planned to started and never back, so the second attempt meets
  every cycle the first one missed.
- **A pause that meets the pass on the same cycle** waits in its
  first statement for the row the start holds. After the commit the
  statement finds the cycle `ACTIVE` and changes nothing, and the
  second pauses it as any active cycle: its waiting tasks are
  `ON_HOLD`. After a rollback the first statement sets the mark. In
  neither case does the cycle go on unnoticed by the caller.
- The wait is as long as the start: the query of the cycle's source,
  which nothing of Pendenz bounds (ADR 0057). The pass itself takes
  rows with `SKIP LOCKED`, so a pass that meets a pause leaves the
  cycle to its next run.
- For an active or paused cycle the two operations do what they do
  today, after one statement that changes no row.
- **Called from the source of the cycle that is being started**, a
  pause or a resume of that cycle would wait for the row its own
  start holds. The guard of ADR 0057 for `replan` and `cancel` covers
  the two as well: the call throws an `IllegalStateException` that
  names the operation. Today such a pause returns false without
  waiting, because its statement finds no active cycle.
- **The listener** hears `onCycleMoved` with `Action.PAUSE_CYCLE` or
  `Action.RESUME_CYCLE`, `PLANNED` as the status before and after, no
  tasks moved, and the actor of the call or of `CallerDefaults`
  (ADR 0036), once the change has committed (ADR 0032).
  `PendenzMetrics` counts them under the actions it counts today.
- The row does not record who holds a cycle or why. The listener gets
  the actor; an application that needs it on the row has its own
  columns (principle 2).

### What the other operations do with a held cycle

- **`cycles.replan`** changes the three conditions and leaves the
  mark. A chain is so put in order, moved and given its start time
  while it is held.
- **`cycles.cancel`** cancels it as it cancels any planned cycle.
- **`cycles.plan` behind it** is accepted, as behind any planned
  cycle.
- **Retention** never removes a planned cycle, held or not, and keeps
  the cycle a planned one names (ADR 0057).
- **A recurrence** (ADR 0059) plans its cycles without the mark. An
  operator who pauses the planned cycle of a recurrence holds the
  series: while the newest cycle of the recurrence is `PLANNED`,
  nothing further is planned. Resumed after its start time has
  passed, the cycle is due at once, and the fire times in between are
  not caught up, as after a downtime. Switching the recurrence off
  with `enabled = false` is the other switch: it plans nothing new
  and lets the cycle that is planned run.

### With SQL

- `UPDATE billing_cycle SET held = true, version = version + 1 WHERE
  id = 43 AND status = 'PLANNED'` holds a planned cycle, and the same
  with `false` releases it. `docs/sql-recipes.md` gets both. The
  listener does not hear them, as it does not hear the `UPDATE` that
  moves a plan.
- The recipes "Which cycles are planned?" and "Which planned cycles
  are overdue?" show the column; the second leaves held cycles out,
  since a held cycle is not late.
- No function is generated. The cycle table has `_cancel` and no
  function for a pause today.

### Stores and dialects

- `NewCycle.held` carries the mark to `CycleStore.insertCycle`.
- **`CycleStore.holdPlannedCycle(tx, id, held)`** writes the mark of
  a cycle that is `PLANNED` and has the other value, and returns
  whether a row changed. `CycleSql` gets its statement, and the insert
  and the read of a cycle get the column.
- **The in-memory store** keeps the mark on its rows and asks it in
  its own predicate for due cycles. It has no row lock; it holds its
  one lock over a whole start (ADR 0057, "The in-memory start taken
  back to one lock"), and a pause waits for it at its first call of
  the store. The order of the two attempts is what makes a pause
  safe there as well: a start between them is met by the second.

### What stays as it is

- Five cycle statuses and their transitions. `PLANNED -> PAUSED` is
  not added.
- What `pause` and `resume` do with an active and a paused cycle, and
  what they return.
- `replan` gives the whole plan of three conditions. The mark is not
  one of them.
- No time at which a hold ends by itself. `starts_at` is that time.
- No reason and no actor of a hold in the row.
- A cycle that is held stays planned without a bound. Nothing reports
  one that has been held for long; the recipe for planned cycles
  lists them.
- `runPending` runs no pass and starts no planned cycle, held or not;
  `runMaintenance` runs the pass and leaves held cycles.
- The rule for the handlers of a predecessor (ADR 0061).

### Tests

In the contract test of the stores, against PostgreSQL and the
in-memory store:

- a planned cycle without conditions that is held is not among the
  due cycles, and `lockDueCycle` returns null for it; released, it is
  due;
- a cycle planned behind a held cycle is not due;
- `holdPlannedCycle` on a planned cycle returns true and the record
  has the mark; a second call with the same value returns false; on
  an active cycle it returns false and changes nothing;
- `insertCycle` with the mark: the record has it.

Through the API, in memory:

- `plan { held = true }`, then a pass: the cycle is `PLANNED` and has
  no tasks; `resume`, then a pass: it is `ACTIVE` with its tasks;
- a chain of three with the first held: a pass starts none; after
  `resume` of the first, passes start them in order as each ends;
- `pause` of a planned cycle: true, then false; `resume`: true, then
  false; `resume` of a planned cycle that was never held: false;
- `replan` of a held cycle with a start time: the cycle keeps the
  mark and has the time; after `resume` it is due when the time has
  come and not before;
- `cancel` of a held cycle: `CANCELLED`;
- the listener hears `PAUSE_CYCLE` and `RESUME_CYCLE` with `PLANNED`
  before and after and the actor; a call that returns false is not
  heard;
- a recurrence whose planned cycle is paused: passes plan no further
  cycle; resumed after its time, it starts in the next pass;
- `pause` and `resume` from the source of the cycle that is being
  started, one case each: `IllegalStateException` that names the
  operation.

On PostgreSQL, end to end:

- a pause while the start of the cycle holds its row, with a source
  that waits: the pause returns after the start, the cycle is
  `PAUSED` and its tasks are `ON_HOLD`;
- the same with a source that throws: the cycle is `PLANNED` and
  held;
- a pass while a transaction holds the row of a planned cycle for a
  pause: the pass returns without it and starts it neither then nor
  after the pause has committed;
- a row inserted with SQL with `held = true` is not started; the
  `UPDATE` of the recipe releases it;
- the schema check reports a cycle table without the column;
- the progress view has the column.

From Java: `PlanOptions.builder().held(true)`, `cycles().resume(id)`.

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
  value, and the start time of a held chain still cannot be stored.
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
  Not taken: the window named in the context stays.
- **Leave it and keep the documented placeholder.** Not taken for the
  three costs the page names.

## Consequences

- An application plans a chain held, orders it, gives it a start
  time and releases it; the placeholder leaves `docs/concepts.md`.
- **The cycle table needs a column.** A table created by an earlier
  version gets `ALTER TABLE billing_cycle ADD COLUMN held boolean NOT
  NULL DEFAULT false`, and its progress view is created again; the
  guide's section on tables of an earlier version says so. A queue on
  a table without the column fails the schema check and, without the
  check, its first statement on the cycle table.
- `cycles.pause` and `cycles.resume` of a planned cycle can wait for
  a start that holds its row. For an active or a paused cycle they
  run one statement more than today, which changes no row.
- A pause of a planned cycle can end as the pause of an active one.
  The event of the listener says which: its status before is
  `PLANNED` or `ACTIVE`.
- A held cycle of a recurrence stops the series until it is released
  or cancelled.
- A held cycle stays without a bound and nothing reports it.
- Public API: `CycleColumns.held`, `CycleRecord.held`,
  `PlanOptions.held` with its builder members, `NewCycle.held`,
  `CycleStore.holdPlannedCycle`, a statement in `CycleSql`. The
  constructors of `CycleColumns`, `CycleRecord`, `NewCycle` and
  `CycleSql` get a parameter, which breaks a store or a dialect of an
  application and a caller that builds one of them by position.
- The path without a held cycle costs one comparison of a boolean in
  the predicate of the pass, and one statement in a pause or a
  resume.
- Documents: `docs/concepts.md`, `docs/guide.md` (the table of
  privileges does not change: `UPDATE` on the cycle table is needed
  today), `docs/sql-recipes.md`, `docs/java.md`, the changelog, and a
  note in ADR 0057, which says a planned cycle cannot be paused.

## Open decisions

Each with the proposal this draft follows.

1. **Where the hold is stored.** A column `held` beside the status
   (proposed); the status `PAUSED` with `started_at` null; a sixth
   status; no storage, the placeholder stays.
2. **What the column holds.** A boolean (proposed); a reason as text,
   as a task has (ADR 0056); a time and an actor.
3. **The operations.** `cycles.pause` and `cycles.resume` accept a
   planned cycle (proposed); `cycles.hold` and `cycles.release` for
   planned cycles only.
4. **A pause that meets the start.** It waits and pauses the started
   cycle, by two attempts in a fixed order (proposed); it returns
   false when the cycle is no longer `PLANNED`.
5. **Planning held.** `PlanOptions.held` (proposed); two calls.
6. **`replan` and the mark.** It leaves the mark (proposed); a
   `replan` releases the cycle, as the placeholder does today.
7. **The planned cycle of a recurrence.** Holding it holds the series
   (proposed); the recurrence does not count a held cycle and plans
   the next one beside it.
8. **The column in the mapping.** Required (proposed); optional, with
   the operations refused on a table without it.
9. **The events.** `PAUSE_CYCLE` and `RESUME_CYCLE` with `PLANNED`
   before and after (proposed); two new actions.
10. **The progress view.** It gets the column at its end (proposed);
    it stays as it is.
