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
next stage of an import whose first stage wrote one row per file. An
application that wants this today has two ways, both of its own
making:

- A recurring task (ADR 0033) that reads the cycle table for rows that
  are `FINISHED` and starts what follows. It needs a mark of its own
  for "already followed up", in a column the application adds to the
  cycle table, and the mark and the start have to commit together.
- A handler of the cycle's last task. No task of a cycle is the last
  one by anything but timing: with a parallelism above 1 several tasks
  may each see the others finished, or none of them.

A handler can start a cycle (ADR 0047) and enqueue follow-ups
(ADR 0019), both in the transaction of its outcome. What is missing is
the same for the end of a cycle: something that is written when the
cycle becomes `FINISHED`, in that transaction.

Read from the code, 2026-12-07:

- `finishCycles` is not bound to task types: the statement takes every
  cycle of the table whose status allows it, whichever queue registers
  the cycle's type.
- A worker runs the sweep every `maintenanceInterval`, one minute by
  default, the first time one interval after its start.
- A cycle without tasks, from a query that returned no row, is
  finished by the next sweep.

## Decision

A queue declares, per cycle type, a task that follows the end of a
cycle of that type. The sweep inserts the task in the transaction that
marks the cycle `FINISHED`, once per cycle.

```kotlin
Pendenz.create(table) {
    dataSource(dataSource)
    enableCycles(cycleTable)
    register(sendInvoice, SendInvoiceHandler(mail))
    register(startReminders) { ctx, run ->
        ctx.startCycle(sendReminder, CycleTasks.query(UNDELIVERED), description = "after run ${run.invoiceRun}")
    }
    afterCycle(sendInvoice, startReminders) { cycle -> StartReminders(invoiceRun = cycle.id) }
}
```

### Declared in code, next to the registration

- **`Builder.afterCycle(type, followUp, payload)`**: `type` is the
  task type of the cycle, `followUp` the type of the task that
  follows, `payload` a function from the finished cycle's
  `CycleRecord` to the payload, or to null for a cycle that is to have
  no follow-up.
- The function is a `fun interface`, `CycleFollowUp<ID, P>`, so that
  Java passes a lambda. It gets the record as the sweep wrote it, with
  the status `FINISHED` and `finishedAt` set. It is to be a function
  of the record: it runs inside the sweep's transaction and has no
  connection.
- The builder refuses a declaration without `enableCycles`, a type
  that is not registered, and a second declaration for the same pair
  of types. One cycle type may have several follow-ups of different
  types.
- Declarations are code. They change with a deploy, as handlers and
  schedules do (ADR 0033).

### Written in the transaction that finishes the cycle

- The sweep reads the cycles that look finished, and then finishes
  **each in a transaction of its own**: it locks the cycle row with
  `FOR UPDATE SKIP LOCKED`, reads its tasks again and marks it
  `FINISHED`, as the two statements of ADR 0053 do for all cycles at
  once today, and inserts the follow-ups of its type. A row another
  transaction holds is left to the next sweep, as today.
- The cycle is `FINISHED` and its follow-ups exist, or neither.
- Several workers that sweep at the same time meet at the row lock;
  one of them finishes the cycle, the others skip it.

### Once per cycle

- The follow-up carries the **idempotency key `cycle:<id>`**
  (ADR 0009), and a repeat never replaces it, whatever the
  `OnDuplicateKey` of its type (ADR 0044), as for the occurrences of a
  schedule.
- A cycle that is `FINISHED`, set `ACTIVE` again by the restart of one
  of its tasks and finished a second time (ADR 0053) therefore gets no
  second follow-up while the first one's row exists. The restart of
  one invoice does not start the reminders for the whole run again.
- Once retention has removed the follow-up's row its key is free
  (ADR 0009), and a later end of the same cycle writes a follow-up
  again.

### The follow-up is an ordinary task

- It is inserted as an enqueue of its type at the time of the sweep:
  `PENDING`, due at once, with the priority 0, without a lane and
  without a parent. It is not a task of the cycle and does not reopen
  it.
- **`created_by` is the cycle's `created_by`.** The hold rule of the
  follow-up's type is asked with it and may hold the task (ADR 0054);
  a cycle a schedule started hands `schedule:<name>` on (ADR 0047).
- The type's resource, retry policy, timeout and retention apply
  unchanged. The handler finds the cycle through its payload.
- The listener hears `onEnqueued`, and `onHeld` for a held one, after
  the commit (ADR 0032).

### Only a queue that registers the type finishes its cycles

- The sweep of a queue finishes the cycles **whose type is registered
  on that queue**, and no others. Today it finishes every cycle of the
  table.
