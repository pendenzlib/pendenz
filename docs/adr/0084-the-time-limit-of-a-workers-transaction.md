# The time limit of a worker's transaction

- Status: proposed
- Date: 2026-12-28

## Context

A worker sets no time limit for its own statements. It waits for each
answer of the database for as long as the driver does, and the
PostgreSQL driver waits without a limit unless the application sets
`socketTimeout`. Two situations follow from that:

- **A connection goes silent.** A firewall or a host between the two
  drops the connection without closing it. The poll that waits on it
  never returns, and the worker claims nothing more. It neither fails
  nor logs. `getWorkerStates()` shows the open poll (ADR 0079), and
  nothing in the worker acts on it.
- **The host of a worker disappears during a poll.** With resource
  limits the poll holds the claim lock, an advisory lock, until its
  transaction ends (ADR 0017). The server keeps the session until it
  notices, and every other worker of the table waits for the lock.

The other steps of a worker have the same property. Read from the code:

| Step | What a silent connection does today |
|---|---|
| poll, with its repair passes (ADR 0049, ADR 0050) | the worker claims nothing more |
| heartbeat | the lock is not renewed again and expires; the handler is not cancelled |
| write of an outcome, release of a claim | the slot of the task stays taken; a stop waits for it |
| comparison of the clocks, check of the isolation level, schedules at the start | the worker does not begin to poll |
| maintenance sweep | no schedule check and no retention on this worker |
| pass for cycles | no cycle is finished, planned or started by this worker |

The guide describes `socketTimeout` and
`idle_in_transaction_session_timeout` as settings of the application.
An application that has not read that section has neither.

### Measured before the decision

Measured on 2026-12-28 against PostgreSQL 17 through Testcontainers,
with throwaway tests. A proxy between the driver and the server goes
silent on open connections and forwards new ones.

**Today.** The worker of a queue with `dataSource(...)` and no
`socketTimeout`, silent during a poll: a task enqueued afterwards had
not run after 30 s. A worker stopped during such a poll had not ended
after 8 s, when the test gave up. While another session held the claim
lock, two workers claimed nothing for the 8 s of the test, and a task
ran 20 ms after the lock was released.

**A limit on the client alone**, `Connection.setNetworkTimeout`, leaves
the sessions on the server. Ten transactions one after the other that
waited for a held advisory lock, given up by the client after 300 ms
each:

| Limit | Error at the client | Connection | Sessions still waiting on the server |
|---|---|---|---|
| network limit alone | `08006` | closed | 10 |
| `statement_timeout` 300 ms, network limit 600 ms | `57014` | usable | 0 |

**A holder that goes silent** with the claim lock: without a limit on
the server the next transaction had not got the lock after 8 s. With
`idle_in_transaction_session_timeout` at 2 s in the transaction of the
holder it got the lock after 2.0 s.

**A silent connection with a network limit** of 1 s: the statement
failed after 1.0 s with `08006`. The rollback failed at once with
`08003`, and the connection was closed. When only the answer to the
`COMMIT` was lost, the client saw `08006` and the row was committed.

**A worker** whose `ConnectionProvider` sets both limits, 3 s on the
server and 3.5 s on the network: the task enqueued after the silence ran
after 3.3 s. With 2 s and 2.5 s, a worker stopped during a silent poll
ended after 2.5 s.

**HikariCP** 7.1, pool of one: the network limit was back at its own
value after the connection was returned. After a connection had gone
silent in use, the next transaction ran after 46 ms on a new one. After
an idle connection had gone silent, it ran after 5.1 s; the test of the
connection by the pool precedes it.

**The login is not covered.** Against a server that accepts the
connection and never answers, `DataSource.getConnection()` of the driver
had not returned after 12 s. With `loginTimeout=2` it failed after
2.0 s.

**Cost**, one open connection to a local server, a transaction of one
`SELECT 1`, median of 3,000, the variants in turn:

| First statement | Median |
|---|---|
| the isolation level, as today | 246 µs |
| with `SET LOCAL` of two settings | 269 µs |
| with `SET LOCAL` of two settings, and the network limit | 268 µs |
| with two settings that keep a smaller one, and the network limit | 336 µs |

