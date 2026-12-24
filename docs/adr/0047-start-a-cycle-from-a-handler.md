# Start a cycle from a handler

- Status: accepted
- Date: 2026-11-12

## Context

A cycle (ADR 0016) starts when the application calls `startCycle`.
Some runs start from a task: a recurring task (ADR 0033) that fires
every Monday at 13:00 and starts the weekly invoice run, or an import
task that has loaded a file into a table and wants one task per row.

Today such a handler calls `Pendenz.startCycle` itself:

```kotlin
register(startInvoiceRun) { _, run ->
    pendenz.startCycle(sendInvoice, CycleTasks.query(UNSENT_INVOICES), description = run.description)
}
```

That has the failure ADR 0019 describes for follow-ups enqueued in a
transaction of their own, and a wiring problem:

- `startCycle` commits in a transaction of its own. When the worker
  dies after that commit and before the task's outcome is recorded, the
  lock expires, the handler runs again and starts a second cycle over
  the same rows.
- A handler that throws after the start leaves the cycle in place and
  is retried, which starts a second one as well.
- The handler needs a reference to the queue it is registered on. The
  queue exists only after the builder that takes the handler has
  returned, so the application needs a late reference (`lateinit`, a
  provider), and with a dependency injection container the handler and
  the queue depend on each other.

A handler cannot use `TaskContext.enqueue` for this: a follow-up may
only keep its parent's cycle lane (ADR 0018), there is no cycle row for
it to belong to, and the rows of a query would have to pass through the
application's memory.

## Decision

A handler starts a cycle on its context. The worker inserts the cycle
row and the cycle's tasks in the transaction that records the outcome,
as it inserts follow-ups.

```kotlin
register(startInvoiceRun) { ctx, run ->
    ctx.startCycle(sendInvoice, CycleTasks.query(UNSENT_INVOICES), description = run.description)
}
```

- **`TaskContext.startCycle(type, tasks, description, priority, id,
  resource)`** buffers a cycle start. Nothing is written while the
  handler runs. The parameters are those of `Pendenz.startCycle`
  without `createdBy` and `correlationId`, which are inherited. It
  returns nothing: the cycle's id is generated at the insert, after the
  handler has returned. A caller that needs the id beforehand passes
  `id`, as with `Pendenz.startCycle`.
- **Written with a `SUCCEEDED` outcome only**, after the follow-ups, in
  the order of the calls. A handler that throws, a result the validator
  refuses (ADR 0020), a deferred or handed-over run (ADR 0035) and a
  dropped outcome start nothing, as they enqueue no follow-ups. The
  retry runs the handler again and collects again.
- **A query runs when the outcome is recorded**, not when the handler
  calls `startCycle`. It sees what is committed at that moment,
  including what the handler itself committed while it ran.
- **Inherited from the task**: the creator and the correlation id, as
  for follow-ups (ADR 0019). The cycle row and the cycle's tasks carry
  both. A cycle started by an occurrence of a schedule therefore has
  `created_by = 'schedule:<name>'` (ADR 0033), which answers "which
  schedule started this run" in SQL. The prefix stays refused for a
  creator the caller passes; here the queue passes it. The priority is
  the task's unless given, as for follow-ups.
- **The cycle's tasks name the starting task as their parent.** "What
  spawned this task" (ADR 0019) then answers for a cycle's task as for
  a follow-up. The query form writes the parent with the other fixed
  columns of its `INSERT ... SELECT`.
- **The lane is the new cycle's.** A handler that itself runs inside a
  cycle starts a second, independent cycle: its tasks do not count in
  the progress of the first, and the first does not wait for them.
- **Approval applies, permissions are not checked**, as for follow-ups:
  the approval rule of the cycle's type decides with the inherited
  creator whether the tasks start as `AWAITING_APPROVAL`; the handler
  is the application's own code, so `START_CYCLE` is not asked for
  (principle 7).
- **Checked when the handler calls**, so a mistake fails the attempt
  with its own message: cycles are enabled, the type is registered, a
  query that gives a resource per row is not combined with a resource
  for the whole cycle, and the store can run the query form (the
  in-memory store cannot, ADR 0016). The list form works in both
  stores.
- **Listener**: `onCycleStarted` after the commit, one event for the
  cycle with the number of its tasks and none per task, as for
  `Pendenz.startCycle` (ADR 0032).
