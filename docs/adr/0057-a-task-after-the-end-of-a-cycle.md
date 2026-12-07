# A task after the end of a cycle

- Status: proposed
- Date: 2026-12-07

## Context

A cycle (ADR 0016) ends without anybody being told. The maintenance
sweep marks it `FINISHED` when every task of its lane is finished
(ADR 0053):

```kotlin
private suspend fun finishCycles() {
    val cycles = store.cycles ?: return
    val finished = store.transaction { tx -> cycles.finishCycles(tx, clock.instant()) }
    if (finished > 0) log.info("{} cycle(s) finished", finished)
}
```

The statement changes the cycle row and nothing else. `TaskListener`
has `onCycleStarted` and `onCycleMoved`, the second for a pause, a
resume and a cancel; the end of a cycle is reported to no listener.

Some work starts when a run has ended: the reminders for the invoices
that the invoice run could not deliver, a report over the run, the
next stage of an import whose first stage wrote one row per file. The
application this draft was written for runs cycles of different task
types one after the other, and its operators want to see, while a
cycle runs, what will follow it, and to call that off.

An application that wants this today has two ways, both of its own
making:

- A recurring task (ADR 0033) that reads the cycle table for rows that
  are `FINISHED` and starts what follows. It needs a mark of its own
  for "already followed up", and until the cycle has ended no row
  says that something will follow.
- A handler of the cycle's last task. No task of a cycle is the last
  one by anything but timing: with a parallelism above 1 several tasks
  may each see the others finished, or none of them.

A handler can start a cycle (ADR 0047) and enqueue follow-ups
(ADR 0019), both in the transaction of its outcome. What is missing is
a task that is written with the cycle and runs when the cycle has
ended.

Read from the code, 2026-12-07:

- `finishCycles` is two statements in one transaction (ADR 0053): it
  locks the cycles that look finished with `FOR UPDATE SKIP LOCKED`,
  then marks those of them `FINISHED` that have no unfinished task.
- A task that is `ON_HOLD` carries the reason in `status_reason`
  (ADR 0054, ADR 0056). The queue writes one reason by itself, `cycle
  paused`, and the resume of a cycle gives back exactly the tasks of
  its lane that carry it. `Hold` refuses that reason from the rule of
  a type; `hold(id, reason)` of an operator refuses only a blank one.
- `resume`, `complete` and `cancel` act on a task that is `ON_HOLD`,
  whoever held it.
- A worker runs the sweep every `maintenanceInterval`, one minute by
  default, the first time one interval after its start.

### Measured before the decision

Measured on 2026-12-07 against PostgreSQL 17 through Testcontainers,
with throwaway tests and the statements written by hand as below, on
tables with the generated indexes, analysed. 2 000 `FINISHED` cycles
beside the n that are about to end, 20 tasks per cycle; one
connection; the median of runs 6 to 15, lowest and highest in
brackets, in milliseconds. Each number is one sweep with its commit.

**The release of this decision**: the two statements of today, the
second with `RETURNING`, and one `UPDATE` of the task table `WHERE
status = 'ON_HOLD' AND status_reason = ANY (?)`.

| Cycles that end in the sweep | Tasks held for another reason | Today | With the release |
|---|---|---|---|
| 1 | 0 | 1.29 (1.10 to 1.67) | 1.54 (1.37 to 1.99) |
| 100 | 0 | 1.86 (1.69 to 3.47) | 2.72 (2.50 to 2.96) |
| 1 000 | 0 | 10.79 (9.54 to 14.24) | 20.60 (17.26 to 26.61) |
| 1 | 10 000 | 0.89 (0.76 to 1.03) | 3.60 (3.42 to 4.00) |
| 1 | 100 000 | 0.98 (0.90 to 1.17) | 9.19 (8.84 to 13.19) |
| 100 | 100 000 | 1.66 (1.37 to 1.76) | 12.07 (11.92 to 18.44) |

The release reads the tasks that are `ON_HOLD` and filters them by
their reason. With few of them the plan is an index scan on
`_claim_idx`, whose first column is the status (0.07 ms for the
statement alone, one row among 1). With 100 000 held tasks in a table
of 140 000 rows it is a sequential scan of 8.0 ms.