The statement that keeps a smaller value was run in sessions with
`statement_timeout` at 0, 500 ms, 5 s, 2 min and 1 h and a limit of
20 s: it gave 20 s, 500 ms, 5 s, 20 s and 20 s, and each session had
its own value again after the commit.

Not measured: a pooler between the driver and the server, a statement of
the queue that takes longer than the proposed limit, the throughput of a
worker with the limits, and a host that is switched off. The proxy
stands for the last one.

## Decision

A transaction that a worker opens for itself has a time limit, a third
of the lock timeout and at least one second unless set. The server ends a statement or an idle
transaction that reaches it, and the client gives up one second later,
when no answer has come.

### The option

`WorkerOptions.transactionTimeout`, a `Duration`, null by default.

- Null means a third of `lockTimeout`, and at least one second: 20 s
  with the defaults, one second for a `lockTimeout` of 500 ms.
- Zero turns the limit off.
- Any other value is at least 1 ms and at most half of `lockTimeout`;
  the options refuse others when they are built.

The lower bound of the default keeps a short lock timeout, as tests use
it, from ending polls that are only slow for a moment. Below a
`lockTimeout` of three seconds it leaves less room for a second try.

A third leaves that room (derived, with the defaults). A
heartbeat that hangs fails 21 s after it began, and the next one begins
5 s later, 31 s after the last renewal of a lock that holds for 60 s. A
write of an outcome that hangs once is repeated, because its repeats
end at half the lock timeout (ADR 0048).

The value limits each statement and each pause between two statements,
not the sum of a transaction. A poll whose statements are all slow can
take longer than the limit.

### What is limited

- the poll, the pass that repairs a promotion and the pass that records
  expired locks;
- both heartbeats, the write of an outcome, the write of the row alone
  after it, and the release of a claim;
- what a worker does at its start: the settings declared in code, the
  comparison of the clocks, the isolation level, the schedules;
- every part of the maintenance sweep;
- the pass for cycles, except the start of a planned cycle.

`runPending` and `runMaintenance` take the same options and limit the
same steps.

Two transactions of a worker have no limit, because a query of the
application runs in them, whose duration the library cannot judge:

- the start of a planned cycle (ADR 0057);
- the write of an outcome with which a handler starts a cycle
  (ADR 0047).

### How the limit reaches the connection

`TaskStore` and `ConnectionProvider` each get an overload:

```kotlin
public suspend fun <T> runInTransaction(timeout: Duration, block: (Connection) -> T): T = runInTransaction(block)
```

The default ignores the limit, so a store or a provider of an
application compiles and works as before. `JdbcTaskStore` hands the
limit on. `DataSourceConnectionProvider` applies it, and so does
`SpringConnectionProvider` where it opens the transaction itself.

The provider does this, in this order:

1. It sets the network limit of the connection to the timeout plus one
   second with `Connection.setNetworkTimeout`, unless the connection has
   a smaller one. This sends nothing.
2. It extends the first statement of the transaction, which sets the
   isolation level (ADR 0080), by `statement_timeout` and
   `idle_in_transaction_session_timeout`, both for this transaction
   only. A smaller value of the session stays:

   ```sql
   SET TRANSACTION ISOLATION LEVEL READ COMMITTED;
   SELECT set_config('statement_timeout', least(nullif(extract(epoch from
              current_setting('statement_timeout')::interval) * 1000, 0), 20000)::bigint::text, true),
          set_config('idle_in_transaction_session_timeout', least(nullif(extract(epoch from
              current_setting('idle_in_transaction_session_timeout')::interval) * 1000, 0), 20000)::bigint::text, true);
   ```

   Both go to the server in one round trip, as the first does today.
3. It runs the block and commits.
4. It puts the network limit back to what it was. That fails on a
   connection the driver has closed, and the failure is ignored.

