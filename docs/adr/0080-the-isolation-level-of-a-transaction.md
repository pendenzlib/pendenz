# The isolation level of a transaction

- Status: proposed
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
statement (1,365 to 1,518) and 1,321 with it (1,265 to 1,467).

With the statement in front, `Connection.getTransactionIsolation`
returns `READ COMMITTED` inside the transaction and the session's level
in the next one. After a query PostgreSQL refuses the statement in a
`REPEATABLE READ` transaction and accepts it in a `READ COMMITTED`
one.

Not measured: a server across a network, a pool such as HikariCP, and
two occurrences of one schedule for different fire times.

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
  the worker's id and the level. For `REPEATABLE READ` it says that
  limits and rates can be exceeded, for `SERIALIZABLE` that polls can
  fail with a serialization failure and are tried again.
- `READ UNCOMMITTED` gives no warning: PostgreSQL treats it as
  `READ COMMITTED`.
- A check that fails is logged at `DEBUG`, and the worker goes on.
  A database that does not answer delays the start once by the
  timeout of its connection.
- `runPending` and `runMaintenance` do not check. Each call would
  warn again, as for the clocks in ADR 0058.

### What stays as it is

- **A joined transaction keeps the level of the application.**
  PostgreSQL refuses the change after the first query, and the level
  is the application's choice. An `enqueue` under `REPEATABLE READ`
  whose idempotency key another transaction has committed since the
  snapshot fails with a serialization failure and does not return the
  id of that task (derived from the measured statements).
- `runPending` and `runMaintenance` inside a Spring transaction of
  `REPEATABLE READ` can still exceed a limit or a rate, and nothing
  warns.
- A provider of an application at `REPEATABLE READ` can still exceed
  limits and rates; its workers warn.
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
- `DataSourceConnectionProvider`: the level inside `runInTransaction`
  and `runInReadTransaction` is `READ COMMITTED`; afterwards the
  connection has the level it came with. The same for sessions that
  default to `SERIALIZABLE`.
- `SpringConnectionProvider`: outside a transaction the level is
  `READ COMMITTED`; inside a Spring transaction of `REPEATABLE READ`
  an enqueue joins and the level stays.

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
- **Refuse to start at another level.** An application at
  `REPEATABLE READ` without limits and rates runs correctly as far as
  measured, and one at `SERIALIZABLE` keeps both bounds.

## Consequences

- Limits and rates hold for a queue built with `dataSource(...)` and
  for the workers of `SpringConnectionProvider`, whatever the default
  level of the pool or the database is.
- Every transaction of such a queue takes one round trip more. On a
  local server that was 80 µs, and about 5 % fewer empty tasks per
  second, with overlapping runs. Across a network it is the round trip
  time per transaction, which counts most for handlers that take a few
  milliseconds.
- An application that set its pool to `SERIALIZABLE` or
  `REPEATABLE READ` on purpose gets `READ COMMITTED` for the queue's
  own transactions, the query of a cycle source included. A provider
  of its own keeps the other level, with a warning per worker.
- A database behind an application's own dialect that does not know
  the statement refuses every transaction of
  `DataSourceConnectionProvider`. Such an application writes a
  provider.
- A data source that hands out a connection inside a running
  transaction above `READ COMMITTED` now fails with the message of the
  database.
- During a rolling deployment an instance of the old version can still
  exceed a limit; the bounds hold once all instances have the new one.
- One transaction more at the start of a worker. Louder: one `WARN`
  line per start of a worker whose provider uses another level.
- Public API added: `TaskStore.readIsolationLevel` with a default, so
  a store of an application compiles unchanged and is not checked.
  Nothing is removed.
- ADR 0017, ADR 0040 and ADR 0059 get a note. Documents: the
  requirement in `docs/guide.md` beside the clocks of several
  instances, providers of an application there and in
  `docs/spring.md`, the KDoc of `ConnectionProvider`, the changelog.

## Open decisions

Each with the proposal this draft follows.

1. Who ensures the level: `DataSourceConnectionProvider` sets it
   (proposed); a check alone; a sentence in the documentation alone.
2. How it is set: `SET TRANSACTION` in every transaction (proposed);
   `Connection.setTransactionIsolation` with a reset; only where the
   first transaction of the provider found another level.
3. A way to keep another level with `DataSourceConnectionProvider`:
   none, a provider of the application does it (proposed); a
   constructor parameter with the level.
4. What a worker does at another level: one warning at its start
   (proposed); refuse to start; nothing.
5. `SERIALIZABLE` gives the warning as well, with its own text
   (proposed); only `REPEATABLE READ` does.
6. The seam is `TaskStore.readIsolationLevel`, with the constants of
   `java.sql.Connection` (proposed); an enum of the library; a
   statement of the dialect.