**The alternative that inserts the follow-up at the end**, each cycle
in a transaction of its own (see the rejected alternatives): a read
of the candidates, then per cycle the lock, the update and an enqueue
through `Pendenz.enqueue(connection, ...)`. No held tasks.

| Cycles that end in the sweep | Today | One transaction per cycle |
|---|---|---|
| 1 | 1.12 (1.07 to 1.36) | 2.19 (2.05 to 2.44) |
| 100 | 1.45 (1.37 to 2.25) | 143.21 (122.74 to 155.07) |
| 1 000 | 4.79 (3.72 to 5.34) | 1 772.51 (1 007.80 to 1 819.28) |

The two tables come from two runs; "today" differs between them by
the tasks the first run adds to the table.

Not measured: the start of a cycle with a follow-up, which is the
start of today and one enqueue; the cancel of a cycle, which gains a
statement of the shape of the release; a sweep under concurrent
restarts, which ADR 0053 measured for the two statements this decision
keeps.

## Decision

The start of a cycle may name a task that follows the cycle. The task
is inserted with the cycle and waits, `ON_HOLD` with a reason that
names the cycle. The sweep that marks the cycle `FINISHED` resumes it
in the same transaction.

```kotlin
pendenz.startCycle(
    sendInvoice,
    CycleTasks.query(UNSENT_INVOICES),
    description = "December invoices",
    followUp = FollowUp.of(startReminders) { cycleId -> StartReminders(invoiceRun = cycleId) },
)

register(startReminders) { ctx, run ->
    ctx.startCycle(sendReminder, CycleTasks.query(UNDELIVERED), description = "after run ${run.invoiceRun}")
}
```

While the invoices are sent, the table shows what follows:

```sql
SELECT id, task_type, status_reason FROM billing_task WHERE status = 'ON_HOLD';
--  812 | start-reminders | after cycle:42
```

### Named at the start

- **`Pendenz.startCycle` and `TaskContext.startCycle` gain `followUp:
  FollowUp<ID, *>?`**, null by default, as their last parameter.
  `FollowUp.of(type, payload)` takes a payload, `FollowUp.of(type) {
  cycleId -> payload }` a function of the new cycle's id, which is
  known only at the insert. The function is a `fun interface`, so
  Java passes a lambda.
- The type must be registered; the start refuses another, as
  `enqueue` does.
- A start names one follow-up. What follows may be of any registered
  type, the cycle's own included.
- From a handler, the follow-up is written when the cycle is: with a
  `SUCCEEDED` outcome, in its transaction (ADR 0047). The handler of
  one follow-up can so start the next cycle with a follow-up of its
  own.

### Written with the cycle, and held

- The follow-up is inserted after the cycle row, in the same
  transaction, as an enqueue of its type: `created_by` and the
  correlation id are those of the start, the priority is 0, and it
  has **no lane**: it is not a task of the cycle, does not count in
  its progress and does not keep it from ending.
- Its status is **`ON_HOLD` and its reason `after cycle:<id>`**, the
  word `after` and the lane of the cycle.
- Its **idempotency key is `cycle:<id>`** (ADR 0009). The reason is
  cleared when the task is resumed (ADR 0056); the key stays and
  answers "what followed cycle 42" afterwards. A key that is taken, by
  a task the application enqueued with it, fails the start with an
  `IllegalStateException`.
- **The hold rule of the follow-up's type is asked at the start**,
  with the creator and the payload. When it holds the task, the start
  fails with an `IllegalArgumentException`: the one reason column
  cannot say both that the task waits for a cycle and that it waits
  for a person. A handler that needs a person hands the task over when
  it runs (ADR 0035).
- The listener hears `onEnqueued` and `onHeld` with the reason, after
  the commit of the start (ADR 0032).

### Resumed at the end

- `finishCycles` gets a third statement. The second returns the ids
  of the cycles it marked `FINISHED`; the third resumes every task
  that is `ON_HOLD` with the reason of one of them, as `resume` does:
  to `PENDING`, or to `SCHEDULED` when its run time lies ahead, with
  the reason cleared.
