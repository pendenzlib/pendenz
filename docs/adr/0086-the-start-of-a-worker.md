# The start of a worker

- Status: accepted
- Date: 2026-12-28

## Context

A task type can declare a limit or a rate for its resource
([ADR 0017](0017-resource-limits.md),
[ADR 0040](0040-rate-limits-per-resource.md)), and the builder can declare
recurrences of cycles ([ADR 0059](0059-recurring-cycles.md)). `runWorker`
inserts them before the first poll, where the tables have no row yet:

```sql
INSERT INTO "resource_limit" ("name", "max_running") VALUES (?, ?)
ON CONFLICT ("name") DO NOTHING
```

The limits and rates go in one transaction, the recurrences in a second
one. An exception in either ends `runWorker`. No other step of a worker
does that. Read from the code: the comparison of the clocks, the check of
the isolation level and the check of the schedules, which follow at the
start, log an `Exception` and go on, and so do the poll, the maintenance
sweep and the pass for cycles.

What fails there is often over soon: a pool without a free connection, a
database that restarts, a deadlock. The worker is gone nevertheless.
`PendenzJava` and the Spring Boot starter log at `ERROR` that it has ended
and is not started again; in Kotlin the exception goes where the
coroutine scope sends it. The health endpoint of the starter answers
`DOWN` ([ADR 0079](0079-the-health-of-a-worker.md)). Tasks wait until
someone restarts the process. When the fault meets every instance at its
start, no worker is left.

A worker whose types declare nothing sends no such insert. It lives
through the same fault, because its first statement is part of a step
that is repeated.

ADR 0079 left the subject open: "whether and how often to retry is a
decision of its own". [ADR 0084](0084-the-time-limit-of-a-workers-transaction.md)
gave the insert no time limit, because a table that is locked for a while
would then have ended the worker. The insert therefore waits for a lock or
a silent connection without an end.

### Measured before the decision

2026-12-28, a throwaway test that is not kept: PostgreSQL 17, the default
options with `parallelism = 10` and no maintenance.

**Connections refused for the first 2 s** by the data source, state
`08001`, one due task, read 6 s after the start:

| The task type | Attempts refused | Worker | Task |
|---|---|---|---|
| declares no limit | 6 | running | `SUCCEEDED` |
| declares a limit | 1 | ended | `PENDING` |

**Two workers that start at once** on an empty limit table, each in a
`Pendenz` of its own, 20 pairs per row:

| Limits declared | Order of registration | Workers ended |
|---|---|---|
| 2 | opposite | 18 of 40 |
| 20 | opposite | 20 of 40 |
| 200 | opposite | 20 of 40 |
| 2 | the same | 0 of 40 |
| 200 | the same | 0 of 40 |

Every one of them ended with `40P01`, `deadlock detected`: the inserts run
in the order in which the types are registered, and each transaction waits
for a name the other one has inserted. Two releases of an application that
register their types in different orders are such a pair during a rolling
deployment, as long as the names are new to the table.

**A worker that polls without the row of its limit.** A limit of 2, ten
due tasks, handlers of 300 ms: at most 2 ran at once with the row, 10
without it.

**A repeated start.** `runWorker` called again 500 ms after each failure,
the limit table renamed away for 3 s: 6 attempts failed, and the task ran
66 to 194 ms after the table was back, median 76 ms of 5 runs.

### Measured in the review

2026-12-28, PostgreSQL 17, a prototype of the decision that is not kept.

**The limit table locked by another session.** With the default options an
attempt ended with `55P03` after 10.0 s, and the worker went on. With a
`transactionTimeout` of 2 s two attempts ended after 1.0 s each, and the
task ran after the release. A stop during an attempt took 9.0 s, until the
attempt had ended.

**A role without `INSERT` on the limit table**, the row of the limit in
place: every attempt failed with `42501`, and the task stayed `PENDING`.
After the `GRANT` it ran, without a new start.

**A connection provider that opens its transactions at
`REPEATABLE READ`**, two workers that start at once and declare 20 limits
in the same order, 10 pairs. With the code of today one worker of every
pair ended with `40001`, `could not serialize access due to concurrent
update`. With the prototype each of these inserts was repeated once, and
no worker ended.

**The code of today beside the prototype**, which inserts by name. Both
register 9 types in the reverse order of their names, 20 pairs: every pair
had a deadlock. In 14 the worker of today ended, in 6 the prototype
repeated its insert.

Not measured: a database that restarts for real, a connection that not answer during the insert, and a pool with one connection.

## Decision

A worker repeats the insert of what code declares until it succeeds, as it
repeats its other steps. It polls only once the limits and rates are in
their tables; the recurrences do not hold it back.

### The limits and rates