- **Outside a running handler**, on the context of a `FailedAttempt`
  (ADR 0038) or in a listener, `startCycle` throws, as `enqueue` does.
- **Java**: `TaskContext.startCycle` gets `@JvmOverloads`; a test in
  Java starts a cycle from a blocking handler.

`Pendenz.startCycle` is unchanged. It remains the way to start a cycle
from outside a handler and inside the application's own transaction.

### What the outcome's transaction now contains

The transaction that records the outcome updates the task's row first
and then runs the application's query. Three things follow, each to be
shown by a test on PostgreSQL before this is accepted as built:

- **A long query holds the task's row.** The heartbeat keeps running
  while the outcome is written; its update waits for the row and finds
  the task finished once the transaction commits. The execution timeout
  (ADR 0039) covers the handler, not the query.
- **A lock that expires meanwhile is not taken over.** Another
  worker's expiry (ADR 0027) sees the row as locked by the open
  transaction and, after the commit, as finished.
- **A query that fails aborts the transaction, and the outcome with
  it.** The worker writes again for half the lock timeout, as for any
  failed write of an outcome; a query that is wrong fails every time.
  The task then stays `RUNNING` until its lock expires and takes the
  path of ADR 0027: a failed attempt, a retry by the type's policy, in
  the end `FAILED` with the error of an expired lock. The query's own
  error is in the worker's log. A follow-up that violates a constraint
  of the application takes the same path today.

### Measured before the decision

Measured on 2026-11-13 against PostgreSQL 17 with today's code. A
trigger on the task table stood in for the cycle's query: it delays or
fails the insert of a follow-up, which runs in the outcome's
transaction after the task's row is updated, where the query would run.
Lock timeout 2 s, heartbeat 200 ms, two workers on the table.

- **An insert that takes 6 s**, three times the lock timeout: the task
  ended `SUCCEEDED` with one attempt and one follow-up. The committed
  row showed an expired lock for 4 s; the second worker did not take it
  over. Both workers went on claiming other tasks throughout, the
  longest pause between two of their completions was 265 ms.
- **An insert that fails**: the worker wrote four times within 1 s and
  gave up; the task stayed `RUNNING` for 2 s more and then became
  `FAILED` with `lock expired: worker ... stopped confirming its lock`.
  The insert's error was in the log only. With the default lock timeout
  of 60 s the same path takes 30 s of writes and up to 60 s until the
  lock expires, per attempt.
- **The schedule check**: a task whose handler enqueues 5000 or 20000
  follow-ups with an empty handler, drained by one worker with
  parallelism 16. With a creator that is no schedule a task took 2.9 ms
  and 3.0 ms; with the inherited `schedule:<name>` 3.4 ms and 3.5 ms.
  The check adds about 0.5 ms per finished task, about 17 % for a
  handler that does nothing, and does not grow with the number of
  tasks.

### Tests

- Through the public API with the in-memory store and `runPending`: a
  handler that starts a cycle with the list form leaves the cycle and
  its tasks; a handler that throws after `startCycle` leaves neither; a
  retry that succeeds leaves one cycle; creator, correlation id, parent
  and priority are inherited; the query form is refused at the call.
- End-to-end on PostgreSQL: the query form from a handler; an occurrence
  of a schedule starts a cycle whose row names the schedule; an outcome
  dropped because an operator cancelled the task starts nothing; a
  query that fails ends in `FAILED` after the lock expired and starts
  nothing; a query that runs longer than the lock timeout starts one
  cycle and the task ends `SUCCEEDED`.
- In Java: a blocking handler starts a cycle.

## Rejected alternatives

- **Leave it to the handler**, with `Pendenz.startCycle` and a cycle id
  derived from the task as a guard. The second attempt then fails at
  the primary key instead of starting a second cycle, so the handler
  has to tell that failure from others and treat it as success, and it
  still needs the late reference to the queue.
- **A schedule that starts a cycle**, `scheduleCycle(name, type, tasks,
  schedule)`. A schedule keeps one occurrence ahead as a task row that
  operators see, cancel to skip a run, and approve (ADR 0033). A cycle's
  tasks must not exist before the fire time, because the query is to run
  then. Such a schedule would either keep a trigger row after all, and
  be this decision with a fixed handler, or need a second mechanism
  with state of its own. It would also cover only the scheduled case,
  and every variation, a query chosen by date, a run skipped while the
  last one is active, would need an option where a handler has code.