- All three run in the one transaction of today. A cycle is
  `FINISHED` and its follow-up resumed, or neither.
- The release waits for a row another transaction holds, an
  operator's `UPDATE` that is not committed yet. It then reads the
  row as that transaction left it: a follow-up that was cancelled
  meanwhile is not resumed. Under a statement timeout the sweep fails,
  is logged as any part of the sweep is, and the next one finds the
  cycle `ACTIVE` again.
- Any queue on the table can end the cycle: the release needs neither
  the follow-up's type nor its payload.
- **Whoever holds a task with that reason has it resumed.** An
  operator who calls `hold(id, "after cycle:42")`, or the generated
  `_hold` function, makes a second task wait for cycle 42. SQL is a
  supported interface (principle 3), and the statement does not ask
  who wrote the reason.
- The sweep logs how many tasks it resumed, at `INFO`, with the line
  that counts the cycles.

### Seen and called off before the end

Nothing new; the follow-up is a task that is `ON_HOLD`, and the
operator actions of today apply (ADR 0031, ADR 0054):

- **`cancel`** calls it off. The row stays, `CANCELLED`, with its
  reason, and the end of the cycle resumes nothing.
- **`resume`** runs it now, before the cycle has ended.
- **`complete`** marks it done without running it.

### The cancel of the cycle

- `cancelCycle` and the generated cancel function of the cycle table
  cancel the tasks that are `ON_HOLD` with the reason `after
  cycle:<id>` as well, after the tasks of the lane and in the same
  transaction. A cancelled cycle has no end the sweep derives, and
  its follow-up would wait for good.
- The event `onCycleMoved` of the cancel counts them among its tasks.

### What stays as it is

- **Once per cycle.** A cycle that is `FINISHED`, set `ACTIVE` again
  by the restart of one of its tasks and finished a second time
  (ADR 0053) finds no task with the reason and resumes nothing. The
  restart of one invoice does not start the reminders again.
- A **paused** cycle is not ended by the sweep; its follow-up waits,
  and the pause does not touch it.
- The end is derived by the sweep: the follow-up is resumed up to one
  `maintenanceInterval` after the last task of the cycle, and not at
  all on a table whose workers all run with a `maintenanceInterval`
  of zero and where nobody calls `runMaintenance`.
- A cycle with failed tasks is `FINISHED` (ADR 0053) and its
  follow-up runs. The handler that wants to stop there reads
  `cycleProgress` and hands the task over.
- A cycle without tasks ends with the next sweep, and its follow-up
  runs.
- `ON_HOLD` now also holds tasks that no person has to release. A
  list of everything that is on hold shows them, with a reason that
  says what they wait for; the Micrometer module counts the hold of
  a follow-up among the holds, through `onHeld`.
- An occurrence of a schedule that is `ON_HOLD` holds its series
  (ADR 0033). A follow-up of the schedule's own type that inherited
  `schedule:<name>` as its creator counts as such an occurrence while
  it waits, as a follow-up of ADR 0019 does.
- A cycle row deleted with SQL while its follow-up waits leaves the
  follow-up `ON_HOLD`; nothing resumes it but an operator.
- Nothing bounds a chain. A handler that starts a cycle of its own
  type with itself as the follow-up runs until somebody cancels.
- The cycle table is unchanged; there is no new column, table or
  index. The listener gets no event for the end of a cycle or for the
  release (open decision 10).

### Tests

- Through the public API with the in-memory store, `runPending` and
  `runMaintenance`: a start with a follow-up leaves the task
  `ON_HOLD` with the reason `after cycle:<id>`, the key `cycle:<id>`,
  the creator and the correlation id of the start and no lane; the
  payload function gets the cycle's id; the cycle's progress does not
  count it; after the cycle's tasks have succeeded and a sweep ran,
  the cycle is `FINISHED` and the follow-up `PENDING` without a
  reason, and `runPending` runs it; with an unfinished task both
  stay; a cycle without tasks releases with the first sweep; a second
  sweep changes nothing.