1. The worker inserts the limits and rates in one transaction, as today.
2. An `Exception` is logged, and the worker tries again after
   `pollInterval`, 500 ms by default. The transaction was rolled back, so
   each attempt inserts everything that is missing.
3. After the first success the start goes on as today: the comparison of
   the clocks, the two checks, then the poll, the sweep and the pass for
   cycles.

There is no last attempt. The library cannot tell a fault that ends from
one that stays: a missing privilege is granted, a renamed table comes
back. A poll that fails has no last attempt either.

The claim waits because a resource without a row is unlimited (ADR 0017).
A worker that polled before the insert would exceed the limit its own code
declares, as measured.

A stop ends the pause between two attempts at once. An attempt that is
under way runs to its end, as every transaction of a worker does, and the
stop waits for it: up to 10 s behind a lock and up to 21 s on a connection
that does not answer, with the default options and the time limit below.
Today that wait has no end. A `CancellationException` that is not the
worker's own stop, such as the timeout of a connection provider, counts as
a failure and is repeated.

### The recurrences

The recurrences are inserted in a coroutine beside the poll, with the
same repeats. No claim reads them; only the pass for cycles does, and it
plans nothing for a type without a row. A worker whose recurrences cannot
be inserted runs its tasks and reports the failure in its log.

No lock inside the process guards the inserts. Calls of one queue object
that meet each insert what is missing, as two processes do, and
`ON CONFLICT DO NOTHING` keeps one row per name. (Changed on 2026-12-28,
see "Noted in the general review"; before that each of the two inserts had
a lock of its own.)

### The order of the inserts

Limits are inserted in the order of their names, then rates in the order
of their names, and recurrences in the order of their task types. Two
workers that start at once then wait for each other and do not deadlock.
At `REPEATABLE READ` the one that waited fails with `40001` whatever the
order is, and repeats its insert. When two types declare a limit for one
resource, the one registered first is inserted, as today.

### The time limit

The insert gets the time limit of the worker's other transactions
(ADR 0084), a third of `lockTimeout`, 20 s by default. The reason it had
none was that a failure ended the worker. An attempt behind a locked table
ends after half the limit, 10 s, and is repeated. A connection that does
not answer is closed one second after the limit, and the next attempt
takes a new one.

`runPending` and `runMaintenance` give their insert the same limit.

### The log and the state

- A failure is logged at `ERROR` with its exception, at most once per
  `failureLogInterval`, one minute by default, with the number of entries
  left out ([ADR 0065](0065-the-log-of-a-step-that-keeps-failing.md)). The
  limits with the rates and the recurrences are one step each. The entry
  for the limits says that the worker claims no task until they are
  inserted.
- The success after failures that were left out is logged at `INFO` with
  their number, as in ADR 0065. After a single failure, which has its
  entry, the line `worker ... started` says that the limits are in; for
  the recurrences there is no line then.
- The worker stays in `getWorkerStates()`, and `openPollDuration` grows
  from its start, as ADR 0079 decided for everything before the first
  poll. The health endpoint answers `DOWN` once no poll has succeeded for
  the tolerance and one poll interval.

### What stays as it is

- **`runPending` throws** what the insert throws. It has a caller that
  hears of the failure and decides about the next call.
- **`runMaintenance`** logs a failure to insert the recurrences and tries
  again at its next call.
- **An `Error` ends the worker**, at the start as in every other step, and
  the worker is not started again. The entry in the log and the status
  `DOWN` of the health endpoint remain for that case.
- **Options that do not fit the task types** fail the caller of
  `startWorker` and `runWorker`.
- **The checks of the starter at startup** still fail the startup of the
  application for a missing table or column.
- **Where the time limit does not reach**, the insert still waits for a
  lock or a silent connection without an end: with
  `transactionTimeout = 0`, with a `BlockingConnectionProvider`, and with
  a provider of an application that does not read the limit (ADR 0084).
  Nothing is logged then; `openPollDuration` and the health endpoint show
  it for the limits.
- **The insert needs the privilege `INSERT`**, also when every row exists.
- **Once per queue object.** After a success, a later worker of the same
  `Pendenz` inserts nothing.
- **The in-memory store** takes part in the repeats like any store. Its
  inserts wait for no database, so neither the order nor the time limit
  has an effect there.

### Tests

On PostgreSQL, through `startWorker`:

- the data source refuses connections when the worker starts and accepts
  them later: the task becomes `SUCCEEDED`, the limit is in its table;
- the limit table is away at the start: a due task stays `PENDING`, the
  worker is running and in `getWorkerStates()` with a growing
  `openPollDuration`; once the table is back, the task runs;
- a limit of 2 whose first insert is refused, ten due tasks: never more
  than 2 run at once;
- one limit of two is refused by a trigger: neither is in the table and no
  task runs; without the trigger both are;
