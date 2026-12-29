# The pause of a queue

- Status: accepted
- Date: 2026-12-29

## Context

An operator stops a queue for one of two reasons. Something fails: a
partner's interface answers wrongly, or a deployed handler has a defect,
and no further task of a type, or of any type, should run until it is
repaired. Or something is maintained: a migration changes tables the
handlers write to, and no handler should run meanwhile.

The library stops a resource
([ADR 0017](0017-resource-limits.md),
[ADR 0035](0035-decisions-a-handler-reports.md)), a cycle
([ADR 0016](0016-cycles.md),
[ADR 0064](0064-pausing-a-planned-cycle.md)) and a single task. It has
nothing for a type or for the queue:

- A limit of 0 or a block stops tasks that name a resource. A type whose
  tasks name none cannot be stopped that way, and one whose tasks name
  many needs a pattern that covers them all and no other type.
- Cancelling the job that `startWorker` returns stops one worker of one
  process. With several instances an operator has to reach each of them.
  An instance that is started or restarted later knows nothing of it and
  claims.
- Neither a row nor a view says that the queue is stopped, by whom or
  why.

Read from the code, 2026-12-29:

- `Worker.pollInOneTransaction` promotes due tasks, records expired
  locks, reads limits, rates and blocks, and claims, in one transaction.
  The types it claims for are those the queue registers, passed to the
  store as a parameter of the statements.
- `CyclePass` starts a planned cycle in a transaction of its own, in
  which the source of the application runs. That transaction has no time
  limit ([ADR 0084](0084-the-time-limit-of-a-workers-transaction.md)).
- A schedule has at most one open occurrence, and a recurrence at most
  one open cycle ([ADR 0033](0033-recurring-tasks.md),
  [ADR 0059](0059-recurring-cycles.md)). While their tasks do not run,
  neither adds a second one.

### Measured before the decision

Measured on 2026-12-29 against PostgreSQL 17.11 through Testcontainers on
the same machine, with a throwaway test that is not kept.

**The read.** The type names of a table as proposed below, read inside an
open transaction, 2,000 runs after 20 that are not counted:

| Rows | Median | 95 % |
|---|---|---|
| 0 | 77 µs | 115 µs |
| 1 | 77 µs | 124 µs |
| 20 | 77 µs | 114 µs |

**The backlog of a paused type.** 1,000 due tasks of one type, and beside
them due tasks of another type with a higher priority and an earlier run
time. The statements of the store for the first type only, 200 runs each,
every run with a new connection, which is part of the time:

| Tasks of the other type | Read the due groups | Claim the 8 oldest |
|---|---|---|
| 0 | 8.5 ms | 8.5 ms |
| 100,000 | 7.7 ms | 7.6 ms |
| 1,000,000 | 7.4 ms | 7.5 ms |

The claim does not get slower with the backlog of a type it leaves out.

**A poll that is under way.** One connection stands for a poll: it reads
the pauses, waits one second and claims a task. A second one inserts the
pause during that second and counts the `RUNNING` tasks. In the variant
with a table lock a third transaction runs `LOCK TABLE ... IN ACCESS
EXCLUSIVE MODE` on the pause table after the insert has committed and
counts behind it. One run per case:

| Isolation of the poll | The poll reads the pauses | Table lock | `RUNNING` counted | `RUNNING` after the poll |
|---|---|---|---|---|
| `READ COMMITTED` | before the insert | no | 0 | 1 |
| `READ COMMITTED` | before the insert | returned after 1,004 ms | 1 | 1 |
| `READ COMMITTED` | after the insert | at once | 0 | 0 |
| `REPEATABLE READ` | before the insert | returned after 1,004 ms | 1 | 1 |
| `REPEATABLE READ` | after the insert, on an older snapshot | at once | 0 | 1 |

In the first row the count says 0 and a task starts afterwards. The lock
closes that window at `READ COMMITTED`, because PostgreSQL keeps the
`ACCESS SHARE` lock of a read until the transaction ends. In the last row
it does not.