- Operator actions, in-memory: a follow-up cancelled before the end
  stays `CANCELLED` after it; one resumed before the end runs while
  the cycle is `ACTIVE`; a second task held with the reason of the
  cycle is resumed with the first; a task held with the reason of
  another cycle is not.
- The cycle, in-memory: `cancelCycle` leaves the follow-up
  `CANCELLED` and reports it in the event's count; a pause leaves it
  `ON_HOLD` with its reason; a cycle reopened by a restart and
  finished again does not run the follow-up a second time.
- Refused starts: a follow-up of an unregistered type; one its type's
  rule holds; a key `cycle:<id>` that is taken, with an id the caller
  gave. Each leaves neither a cycle nor a task.
- From a handler, in-memory: `ctx.startCycle` with a follow-up leaves
  both after `SUCCEEDED` and neither after a failure; a chain of
  three cycles of three types runs to its end.
- End-to-end on PostgreSQL: a cycle from a query ends and its
  follow-up starts a second cycle from a query, which ends; two
  queues that sweep at the same time release the follow-up once; a
  queue that registers neither type ends the cycle and releases the
  follow-up; a sweep that meets a follow-up locked by an open
  transaction waits, and after that transaction cancelled it leaves
  it `CANCELLED`; the generated cancel function of the cycle table
  cancels the follow-up; the generated `_cancel` and `_resume`
  functions act on a waiting follow-up.
- Store contract: both stores return the cycles they finished and
  resume by reason.
- The schema check: a `status_reason` column too narrow for `after
  cycle:` and an id is reported.
- In Java: a start with a follow-up through `PendenzJava`, the
  payload function as a lambda, and from a blocking handler.

## Rejected alternatives

- **Leave it, and document the recurring task that reads the cycle
  table.** Works today. Every application then writes the mark for
  "already followed up", and what follows a running cycle is in no
  row.
- **The follow-up declared in code, per cycle type**,
  `afterCycle(type, followUp) { cycle -> payload }` on the builder,
  inserted by the sweep when the cycle ends. No row waits, so nothing
  is held. But what follows is not in the database before the end,
  and an operator cannot call it off for one cycle; that is what the
  application asks for. The sweep would run application code and an
  insert that can fail, which needs a transaction per cycle, measured
  above at 143 ms for 100 cycles against 1.45 ms; only a queue that
  knows the declaration could end the cycle; and an instance with
  older code would end it without the follow-up.
- **A status of its own for a task that waits for a cycle.** An
  eighth value in a column whose values are stable from 1.0
  (principle 8), with its transitions, its place in every list of
  statuses and in the generated functions, for a wait that `ON_HOLD`
  with a reason expresses. ADR 0016 decided the same for the pause.
- **`SCHEDULED` with a run time far ahead.** The status would say
  that Pendenz acts next, which is true, and the run time would be a
  date nobody means; the promotion would have to be kept from it, and
  an operator who sorts by run time reads a wrong year.
- **The link in a column of the cycle table**, the id of the
  follow-up. A lookup by primary key instead of by reason, and a join
  in SQL. A new mapped column for every application with cycles, one
  follow-up per cycle for good, and a second place that has to agree
  with the task's own state. The reason is what an operator reads
  anyway, and the scan by reason is measured.
- **The follow-up in the cycle's lane.** The lane index would find
  it, the progress view would show it and the cancel of the lane
  would take it along. It would be an unfinished task of the cycle,
  so "finished when every task of the lane is finished" would need an
  exception in the sweep, in both stores and in the view, and a
  `FINISHED` cycle would have a task that is about to run.
- **A listener event `onCycleFinished` as the mechanism.** Listener
  events are delivered after the commit and are lost when the process
  ends between the two (ADR 0032).
- **The next cycle named directly**, `followUp =
  CycleFollowUp(nextType, CycleTasks.query(...))`. Its query is code
  and would have to be stored until the end; a task that starts the
  cycle has a row, a handler that can decide by what the first run
  left, and the operator actions. ADR 0047 decided the same way for
  schedules.

## Consequences