- Without this a second application on the same tables, which does
  not know the first one's declarations, could finish a cycle without
  its follow-up.

### When the follow-up cannot be written

- A payload function that throws, a payload its type's mapping
  refuses and an insert the database refuses roll the transaction of
  that cycle back. The cycle stays `ACTIVE`; the other cycles of the
  sweep are finished.
- The failure is logged at `ERROR`, once per cycle and sweep, with
  the cycle's id and type, and the next sweep tries again. A function
  that fails for one cycle every time is logged once per
  `maintenanceInterval` until the code or the row is corrected.
- A database that does not answer fails the read of the candidates;
  the sweep logs that as it does today and goes on with its other
  parts.

### What stays as it is

- A **cancelled** cycle gets no follow-up. `CANCELLED` is no end the
  sweep derives: somebody called the cancel and can enqueue what
  should follow it.
- A **paused** cycle is not finished by the sweep and gets no
  follow-up until it is resumed, as today.
- The end is derived by the sweep: the follow-up is written up to one
  `maintenanceInterval` after the last task of the cycle, and not at
  all on a table whose workers all run with a `maintenanceInterval`
  of zero and where nobody calls `runMaintenance`.
- A cycle with failed tasks is finished (ADR 0053) and gets its
  follow-up. The handler that wants to stop there reads the cycle's
  progress and hands the task over to a person (ADR 0035).
- The cycle row has no correlation id; the follow-up starts a chain
  of its own (ADR 0019).
- `Pendenz.startCycle`, `TaskContext.startCycle` and the cycle table
  are unchanged. There is no new column and no new table.
- Nothing bounds a chain. A follow-up that starts a cycle of a type
  whose follow-up starts the first type again runs until somebody
  cancels a cycle; that is the application's code, as a handler that
  enqueues itself is.
- The listener gets no event for the end of a cycle (open
  decision 9).

### Tests

- Through the public API with the in-memory store, `runPending` and
  `runMaintenance`: a cycle whose tasks have all succeeded leaves one
  follow-up with the payload of the function and the cycle's creator;
  a cycle with an unfinished task leaves none; a function that
  returns null leaves none and the cycle `FINISHED`; a cycle without
  tasks leaves one; a second sweep leaves no second one; a cycle
  reopened by a restart and finished again leaves no second one; a
  cancelled cycle leaves none; a held follow-up is `ON_HOLD` with the
  reason of its type's rule; the listener hears one `onEnqueued`.
- Failures, in-memory: a function that throws leaves the cycle
  `ACTIVE` and a second cycle of the same sweep `FINISHED` with its
  follow-up; after the function is corrected the next sweep finishes
  the first.
- The builder: a declaration without cycles, with an unregistered
  type on either side, and a pair declared twice each throw
  `IllegalArgumentException`.
- End-to-end on PostgreSQL: a cycle from a query ends and its
  follow-up starts a second cycle from a query, which ends; two
  queues that sweep the same cycle at the same time leave one
  follow-up; a queue that does not register the cycle's type leaves
  the cycle `ACTIVE`; an insert the database refuses, by a constraint
  on the task table, leaves the cycle `ACTIVE` and finishes the other
  cycle of the sweep; a restart that holds the cycle row is not
  passed by the sweep, as in ADR 0053.
- Store contract: both stores finish one cycle per call and leave a
  locked one.
- In Java: a queue built through `PendenzJava` declares a follow-up
  with a lambda, and it is written.

## Rejected alternatives

- **Leave it, and document the recurring task that reads the cycle
  table.** Works today. Every application then writes the mark for
  "already followed up", the transaction around mark and start, and
  the query, and the delay is the interval of that task on top of the
  sweep's.
- **A listener event `onCycleFinished` as the mechanism.** Listener
  events are delivered after the commit and are lost when the process
  ends between the two (ADR 0032). A chain of cycles that breaks
  there has no row that says so.
- **The follow-up given at the start**, `startCycle(..., then =
  FollowUp(type, payload))`, stored as a task row from the start and
  released at the end. It would let each start choose its follow-up,
  show the follow-up in SQL while the cycle runs, let an operator
  cancel it to skip it, and would not depend on which code the
  sweeping instance runs. It needs a status for a task that waits for
  a cycle. `ON_HOLD` means that a person acts next, and its one
  reason column would hold the wait, so the hold rule of the
  follow-up's type could only be asked when the cycle ends, which is
  a second release rule beside the one of ADR 0054. It also needs the
  link from the cycle to the row, a new column on the cycle table or
  a convention for the reason. This is open decision 1.
- **Type and payload of the follow-up in columns of the cycle row.**
  A payload stored outside a task row, in an encoding beside the
  payload columns of ADR 0013; the reason ADR 0033 gives against a
  schedule table.