**The table lock** was refused to a role with `SELECT` and `INSERT` and
granted to one with `DELETE` as well. While a transaction that had read
the table stayed open, the lock with `lock_timeout` at 2 s failed after
2.0 s, and a read that began 0.3 s after it waited for 1.7 s.

### Measured in the review

Measured on 2026-12-29 in the same way.

**The table lock under load.** Six connections stand for polls: each reads
the pauses in a prepared statement, claims a task when there is none, in a
third of the cases after a wait of up to 3 ms, and commits. A further
connection inserts the pause, counts the `RUNNING` tasks, counts again
15 ms later and deletes the pause. 500 rounds each:

| Between the pause and the count | Rounds with a claim after the count | Tasks claimed after it |
|---|---|---|
| nothing | 482 | 1,586 |
| the table lock | 0 | 0 |

The lock was granted after 2.3 ms in the median and 12.7 ms at most.

**The throughput.** One worker with a parallelism of 8, 4,000 tasks with
an empty handler, seven runs each in turn after one that is not counted.
The read of an empty execution timeout table in every poll stood for the
read of the pauses:

| | Median | Range |
|---|---|---|
| without the read | 1,107 tasks per second | 1,087 to 1,112 |
| with it | 1,055 tasks per second | 1,004 to 1,116 |

A poll claimed four tasks on average.

**A pause beside a resume.** One transaction has deleted the row and stays
open for 0.7 s, a second one inserts it with `ON CONFLICT DO NOTHING`. The
insert waited for the first in both cases. After its commit the row was
inserted, after its rollback the old row was kept.

Not measured: a database on another host, where the read is one round trip
more per poll, a PostgreSQL other than 17, and the start of a cycle beside
the table lock.

## Decision

An optional table holds the pauses of a queue: one row for the whole
queue, or one per task type. Every worker reads it in each poll and claims
no task of a paused type; the pass for cycles starts no planned cycle of
one. What runs goes on to its end. The pause is over when the row is
deleted.

```kotlin
val pendenz = Pendenz.create(table) {
    dataSource(dataSource)
    enablePauses()
    register(importOrders, ImportOrdersHandler(partner))
}

pendenz.pauses.pauseType(importOrders, reason = "partner sends wrong prices", actor = "ada")
pendenz.pauses.resumeType("import-orders")

pendenz.pauses.pauseQueue(reason = "migration 42", actor = "ada")
pendenz.pauses.resumeQueue()
```

```sql
INSERT INTO pendenz_pause (task_type, reason, paused_by) VALUES ('*', 'migration 42', 'ada');
SELECT * FROM pendenz_pause;
DELETE FROM pendenz_pause WHERE task_type = '*';
```

### The table

`Builder.enablePauses(pauseTable = PauseTable())`. The table is
`pendenz_pause` by default, its names are mapped as for the other tables:

| Column | Type | Meaning |
|---|---|---|
| `task_type` | `varchar(200)`, primary key | the paused type, or `*` for the whole queue |
| `reason` | `text NOT NULL` | why |
| `paused_by` | `varchar(200)`, nullable | who, as the caller says |
| `paused_at` | `timestamptz NOT NULL DEFAULT now()` | since when: the clock of the queue for a pause through the API, as for a block, the database's for one written with SQL without the column |

- `PostgresDdlGenerator.createPauseTable` generates it and
  `Pendenz.schema` reports it, so the schema check covers it.
- `*` stands for the queue and is no pattern: `import-*` names a type of
  exactly that name. A queue with `enablePauses()` refuses to register a
  type named `*` when it is built.
- "The queue" is every worker that reads this table. A row for a type a
  worker does not register has no effect on that worker and is not
  reported, since another queue on the table may own the type.

### What a pause stops

- **The claim of a task of the type**, on every worker and in
  `runPending`. The task keeps its status, its run time and its attempts.
- **The start of a planned cycle of the type** by the pass for cycles,
  also in `runMaintenance`. The cycle stays `PLANNED`. Its source, a query
  of the application, is not called.

Both hold for the whole queue and for one type alike.

### In the poll