- An application chains cycles of different types with one parameter
  at the start and a handler that calls `ctx.startCycle`. Operators
  see what follows a running cycle with `WHERE status = 'ON_HOLD' AND
  status_reason = 'after cycle:42'`, call it off with the cancel they
  know, and find what followed afterwards with `WHERE idempotency_key
  = 'cycle:42'`.
- Not seen before the end: the cycle that follows. The row that waits
  is the task that will start it; the next cycle and its tasks exist
  when that task has succeeded, and its query reads the data of then.
- **`ON_HOLD` is no longer only "a person acts next".** The table of
  statuses in the README and in `docs/concepts.md`, and ADR 0054, get
  the end of a cycle as a fifth holder. A user interface that shows
  held tasks as work for a person shows waiting follow-ups too,
  unless it filters by the reason.
- A sweep in which a cycle ends runs one statement more: 0.25 ms for
  one cycle and 0.86 ms for 100, the differences of the measured
  medians. The statement reads every
  task that is `ON_HOLD`: with 100 000 tasks held for other reasons
  the sweep took 9.19 ms against 0.98 ms. A sweep in which no cycle
  ends is the sweep of today.
- The follow-up is resumed up to one `maintenanceInterval` after the
  cycle's last task ended.
- A start with a follow-up fails where it did not before: when the
  rule of the follow-up's type holds it, and when the key
  `cycle:<id>` is taken.
- **An operator who today holds a task with a reason that reads
  `after cycle:` and the id of a cycle** has it resumed when that
  cycle ends. `Hold` refuses such a reason from the rule of a type,
  as it refuses `cycle paused`.
- Public API added: the `followUp` parameter of both `startCycle`
  functions and of their Java forms, `FollowUp`, a constant for the
  prefix of the reason beside `CycleStore.PAUSED_REASON`.
- Public API broken: `CycleStore.finishCycles` returns the ids of the
  cycles it finished instead of their number, and `CycleStore` gains
  the release and the cancel of tasks held with given reasons;
  `SqlDialect.cycleStatements` gains their statements. A store or a
  dialect of an application follows.
- The startup check of column widths (ADR 0051) counts, for a table
  with cycles, the reason `after cycle:` and an id for
  `status_reason`, 31 characters for a `bigint` id and 48 for a UUID,
  as a warning, as for `cycle paused`; and the key `cycle:<id>` for
  the idempotency key column, 25 and 42 characters (all derived).
- Documents: the cycles section of `docs/concepts.md`, the status
  tables, `docs/java.md`, the recipes "what follows a cycle", "call
  it off" and "what followed a cycle" and the cancel of a cycle in
  `docs/sql-recipes.md`, notes in ADR 0016, ADR 0047 and ADR 0054,
  the changelog with the break of `CycleStore`.

## Open decisions

Each with the proposal this draft follows.

1. Where the follow-up is defined: at the start, stored as a task
   that waits (proposed); or in code per cycle type and inserted at
   the end, which shows nothing before the end.
2. The status of the task that waits: `ON_HOLD` with a reason
   (proposed); or a status of its own; or `SCHEDULED` with a run time
   far ahead.
3. The link from the cycle to the task: the reason `after
   cycle:<id>` (proposed); or a column of the cycle table with the
   task's id.
4. The idempotency key `cycle:<id>` on the follow-up (proposed); or
   none, and what followed a cycle is found through the correlation
   id or the payload only.
5. The hold rule of the follow-up's type: asked at the start, which
   fails when the rule holds the task (proposed); or asked when the
   cycle ends, which needs the type and the payload at the queue
   that sweeps; or not asked.
6. The cancel of a cycle: cancels the follow-up (proposed); or leaves
   it `ON_HOLD` for an operator.
7. A task somebody else holds with the reason: resumed with the
   cycle's end (proposed); or only the task the start wrote, which
   needs a mark beside the reason.
8. `resume` before the end: runs the follow-up at once (proposed);
   or is refused while the cycle is not `FINISHED`.
9. Follow-ups per start: one (proposed); or a list.
10. Listener events: none for the end of a cycle and none for the
    release (proposed); or `onCycleMoved` with a new action and the
    number of tasks released.