- **A function the sweep calls with a context**, on which it starts
  the next cycle directly. The sweep would run application code of
  any duration inside its transaction, with the cycle row locked. A
  task has a timeout, retries, a row that shows a failure, and can be
  held.
- **The next cycle declared directly**, `afterCycle(type, nextType,
  CycleTasks.query(...))`. Covers one case; a query chosen by what
  the first run left, or no second run when the first had failures,
  would each need an option where a handler has code. ADR 0047
  decided the same way for schedules.
- **A follow-up for every end of the cycle**, without the key. A
  restart of one task in a finished cycle would start whatever
  follows the whole run a second time.
- **The follow-up in the cycle's lane.** It would be an unfinished
  task of the cycle, which then is not finished.

## Consequences

- An application chains runs with one declaration and a handler that
  calls `ctx.startCycle`. The chain is visible in SQL through the
  key: `WHERE idempotency_key = 'cycle:42'` is what followed cycle 42.
- **Instances that register a cycle type must agree on its
  follow-ups**, as on its handler. During a rolling deployment that
  adds a declaration, an instance with the old code may finish a
  cycle without the follow-up; nothing writes it later. The guide
  says so.
- **A cycle whose type no queue registers stays `ACTIVE`**, where
  today any queue on the table finishes it. Retention of cycle rows
  is per registered type already, so such a row is not removed today
  either; what changes is its status. An application that removed a
  cycle type from its code and still has `ACTIVE` cycles of it sees
  them stay `ACTIVE`.
- The sweep runs one read for the candidates and one transaction per
  cycle it finishes, where today it runs one transaction for all.
  Derived, not measured: ADR 0053 measured the sweep that finishes
  nothing at 0.84 ms and a restart, a transaction of comparable size,
  at 0.60 ms; a sweep that finishes n cycles then costs about n such
  transactions. A sweep without a finished cycle runs one statement,
  as today.
- The follow-up is written up to one `maintenanceInterval` after the
  cycle's last task ended.
- Public API added: `Pendenz.Builder.afterCycle`, `CycleFollowUp`,
  and the same on the builder of `PendenzJava`.
- Public API broken: `CycleStore.finishCycles(tx, now): Int` is
  replaced by a read of the candidates for a set of types and a call
  that finishes one cycle and returns its record. A store of an
  application that implements `CycleStore` follows; `SqlDialect`
  gets the statements.
- The startup check of column widths (ADR 0051) counts the key
  `cycle:<id>` for the idempotency key column of a table whose queue
  declares a follow-up: 25 characters at most for a `bigint` id, 42
  for a UUID (derived).
- A task of the follow-up's type that an application enqueued with
  the key `cycle:<id>` itself stands in for the follow-up: the sweep
  stores nothing (open decision 8).
- Documents: the cycles section of `docs/concepts.md`, the guide's
  part on deployments, `docs/java.md`, a recipe "what followed a
  cycle" in `docs/sql-recipes.md`, the changelog with the break of
  `CycleStore` and the cycles that stay `ACTIVE`.

## Open decisions

Each with the proposal this draft follows.

1. Where the follow-up is defined: per cycle type in code, on the
   builder (proposed); or per start, as a parameter of `startCycle`,
   stored as a held task row until the cycle ends, which needs a
   release rule and a link from the cycle to the row.
2. How often: once per cycle, by the idempotency key (proposed); or
   at every end, a reopened cycle included.
3. A cancelled cycle: no follow-up (proposed); or one, with the
   function reading `CANCELLED` from the record.
4. A follow-up that cannot be written: the cycle stays `ACTIVE` and
   the next sweep tries again (proposed); or the cycle is finished
   and the failure only logged.
5. Transactions of the sweep: one per cycle (proposed); or one for
   all cycles, where one refused insert keeps every cycle of the
   sweep `ACTIVE`.
6. Which cycles a queue finishes: those of its registered types
   (proposed); or all of the table as today, with follow-ups only
   for the types it knows.
7. The creator of the follow-up: the cycle's `created_by`
   (proposed); or `cycle:<id>`, which would name the cycle in a
   second column and take the creator from the hold rule.
8. The key `cycle:<id>`: not reserved, an enqueue with it is the
   application's (proposed); or `enqueue` refuses an idempotency key
   that starts with `cycle:`, as it refuses `schedule:`, which
   breaks an application that uses such keys today.
9. A listener event for the end of a cycle: not in this decision
   (proposed); or `onCycleMoved` with a new action, which the
   Micrometer module would count.
10. The name: `afterCycle` (proposed); or `onCycleFinished`, which
    reads like the listener's callbacks, or `followUp`.