- **The deferred hook of ADR 0019**: a function the handler registers
  and the worker calls inside the outcome's transaction, with the
  connection. It would cover this case and business writes as well. It
  is a larger decision: it hands the outcome's transaction to
  application code, and the in-memory store has no connection to give.
  This decision does not stand in its way.
- **Return the cycle's id.** An identity column does not know its value
  before the insert; inserting the cycle row early, in a transaction of
  its own, would bring back the cycle without an outcome.
- **Run the query when the handler calls**, and keep the rows for the
  insert. The rows would pass through the application's memory, which
  ADR 0016 avoids for large runs.
- **Run the cycle start in a second transaction right after the
  outcome's.** The task's row would be free during a long query, but a
  crash between the two would lose the cycle, which is the failure this
  decision removes.
- **The cycle's tasks in the lane of the starting task's cycle.** A
  lane is one cycle's (ADR 0016); pausing or cancelling the first cycle
  would then reach tasks of a run with its own row and status.

## Consequences

- New public API: `TaskContext.startCycle`. No new type; `CycleTasks`
  and `CycleResource` exist.
- `CycleStore.insertTasksFromQuery` writes the parent from its fixed
  task, and the cycle statement of the dialect gains the parent column.
  A custom store or dialect that does not write it leaves the parent of
  such tasks empty; named in the changelog.
- No schema change: creator, correlation id and parent are existing
  columns of the task table, creator an existing column of the cycle
  table. The cycle table has no correlation column; the correlation is
  on the cycle's tasks, as today.
- A cycle's tasks that inherit `schedule:<name>` as creator make the
  worker check that schedule after each of their final outcomes, as
  follow-ups of an occurrence do today (ADR 0033): one advisory lock
  and one read per finished task, measured at about 0.5 ms (see above).
  The lock is held until the outcome's transaction commits, so the
  outcomes of such tasks are written one after the other. The check is
  therefore limited to tasks of the schedule's own type: only an
  occurrence that ends can leave its schedule without an open one. That
  also spares the follow-ups of an occurrence the check they get today.
- The guide and the concepts page show a recurring task that starts a
  cycle; the SQL recipes gain "the cycles a schedule started".
- Whether runs overlap stays the handler's decision: it reads the
  cycles of its type and does not call `startCycle` while one is
  active. No option for it here.

## Decisions taken with the acceptance (2026-11-13)

Accepted with every proposal:

1. `TaskContext.startCycle` buffers; the worker writes with a
   `SUCCEEDED` outcome only, in the outcome's transaction, after the
   follow-ups.
2. No return value; a caller that needs the id passes one.
3. Creator and correlation id are inherited and cannot be set.
4. The cycle's tasks name the starting task as their parent.
5. The priority is the starting task's unless given.
6. Permissions are not checked, approval applies.
7. A failing query surfaces as an expired lock. A better error for a
   failed write of an outcome is a decision of its own.
8. No scheduled-cycle API and no overlap option.
9. The schedule check after a final outcome runs only for a task of the
   schedule's own type.

The proposal named `onEnqueued` for the tasks of the list form. That
contradicted ADR 0032, by which a cycle start reports one event and
none per task; the decision above is corrected.

## Noted during implementation

- `CycleStore.runsQueries`, true by default and false for the in-memory
  store, is how the call learns that a store cannot run the query form.
  It is public API beside what the consequences list.
- The call checks the resource combination before the store, and
  encodes the payloads of the list form once, so a payload the type's
  mapping refuses fails the attempt and not the write of the outcome.
- `Pendenz.startCycle` and the worker share one internal `CycleStarter`.
  The list form stamps every task with the time of the start; before,
  each task read the clock on its own.
- A context a listener receives after the run, in `onSucceeded` for
  example, is the handler's own and still collects; a call on it writes
  nothing, as for `enqueue`. The contexts of `onClaimed`, of a
  `FailedAttempt` and of an expired lock throw.
- The schedule check by type is shown by a test in which a follow-up of
  another type ends while no occurrence is open and inserts none.

Changed with ADR 0048 (2026-11-17): a query that fails no longer ends
as an expired lock. The attempt is recorded as failed with the query's
error after the repeats of a refused write, and `ExponentialBackoff`
does not retry it; decision 7 above is replaced by that ADR.

Amended with ADR 0074 (2026-12-23): the call also refuses a query
without a resource expression when the type of the cycle derives its
resource from the payload. The attempt fails with the message, as for a
resource combination that cannot apply.