- The poll reads the rows after it has promoted due tasks and recorded
  expired locks, and before the claim lock of the resource limits.
- It passes the claim strategy and the store only the types that are not
  paused. When none is left, it takes no claim lock, reads no limits,
  rates or blocks, does not call the claim strategy, and waits as after a
  poll that found nothing.
- `ClaimContext.claimFromGroup` claims nothing from a group whose type is
  paused, so a strategy that remembers a group from an earlier poll
  cannot pass by the pause.
- The worker logs one line at `INFO` when the paused types among its own
  differ from those of its last poll, with the names of the types and
  whether the queue is paused. It keeps that set and nothing else.
- A read the database refuses fails the poll, as for the limit table: the
  transaction is rolled back, the failure is logged under the rules of
  [ADR 0065](0065-the-log-of-a-step-that-keeps-failing.md), and the worker
  claims nothing until the table can be read.

### In the pass for cycles

- The pass leaves the paused types out when it reads the due cycles.
- The transaction that starts a cycle reads the pauses again before it
  locks the row, and starts nothing when the type is paused by then.
- A start whose transaction has read no pause runs to its end.

### When a pause is in effect

A poll or a start that has read the table before the row was committed can
still commit its claim or its cycle afterwards. Every one that reads later
sees the row. For a failure this is enough: per worker at most the claim
of one poll, up to its free slots, and the start of one cycle are under
way.

A migration needs to know that no handler runs. This holds only when
**every queue on the task table has `enablePauses()`** with this table;
another one goes on claiming. After the pause has committed, an operator
closes the window with a second transaction and then looks at the tasks
that still have a worker:

```sql
BEGIN;
SET LOCAL lock_timeout = '5s';
LOCK TABLE pendenz_pause IN ACCESS EXCLUSIVE MODE;  -- waits for polls and starts that have read the table
COMMIT;

SELECT id, task_type, status, locked_by, locked_until
FROM pendenz_task
WHERE status = 'RUNNING' OR (status = 'CANCELLED' AND locked_by IS NOT NULL)
ORDER BY locked_until;
```

**The lock.**

- It is needed only for the queue at rest. When it ends in the timeout, it
  is repeated: the pause has committed, so no further poll claims and no
  further start begins.
- It waits for the start of a planned cycle that is under way. That
  transaction has no time limit, so the lock can time out until the query
  of its source has ended. A running `pg_dump` has the same effect: it
  holds a lock on every table it dumps.
- While it waits, polls wait behind it. `lock_timeout` stays below the
  `transactionTimeout` of the workers, 20 s by default. With a longer one
  their polls fail and are logged at `ERROR`.
- The guarantee needs `READ COMMITTED`, which
  `DataSourceConnectionProvider` sets
  ([ADR 0080](0080-the-isolation-level-of-a-transaction.md)). On a
  provider of the application at a higher level a poll can claim on an
  older snapshot after the lock.

**The rows.** Behind the lock no row is added. A row whose `locked_until`
lies ahead belongs to a handler that runs, and goes when the handler ends;
that its worker has died shows once the time has passed. The others have
no worker that renews their lock:

| Row | Goes |
|---|---|
| `RUNNING`, expired, of a type a worker registers | with one of the next polls, as a failed attempt |
| `RUNNING`, expired, of a type no worker registers | never by itself |
| `RUNNING` without `locked_until`, which only SQL writes | never by itself |
| `CANCELLED`, expired | with the next maintenance sweep; never when `maintenanceInterval` is zero on every worker |

An operator who knows that the worker in `locked_by` is gone need not wait
for them.

**What the rows do not show.**

- A handler whose worker has lost its lock, say after a long halt of its
  process: its task has gone back to waiting.
- A handler whose task was cancelled with SQL that also cleared
  `locked_by`, as `docs/sql-recipes.md` describes for freeing a resource
  slot. A cancel before a migration leaves the lock in place.
- A `TaskListener`. It is called after the commit of an outcome, so it can
  still run when the row is gone from the result. An application whose
  listener writes to the tables of the migration stops the workers
  instead.

The guide gets this as the recipe "Bring the queue to rest". The library
has no call for it.

