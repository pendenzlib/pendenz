# The isolation level of a transaction

- Status: accepted
- Date: 2026-12-26

## Context

Several steps of a queue take a lock and then read what the holder
before them has committed. That needs `READ COMMITTED`, where every
statement sees what is committed when it begins. Under
`REPEATABLE READ` a transaction keeps the snapshot of its first
statement, and a lock it waited for does not renew it.

The library neither sets the isolation level nor checks it, and no
document names it as a requirement. `READ COMMITTED` is the default of
PostgreSQL. A connection pool, a role or a database can set another
one, and the queue then works at that level.

Read from the code, 2026-12-26:

- **The claim with resource limits** (ADR 0017): `pollInOneTransaction`
  promotes due tasks and records expired locks, then waits for the
  claim lock, `SELECT pg_advisory_xact_lock(...)`, then counts the
  running tasks per resource. The snapshot is older than the wait.
- **Resource rates** (ADR 0040) count the starts under the same lock.
- **Schedules** (ADR 0033) take an advisory lock per schedule, then
  read the newest occurrence and insert the next one.
- **Recurring cycles** (ADR 0059) lock the row of the recurrence, then
  read the newest cycle. Since the note of 2026-12-26 in that ADR the
  lock also writes the row, so a transaction with an older snapshot
  fails and plans nothing.
- **The end of a cycle** (ADR 0053): `finishCycles` locks the rows of
  the cycles that look finished, then reads their tasks in a second
  statement. A restart in a cycle that is still `ACTIVE` locks the row
  of the cycle and does not write it, so nothing fails when the pass
  gets the row with an older snapshot.
- **The retention of cycles** (ADR 0057) deletes in the same two
  steps.

Who opens the transaction decides who can set its level:

- `DataSourceConnectionProvider` opens its own. The builder's
  `dataSource(...)` uses it, and so does `SpringConnectionProvider`
  for everything outside a Spring transaction, which includes its
  workers (ADR 0023).
- `SpringConnectionProvider` joins the transaction of the caller when
  there is one. Its level belongs to the application.
- A `ConnectionProvider` of an application does either.

### Measured before the decision

Measured on 2026-12-26 against PostgreSQL 17 through Testcontainers,
with today's code and a throwaway test.

Four queues in one JVM on one table, one worker each with a
parallelism of 4 and a poll interval of 10 ms. Every queue has a task
type of its own; all types name the same resource. 200 tasks of 15 ms
under a limit of 1, and 32 tasks under a rate of 3 per hour. Two runs
per level, with the same result in both:

| Isolation level | Most tasks at once, limit 1 | Starts, rate 3 |
|---|---|---|
| `READ COMMITTED` | 1 | 3 |
| `REPEATABLE READ` | 3 | 12 |
| `SERIALIZABLE` | 1 | 3 |

- With the same types on all four queues, one run, both bounds held
  at every level. The queues then claim the same rows, and
  `REPEATABLE READ` ends the second transaction with a serialization
  failure.
- Under `SERIALIZABLE` 7 and 8 transactions failed with a
  serialization failure in the two runs.

The same four queues on connections whose session default is
`REPEATABLE READ`, two runs each. With
`SET TRANSACTION ISOLATION LEVEL READ COMMITTED` as the first
statement of every transaction there was at most 1 task at once and 3
starts; without it 4 at once and 12 starts.

The statements of a schedule, run by hand in two transactions: under
`REPEATABLE READ` the second one does not see the occurrence the first
has committed, and its insert with the same idempotency key fails with
a serialization failure. Under `READ COMMITTED` it sees the occurrence
and inserts none.

The end of a cycle, with one failed and one succeeded task and the
cycle still `ACTIVE`: a restart of the failed task commits after the
pass has taken its snapshot and before it gets the row of the cycle. A
lock on the cycle table held the pass between the two. The restart ran
at `READ COMMITTED`; one run per level, two for `REPEATABLE READ`:

| Isolation level of the pass | Cycle | Restarted task |
|---|---|---|
| `READ COMMITTED` | `ACTIVE` | `PENDING` |
| `REPEATABLE READ` | `FINISHED` | `PENDING` |
| `SERIALIZABLE` | `FINISHED` | `PENDING` |

An `enqueue` in a transaction that has read before another one
commits a task with the same idempotency key: at `READ COMMITTED` it
returns the id of that task, at `REPEATABLE READ` it fails with a
serialization failure.

The cost of setting or reading the level, on one open connection to a
local server, a transaction of one `SELECT 1`, median of 3,000:

| In the transaction | Median |
|---|---|
| nothing else | 152 µs |
| `SET TRANSACTION ISOLATION LEVEL READ COMMITTED` first | 232 µs |
| `Connection.getTransactionIsolation` | 234 µs |
| `Connection.setTransactionIsolation` before it and again after it | 312 µs |

