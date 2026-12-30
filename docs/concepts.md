# Concepts

How Pendenz works underneath, one topic per section. The decisions
behind each are in [`adr/`](adr); how to use them is in [`guide.md`](guide.md).

## Tasks and their status

A task is a row. The queue's own columns, status, run time, attempts, lock,
version, are the same for every row; the payload columns belong to the
task type. Its `status` column holds one of seven states; the library
enforces the legal transitions, and so do the generated SQL functions
([Operating with SQL](#operating-with-sql)).

| Status | Who acts next | Meaning |
|---|---|---|
| `PENDING` | Pendenz | Due, waiting to be claimed, also while its resource is blocked, limited or at its rate |
| `SCHEDULED` | Pendenz | Run time in the future: planned for later, waiting for its next attempt after a failure, or deferred by its handler |
| `RUNNING` | Pendenz | Claimed, heartbeat running |
| `ON_HOLD` | an operator | Held with a reason, by the rule of its type, an operator, its handler or the pause of its cycle; runs when it is resumed |
| `SUCCEEDED` | nobody | Finished: done |
| `FAILED` | nobody | Finished: attempts exhausted, or the result refused by validation |
| `CANCELLED` | nobody | Finished: stopped before it ran, or while it ran |

A finished task has ended: retention may remove it, a cycle is finished
with it, and as long as the row exists an operator can restart it
([ADR 0053](adr/0053-a-finished-task-can-run-again.md)).

A task that is `ON_HOLD` has not finished and does not run. Its
`status_reason` column holds the reason: the one the rule of its type
returned, an operator's, the one its handler handed it over with, or
`cycle paused`. It leaves the status by being resumed, to `PENDING` or
to `SCHEDULED` when its run time lies ahead, by being completed or by
being cancelled; a restart does not take it
([ADR 0054](adr/0054-one-status-for-a-task-that-is-held.md)).

Two columns hold text about a task, and neither is written for the
other. `last_error` holds what the last failed attempt left. The next
failed attempt replaces it, a success or a refused result clears it,
and a hand-over, a deferral or a report of an unavailable resource
keeps it: on a task that is `ON_HOLD`, `SCHEDULED` or `PENDING` it can
be the error of an attempt before the latest run. `status_reason` holds
the reason given for the status: why the task is held, why it was cancelled when
a reason was given, why its handler deferred it, and why a validator
refused its result. A `PENDING` task has one when its handler reported
the resource it now waits for as unavailable; the claim clears it
([ADR 0078](adr/0078-a-task-behind-the-block-it-reported.md)). It is
null in every other case
([ADR 0056](adr/0056-the-reason-for-the-status-of-a-task.md)).

## Workers and claiming

Workers poll the table, promote due tasks, claim with `FOR UPDATE SKIP
LOCKED` and run the registered handler. Polling is the default and the
safety net; with the optional trigger from
`PostgresDdlGenerator.createNotifyTrigger` and
`PostgresNotifyWorkerWakeUpStrategy` from `pendenz-postgres-notify` as the
worker's `wakeUpStrategy`, a task runs the moment its transaction
commits, however long the poll interval is. Several workers on several
JVMs can share one table; how the tasks spread over them is not
balanced, least of all while a resource is
[limited](#how-instances-share-a-limited-resource). Every write bumps a `version` column; a worker only records
an outcome if the version it claimed is still current, so an operator's SQL
always wins over a running worker.

A running task's lock lasts until `locked_until`: the claim sets it to now
plus the worker's `lockTimeout`, every heartbeat moves it on, so workers with
different timeouts can share a table. How long one run of a handler may take
is a different setting: the worker's `executionTimeout`, the task type's own,
or, with `enableExecutionTimeouts()`, a row per type in a table that the poll
reads when it claims and that operators change with SQL
([ADR 0060](adr/0060-the-execution-timeout-of-a-task-type-at-runtime.md)); the
in-memory store keeps these rows in memory. Whatever a handler throws, an `Error`
included, is a failed attempt for the retry policy, unless it is one of the
decisions a handler reports ([below](#decisions-a-handler-reports)). When a worker dies with a
task, its lock expires, and the next worker that handles the type records the
lost attempt as failed, with a `LockExpiredException` as the cause. A task
that kills every worker therefore ends `FAILED` after the policy's attempts
instead of running forever. When the table does not take that failed
attempt, the worker sets the row aside and reports it, see
[the guide](guide.md#when-an-expired-lock-cannot-be-recorded).

With `enablePauses()` a poll reads a further table before it claims: a row
per paused task type, or one named `*` for the whole queue. It claims no
task of a paused type, and the pass for cycles starts no planned cycle of
it. Expired locks, retention, recurrences and the end of cycles go on, and
so does enqueuing ([ADR 0087](adr/0087-the-pause-of-a-queue.md),
[the guide](guide.md#stop-work-for-a-while)). The in-memory store keeps
pauses in memory.

## Handlers that run twice for the same row

A task runs at least once. Its handler can run again for the same row
of the application, in some cases while the first run still goes on:

- **A retry.** An attempt that failed after a part of its work runs
  again when the retry policy says so. A handler that returned and
  whose outcome could not be written is a failed attempt as well.
- **An expired lock.** A worker that died, or that could not renew the
  lock for `lockTimeout`, loses the task: the next worker records the
  attempt as failed and the policy decides about another. The first
  handler is cancelled when a heartbeat of its worker reaches the
  database again; until then, and for as long as it ignores the
  cancellation, both runs go on. A worker whose
  [clock is ahead](guide.md#the-clocks-of-several-instances) takes a
  task over in the same way.
- **A restart.** `restart`, from the API or with the generated
  function, runs the handler of a finished task again, also of one
  that `SUCCEEDED`.
- **Two tasks for one row.** The same work enqueued twice without an
  [idempotency key](guide.md#idempotency), or two cycles whose sources
  select the same rows, as under
  [recurring cycles](#recurring-cycles). Two tasks run side by side
  when a worker has a parallelism above one or several workers share
  the table. A lane does not prevent that: it groups tasks for fair
  turns, and two tasks of one lane run at the same time.

A handler whose effect must not happen twice therefore decides by the
row of the application and not by the task. It marks the row only
where it is not marked yet, and acts only when that changed a row:

```kotlin
class SendInvoiceHandler(
    private val dataSource: DataSource,
    private val sendMail: (Long) -> Unit,
) : TaskHandler<Long, SendInvoice> {
    override suspend fun handle(context: TaskContext<Long>, payload: SendInvoice) =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                try {
                    val marked =
                        connection
                            .prepareStatement("UPDATE invoice SET sent_at = now() WHERE id = ? AND sent_at IS NULL")
                            .use { update ->
                                update.setLong(1, payload.invoiceId)
                                update.executeUpdate()
                            }
                    if (marked == 1) sendMail(payload.invoiceId)
                    connection.commit()
                } catch (exception: Exception) {
                    connection.rollback()
                    throw exception
                }
            }
        }
}
```

- The update, the mail and the commit are one transaction. A second
  run that arrives while the first holds the row waits at its
  `UPDATE`. After the commit of the first it finds `sent_at` set,
  changes no row and sends nothing; its task ends `SUCCEEDED`. After a
  rollback of the first it finds the row unmarked and sends.
- A mail that fails rolls the mark back, and the retry sends it. A
  task that fails in every attempt leaves the invoice unmarked.
- One window is left: the mail went out and the commit failed, or the
  JVM died between the two. The mark is missing then, and the next run
  sends the mail again. In this order the mail goes out at least once.
  A handler that commits the mark first and sends afterwards sends at
  most once: a run that dies in between leaves an invoice that is
  marked and was not sent. An effect that is a write in the same
  database goes into the transaction of the mark and happens exactly
  once.
- The transaction holds a connection and the lock on the row for as
  long as the mail takes.

`RepeatedRunEndToEndTest` in the core runs this handler against
PostgreSQL: with two tasks for one invoice at the same time, with a
restart after the task succeeded and with a mail that fails.

## Cycles

A cycle runs a task type over a whole dataset. Its tasks come from a
query the application writes, inserted with `INSERT ... SELECT` so the
rows never leave the database, and share the lane `cycle:` plus the
cycle's id:

```kotlin
val cycle = pendenz.cycles.start(
    sendInvoiceType,
    CycleTaskDefinition.query("SELECT i.id, c.name FROM invoice i JOIN customer c ON c.id = i.customer_id WHERE i.sent_at IS NULL"),
) {
    description = "October invoices"
}
pendenz.readTasks(TaskQuery.builder().cycle(cycle).build())    // the tasks of the cycle, by its lane
pendenz.cycles.pause(cycle)    // waiting tasks step aside, running ones finish
pendenz.cycles.resume(cycle)
pendenz.cycles.cancel(cycle)
```

For tasks known in code, `CycleTaskDefinition.of(listOf(...))` takes the
payloads instead of a query and inserts them one by one in the same
transaction. The list is held in memory and the transaction lasts as
long as the inserts: measured against a local PostgreSQL 17, 2 000
tasks took 0.6 seconds, 20 000 about 4.5 and 100 000 about 21, where
the query inserts without the rows leaving the database. A cycle's tasks can share one resource,
`resource = CycleResource.fixed("mail-server")`, or take it per row from
the query, `CycleTaskDefinition.query(sql, resource = "'customer:' || q.customer_id")`.

Without either, the tasks run against the resource of their type. For a
query that is possible only when the type names a fixed one: a type with
`TaskResourceAssignment.fromPayload` derives the resource in Kotlin or
Java, and the rows of a query never get there. A query for such a type
gives the resource as an expression; without one the start throws an
`IllegalArgumentException`, in `cycles.start` and in a handler's
`startCycle` at the call. A planned cycle whose source leaves the
expression out stays `PLANNED`, and the pass logs the refusal, until the
source is changed. `resource = CycleResource.none()` starts a cycle whose
tasks have no resource, whatever the type says; no limit, rate or block
applies to them ([ADR 0074](adr/0074-the-resource-of-a-cycle-from-a-query.md)).

The query yields the payload columns of the type in their declared
order. For a JSON type that is one column, the document:

```kotlin
pendenz.cycles.start(
    notifyType,
    CycleTaskDefinition.query(
        "SELECT jsonb_build_object('customerId', c.id) AS payload FROM customer c WHERE c.active",
        resource = "'customer:' || (q.payload->>'customerId')",
    ),
)
```

The keys of the document are the field names the codec of the type
reads. The database does not check them: a document with another key
is inserted, and the handler's first attempt fails when it decodes it.

A handler reads the cycle of its task from `context.cycleId`, which is
null for a task outside a cycle: a handler that stores what it found
per run, in a table of the application that refers to the cycle, takes
the id from there.

The cycle lives in a table of its own, generated by
`PostgresDdlGenerator.createCycleTable`, and a generated view shows its progress
per task status; from code, `cycles.readProgress(id)` returns the same
counts. Enable cycles with `enableCycles()` on the builder.

`cycles.find(id)` reads one cycle, `cycles.read(query)` lists them,
newest first and one page at a time
([ADR 0075](adr/0075-the-list-of-cycles.md)):

```kotlin
val open = pendenz.cycles.read(CycleQuery(statuses = setOf(CycleStatus.ACTIVE, CycleStatus.PAUSED)))

val started = setOf(CycleStatus.ACTIVE, CycleStatus.PAUSED, CycleStatus.FINISHED)
val latestRecurringRun =
    pendenz.cycles
        .read(CycleQuery(setOf("send-invoice"), started, createdBy = "recurrence:send-invoice", limit = 1))
        .firstOrNull()
```

`CycleQuery` filters by `taskTypes`, `statuses` and `createdBy`, all
optional; `limit` is 50 by default and at most 1000, and
`query.continueAfter(lastCycle)` asks for the next page. The order is by
creation, and a planned cycle counts by the time it was planned: the
newest cycle of a type that recurs is as a rule the one planned ahead,
which is why the second query leaves `PLANNED` out. It leaves out
cancelled runs too, and asks for the type and the creator of the
recurrence, which plans one cycle at a time. The type is needed because
a cycle that a handler starts with `ctx.startCycle` has the creator of
its task; one of the same type is not told apart. Without the creator the answer can be another
one: a cycle planned on Monday for Friday stands behind one started by
hand on Wednesday, also after it has started. `startedAt` of the records
tells which started last.

The list has the rows
of the cycles without task counts; `readProgress` gives those of one
cycle, and the view those of all with [SQL](sql-recipes.md#how-far-is-a-cycle).

The list reads the whole cycle table, unless it asks for `PLANNED`
alone: 9 ms with 100 000 cycles, measured on a local PostgreSQL 17. For
a table with many more rows, an index on `(created_at DESC, id DESC)`
serves the list without a filter; it is not generated.

A follow-up that a handler enqueues with `ctx.enqueue` stays in the lane
of its task and so belongs to the cycle: the number of tasks grows while
the cycle runs, and the cycle ends after its follow-ups. A block that
sets `lane = null` leaves the follow-up out of the cycle.

### Which way to start a cycle

A cycle is one run. What starts it depends on when it is to run:

| The run is wanted | Way |
|---|---|
| now, or together with a change of the application | `cycles.start` |
| once, at a later time or behind one other cycle | [`cycles.plan`](#planned-cycles) |
| after every cycle of another type | [`cycleAfter`](#successor-cycles) on the builder |
| again and again, without overlap, on a rule an operator changes at runtime | a [recurrence](#recurring-cycles) |
| when a handler decides so, also at the fire times of a [schedule](#recurring-tasks) | [`ctx.startCycle`](#a-cycle-started-by-a-task) |

For a nightly run over a dataset both of the last two serve. A
recurrence is a row in the database, needs no task type beside that of
the cycle and never starts a run beside the one before. A schedule is
code, and its handler computes something first, reads the cycles that
are still open, or starts none.

### The end of a cycle

The pass for cycles of a worker marks a cycle `FINISHED` once every
task of it is finished, and reports it to the listener after the
commit:

```kotlin
class RunReport : TaskListener<Long> {
    override fun onCycleFinished(cycle: FinishedCycle<Long>) {
        log.info("{} #{} finished at {}, {} failed", cycle.taskType, cycle.id, cycle.finishedAt, cycle.failedTaskCount)
    }
}
```

- `failedTaskCount` is the number of the cycle's tasks that were `FAILED` when
  it was marked. A cycle with failed tasks is `FINISHED` like one
  without; the count is what tells them apart. A failed task that an
  operator completed before the pass is not counted, and neither is
  one that retention has removed.
- A cancelled cycle is not reported here; the listener hears a cancel
  as `onCycleMoved`.
- A restart of a task reopens a `FINISHED` cycle, and the cycle is
  reported again when it has finished again, with the later time.
- The listener of a pass hears the end of a cycle before that pass
  starts a cycle planned behind it. Between workers there is no such
  order, and a listener hears the ends its own process marked.
- The event is delivered at most once: a process that ends between
  the commit and the call does not deliver it, and the row says
  `FINISHED` with its `finished_at`. Work that has to follow a cycle
  is a [cycle planned behind it](#planned-cycles) or a
  [successor cycle](#successor-cycles), which the database holds.
- `runPending` runs no pass and reports no end; `runMaintenance` does.
- A stop does not interrupt the finish: a worker that is stopped
  while the transaction commits delivers its events first, so the
  stop waits for the listeners of that pass
  ([ADR 0068](adr/0068-the-end-of-a-cycle.md)).

### Planned cycles

A cycle can be stored before it has tasks, as a row with the status
`PLANNED`, a start time, a predecessor, or both
([ADR 0057](adr/0057-planned-cycles.md)):

```kotlin
val pendenz = Pendenz.create(table) {
    dataSource(dataSource)
    enableCycles()
    register(sendInvoiceType, SendInvoiceHandler(dataSource, mail::sendInvoice))
    register(sendReminderType, SendReminderHandler(invoices))
    cycleSource(sendInvoiceType) {
        CycleTaskDefinition.query("SELECT i.id, c.name FROM invoice i JOIN customer c ON c.id = i.customer_id WHERE i.sent_at IS NULL")
    }
    cycleSource(sendReminderType) { cycle -> CycleTaskDefinition.query("SELECT i.id FROM invoice i WHERE i.paid_at IS NULL") }
}

val january = pendenz.cycles.plan(sendInvoiceType) {
    startsAt = firstOfJanuary
    description = "January invoices"
}
val reminders = pendenz.cycles.plan(sendReminderType) { predecessorId = january }
pendenz.cycles.replan(january, startsAt = secondOfJanuary)    // the whole plan: what is left out is removed
pendenz.cycles.cancel(reminders)                              // calls a planned cycle off
```

A planned cycle is due when its `starts_at` is not after the time of
the queue's clock and its `predecessor_id` names a cycle that has ended
the way `awaited_predecessor_end` asks for: `AwaitedPredecessorEnd.FINISHED`, the
default, waits for a predecessor that is `FINISHED`, with or without
failed tasks; `AwaitedPredecessorEnd.ANY` also takes one that was cancelled.
Without a start time and a predecessor a cycle is due at once. Behind
a cancelled predecessor, a cycle that asks for `FINISHED` stays
`PLANNED` until an operator cancels it or points it at another cycle.

A predecessor has ended only when its handlers have returned, too
([ADR 0061](adr/0061-the-handlers-of-a-predecessor-that-has-ended.md)).
`cycles.cancel` sets the status of the cycle and of its running tasks at
once; their handlers go on until the next heartbeat cancels them, or
until they return when they do not react to the cancellation, and each
such task keeps its lock until then. A planned cycle is not due while
a task of its predecessor is `CANCELLED` and has a lock, behind a
`CANCELLED` predecessor and behind a `FINISHED` one in which a single
running task was cancelled. So:

- a handler that never returns keeps every cycle behind its cycle
  `PLANNED`, the next cycle of a recurrence included. Stopping the
  worker named in `locked_by` lets the lock expire, or `cycles.replan`
  takes the predecessor out of the plan;
- the lock a worker left when it died counts until it has expired and
  the maintenance sweep has cleared it: `lockTimeout` plus one
  `maintenanceInterval`. A queue with cycles therefore needs the
  sweep: on a queue where every worker has `maintenanceInterval`
  zero and nothing calls `runMaintenance`, such a lock stays and the
  cycle behind it stays `PLANNED`;
- [the recipe for overdue cycles](sql-recipes.md#which-planned-cycles-are-overdue)
  shows a cycle that waits this way;
- only the cycle named as predecessor counts, not the ones before it.
  A planned cycle that is called off has no tasks, so a cycle behind
  it with `AwaitedPredecessorEnd.ANY` is due at once, whatever still runs
  further back.

The tasks come from the **cycle source** of the task type, a function
from the record of the planned cycle to its tasks, registered on the
builder and asked when the cycle starts. The lambda above answers with
the tasks alone. A `CycleSource` answers with a `CyclePlan`, which adds a
priority and a resource to them:

<!-- example: builder -->
```kotlin
cycleSource(
    sendInvoiceType,
    CycleSource { cycle -> CyclePlan(CycleTaskDefinition.query(UNSENT_INVOICES), priority = 5, resource = CycleResource.none()) },
)
```

The query is code of the application, not
a value in the row. A row inserted with SQL as `PLANNED` is a planned
cycle like one of `cycles.plan`.

A plan carries no parameters. Two planned cycles of one type that are
to select different rows are told apart by their id: a table of the
application holds what each run is for, and the source reads it in its
query.

```kotlin
// invoice_run (cycle_id bigint primary key, period date): one row per planned run
val january = pendenz.cycles.plan(sendInvoiceType) {
    startsAt = firstOfFebruary
    description = "January invoices"
}
jdbc.update("INSERT INTO invoice_run (cycle_id, period) VALUES (?, ?)", january, LocalDate.of(2027, 1, 1))
```

<!-- example: builder -->
```kotlin
cycleSource(sendInvoiceType) { cycle ->
    CycleTaskDefinition.query(
        "SELECT i.id, c.name FROM invoice i JOIN customer c ON c.id = i.customer_id " +
            "WHERE i.period = (SELECT r.period FROM invoice_run r WHERE r.cycle_id = ${cycle.id})",
    )
}
```

The id is a number the queue assigned, so it can stand in the text of
the query; a value that comes from a user cannot.

The source reads the table when the cycle starts, so the row has to be
there by then. A cycle planned without a start time and without a
predecessor is due at the next pass, which may come between the plan
and the insert: such a plan and its row are written in one transaction,
or the cycle is planned with `paused = true` and resumed once the row
is stored.

A planned cycle can be **paused**
([ADR 0064](adr/0064-pausing-a-planned-cycle.md)). It stays `PLANNED`,
keeps its conditions and carries a mark, the column `paused`; the pass
does not start it until `cycles.resume`. A chain that is to be built
before any of it runs is planned with its first cycle paused, since a
cycle behind a planned cycle waits for it:

```kotlin
val first = pendenz.cycles.plan(importOrdersType) { paused = true; startsAt = monday }
val second = pendenz.cycles.plan(sendInvoiceType) { predecessorId = first }
val third = pendenz.cycles.plan(sendReminderType) { predecessorId = second }
pendenz.cycles.resume(first)    // due when Monday has come
```

- `paused = true` is written with the row, so no pass sees the cycle
  without the mark. `cycles.pause(id)` sets it on a cycle that is
  planned already and `cycles.resume(id)` removes it; each returns
  false when nothing changed.
- `cycles.replan` leaves the mark: a paused chain is put in order and
  given its start time, and a `replan` without conditions does not
  start a paused cycle. `cycles.cancel` calls it off like any planned
  cycle.
- `cycles.pause` asks nothing about the status. A cycle that has
  started becomes `PAUSED` and its waiting tasks `ON_HOLD`; a pause
  that meets the start of a planned cycle waits for it, as long as the
  cycle's source takes, and then pauses the started cycle. The
  listener's event says which it was: its status before is `PLANNED`
  or `ACTIVE`.
- The mark is read only while the cycle is `PLANNED`, and `NULL` in a
  table whose column allows it reads as not paused.
- A cycle source must not pause the cycle it is asked about; the call
  throws, like `replan` and `cancel` from there.
- The planned cycle of a [recurrence](#recurring-cycles) can be paused
  as well. Nothing further is planned for the series while it waits,
  and the fire times in between are not caught up; `enabled = false`
  on the recurrence is the other switch, which lets the planned cycle
  run and plans none after it.
- A paused cycle waits without a bound, and nothing reports it. The
  [list of planned cycles](sql-recipes.md#which-cycles-are-planned)
  shows the mark.

Workers start planned cycles in their **pass for cycles**, which runs
every `WorkerOptions.cycleInterval`, by default the maintenance
interval. The pass first finishes the cycles whose tasks are all
finished, then calls off the [successors](#successor-cycles) of
cancelled cycles on a queue with such a rule, then plans for the
[recurrences](#recurring-cycles), and then starts the due ones, so a
cycle that waits for another starts in the pass that ended it. A cycle so waits for the pass twice, for its
start and for its end, each time up to one interval, and a chain of
three short cycles takes up to four intervals beside its work; a
shorter `cycleInterval` shortens the wait. Each start is a transaction
of its own: it locks the row, asks the source, inserts the tasks into
the lane of the cycle with the row's `created_by` and the hold rule of
the type, and sets the cycle `ACTIVE` with `started_at`. Of two queues
that run the pass at once, one starts the cycle.

A source must not replan or cancel the cycle it is asked about, nor
plan another cycle behind it: the start holds that cycle's row, and
such a call throws `IllegalStateException`. A source that throws, or a
query the database refuses, leaves its cycle `PLANNED`; the other due cycles start, the pass logs one line at
`ERROR` with the number of failed starts and the first of them, and the
next pass tries again. Nothing of Pendenz bounds the query of a source,
nor does the `transactionTimeout` of the worker; a `statement_timeout` of the application does. A worker that is stopped
during a start leaves the cycle `PLANNED`. Retention never removes a
planned cycle and keeps a finished cycle that a planned cycle names. The
in-memory store cannot run a query: there a source returns
`CycleTaskDefinition.of(...)`.

### Successor cycles

A rule on the builder says that a cycle of one type follows every cycle
of another ([ADR 0067](adr/0067-successor-cycles.md)):

```kotlin
val pendenz = Pendenz.create(table) {
    dataSource(dataSource)
    enableCycles()
    register(scanRepositoriesType, ScanHandler(repositories))
    register(computeTrendsType, TrendHandler(repositories))
    cycleSource(computeTrendsType) { CycleTaskDefinition.query("SELECT r.id FROM repository r WHERE r.scanned_at IS NOT NULL") }
    cycleAfter(scanRepositoriesType, computeTrendsType)                       // called off behind a cancelled scan
    // cycleAfter(scanRepositoriesType, computeTrendsType, AwaitedPredecessorEnd.ANY)   starts behind a cancelled scan as well
}
```

- The transaction that starts a cycle of the first type inserts the
  cycle of the second as `PLANNED` behind it: for `cycles.start`, also
  inside the caller's transaction, for a handler's `startCycle` and for
  the start of a planned cycle by the pass, which covers the cycles of
  a recurrence. A start that is rolled back leaves no successor, and a
  database that refuses the successor fails the start.
- The successor is a planned cycle like any other: its tasks come from
  the cycle source of its type when the pass starts it, and it can be
  paused, replanned and cancelled. Its `created_by` is `successor:` and
  the name of the predecessor type, and its tasks carry the same
  creator. Callers cannot use a creator with that prefix: `enqueue`,
  `cycles.start` and `cycles.plan` refuse it.
- The listener hears the plan as `onCycleMoved` with the action
  `PLAN_CYCLE` and the creator as actor, after `onCycleStarted` of the
  predecessor.
- Behind a predecessor that was **cancelled**, by `cycles.cancel`, the
  generated function or an `UPDATE`, the next pass for cycles calls the
  successor off: it becomes `CANCELLED`, and the listener hears
  `CANCEL_CYCLE` with the creator as actor. A rule with
  `AwaitedPredecessorEnd.ANY` starts the successor there instead. A successor
  that is paused, or that was replanned to `ANY`, is not called off. A
  cycle that a caller planned behind the same cycle is not either: it
  waits, as described under [planned cycles](#planned-cycles).
- The call-off looks at the creator and not at the rules of the queue:
  the pass of any queue with at least one rule calls off the successors
  of every rule on its cycle table. A queue without a rule runs no
  call-off.
- A type may have several successors and follow several types. The
  builder refuses a circle of rules, a type that is not registered, a
  successor type without a cycle source and the same pair twice.
- The rule is read from the queue that starts the cycle. While a
  deployment adds a rule, an instance with the older code starts cycles
  that nothing follows.
- In the in-memory store `cycles.start` and a handler's `startCycle`
  run without a rollback, as they do without a rule; the successor is
  inserted last, so a start that fails before leaves none.

Successors can pile up. Every start of a predecessor plans one more, also
while the earlier ones cannot start, because their source fails or no
worker runs the pass for cycles. Once the cause is gone, the next pass
starts every one that is due. When their sources select the same rows,
each row gets a task per cycle. The same holds for cycles that an
application plans with `cycles.plan` at regular times; a recurrence keeps
one cycle ahead and has no such backlog.

- Planned cycles that are due and do not start show in a
  [recipe](sql-recipes.md#which-planned-cycles-are-overdue). Those that
  are not wanted any more are [cancelled](sql-recipes.md#cancel-a-cycle)
  before the cause is removed.
- A source can leave out the rows that have an open task:

  ```sql
  SELECT i.id, i.customer FROM invoice i
  WHERE i.sent_at IS NULL
    AND NOT EXISTS (
        SELECT 1 FROM billing_task t
        WHERE t.task_type = 'send-invoice' AND t.invoice_id = i.id
          AND t.status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED'))
  ```

  A pass starts its cycles one after the other, and each sees the tasks
  of those before it. Two workers that start a cycle each at the same
  moment do not see each other's tasks, and a row can get two. On a large
  task table the subquery needs an index on the payload column.
- A handler whose effect must not happen twice decides by the row of the
  application in any case, see
  [above](#handlers-that-run-twice-for-the-same-row).

### Recurring cycles

A task type whose cycles are to come again gets a **recurrence**: one
row in the table `pendenz_cycle_recurrence` with a rule and a switch
([ADR 0059](adr/0059-recurring-cycles.md),
[ADR 0069](adr/0069-recurring-cycles-at-a-fixed-interval.md)). The queue then keeps one
planned cycle ahead for it; the tasks come from the cycle source of the
type, as for every planned cycle.

```kotlin
val pendenz = Pendenz.create(table) {
    dataSource(dataSource)
    enableCycles()
    enableRecurringCycles()
    register(importOrdersType, ImportOrdersHandler(shop))
    cycleSource(importOrdersType) { CycleTaskDefinition.query("SELECT s.id FROM shop s WHERE s.active") }
    cycleRecurrence(importOrdersType, CycleRecurrence.afterEnd(Duration.ofHours(2)))   // inserted where no row exists
}

pendenz.cycles.setRecurrence(importOrdersType, CycleRecurrence.cron("0 3 * * *", ZoneId.of("Europe/Berlin")))
pendenz.cycles.setRecurrence(
    importOrdersType,
    CycleRecurrence.atInterval(Duration.ofDays(14), anchor = Instant.parse("2027-01-04T03:00:00Z")),
)
pendenz.cycles.setRecurrence(importOrdersType, CycleRecurrence.afterEnd(Duration.ofHours(4)), enabled = false)
pendenz.cycles.readRecurrences()                      // the rows as they stand
pendenz.cycles.removeRecurrence("import-orders")
```

There are three rules. `afterEnd(interval)` starts the next cycle so long
after the latest end of the recurrence's cycles, whenever that was; the
first cycle is due at once. `cron(expression, zone)` starts cycles at the fire times
of the five-field expression that `Schedule.cron` reads, in UTC unless
a zone is given. `atInterval(interval, anchor)` starts cycles at the
anchor and every interval after it, whatever the length of a run:
every fourteen days from a Monday at three, which `afterEnd` moves
with every run and a cron expression cannot say. Both intervals are
kept in whole milliseconds. A type has one
recurrence.

The interval of `atInterval` has a fixed length: a day is 24 hours and
the rule has no zone, so a start at three local time is at four while
daylight saving holds; a weekly run at a local time of day is a `cron`.
No cycle starts before the anchor, and a row that is first read at its
anchor or later starts one interval after it at the earliest. This
is where the rule differs from `Schedule.every` for
[recurring tasks](#recurring-tasks), whose fire times also reach back
from the anchor and whose anchor defaults to the epoch. The anchor is
kept to the microsecond.

The pass for cycles plans between finishing and starting. For every
row that is switched on and whose type has a source on this queue it
looks at the cycles the recurrence planned, those with the creator
`recurrence:<type>`. While one of them is `PLANNED`, `ACTIVE` or
`PAUSED`, nothing is planned. Once all have ended, the next one is
inserted as `PLANNED`, with its `starts_at` counted from the one that
was created last and with that cycle as predecessor under
`AwaitedPredecessorEnd.ANY`. So:

- cycles of one recurrence do not overlap, and a restart in the last
  cycle that makes it `ACTIVE` again holds the planned one until it has
  ended again;
- cancelling the planned cycle skips one run: with `afterEnd` the next
  is planned `interval` after the cancel, with `cron` and `atInterval`
  for the time after the cancelled one. The next one waits for the cancelled one
  only, which has no tasks: when a handler of the cycle before still
  runs at that moment, the next cycle starts beside it;
- after a downtime one cycle runs, late; fire times in between are not
  caught up;
- with `atInterval`, a run that is longer than the interval skips the
  times it runs over, and a run that ends shortly before a time on the
  grid is followed at that time: the rule keeps no distance between an
  end and the next start;
- the first cycle of an `afterEnd` recurrence is due at once, also
  beside a cycle of the type that was started by hand and still runs:
  that one is not counted. The two then overlap. A source that selects
  what is still to do, `WHERE i.sent_at IS NULL`, also selects the rows
  whose task in the running cycle has not finished, so both cycles get
  a task for them, and the two tasks can run at the same time. A
  handler that marks the row only where it is not marked sends once,
  see [above](#handlers-that-run-twice-for-the-same-row);
- a cycle started or planned by hand is not counted and holds nothing;
- `cycles.replan` moves the planned cycle. It gives the whole plan, so a
  call without the predecessor removes it. A `cron` or `atInterval`
  cycle that is moved to start earlier is still followed by one at the
  fixed time.

Four limits follow from this. A cycle that a handler starts with
`ctx.startCycle` takes the creator of its task: started for the same
type from a task of the recurrence's cycle, it counts as a cycle of the
recurrence, holds the planning while it is open and is the one the
next cycle is counted from. The cycle table grows by one row per
run, until the retention of the type removes ended cycles. A planned
cycle that was called off and that retention removes before the next
pass leaves nothing to count from: with `afterEnd` the next cycle is
then due at once, with `cron` and `atInterval` the time that was
called off is planned again. And a restart in the last cycle after the planned
one has started changes nothing, as for every predecessor: the two run
side by side.

The table holds what applies. A row is changed through the three calls
above or with SQL, and the next pass reads it; a recurrence declared on
the builder is only inserted where the type has no row, when the first
worker starts or at the first `runPending` or `runMaintenance`. A queue
does that once: an application that starts no worker and makes none of
the two calls never inserts the row, and a test that empties the table
afterwards has none either. `cycles.setRecurrence` writes the row in
both cases. A
worker and `runPending` throw when that insert fails, as for limits and
rates; `runMaintenance` logs the failure, runs its other parts and
tries again at the next call.
Switching a recurrence off or deleting its row plans nothing further
and leaves the planned cycle, which starts at its time unless it is
cancelled. A changed rule holds from the cycle after the planned one.
Moving the anchor of an `atInterval` rule moves the whole series: an
anchor set to a later date holds the series until that date, once the
planned cycle has run or was called off.

A rule that is changed after the planned cycle was called off counts
from the time that was called off, also when the old rule set that
time: a `cron` cycle for three the next morning that is called off at
noon, followed by a change to `atInterval` with an hour, gives the
next cycle the next morning after three and none in between. The same
holds for a planned cycle that `cycles.replan` moved far ahead and
that was then called off. `cycles.plan` starts a cycle of the type
sooner; it is not counted by the recurrence.

Two queues whose clocks differ plan no time of an `atInterval` rule
twice. A time that lies between the two clocks is run or skipped by
which of the queues plans.

One read per pass finds the types without an open cycle; each of them
is planned for in a transaction of its own under the lock of its row,
so of two queues that run the pass at once one plans. The lock writes
the row without a change. In a transaction of the application at
`REPEATABLE READ` the second queue can therefore fail with a
serialization failure, which the pass logs, and its next pass finds the
planned cycle. A row
that no rule can be read from, in a table without the generated check
constraints, leaves its type without a cycle; the other rows are
planned and the pass logs one line at `ERROR` with the number of such
rows and the first of them. A row whose type has no source on any
queue is read by none of them and nothing is logged; the
[recipe](sql-recipes.md#which-recurrences-have-no-cycle-ahead) finds
it. `enqueue`, `cycles.start` and `cycles.plan` refuse a `createdBy` that
starts with `recurrence:`. The in-memory store keeps recurrences in
memory and plans under its one lock.

### A cycle started by a task

A handler starts a cycle on its context. Nothing is written while the
handler runs; when the task's outcome is recorded as `SUCCEEDED`, the
worker inserts the cycle row and the cycle's tasks in the same
transaction, after the follow-ups, so a crash or a retry can neither
lose the cycle nor start it twice. A recurring task that starts the
weekly invoice run:

```kotlin
Pendenz.create(table) {
    dataSource(dataSource)
    enableCycles()
    register(sendInvoiceType, SendInvoiceHandler(dataSource, mail::sendInvoice))
    register(startInvoiceRunType) { ctx, run ->
        ctx.startCycle(sendInvoiceType, CycleTaskDefinition.query(UNSENT_INVOICES)) { description = run.description }
    }
    schedule(
        "weekly-invoices",
        startInvoiceRunType,
        StartInvoiceRun("Weekly invoices"),
        Schedule.cron("0 13 * * 1", ZoneId.of("Europe/Berlin")),
    )
}
```

- The query runs when the outcome is recorded, not at the call, and
  sees what is committed then. It runs inside that transaction, which
  holds the task's row meanwhile; other tasks go on.
- The cycle and its tasks inherit the task's creator and correlation
  id; the tasks name the task as their parent and take its priority
  unless `priority` is given. A cycle started by an occurrence of a
  schedule therefore carries `schedule:<name>` as its creator.
- The cycle gets a lane of its own, also when the starting task is
  itself part of a cycle.
- The hold rule of the cycle's type is asked with the inherited
  creator.
- `startCycle` returns nothing, because the id is generated at the
  insert. A handler that needs the id passes `id`.
- A mistake the call can see fails the attempt with its own message:
  cycles not enabled, a type that is not registered, a query on the
  in-memory store. A query that fails in the database fails the write
  of the outcome: the attempt is recorded as failed with the query's
  error, and `ExponentialBackoffRetryPolicy` does not retry it, see the
  [guide](guide.md#when-the-outcome-cannot-be-written).
- Whether runs overlap is the handler's decision: it reads the cycles
  of its type and does not call `startCycle` while one is active.

`cycles.start` remains the way to start a cycle from outside a
handler and inside the application's own transaction
([ADR 0047](adr/0047-start-a-cycle-from-a-handler.md)).

## Chaining

A handler that has a next step enqueues it on its context. Nothing is
written until the task's outcome is recorded; then the follow-ups go into
the same transaction, with the task as their parent and the chain's
correlation id, so a crash can neither lose them nor double them:

<!-- example: builder -->
```kotlin
register(sendInvoiceType) { ctx, invoice ->
    mail.send(invoice)
    ctx.enqueue(remindType, Reminder(invoice.invoiceId)) { runAt = Instant.now().plus(Duration.ofDays(14)) }
}
```

The block sets the attributes of the follow-up on a builder that starts
with the lane and the priority of the running task. Creator and
correlation id are inherited and cannot be set, nor can an id; a block
that sets one fails the attempt with a message that names the attribute
([ADR 0063](adr/0063-the-operations-of-a-queue.md)).

## Recurring tasks

A schedule enqueues a fixed payload of a registered type at every fire
time. The queue keeps exactly one occurrence ahead as an ordinary row: it
is `SCHEDULED` until its fire time, then claimed, retried, held and
retained like any task. When it ends, the worker writes the next one in
the same transaction; a check at worker start, in every maintenance sweep
and in `runPending` starts a series and repairs one an operator broke.

```kotlin
Pendenz.create(table) {
    dataSource(dataSource)
    register(nightlyReportType, ReportHandler(reports))
    schedule(
        "nightly-report",
        nightlyReportType,
        ReportRequest("all"),
        Schedule.cron("0 3 * * *", ZoneId.of("Europe/Berlin")),
    )
}
```

`Schedule.every`, `Schedule.daily` and `Schedule.cron` with the five
standard fields are built in; anything else implements the one-method
interface. The fire times of `Schedule.every` reach back from its
anchor, so an anchor that lies ahead does not hold the series; the
recurrence of cycles `CycleRecurrence.atInterval` starts none before
its anchor, see [recurring cycles](#recurring-cycles). The schedule
inserts no occurrence while another one is open, so occurrences do not
overlap by themselves. An operator who restarts a finished occurrence
adds an open one: it can run beside the open occurrence of its series
([ADR 0053](adr/0053-a-finished-task-can-run-again.md)). A failed occurrence stays
`FAILED` while the next one runs on time. An occurrence that is
`ON_HOLD` keeps its series waiting, whoever holds it, the rule of its
type, an operator or its handler: the next occurrence is inserted once
it was resumed and has run, or was completed or cancelled
([ADR 0054](adr/0054-one-status-for-a-task-that-is-held.md)). After a downtime the overdue
occurrence runs once and the fire times in between are skipped;
cancelling an occurrence skips that run. Every instance may check: the
fire time is in the occurrence's idempotency key, and a lock per schedule
keeps two instances from inserting at once.

`readSchedules()` reads where every schedule of the queue stands: its newest
occurrence, its newest successful one, and when it runs next, null while
the series is broken. It reads and never inserts
([ADR 0034](adr/0034-schedules-in-spring-and-micrometer.md)).

A schedule enqueues one task. To run a whole dataset at every fire
time, the occurrence's handler
[starts a cycle](#a-cycle-started-by-a-task).

## Results, validation, provenance, preview

A handler may produce a result. It is registered with how to store and
how to validate it; the worker validates before it writes, and a refused
result makes the task `FAILED`, with the result and the validator's
reason, in `status_reason`, in the row and without a retry; follow-ups
the handler enqueued are not written. Handlers attach provenance, the code or model version that
produced the result, and a task type may compute a preview of what a
task would do, stored at enqueue for the operator who resumes it:

<!-- example: builder -->
```kotlin
val scoreTicketType = TaskType.withJsonPayload<Ticket>("score-ticket", preview = { "Score ticket ${it.id}" })
register(scoreTicketType, TaskResultConfig.forJson<Ticket, Score> { _, s -> if (s.value in 0..100) TaskResultVerdict.accept() else TaskResultVerdict.reject("out of range") }) { ctx, ticket ->
    ctx.addProvenance("model", "claude-sonnet-5-5")
    model.score(ticket)
}
```

## Held tasks and permissions

Some tasks need a second pair of eyes. A hold rule on the task type
returns a reason for the tasks it holds and null for the others. A held
task is stored as `ON_HOLD` with that reason and does not run until
it is resumed; `complete` and `cancel`, with a reason of its own,
are the other two ways out:

```kotlin
val refundType = TaskType.withJsonPayload<Refund>("refund", holdOnEnqueueRule = HoldOnEnqueueRule.of { createdBy, p -> "more than 1000".takeIf { p == null || p.amount > 1000 } })

val pendenz = Pendenz.create {
    dataSource(dataSource)
    register(refundType) { _, r -> payments.refund(r) }
}
pendenz.resume(id, actor = "manager")
```

- `HoldOnEnqueueRule.always("second pair of eyes")` holds every task of a type. A
  blank reason and the reason `cycle paused` fail the enqueue with an
  `IllegalStateException`.
- An operator holds a task that waits to run with `hold(id, reason)`,
  and a handler hands its task over with `HandOverException`. All of
  them are `ON_HOLD`; the reason tells them apart.
- `cycles.resumeHeldTasks(cycleId, reason, actor)` resumes every task of an active
  cycle that is held with exactly this reason, in one statement.
  Follow-ups held with another reason stay held.
- The payload of a rule is null for the tasks of a cycle started from a
  query, since the rows are never loaded.

Who may enqueue, resume, restart or cancel what is decided by the
application, in the code that calls the queue and knows the user. The
queue refuses nobody: it has no permission check, and it does not
compare who resumes with the creator. The row keeps who created a task
and who resumed it last. The actor of a restart, a complete, a hold or a
cancel goes to the listener only, which hears each at most once. The guide
shows the check [in front of a call](guide.md#who-may-do-what) and how an
application [records who did what](guide.md#who-did-what-to-a-task). SQL is governed by the database's grants
([ADR 0018](adr/0018-approval-and-permissions.md),
[ADR 0052](adr/0052-permissions-belong-to-the-application.md),
[ADR 0054](adr/0054-one-status-for-a-task-that-is-held.md)).

## Resource limits

A task may name the resource it runs against, and a limit table says how
many tasks of a resource may run at once, across all workers. The claim
skips tasks whose resource is full; an operator changes the limit with
SQL, effective at the next poll:

```kotlin
val sendInvoiceType = TaskType.withJsonPayload<SendInvoice>("send-invoice", resource = TaskResourceAssignment.fixed("mail-server", maxRunning = 4))
val notifyType = TaskType.withJsonPayload<Notify>("notify", resource = TaskResourceAssignment.fromPayload({ "customer:${it.customerId}" }, "customer:%", 2))
```

Enable it with `enableResourceLimits()` on the builder and
`PostgresDdlGenerator.createResourceLimitTable` in your migration.

A limit row names an exact resource or a `LIKE` pattern such as
`customer:%`; when several match, the longest name wins, and a resource
without a matching row is unlimited. A limit a task type declares is
inserted when a worker starts or `runPending` runs, and only where no row exists, so an
operator's change survives a restart. From code, `resources.setLimit(name, maxRunning)`,
`resources.removeLimit(name)` and `resources.readLimits()` do what the SQL does.

A limit of 0 pauses a resource: its tasks stay `PENDING`, running ones
finish. `resources.setLimit("customer:%", 0)` pauses every customer, and
a longer row such as `customer:acme` with a limit above 0 lets that one
through. A row with a name of the same length does not: of equally long
names a limit of 0 wins, then the first by name. Unlike a block ([below](#decisions-a-handler-reports)), a pause
has no end time; it lasts until the limit is raised.

A cycle started from a query cannot apply `fromPayload`; its query names
the resource, see [cycles](#cycles). The same holds for rates.

### How instances share a limited resource

A limit says how many tasks run at once, not on which instance. When a
handler ends, the worker that ran it polls at once, and a worker without
a running task polls every `pollInterval`. The first one therefore takes
the free slot in most cases, and one instance can run a whole backlog
while the other runs nothing. The throughput is the same, since the
limit bounds it. Measured with two instances, 30 tasks of 200 ms and a
limit of 2, five runs each:

| Setting | Tasks per instance |
|---|---|
| `parallelism` 4, `pollInterval` 500 ms | 30 and 0 in three runs, 28 and 2 in two |
| `parallelism` 4, `pollInterval` 50 ms | between 16 and 14 and 22 and 8 |
| `parallelism` 1, `pollInterval` 500 ms | 16 and 14 or 15 and 15 |
| no limit, `parallelism` 4, `pollInterval` 500 ms | 16 and 14 or 18 and 12 |

It matters when the instances handle **different task types** on the same
resource. A poll sees only the types registered on its queue, so the
[priority](#fairness-and-priority) of a task has no effect on an instance
that does not know its type. With the first setting and a backlog of 30
tasks on one instance, the first of four tasks of priority 10 on the
other started between 0.03 and 3.1 seconds after its enqueue, in five of
ten runs only after the backlog had ended; with both types registered on
both instances it started within 0.25 seconds in all five runs. A backlog that does not end can keep
them waiting without a bound. Three settings avoid it:

- both types are registered on both instances;
- the `parallelism` of all instances that run one of the types stays, in
  sum, below the limit, so that this type cannot hold every slot;
- each type has a resource of its own, with limits that add up to what
  the resource behind them takes.

## Resource rates

A limit bounds how many tasks run at the same moment, not how many start
per minute. A partner API that allows 100 calls per minute is exceeded by
two tasks in flight whose calls take half a second. A rate row says how
many tasks of a resource may be claimed within any window of a given
length, across all workers
([ADR 0040](adr/0040-rate-limits-per-resource.md)):

```kotlin
val syncCustomerType = TaskType.withJsonPayload<SyncCustomer>(
    "sync-customer",
    resource = TaskResourceAssignment.fromPayload({ "partner:${it.partner}" }, "partner:%", maxStarts = 100, period = Duration.ofMinutes(1)),
)
```

A type that needs both gives both, here one call at a time and at most
ten a minute per partner:

```kotlin
val syncCustomerType = TaskType.withJsonPayload<SyncCustomer>(
    "sync-customer",
    resource = TaskResourceAssignment.fromPayload(
        { "partner:${it.partner}" },
        "partner:%",
        maxRunning = 1,
        maxStarts = 10,
        period = Duration.ofMinutes(1),
    ),
)
```

Enable it with `enableResourceRates()` beside `enableResourceLimits()`,
whose claim lock it uses (the limit table may stay empty), and create
the tables with
`PostgresDdlGenerator.createResourceRateTable(ResourceRateTable())` and
`PostgresDdlGenerator.createResourceStartTable(ResourceStartTable())`.

- A rate row holds an exact resource or a `LIKE` pattern, a number of
  starts and a window as an `interval`. The longest matching name wins,
  independently of the limit table; a resource may have a limit, a rate,
  both or neither. With a pattern, every resource value gets its own
  rate.
- Every claim of a task whose resource has a rate writes a row into the
  start table: first attempts, retries and the claim after an expired
  lock alike. The poll counts the rows inside each window and leaves a
  resource that used its rate out, as it does with a full one; its tasks
  stay `PENDING` until the window has moved on far enough, and the next
  poll after that claims them.
- The window is measured at the claim, not at the call the handler makes
  later. The time between the two varies, so a partner that counts calls
  can see more than `maxStarts` of them within one window of its own:
  when the first call comes later after its claim than the last one. A
  quota that must hold at the partner is declared with a margin, a
  `period` somewhat longer than the partner's or a smaller `maxStarts`.
- The maintenance sweep deletes start rows older than the longest
  window.
- A rate a task type declares is inserted where no row exists, as for
  limits. From code, `resources.setRate(name, maxStarts, period)`,
  `resources.removeRate(name)` and `resources.readRates()` do what the SQL does.

A rate keeps a quota; a block ([below](#decisions-a-handler-reports))
reacts when the partner refuses anyway.

## Decisions a handler reports

Some answers are neither a success nor a failure. A handler reports them
by throwing; the worker looks for them in the cause chain, so a client
library deep in the handler may throw them, and records the outcome
without asking the retry policy
([ADR 0035](adr/0035-decisions-a-handler-reports.md)):

| Thrown | Outcome |
|---|---|
| `RetryLaterException(at, reason)` | `SCHEDULED` until `at`, with the reason in `status_reason` until the task is due; the attempt does not count |
| `ResourceUnavailableException(until, reason, resource)` | no task of the resource is claimed before `until`; the task itself waits as `PENDING` with the reason in `status_reason`; the attempt does not count |
| `HandOverException(reason)` | `ON_HOLD` with the reason in `status_reason`, until an operator resumes, completes or cancels it |

<!-- example: builder -->
```kotlin
register(syncCustomerType) { _, sync ->
    val response = partnerApi.push(sync)
    if (response.status == 429) {
        throw ResourceUnavailableException(Instant.now().plus(response.retryAfter), "partner quota used up")
    }
    if (response.status == 422) throw HandOverException("partner refused the record: ${response.body}")
}
```

- A time that is not after now counts as a failed attempt, so that a
  `Retry-After: 0` goes through the retry policy instead of looping.
- Each of the three takes a `cause` as its last argument, the
  exception of a client for example. The queue does not store it; an
  interceptor or a log of the application that sees the decision reads
  it there.
- Nothing bounds how often a task defers itself: the attempt does not
  count, so the retry policy never sees it. A handler that is to give
  up after a while decides so itself, from the time the task was
  created. `dueAt` does not serve: it is the run time, which every
  deferral moves.

  <!-- example: builder -->
  ```kotlin
  register(syncCustomerType) { ctx, sync ->
      val response = partnerApi.push(sync)
      if (response.status == 429) {
          val waitedFor = Duration.between(ctx.createdAt, Instant.now())
          check(waitedFor < Duration.ofHours(6)) { "partner quota used up for six hours" }
          throw RetryLaterException(Instant.now().plus(response.retryAfter), "partner quota used up")
      }
  }
  ```

  The `check` fails the attempt, and the retry policy decides from
  there. The bound counts from the creation of the task, not from its
  first deferral: the time before the first run is in it, a run time
  that was set ahead at the enqueue, a backlog, and for a task that
  was restarted everything since it was first created. A type for
  which that matters keeps the time of the first deferral in a column
  of the application. [A recipe](sql-recipes.md#which-tasks-keep-deferring)
  lists the tasks that have deferred for long.
- The block names the task's own resource unless the exception names
  another. It lives in a table of its own, enabled with
  `enableResourceBlocks()` on the builder and created with
  `PostgresDdlGenerator.createResourceBlockTable`. A row holds an exact resource
  or a `LIKE` pattern; any row whose time lies ahead blocks, whatever the
  limits say. A second report never shortens a block.
- A block that a handler reports covers exactly the resource it names
  ([ADR 0077](adr/0077-the-name-of-a-block-a-handler-reports.md)).
  The worker escapes `%`, `_` and the backslash in the name, so the row
  for the resource `shop_1` is `shop\_1`, and `readBlocks` and the
  listener show it in that form. A group such as `partner-api:%` is
  blocked with `resources.block` or with SQL, not through the exception.
  `resources.block` writes the name as given: a name that comes from data
  is escaped by the caller.
- The block is written in the transaction that records the outcome. The
  poll reads the active blocks once; tasks of a blocked resource stay
  `PENDING`, running ones go on, and when the time has passed the next
  poll claims them. The maintenance sweep deletes expired rows.
- The task that reported its own resource waits behind the block like the
  others of the resource and runs when the block ends, at its time or
  when it is lifted
  ([ADR 0078](adr/0078-a-task-behind-the-block-it-reported.md)). Its run
  time becomes the time of the report, so it runs after the tasks of its
  priority and lane that were due before. When the exception names
  another resource than the task's, that block does not hold the task: it
  is `SCHEDULED` until `until`, and lifting the block does not change
  that. The same holds when the table
  [does not take the task as `PENDING`](guide.md#when-the-outcome-cannot-be-written).
- The exception is about the resource, not about one task. A task whose
  handler reports the resource on every run, although other tasks reach
  it, blocks it for all of them each time, also after an operator has
  lifted the block. A condition of one task is a `RetryLaterException`.
- Without the block table, `ResourceUnavailableException` defers the task
  only, as `RetryLaterException` does, and logs a warning once per
  resource.
- The block table does not need the limit table. A resource that is only
  ever blocked, never limited, is a name on the task type,
  `TaskResourceAssignment.fixed("partner-api")` without a limit, and
  `enableResourceBlocks()` alone.
- Operators lift a block with `DELETE`, set one with an `INSERT`, or use
  `block`, `unblock` and `readBlocks` of `pendenz.resources`. Every task
  that waits behind the block runs from the next poll on, the one that
  reported it included.
- A block can be reported before any task meets it. A client that reads
  from a response that its quota is nearly used up calls
  `resources.block` itself, and no task is claimed for the resource
  from the next poll on. Otherwise the block is written only when the
  next handler throws, after a claim that did no work, and so for every
  task that started in the meantime. So that the client does not
  depend on the queue, it takes a function and the application passes
  the call:

  ```kotlin
  class PartnerClient(private val quotaUsedUp: suspend (until: Instant) -> Unit)

  val partner = PartnerClient { until -> pendenz.resources.block("partner-api", until, "partner quota used up") }
  ```

  A handler that uses the client then needs the queue to exist before
  the handler does. In Spring that is the circle
  [`spring.md`](spring.md#handlers-that-need-what-enqueues) describes, and
  the registration by handler class resolves it.
- With the in-memory store and several workers, a task can run once more
  right after its report: the outcome and the block are two operations
  there, and a worker can poll between them.
- A deferral drops the handler's follow-ups and keeps a schedule waiting
  for the deferred occurrence. A report of an unavailable resource and a
  hand-over do the same: the schedule goes on when the occurrence has
  finished.
  The listener hears `onDeferred`, `onHandedOver` and `onResourceBlocked`.

## Fairness and priority

Workers take due tasks fairly. A `lane`, say a tenant or a batch, groups
tasks within a type; each poll visits the lanes in turn, so a batch of ten
thousand and a single task enqueued a second later alternate. `priority`
is a strict tier above that: higher runs first. First come, first served
is still available as `FifoClaimStrategy` for teams that need arrival order.

A task type that is cheap to run can set `claimBatchSize`, so a worker
takes several of its tasks from one lane per visit instead of one; lanes
still take turns.

Both hold within one poll, which sees the task types registered on its
queue. Instances with different types that share a limited resource do
not weigh their tasks against each other, see
[how instances share a limited resource](#how-instances-share-a-limited-resource).

## Replacing parts

Every part the queue uses has a default and an interface (principle 1):

| Part | Default | Set with |
|---|---|---|
| `RetryPolicy` | `ExponentialBackoffRetryPolicy()` | the task type |
| `PayloadCodec` | kotlinx-serialization | the task type; Jackson in `pendenz-serialization-jackson` |
| `ClaimStrategy` | `FairClaimStrategy()` | `WorkerOptions.claimStrategy` |
| `WorkerWakeUpStrategy` | `WorkerWakeUpStrategy.POLLING` | `WorkerOptions.wakeUpStrategy`; `PostgresNotifyWorkerWakeUpStrategy` in `pendenz-postgres-notify` |
| `ConnectionProvider` | with `dataSource(...)`, one connection and transaction per operation, at `READ COMMITTED` | `connectionProvider(...)`; Spring's in `pendenz-spring` |
| `Clock` | `Clock.systemUTC()` | `clock(...)` |
| `LastErrorFormatter` | `Throwable.toString()` | `lastErrorFormatter(...)` |
| `TaskInterceptor` | none | `interceptor(...)`, several in order |
| `CallerContextProvider` | none: actor and correlation id stay empty when a call leaves them out | `callerContextProvider(...)` |
| `TaskListener` | none | `listener(...)`, several; Micrometer's in `pendenz-micrometer` |
| `TaskStore` | `JdbcTaskStore` | `store(...)`; `inMemory()` for [tests](guide.md#test-without-a-database) |
| `SqlDialect` | `PostgresSqlDialect` | `JdbcTaskStore(..., dialect = ...)`, or `dialect(...)` on `JdbcTaskStore.builder`; `toBuilder()` of `TaskSql` and `CycleSql` replaces single statements |

Interceptors, caller defaults and the error text are described in the
[guide](guide.md#around-every-handler), listeners in
[`metrics.md`](metrics.md).

A **claim strategy** decides which due tasks a poll takes, through
`ClaimContext`: `readDueGroups()` lists the `(priority, type, lane)` groups
with due work, `claimFromGroup` and `claimOldest` claim from them. The
worker does the claiming, under its lock deadline and the resource
limits, so a strategy can reorder work but cannot break a limit. One that serves a single
lane before all others:

```kotlin
class LaneFirst(private val lane: String) : ClaimStrategy {
    private val fair = FairClaimStrategy()

    override fun <ID : Any> claim(claimContext: ClaimContext<ID>, request: ClaimRequest): List<ClaimedTask<ID>> {
        if (request.limit <= 0) return emptyList()
        val first = mutableListOf<ClaimedTask<ID>>()
        for (group in claimContext.readDueGroups().filter { it.lane == lane }) {
            first += claimContext.claimFromGroup(group, request.limit - first.size)
            if (first.size == request.limit) return first
        }
        return first + fair.claim(claimContext, ClaimRequest(request.batchSizeByType, request.limit - first.size))
    }
}
```

A **store** is everything the queue does to its rows, as plain
operations inside a transaction the store defines; the in-memory store
and the JDBC store are the two implementations, tested against the same
contract in the repository ([ADR 0006](adr/0006-store-seam-and-in-memory-mode.md)).
With `store(...)`, the builder's `enableCycles()`, `enableResourceLimits()`,
`enableResourceBlocks()` and `enableResourceRates()` are refused; the store brings its own
tables. A **dialect** produces the SQL that `JdbcTaskStore` binds and
runs, for another database than PostgreSQL ([ADR 0008](adr/0008-sql-dialect.md)).
Both interfaces are public so that a second database can be proven
outside the core. Before 1.0 they may still break, as [ADR 0035](adr/0035-decisions-a-handler-reports.md) and
[ADR 0050](adr/0050-a-promotion-that-fails.md) broke them; every break is named in the CHANGELOG.

A store may leave the payload out of a claim and says so with
`isPayloadLeftOut`; the worker then asks for it with `readPayload` once the
claim is committed. The JDBC store does so above 100,000 bytes, the
in-memory store never
([ADR 0085](adr/0085-a-payload-larger-than-the-memory.md)).

## Operating with SQL

`PostgresOperatorDdlGenerator.createViews` generates three views for operators: failed
tasks grouped by error, running tasks whose heartbeat stopped, and
everything that is on hold. `PostgresOperatorDdlGenerator.createFunctions`
generates `_restart`, `_complete`, `_hold`, `_resume` and `_cancel` functions,
and with a cycle table `<cycle_table>_cancel`,
that take the id and the version the caller saw, apply the legal
transition and return whether the row changed, so a UI or a script never
has to know the rules. [`sql-recipes.md`](sql-recipes.md) shows them, and
the plain SQL behind them, at work.

## Agents

An AI agent uses the queue through MCP. The application exposes the task
types an agent may enqueue; each becomes a tool that enqueues, beside
`preview_<type>`, `get_task` and `list_tasks`. Every call acts as one
actor, so the hold rule can hold what the agent creates and the
agent can never resume it. The agent sees only the tasks whose creator
is its actor, follow-ups included, and the result and the preview of a
follow-up only when the application names its type
([ADR 0090](adr/0090-what-an-agent-reads-of-a-task.md)):

```kotlin
val mcp = PendenzMcp.create(pendenz, IdType.BIGINT, actor = "ticket-agent") {
    tool(escalateTicketType, "Escalates a ticket to second level.", JsonSchemaGenerator.generate<Escalation>())
}
mcp.serveStdio()                         // an agent host starts this application
servletContext.addServlet("mcp", mcp.createServlet("/mcp")).addMapping("/mcp")   // or Streamable HTTP
```

More in [`agents.md`](agents.md).

## Stopping a worker

Stopping a worker means cancelling its coroutine. It stops claiming at once,
gives running handlers `shutdownTimeout` (thirty seconds by default) to
finish, then cancels the rest and hands their tasks back as `PENDING` so
another worker picks them up without waiting for the lock timeout. A
handler that ignores the cancellation, say one blocked in a socket read,
is waited for and its outcome recorded, since the work was done; its
heartbeat has stopped, though, so past the lock timeout the next worker
counts the attempt as failed and the late outcome is dropped.

A stop also waits for a transaction that is under way.
`transactionTimeout` bounds each wait for the database in it, except for
an outcome that waits behind a lock and for a transaction in which the
query of a cycle runs
([guide](guide.md#when-the-database-does-not-answer)).

## Words in names

The names of types, functions and properties use these words with one
meaning each
([ADR 0070](adr/0070-the-names-of-types-and-functions.md),
[ADR 0071](adr/0071-the-names-of-properties-parameters-and-constants.md),
[ADR 0088](adr/0088-the-names-of-fields-and-local-values.md)).
Task, queue, resource, schedule, lock, worker, handler and payload mean
what the sections above describe.

| Word | Meaning |
|---|---|
| attempt | one run of a handler that counts against the retry policy |
| block | a resource closed until a point in time; in the name of a type or a function never a block of code. A parameter that is a function to run may be named `block`, as in Kotlin's own functions |
| claim | a worker taking due tasks under a lock |
| creator | the value of `created_by` |
| cycle | a group of tasks started together; a circular reference is a "circular dependency" |
| decision | what a handler reports by throwing: later, unavailable, hand over |
| follow-up | a task a handler enqueues with its outcome |
| expired | said of a lock whose time has passed; a task or a hold does not expire |
| hold | a task kept in `ON_HOLD` until it is resumed; not a lock that is kept |
| lane | the group of tasks a fair claim takes turns between |
| move | a change of status by an operator, through the API or SQL |
| occurrence | a task a schedule created |
| operator | any caller that acts on a task or a cycle from outside a handler, through the API or SQL: a process of the application, a script, a user interface, an agent |
| outcome | how a run ended, as it is written to the row |
| pass | one run of a component over the rows it is due to look at |
| poll | one round of a worker: promote, record expired locks, claim |
| promotion | the change from `SCHEDULED` to `PENDING` when the run time has come |
| recurrence | the rule by which cycles of a type come again |
| release | giving up a claim, so that the task can be claimed again; a hold is not released |
| result | what a handler returns for a task and the `result` column stores |
| resume | ending a hold or the pause of a cycle; said of nothing that is claimed |
| run | one call of a handler for a claimed task, whether it counts as an attempt or not |
| runtime setting | a row an operator can change while the queue runs: a limit, a rate, a recurrence, an execution timeout |
| set aside | said of a row whose promotion or lock expiry failed: the worker skips it for a time and keeps its id in memory; the status does not change ([ADR 0050](adr/0050-a-promotion-that-fails.md)) |
| successor | a cycle planned behind another by a rule |

A name says what kind of call it is by its first word: `read` asks the
database, `get` returns what an object already holds, `find` returns
null when the thing is absent, `create` builds a new object or returns
SQL text, `resolve` derives a value from its arguments, `run` executes a
block or a handler. A property that is a point in time ends in `At`,
`Until`, `Before` or `Time`; a count ends in `Count`, `Size` or `Limit`
or begins with `max` or `min`; a yes/no begins with `is`.