### The operations

`Pendenz.pauses` is a `PauseService`, as `cycles` and `resources`
([ADR 0063](0063-the-operations-of-a-queue.md)). Without `enablePauses()`
its operations throw an `IllegalStateException` that names the builder
method.

| Function | Does | Returns |
|---|---|---|
| `pauseQueue(reason, actor = null)` | inserts the row `*` | whether it was inserted |
| `pauseType(type, reason, actor = null)` | inserts the row of the type | whether it was inserted |
| `resumeQueue()` | deletes the row `*` | whether there was one |
| `resumeType(type)` | deletes the row of the type, given by its name | whether there was one |
| `readPauses()` | reads every row | a list of `PauseSetting` |

- `pauseType` refuses a type that is not registered, as
  `setExecutionTimeout` does, and both refuse a blank reason. An
  application that does not register the type pauses it with SQL.
- **An existing pause stays as it is.** A second `pauseQueue` returns
  false and changes neither reason nor actor. Two callers at once: one
  row, one of them gets true. A pause beside a resume that has not
  committed waits for it.
- **The rows are independent.** `resumeQueue` leaves a type paused that
  has a row of its own.
- The queue checks no permission
  ([ADR 0052](0052-permissions-belong-to-the-application.md)).
- `PendenzJava.pauses()` returns the blocking counterpart.

### The in-memory store

The store keeps pauses in memory, always enabled. `runPending` and
`runMaintenance` obey them, so a test shows what an application does while
its queue is paused. The store has no transaction around a poll: a worker
that has read the pauses can still claim after `pauseQueue` has returned,
as on the database, and there is no table lock to wait for it. A test
that needs the queue at rest uses `runPending`.

### What stays as it is

- Running handlers finish, with their heartbeat, their timeout and their
  outcome. Their follow-ups and cycles are written; follow-ups of a
  paused type wait.
- Enqueuing goes on, and so does `cycles.start`, which an application or
  a handler calls itself: the tasks are inserted and wait.
- Due tasks become `PENDING`, expired locks are recorded, cycles are
  finished, and retention runs. The queue so keeps writing to its own
  tables while it is paused. A migration that needs these tables without
  any access stops the workers.
- A schedule and a recurrence keep one occurrence or cycle ahead. After a
  long pause one runs, not one per missed time.
- The health of a worker
  ([ADR 0079](0079-the-health-of-a-worker.md)) stays up: its polls
  succeed. The backlog and the age of its oldest task grow.
- One worker is stopped as today, by cancelling the job of `startWorker`.
- A queue without `enablePauses()` runs no further statement.

### Tests

- Contract test of the store, PostgreSQL and in memory: pause, pause
  again with another reason, resume, resume without a row, read.
- `runPending` on the in-memory store: a paused type runs nothing and
  another one does; a paused queue runs nothing; the tasks run after the
  resume; `resumeQueue` leaves the type with its own row paused; a
  follow-up of a paused type waits.
- A claim strategy that asks for a group of a paused type gets nothing.
- `runMaintenance`: a due cycle of a paused type stays `PLANNED` and its
  source is not called; it starts after the resume.
- End to end on PostgreSQL: two workers, a pause inserted with SQL; the
  running task ends `SUCCEEDED`, a task enqueued after it stays `PENDING`
  on both, and runs after the row is deleted. A worker started during the
  pause claims nothing.
- End to end: a schedule whose fire time passes several times during a
  pause has one open occurrence.
- Contract test on PostgreSQL: two pauses of the queue at once leave one
  row, and one of the calls returns true; a pause beside an open resume
  inserts the row after the commit of the resume and returns false after
  its rollback.
- `paused_at` is the time of the queue's `Clock` after `pauseQueue`.
- End to end: the recipe, with a poll that is held between its read and
  its claim. The table lock waits for it, and the query behind it returns
  the claimed task.
- End to end: the recipe beside the start of a cycle whose source is held.
  The table lock ends in its timeout; repeated after the source has
  returned, it is granted, and the cycle is `ACTIVE`.