One worker with a parallelism of 8, 2,000 tasks with an empty handler,
five runs each: a median of 1,392 tasks per second without the
statement (1,365 to 1,518) and 1,321 with it (1,265 to 1,467). Through
a proxy that delays every packet, with a round trip of 1.3 ms, 800
such tasks and five runs each: 278 per second without it (271 to 280)
and 259 with it (246 to 261).

With the statement in front, `Connection.getTransactionIsolation`
returns `READ COMMITTED` inside the transaction and the session's level
in the next one. After a query PostgreSQL refuses the statement in a
`REPEATABLE READ` transaction and accepts it in a `READ COMMITTED`
one. A connection at `REPEATABLE READ` with auto-commit off that has
run `SELECT 1` and neither committed nor rolled back refuses it too;
`Connection.isValid` in place of the query does not have this effect.

Not measured: a pool such as HikariCP, two occurrences of one schedule
for different fire times, the retention of cycles, and a restart and a
pass that both run at `SERIALIZABLE`.

## Decision

A transaction that `DataSourceConnectionProvider` opens runs at
`READ COMMITTED`, whatever the default of the session is. A worker
reads the level its transactions have once, at its start, and logs a
warning when it is `REPEATABLE READ` or `SERIALIZABLE`.

### The provider sets the level

- `DataSourceConnectionProvider` runs
  `SET TRANSACTION ISOLATION LEVEL READ COMMITTED` as the first
  statement after it has switched auto-commit off, in
  `runInTransaction` and so in `runInReadTransaction`.
- The statement holds for that transaction only. The connection goes
  back to its pool with the level it had, and nothing has to be put
  back.
- A failure of the statement is a failure of the transaction: it is
  rolled back and the exception reaches the caller, as for any other
  statement.
- The provider does this for every operation, not only for those that
  lock and read. Which operations depend on the level is not visible
  to a `ConnectionProvider`.

### The worker checks the level

- **`TaskStore.readIsolationLevel(transaction): Int?`** is the seam: a
  constant of `java.sql.Connection`, null by default. The JDBC store
  returns `Connection.getTransactionIsolation`. A store that returns
  null is not checked; the in-memory store returns null.
- The worker asks once, at the start of `runWorker`, before the first
  poll, in a transaction that may write, because that is the kind of
  transaction its polls run in.
- `REPEATABLE READ` and `SERIALIZABLE` give one line at `WARN` with
  the worker's id and the level. For both it says that a step which
  waits for a lock can then read what is out of date, and names
  `READ COMMITTED` as the level the queue is written for. For
  `REPEATABLE READ` it names limits, rates and the end of cycles as
  examples; for `SERIALIZABLE` the end of cycles, and that polls can
  fail with a serialization failure and are tried again.
- `READ UNCOMMITTED` gives no warning: PostgreSQL treats it as
  `READ COMMITTED`.
- A check that fails is logged at `DEBUG`, and the worker goes on.
  A database that does not answer delays the start by the timeout of
  its connection once more, beside the comparison of the clocks
  (ADR 0058), which waits for the same timeout before it.
- `runPending` and `runMaintenance` do not check. Each call would
  warn again, as for the clocks in ADR 0058.

### What stays as it is

- **A joined transaction keeps the level of the application.**
  PostgreSQL refuses the change after the first query, and the level
  is the application's choice. An `enqueue` under `REPEATABLE READ`
  whose idempotency key another transaction has committed since the
  snapshot fails with a serialization failure and does not return the
  id of that task. The note of 2026-12-26 in ADR 0059 rejects for this
  reason that the library sets the level; it speaks of joined
  transactions, and this decision sets the level only where the
  library opens the transaction.
- `runPending` and `runMaintenance` inside a Spring transaction of
  `REPEATABLE READ` can still exceed a limit or a rate or finish a
  cycle with a restarted task, and nothing warns.
- The same holds for a provider of an application that uses another
  level; its workers warn.
- The lock of a recurrence goes on writing its row (ADR 0059). It
  covers the transactions this decision does not reach.
- The warning is given at the start only. A database whose default is
  changed while a worker runs gives none.
- The in-memory store has no isolation levels. It counts and claims
  under its one lock.

### Tests

Against PostgreSQL, on a data source whose sessions default to
`REPEATABLE READ`:

- Two queues with a type each on one resource with a limit of 1. One
  holds the claim lock with a claimed task not yet committed, the
  other waits for the lock; after the commit the second claims
  nothing. The same for a rate of 1.
- Two queues check one schedule in the same order: one occurrence
  exists and neither check fails.
- A restart commits between the snapshot of the pass for cycles and
  its lock of the row: the cycle is `ACTIVE` and the task `PENDING`.