- the recurrence table lacks a column: a task of another type becomes
  `SUCCEEDED`; once the column is there, the row of the recurrence is
  inserted. This replaces the test that expects the worker to end;
- the limit table stays locked beyond the time limit of the worker: the
  worker is running after it, and the task runs after the release;
- two queues that declare the same limits in opposite orders start at
  once, repeated for several pairs: no transaction ends with `40P01`; the
  same for rates and for recurrences;
- two workers with a provider at `REPEATABLE READ` declare the same limits
  and start at once, repeated for several pairs: both are running, and
  every limit is in its table;
- the recurrence table is locked while `runMaintenance` waits for it: a
  worker of the same queue object that starts then runs its task;
- `runPending` with a locked limit table and `runMaintenance` with a
  locked recurrence table: `runPending` throws once its time limit is
  over, `runMaintenance` returns;
- two types declare different limits for one resource: the limit of the
  type registered first is in the table.

With a store of the test that throws:

- a stop while the worker waits for its next attempt: the job ends, and no
  further attempt is made;
- a stop during an attempt: the job ends once the attempt has, and no
  further attempt is made;
- a `CancellationException` that is not the worker's: the insert is
  repeated;
- an `Error`: the worker ends with it, after one attempt;
- several failures within one `failureLogInterval` write one entry, and
  the success after them one more; the success after a single failure
  writes none;
- `runPending`: throws the exception, after one attempt.

In `core-java`, written in Java: a `WorkerHandle` whose first insert fails
is running, and its task runs later. In the starter: the health component
is `DOWN` while the limits cannot be inserted and `UP` afterwards, without
a restart of the context; it is `UP` while only the recurrences cannot be
inserted.

## Rejected alternatives

- **Leave it and document it.** The guide says today that the worker ends.
  Each application would write the same loop around `runWorker`, and in
  the starter it has no place for one: the worker is started by a bean of
  the starter.
- **Start an ended worker again**, in `PendenzJava` and in the lifecycle
  of the starter. It would need the loop twice, leave Kotlin callers
  without it, and would also start a worker again after an `Error`, for
  example an `OutOfMemoryError`. That is a different question: the state
  of the process is unknown then.
- **Repeat only what is known to pass**, such as class `08`, `40P01`,
  `40001` and `57P03`. A missing privilege or a renamed table would still end the
  worker, although an operator can repair both while the process runs, and
  a poll with the same failure goes on. A connection provider of an
  application may also wrap the exception.
- **Give up after a number of attempts.** Whatever the number, a fault
  that lasts one attempt longer leaves the state this decision removes.
- **Poll without the limits and insert them later.** Tasks would run
  sooner. The declared limit would not hold until then: 10 at once instead
  of 2 in the measurement.
- **Hold back only the types whose limit is missing.** The other types
  would run. The claim would have to be told which types to leave out, a
  resource can be shared by several types, and the poll itself reads the
  limit table: where the table is the fault, every poll fails as well.
- **Fail the start of the application.** `startWorker` would insert
  before it returns. It is not a suspending function, so it would block
  its caller, and an application that serves requests would not start
  while its queue is not ready.
- **A growing pause between the attempts.** The poll that follows sends
  its statements every `pollInterval` to the same database, during a fault
  as well. A longer pause at the start alone would delay the first task
  and save one transaction per pause.

## Consequences

- A worker that meets a passing fault at its start works once the fault
  is over, without a restart of the process.
- **`runWorker` no longer throws when the insert fails.** An application
  that ends its process on this exception, so that its environment starts
  it again, keeps running. It finds the fault in the log and in
  `openPollDuration`.
- **A fault that stays is reported later by the health endpoint.** The
  worker that ended was `DOWN` at once; now it is after the tolerance of
  one minute and one poll interval. The entry at `ERROR` still comes with
  the first failure.
- **Recurrences that cannot be inserted do not change the health.** The
  worker polls and is `UP`; its log has an `ERROR` once per
  `failureLogInterval`. Today the worker is `DOWN` and runs nothing.
- **A stop can wait for an attempt**, up to 10 s behind a lock and up to
  21 s on a silent connection with the default options.
- **The recurrences can take a second connection beside the poll.** Behind
  a lock an attempt holds it for up to 10 s. With a pool of one connection
  the poll waits that long, or fails at the timeout of the pool.
- **The change to this version can itself meet the deadlock.** The version
  before inserts in the order of registration and this one by name. When
  both start at once and declare names that are new to the table, one of
  the two transactions is rolled back. This version repeats it; a worker
  of the version before ends.
- **One limit that is refused holds back every task type** of the worker,
  as today, and now with an entry every minute.
- While the insert fails, the worker runs no maintenance and no pass for
  cycles either, and it does not recover expired locks. Today it does none
  of this either, since it has ended.