A driver or a wrapper that answers `setNetworkTimeout` with
`SQLFeatureNotSupportedException` does not fail the transaction. The
limit on the server still applies, and the provider logs one line at
`WARN` in its lifetime.

### What happens at the limit

The step fails as it does today for any other error of the database, and
no new handling is added:

- **The database answers** with `57014`: the transaction is rolled back
  and the connection goes back to its pool. A promotion that is ended
  this way is repeated in halves (ADR 0050).
- **No answer comes**: the driver closes the connection and throws with
  a state of class `08`. A pool replaces the connection.
- **The poll** is logged at `ERROR` at most once per
  `failureLogInterval` (ADR 0065) and repeated after `pollInterval`.
  `openPollDuration` goes on growing until a poll succeeds.
- **A heartbeat** is logged at `WARN` and repeated after
  `heartbeatInterval`.
- **An outcome** is written again for up to half the lock timeout, then
  the row alone (ADR 0048). Neither state is a refusal, so
  `refusedWriteRetryPeriod` does not end the repeats.

When the answer to a commit is lost, the client cannot tell whether it
took place. Today a connection that breaks at that moment has the same
effect. Read from the code:

- A claim that was committed leaves its tasks `RUNNING` with no handler.
  Their locks expire, and each counts a failed attempt.
- An outcome that was committed is found with another version by the
  repeat. Nothing is written twice; the worker logs that the outcome was
  dropped and calls `onOutcomeDropped`, although it is in the row.

### What stays as it is

- **Calls of the application**: `enqueue`, the operator calls, the reads
  and `cycles.start` have no limit of the library. They run while a
  request of the application waits, and the application limits them.
- **A transaction the provider joins** keeps the settings of the
  application, also for `runPending` inside it.
- **The opening of a connection** belongs to the `DataSource`. A login
  that is never answered still blocks the step. `loginTimeout` of the
  driver, or the connection timeout of a pool, limits it; the guide
  names it beside `socketTimeout`.
- **The listener of `PostgresNotifyWorkerWakeUpStrategy`** checks its
  connection itself (ADR 0014).
- **A session that holds the claim lock without being a worker's**, a
  console for example, is not ended. The polls that wait for it fail at
  the limit and are repeated.
- **The in-memory store** waits for no server and ignores the limit. Its
  transactions behave the same with it and without it.

### Tests

Against PostgreSQL, through a proxy that goes silent:

- silent during a poll: a task enqueued afterwards runs;
- silent during a heartbeat: the lock is renewed and the task runs once;
- silent during the write of an outcome: the task ends `SUCCEEDED` and
  its handler ran once;
- silent during a part of the sweep: the next sweep removes an expired
  row;
- a worker stopped during a silent poll ends.

Against PostgreSQL, without the proxy:

- a session holds the claim lock for several limits: no session of the
  worker is left waiting on the server, and a task runs after the
  release;
- a transaction of the provider stays idle beyond its limit with the
  claim lock: another worker claims;
- a planned cycle and a cycle started by a handler, each with a query
  that takes longer than the limit: both start;
- `DataSourceConnectionProvider`: the limit inside the transaction,
  smaller settings of the session and of the connection kept, and both
  as before afterwards; a connection that refuses `setNetworkTimeout`
  runs the block;
- `SpringConnectionProvider`: the same outside a transaction; inside one
  the settings stay.

Without a database:

- `WorkerOptions`: the default follows `lockTimeout` and stays at one
  second below three seconds of it, zero is accepted,
  half the lock timeout is accepted and a value above it refused, on the
  builder as well;
- a store that does not override the overload runs a worker as before;
- the contract test of both stores: the overload commits, and rolls back
  when the block throws.

## Rejected alternatives

- **Leave it to the application and document it**, as the guide does
  today. It costs nothing at runtime. A worker without `socketTimeout`
  hangs without a line in the log, and `socketTimeout` alone leaves the
  sessions on the server that the measurement shows.
- **The network limit alone.** One call per transaction and no change of
  the statement. While a lock on the table or the claim lock is held,
  each repeated poll leaves a session waiting, at 20 s three a minute
  and worker (derived), until the connections of the server are used up.