- `DataSourceConnectionProvider`: the level inside `runInTransaction`
  and `runInReadTransaction` is `READ COMMITTED`; afterwards the
  connection has the level it came with. The same for sessions that
  default to `SERIALIZABLE`.
- `SpringConnectionProvider`: outside a transaction the level is
  `READ COMMITTED`; inside a Spring transaction of `REPEATABLE READ`
  an enqueue joins and the level stays. With an idempotency key that
  another transaction has committed since the snapshot it throws, and
  no second task exists.
- A connection with auto-commit off and an open transaction of
  `REPEATABLE READ` that has read: `runInTransaction` throws, and the
  block does not run.

Through a store that wraps the in-memory store and answers
`readIsolationLevel`:

- A worker asks once before its first poll; `runPending` and
  `runMaintenance` do not ask.
- A worker finishes a task when the answer is `REPEATABLE READ`, when
  it is null and when the call throws.

The log lines are not tested, as in ADR 0058.

## Rejected alternatives

- **Document `READ COMMITTED` as a requirement and change nothing.**
  It costs nothing at runtime. A limit that is exceeded leaves no
  error and no trace in a row, so an application that has missed the
  sentence learns of it from the system behind the limit.
- **Check only, and set nothing.** No statement per transaction. The
  application has to give the queue a data source of its own when the
  rest of it needs another level, although the library opens the
  transaction itself.
- **`Connection.setTransactionIsolation`.** The JDBC call for it, and
  independent of the database. The PostgreSQL driver sets the level
  of the session with it, so the provider has to put it back: two
  round trips where the statement needs one.
- **Read the level once per provider and set it only where it is
  another one.** Saves the round trip where the default is
  `READ COMMITTED`. It assumes that all connections of a data source
  have one level for as long as the provider lives, which a changed
  default of the database and a pool that does not reset its
  connections both break, without a sign.
- **Make each step safe by itself**, as the lock of a recurrence is:
  the claim lock as a row that every claim writes. Under
  `REPEATABLE READ` every poll that waited would then fail and be
  tried again, the row takes a table or a column of the library's own
  (principle 2), and every later step with a lock needs the same care.
- **Refuse to start at another level.** What goes wrong needs limits,
  rates or cycles; a queue with none of them uses no step of the list
  above but the schedules, which fail and do not double. Refusing
  would stop such an application at an update, for a level its own
  provider has chosen.

## Consequences

- Limits and rates hold, and a cycle with a restarted task stays
  `ACTIVE`, for a queue built with `dataSource(...)` and for the
  workers of `SpringConnectionProvider`, whatever the default level of
  the pool or the database is.
- Every transaction of such a queue takes one round trip more. On a
  local server that was 80 µs, and about 5 % fewer empty tasks per
  second, with overlapping runs; with a round trip of 1.3 ms it was
  about 7 % fewer. A handler that takes longer than a few round trips
  hides it (derived).
- An application that set its pool to `SERIALIZABLE` or
  `REPEATABLE READ` on purpose gets `READ COMMITTED` for the queue's
  own transactions, the query of a cycle source included. A provider
  of its own keeps the other level, with a warning per worker.
- A database behind an application's own dialect that does not know
  the statement refuses every transaction of
  `DataSourceConnectionProvider`. Such an application writes a
  provider.
- A data source that hands out a connection inside a running
  transaction above `READ COMMITTED` that has read now fails with the
  message of the database, at every operation of the queue. An example
  is a pool with auto-commit off and `REPEATABLE READ` whose test
  query leaves its transaction open. The queue works on such a pool
  today. The pool is set to roll back after its test query, to test
  with `Connection.isValid`, or to `READ COMMITTED`. The provider does
  not roll back by itself: the open transaction can hold work of
  someone else.
- During a rolling deployment an instance of the old version can still
  exceed a limit; the bounds hold once all instances have the new one.
  Where the default is `SERIALIZABLE` they held before, and the mix of
  the two versions is what exceeds them. An update from 0.5 does not
  meet this: its workers are stopped first for the status model
  (`docs/upgrading.md`).
- A queue at `SERIALIZABLE` through a provider of the application can
  exceed a limit or a rate beside a queue at `READ COMMITTED`. All
  queues on one table run at `READ COMMITTED`.
- One transaction more at the start of a worker, also with
  `DataSourceConnectionProvider`, whose answer is always
  `READ COMMITTED`. Louder: one `WARN`
  line per start of a worker whose provider uses another level.
- Public API added: `TaskStore.readIsolationLevel` with a default, so
  a store of an application compiles unchanged and is not checked.
  Nothing is removed.
- ADR 0017, ADR 0040, ADR 0053 and ADR 0059 get a note. Documents: the
  requirement in `docs/guide.md` beside the clocks of several
  instances, providers of an application there and in
  `docs/spring.md`, the KDoc of `ConnectionProvider`, the changelog.

## Decisions taken with the acceptance (2026-12-26)