- While the fault lasts, each worker opens one transaction per
  `pollInterval` for the limits and, once those are in, one for the
  recurrences. That is the rate of failing polls.
- A start without a fault sends the same inserts as today, once per queue
  object, with the statements that set the time limit in addition.
- `runPending` and `runMaintenance` no longer wait for a locked limit or
  recurrence table without an end: `runPending` throws after 10 s with the
  default options.
- A store of an application is called again after `seedLimit`, `seedRate`
  or `seedRecurrence` has thrown. Its transaction has to be rolled back
  then, as for every other step.
- No public signature, option, key or table changes.
- Documents that change: the KDoc of `runWorker` and `startWorker` in both
  facades, `docs/guide.md` (missing privileges, "Whether a worker works",
  the time limit), `docs/spring.md` (health), `CHANGELOG.md`, and notes in
  ADR 0059, whose text says that `runWorker` throws when the recurrences
  cannot be inserted, ADR 0079 and ADR 0084.

## Decisions taken with the acceptance (2026-12-28)

All as proposed.

1. The worker in the core repeats the insert.
2. It repeats after every `Exception`.
3. It repeats until the insert succeeds or the worker is stopped.
4. The pause between two attempts is `pollInterval`.
5. The claim waits until the limits and rates are in their tables.
6. The recurrences are inserted beside the poll and do not hold it back.
7. The insert has the time limit of the worker's other transactions. This
   changes ADR 0084.
8. The inserts run in the order of the names.

## Noted during implementation

- **The repeats are in `RuntimeSettingInsertRunner`**, an internal class
  of the worker package. `RuntimeSettingSeeder` still inserts; its
  functions take the `WorkerOptions` for the time limit. A blind reading
  found the class and its two functions clear. Two parameters of the third
  one were not, and are `description` and `failureEffect` now.
- **A worker stopped during its first insert keeps an open poll** until
  the attempt has ended. ADR 0079 says that a stopped worker has none; that
  begins with the poll loop. The health endpoint of the starter is not
  affected, it answers `UNKNOWN` for a context that is stopping.
- **The tests of an ended worker use an `Error`.** The test of the starter
  that starts its context again after the worker had ended, and the one of
  the log entry, ended the worker with a refused limit before.
- **`docs/spring.md` has a row for the recurrences**: the component stays
  `UP`, and the failure is in the log.
- **Counter-check.** With the code before the decision every new test of a
  changed behaviour failed. The test of `runPending` behind a locked table
  and that of `runMaintenance` behind one did not end there. Three new
  tests pass on both sides and hold what stays: an `Error` ends the
  worker, `runPending` throws after one attempt, and the limit of the type
  registered first is inserted.
- Not tested: a connection that does not answer during the insert. The
  limit on the network is that of ADR 0084 and is tested there for the
  poll, the heartbeat, the outcome and the sweep.

## Noted in the review of the implementation (2026-12-28)

One fault, older than this decision, that broke its rule:

- **A rolled back insert counted as done.** The queue object remembered
  the insert as soon as the call returned. With `SpringConnectionProvider`
  a `runPending` inside a transaction of the application joins it. In a
  test that rolled this transaction back, the limit table stayed empty, a
  worker of the same queue object inserted nothing, and 10 tasks ran at
  once with a limit of 2. The insert is remembered after the commit now,
  through `TaskStore.runAfterCommit`. A worker that starts while such a
  transaction is open inserts the rows itself; it waits for the
  transaction and repeats the insert if the wait reaches the time limit.
  The same held for the recurrences and `runMaintenance`.

Added besides:

- the KDoc of `runPending` in both facades says that the call throws when
  the insert fails;
- the guide says where an attempt has no time limit, and that nothing is
  logged then; ADR 0065 has a note on the two further steps;
- a test of the time limit of the recurrences beside the polls.

Left as it is:

- A stop during an attempt that then fails can write one more entry at
  `ERROR` that speaks of a retry. A poll does the same.

## Noted in the general review (2026-12-28)

One finding, which exists only because of the fix before it:

- **Two calls of one queue object could block each other for good.** An
  insert guarded by a lock inside the process counted as done after the
  commit only. A call in a transaction of the application inserted the
  limits. A second call took the lock and waited in the database for the
  first transaction, which then called the queue again and waited for the
  lock. PostgreSQL sees one half of this circle. In a test with
  `SpringConnectionProvider` both calls hung until it gave up after 14 s.

The lock is removed. It saved inserts of rows that exist and was not
needed for a correct result: several processes never had it. Without it
the second call waits for the first transaction, which goes on.

What this costs:

- Workers of one queue object that start at once each send the inserts
  once.
- With a provider that opens transactions at `REPEATABLE READ`, two calls
  of `runPending` of one queue object that meet at the first insert can
  end with `40001` in one of them, as two processes can. A worker repeats
  the insert.