- **The limits of the server alone.** They end a wait for a lock and a
  slow statement. An answer that never arrives still blocks the client.
- **`lock_timeout` in place of `statement_timeout`.** It ends the wait
  for a lock and not a slow statement. The client would give up on such a
  statement while the server goes on with it.
- **`transaction_timeout`.** One setting for the whole transaction in
  place of two. PostgreSQL has it from version 17 on, and the library
  supports 15 and 16.
- **A coroutine timeout around the step.** It cancels the coroutine and
  not the thread that waits in the driver. The step would return only
  when the driver does.
- **`Connection.abort` from a watching thread.** It frees the client. It
  needs a thread or a timer per transaction and leaves the session on
  the server, as the network limit does.
- **A limit for every transaction of the provider**, as a parameter of
  its constructor. No overload on two interfaces. It would end the query
  of a cycle and calls of the application, which the provider cannot
  tell from a poll.

## Consequences

- A worker with `dataSource(...)` or `SpringConnectionProvider` claims
  again after a silent connection, 21 s and a poll interval later with
  the defaults, provided that a new connection can be opened (derived).
- Workers that wait for the claim lock of a host that disappeared get it
  after 20 s with the defaults, in place of the time the server needs to
  notice (derived).
- A stop can take longer than `shutdownTimeout` by the time a write of
  an outcome takes at its limits. With the defaults that is about 63 s
  (derived: two tries of 21 s and the write of the row alone). Today it
  has no bound.
- **A step whose statement takes longer than the limit now fails each
  time.** A poll that needs 25 s, on a table without the generated
  indexes for example, claims today and would claim nothing, with an
  entry at `ERROR`. The application adds the index, or sets
  `transactionTimeout` to zero. ADR 0050 measured 85 ms for a
  promotion of 10,000 tasks on a table with the indexes.
- A change of the table that holds its lock for longer than the limit
  makes polls, heartbeats and outcomes fail and repeat where they wait
  today. The locks of running tasks are not renewed in either case.
- Every limited transaction costs 90 µs more on a local server, 22 µs
  if smaller settings were not kept, and no further round trip.
- Louder: polls and heartbeats that hang today log their failure.
- A provider of an application has no limit until it implements the
  overload.
- A database behind a dialect of an application that does not know the
  two settings refuses the transactions of a worker with
  `DataSourceConnectionProvider`. With the option at zero they run as
  today.
- Public API added: `WorkerOptions.transactionTimeout` with its builder
  setter, and one overload each on `TaskStore` and `ConnectionProvider`.
  With Spring Boot the key is `pendenz.worker.transaction-timeout`.
  Nothing is removed.
- ADR 0017, ADR 0048 and ADR 0080 get a note. Documents: the table of
  worker options and "When the database does not answer" in
  `docs/guide.md`, the stop of a worker in `docs/concepts.md`,
  `docs/spring.md`, the KDoc of both interfaces, the changelog.

## Open decisions

Each with the proposal this draft follows.

1. **Whether the library limits its own transactions**: yes, by default
   (proposed); off by default; only documented.
2. **Where the limit acts**: on the server and on the network
   (proposed); on one of the two.
3. **The default**: a third of `lockTimeout`, at least one second
   (proposed); a third without a lower bound; a fixed duration such as
   30 s, which does not follow a short lock timeout.
4. **The upper bound**: half of `lockTimeout`, and zero for off
   (proposed); no upper bound, which allows a poll of several minutes
   and gives up the second try of a heartbeat.
5. **A smaller setting of the session**: is kept, for 68 µs per
   transaction (proposed); is overwritten by `SET LOCAL`.
6. **The maintenance sweep and the pass for cycles**: the same limit as
   the poll (proposed); no limit; an option of their own.
7. **A driver without a network limit**: one `WARN`, and the
   transaction runs (proposed); the transaction fails.
8. **The names**: `transactionTimeout` and an overload of
   `runInTransaction` (proposed); `databaseTimeout`; a function of its
   own such as `runInLimitedTransaction`.