- End to end: the query of the recipe returns an expired `RUNNING` row of a
  type that is not registered, and not one of a registered type after the
  next poll.
- End to end: a pause that commits between the read of the due cycles and
  the start of one leaves it `PLANNED`.
- End to end: a poll against a table that was renamed claims nothing, and
  claims again once it has its name back.
- Builder and schema check: a type named `*` is refused; a missing table
  or column is an error; the role of the privileges test can run the
  recipe.
- In Java: the builder method and the five operations.

## Rejected alternatives

- **A pause per instance**, as a call on `Pendenz` that stops the workers
  of its process. It needs a way to every instance, and one that is
  started later claims. For a single instance the job of the worker
  exists.
- **Leave it and document it.** The guide lists what stops which work
  today. Both cases of the context stay without an answer for tasks
  without a resource.
- **`ON_HOLD` for every waiting task.** Writes every waiting row twice,
  does not reach tasks enqueued later, and mixes with tasks that are held
  for a reason of their own.
- **A reserved resource name in the limit or block table.** It needs that
  table enabled, and a row would mean something else than its columns
  say. ADR 0040 and
  [ADR 0060](0060-the-execution-timeout-of-a-task-type-at-runtime.md)
  kept settings apart for that reason.
- **A lock the poll takes for the pause**, such as a shared advisory lock,
  so that `pauseQueue` returns only when no claim is under way. A row
  written with SQL would not get that guarantee without the same lock, and
  each poll would run a further call. The table lock uses what the read
  holds anyway.
- **Stop the maintenance as well.** Expired locks would stay `RUNNING`,
  and after a crash the recipe would go on returning their tasks.
- **Patterns over type names**, as for resources. `_` is a wildcard of
  `LIKE` and common in type names, so `send_invoice` would pause
  `send-invoice` as well.

## Consequences

- An operator stops a type or the queue on every instance with one
  statement and sees in the same table that it is stopped, by whom and
  why.
- Every poll of a queue with the table runs one more statement, 77 µs on
  a local server. With an empty handler that cost 5 % of the throughput of
  a worker (both measured above); the share falls with the time a handler
  takes. A poll of a fully paused queue runs fewer statements than today.
- **Only queues that enable the pauses obey them.** While a deployment
  brings `enablePauses()` to the instances one after the other, the old
  ones go on claiming. The same holds for a second queue on the task table
  that does not enable them. The recipe holds only once all have them.
- The recipe can take as long as the longest query of a cycle source that
  is under way, and leaves rows without a worker to the judgement of the
  operator.
- **A table that cannot be read stops the claims**, as a limit table does.
- **A type that is misspelled in SQL pauses nothing**, and no log says so.
  The `INFO` line of the workers names what is paused.
- **A pause has no end of its own.** A forgotten one keeps the queue
  stopped; the backlog and the age of the oldest task show it.
- **One row holds one reason.** When two people pause the queue for two
  reasons, the second gets false, and the first resume ends the pause for
  both.
- A resume deletes the row, so the table is no history.
- After a resume the waiting tasks and cycles are due together. Limits and
  rates bound them as after any backlog. A worker sees the resume with its
  next poll, at the latest after the poll interval.
- A cycle that waited takes the rows its source finds when it starts, not
  those of its planned time.
- New public API: `Builder.enablePauses`, `Pendenz.pauses`,
  `PauseService`, `PauseSetting`, `PauseTable`, `PauseColumnMapping`,
  `PauseStore`, `PauseSql`, `TaskStore.pauses` with the default null,
  `SqlDialect.createPauseSql` with a default that throws,
  `PostgresDdlGenerator.createPauseTable`, `PendenzJava.pauses` with its
  service and `enablePauses` on its builder.
- `JdbcTaskStore` gets `pauseTable` as last parameter of its constructor
  and as a setter of its builder, `QueueSchema` gets `pauses` as last
  parameter. Both have a default, so source code compiles as before.
  Kotlin code that was compiled against the old constructors and left out
  a parameter is compiled again.
- A store or dialect of an application compiles as before and has no
  pauses.