All as proposed.

1. `DataSourceConnectionProvider` sets the level.
2. It does so with `SET TRANSACTION` in every transaction.
3. `DataSourceConnectionProvider` has no way to keep another level; an
   application that needs one writes a provider.
4. A worker at another level logs one warning at its start and runs.
5. `SERIALIZABLE` gives the warning as well, with its own text.
6. The seam is `TaskStore.readIsolationLevel`, with the constants of
   `java.sql.Connection`.

## Noted during implementation

Decided without asking:

- The check is the internal class `IsolationLevelCheck`; its logger has
  the same name. It runs after the first comparison of the clocks
  (ADR 0058) and before the schedule check of the start.
- The statement runs inside the block that rolls back, so a refused
  statement ends the transaction as any other failure does.
- The test fixture `SessionDefaultDataSource` hands out connections with
  another session default; the tests of `pendenz-spring` use it as well.

Different from the text above:

- **The test with two queues that check one schedule was not written.**
  Without the level the second check fails in the log and one occurrence
  exists all the same, so the state a test can read does not differ.
- The test of a restart beside the pass uses a queue whose types have no
  retention. With one, the statement of the retention waited for the
  table first, and the pass began after the restart had committed.

Counter-check: with the statement left out of the provider and the check
left out of the worker, 13 of the 17 new cases fail, a parameterised
test counted once per value. The four that pass hold behaviour that has
not changed: the connection has its own level after the transaction,
`runPending` and `runMaintenance` do not read the level, and the two
cases of a joined Spring transaction.

Not done: the texts of the warning have no test, as decided above.

## Noted in the review of the implementation (2026-12-26)

No place was found where the code differs from the decision. Measured
with throwaway tests against PostgreSQL 17:

- **The cancel of a cycle can miss a restarted task** in a transaction
  the library does not open. A restart holds the row of the cycle
  without writing it; the cancel waits for the row and then moves the
  tasks of its older snapshot. At `REPEATABLE READ` and `SERIALIZABLE`
  the cycle was `CANCELLED` and the restarted task `PENDING`, for the
  generated function `_cancel` in such a session and for
  `cycles.cancel` in a joined transaction; at `READ COMMITTED` both
  were `CANCELLED`. The case is older than this decision. It is
  documented as a limit in the guide and the SQL recipes, and no
  mechanism was added.
- **HikariCP** at `REPEATABLE READ`, by its own setting and by the
  default of the session, with auto-commit on and off, with and without
  `connectionTestQuery` and `isolateInternalQueries`: the transactions
  run at `READ COMMITTED` and the connections keep their level. One
  combination fails at every operation: the level as the default of the
  session, auto-commit off, a `connectionTestQuery` and
  `isolateInternalQueries` off. With the level set on the pool, that
  combination already fails when the pool is created.
- **A provider that wraps `DataSourceConnectionProvider`** and calls
  `Connection.setTransactionIsolation` in the block gets an exception
  of the driver, because the transaction has begun. `SET TRANSACTION`
  in the same place is accepted.

Fixed: the KDoc of both providers and the changelog name the last case
and the level a provider needs; a test for a store that names no level,
which the list above asks for, was missing; the text on the delay of a
start named one wait where there are two.

## Noted in the general review of the diff (2026-12-26)

Two findings, both reproduced against PostgreSQL 17 with throwaway
tests.

- **Mixed levels exceed limits and rates.** The measurement before the
  decision had all queues at one level. Two queues with a type each on
  one resource, a limit of 1 and in a second run a rate of 1; the second
  queue waits for the claim lock while the first commits its claim:

  | First queue | Second queue | The second claims |
  |---|---|---|
  | `READ COMMITTED` | `READ COMMITTED` | nothing |
  | `SERIALIZABLE` | `SERIALIZABLE` | nothing, serialization failure |
  | `READ COMMITTED` | `SERIALIZABLE` | a task beyond the bound |
  | `SERIALIZABLE` | `READ COMMITTED` | nothing |

  PostgreSQL finds conflicts only among transactions at `SERIALIZABLE`.
  Before this decision a database with that default had all queues of
  `dataSource(...)` and of a provider without a level of its own at one
  level. The warning for `SERIALIZABLE`, the guide, the changelog and
  the consequences above name it now, and a test holds that a queue at
  `READ COMMITTED` keeps the limit beside one at `SERIALIZABLE`. No
  mechanism was added.
- **`Connection.setReadOnly` in the block of a wrapping provider
  throws**, for the same reason as `setTransactionIsolation`. The KDoc
  and the changelog named only the latter. `SET TRANSACTION READ ONLY`
  is accepted there.

Note of 2026-12-28: for the transactions of a worker the first statement
also sets time limits, in the same round trip
([ADR 0084](0084-the-time-limit-of-a-workers-transaction.md)).