- Documents that change: README, CHANGELOG, `guide.md` ("Stop work for a
  while", the privileges, the recipe), `concepts.md`, `upgrading.md`, and
  notes in ADR 0057 and ADR 0063.

## Decisions taken with the acceptance (2026-12-29)

All as proposed.

1. A planned cycle of a paused type is not started.
2. A pause covers the whole queue or one type, in one table.
3. `*` in the type column stands for the whole queue.
4. The queue is brought to rest with a recipe in SQL; there is no call.
5. A second pause leaves the first row as it is and returns false.
6. A pause has no end time.
7. The listener hears of neither pause nor resume.
8. `pendenz-micrometer` gets no gauge for paused types.
9. A type in the table that no queue registers is not reported.
10. `paused_at` is the clock of the queue for a pause through the API.
11. `pauseType` refuses a type that is not registered.

## Noted during implementation

- **`PauseSetting.WHOLE_QUEUE` and `isWholeQueue` are public.** The draft
  names the value `*` only. A caller that lists the pauses tells the row
  of the queue by them.
- **`pauseType` refuses a type named `*`.** The builder refuses it only
  with `enablePauses()`; the in-memory store has pauses without that call,
  and the pause of such a type would be one of the whole queue there.
- **The in-memory store reads and writes pauses under a lock of their
  own**, not under the one of its tasks.
- **The log line names what has changed**: that the queue is paused, with
  the types that have a pause of their own, or the paused types alone. A
  further line says that none of the worker's types is paused any more.
- **The pass that finds every type with a source paused reads no due
  cycles.** The poll has the same rule in the decision.
- **The reading of the table is in `PauseReader`**, an internal class of
  the root package, because the worker and the pass for cycles both use
  it.
- **`PausesJava` and `PendenzJava.pauses` are excepted names** of the
  facade; ADR 0070 has a note.
- **The names were read blind.** Of the internal ones two were changed
  after it: `insertPause` in `PauseService` and `writeWhenChanged` in
  `PauseLogWriter`. `PauseStore.pause` and `resume` stay, as `block` and
  `unblock` of the block store, and their KDoc says what a second pause
  does.
- **Two cases are tested on both stores**: the schedule during a pause,
  and the pause between the read of the due cycles and a start.
- **The recipe in the tests is a copy** of the one in the guide. The
  statements of `docs/sql-recipes.md` run from the page.
- **Counter-check.** With the read of the pauses switched off, 17 of the then
  27 tests in `PauseTest` and `PauseEndToEndTest` fail; the others are
  those of the operations themselves, of the builder and of the query for
  expired tasks. Without the check in `claimFromGroup` the test of the
  claim strategy fails, without the second read those of the pause between
  read and start, and with a log line per poll the test of the log. The
  end-to-end test of the second read passed at first without it: its
  source inserted the pause twice and failed on the key. It inserts the
  pause once now.

## Noted in the review of the implementation (2026-12-29)

No case was found in which a paused task or cycle starts.

- **Fixed: the log line repeated itself.** A pause of a type added while the
  queue was paused wrote the line of the paused queue a second time, word
  for word. It names the types with a pause of their own now.
- **Decided: `resumeType` refuses `*`.** It ended the pause of the whole
  queue, which `pauseType` does not start. An application that checks a
  permission per type and passes the name on would have resumed the queue
  that way.
- **Added: tests for two rules that had none.** With every type paused a
  poll does not take the claim lock and does not call the strategy, and
  the strategy is asked only for types that are not paused. Before, the
  tests passed with either rule switched off.
- **Corrected: KDoc** of `ClaimRequest`, `ClaimContext.claimOldest` and
  `WorkerOptions.cycleInterval`, which did not mention the pause.
- **Left: `runPending` logs the pause on every call.** Each call builds a
  worker that keeps nothing from the one before.
- **Added after the general review: a case the recipe does not show.** A
  cancel with SQL that clears `locked_by` hides a handler that still runs
  from the query. The guide, the recipe for the cancel and this ADR name
  it. The query stays as it is, since the row holds no trace of the
  handler.
