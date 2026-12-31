# The time limit of a worker's transaction

- Status: accepted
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

**The idle limit** ends the session: after a pause beyond it the next
statement failed with `25P03`, and the connection was closed.

**Cost**, one open connection to a local server, a transaction of one
`SELECT 1`, median of 3,000, the variants in turn. All but the first
also set the network limit:

| First statement | Median |
|---|---|
| the isolation level, as today | 257 µs |
| with `SET LOCAL` of the three settings below | 294 µs |
| with the three settings, a smaller one of the session kept | 443 µs |

### Measured in the review

Measured on 2026-12-28 in the same way, the rules below with a prototype
of them in the worker and in `DataSourceConnectionProvider`. One run per
case.

**A lock on the table is not a failure of a row.** `CREATE INDEX` takes a
`SHARE` lock, under which due tasks can be read and not promoted. 1,000
due tasks, the lock held for 12 s:

| Limit | After the release |
|---|---|
| none | all promoted after 68 ms |
| `statement_timeout` 500 ms | 7 still `SCHEDULED` after 6 s, set aside for a minute by the repair pass of ADR 0050 |
| with `lock_timeout` 450 ms, and `55P03` not taken for a failure of a row | all promoted after 40 ms |

The same lock for 3.3 s while a handler ends, `lockTimeout` 4 s, a limit
of 1 s:

| Limit | Runs of the handler | Attempts |
|---|---|---|
| none | 1 | 1 |
| `statement_timeout` alone | 2 | 2 |
| with `lock_timeout`, the write repeated after `55P03` | 1 | 1 |

In the second row the repeats of the write ended at half the lock
timeout, and the worker recorded a failed attempt for a handler that had
succeeded (ADR 0048).

**The start.** The table of the limits locked for 2 s while a worker
started, with a limit of 500 ms for the insert of the declared limits:
the worker ended with `57014` and ran nothing. Without a limit it ran its
task after the release.

**Which limit ends a wait for a lock**, with a limit of 1 s:

| `statement_timeout` / `lock_timeout` of the session | In the transaction | Ends with |
|---|---|---|
| 0 / 0 | 1 s / 900 ms | `55P03` after 902 ms |
| 300 ms / 0 | 300 ms / 270 ms | `55P03` after 272 ms |
| 0 / 200 ms | 1 s / 200 ms | `55P03` after 200 ms |
| 1 h / 1 h | 1 s / 900 ms | `55P03` after 900 ms |

**The way through a wrapper.** A provider written as
`ConnectionProvider by inner` that overrides `runInTransaction`: a new
overload with a default goes to `inner` and passes the override by
(shown with an interface of the same form). With the limit in the
coroutine context, the override ran and the limit was in effect, also in
`runInReadTransaction`.

**A trigger that waits for a lock for one row**, held for 6 s: no other
task ran meanwhile, with and without the limits.

Not measured: the rule for `25P03`, a pooler between the driver and the server, a statement of
the queue that takes longer than the proposed limit, the throughput of a
worker with the limits, and a host that is switched off. The proxy
stands for the last one.

## Decision

A transaction that a worker opens for itself has a time limit, a third
of the lock timeout unless set. The server ends a wait for a lock, a
statement or an idle transaction that reaches it, and the client gives
up one second later, when no answer has come. A wait for a lock that ends
this way is not taken for a failure of the rows in the transaction.

### The option

`WorkerOptions.transactionTimeout`, a `Duration`, null by default.

- Null means a third of `lockTimeout`: 20 s with the defaults. It is at
  least one second, and never more than half of `lockTimeout`: 1 s for a
  `lockTimeout` of 2.5 s, 250 ms for one of 500 ms.
- Zero turns the limit off.
- Any other value is at least 1 ms and at most half of `lockTimeout`;
  the options refuse others when they are built.

A third leaves room for a second try (derived, with the defaults). A
heartbeat that hangs fails 21 s after it began, and the next one begins
5 s later, 31 s after the last renewal of a lock that holds for 60 s. A
write of an outcome that hangs once is repeated, because its repeats
end at half the lock timeout (ADR 0048). The second of the default keeps
a short lock timeout, as tests use it, from ending polls that are only
slow for a moment; below three seconds it leaves less of that room.

The value limits each statement and each pause between two statements,
not the sum of a transaction. A poll whose statements are all slow can
take longer than the limit.

### What is limited

- the poll, the pass that repairs a promotion and the pass that records
  expired locks;
- both heartbeats, the write of an outcome, the write of the row alone
  after it, and the release of a claim;
- the comparison of the clocks, the check of the isolation level and the
  schedules at the start of a worker;
- every part of the maintenance sweep;
- the pass for cycles, except the start of a planned cycle.

`runPending` and `runMaintenance` take the same options and limit the
same steps.

Three steps of a worker have no limit. In the first two runs a
query of the application, whose duration the library cannot judge:

- the start of a planned cycle (ADR 0057);
- the write of an outcome with which a handler starts a cycle
  (ADR 0047);
- the insert of the limits, rates and recurrences declared in code, at
  the start. A failure there ends the worker today, and the lifecycle of
  `pendenz-spring-boot` does not start it again. With a limit, a table
  that is locked for a while would end the worker.

Other code of the application does run in limited transactions: a
`ClaimStrategy` in the poll, a retry policy where an expired lock is
recorded. A pause in it counts towards the idle limit.

### How the limit reaches the connection

The worker puts the limit into the coroutine context of the one call:

```kotlin
public class TransactionTimeLimit(public val duration: Duration) :
    AbstractCoroutineContextElement(TransactionTimeLimit) {
    public companion object Key : CoroutineContext.Key<TransactionTimeLimit>
}
```

`runInTransaction` and `runInReadTransaction` keep their signatures. The
element is set around the call and not around the worker, so a handler
and what it calls do not see it. A store or a provider that wraps another
one passes it on without doing anything.

`DataSourceConnectionProvider` reads the element and applies it, and
`SpringConnectionProvider` does where it opens the transaction itself. A
provider of an application can read it; one that does not works as
before, without a limit. `BlockingConnectionProvider` of the Java facade
has no coroutine context and does not see it. Its KDoc says so, and that
the provider sets limits of its own.

The provider does this, in this order:

1. It sets the network limit of the connection to the timeout plus one
   second with `Connection.setNetworkTimeout`, unless the connection has
   a smaller one. This sends nothing.
2. It extends the first statement of the transaction, which sets the
   isolation level (ADR 0080), by three settings that hold for this
   transaction only:

   | Setting | Value |
   |---|---|
   | `statement_timeout` | the limit |
   | `idle_in_transaction_session_timeout` | the limit |
   | `lock_timeout` | half of the `statement_timeout` in effect (nine tenths until the general review, see the end) |

   A smaller value of the session stays, for each of the three:

   ```sql
   SET TRANSACTION ISOLATION LEVEL READ COMMITTED;
   SELECT set_config('statement_timeout', s::bigint::text, true),
          set_config('idle_in_transaction_session_timeout', i::bigint::text, true),
          set_config('lock_timeout', least(l, greatest(s * 0.9, 1))::bigint::text, true)
   FROM (SELECT
       least(nullif(extract(epoch from
           current_setting('statement_timeout')::interval) * 1000, 0), 20000) AS s,
       least(nullif(extract(epoch from
           current_setting('idle_in_transaction_session_timeout')::interval) * 1000, 0), 20000) AS i,
       nullif(extract(epoch from
           current_setting('lock_timeout')::interval) * 1000, 0) AS l) AS own;
   ```

   Both statements go to the server in one round trip, as the first does
   today. `lock_timeout` is the smaller one so that a wait for a lock
   ends with a state of its own, `55P03`, and not with that of a slow
   statement.
3. It runs the block and commits.
4. It puts the network limit back to what it was. That fails on a
   connection the driver has closed, and the failure is ignored.

A driver or a wrapper that answers `setNetworkTimeout` with
`SQLFeatureNotSupportedException` does not fail the transaction. The
limit on the server still applies, and the provider logs one line at
`WARN` in its lifetime.

### What happens at the limit

- **A wait for a lock ends** with `55P03`: the transaction is rolled back
  and the connection goes back to its pool. What the worker does next is
  below.
- **A slow statement ends** with `57014`, and the connection goes back
  as well. The step fails as it does today at a `statement_timeout` of
  the application: a promotion is repeated in halves (ADR 0050).
- **An idle transaction ends** with its session, and the next statement
  fails with `25P03`. A pool replaces the connection.
- **No answer comes**: the driver closes the connection and throws with
  a state of class `08`. A pool replaces the connection.
- **The poll** is logged at `ERROR` at most once per
  `failureLogInterval` (ADR 0065) and repeated after `pollInterval`.
  `openPollDuration` goes on growing until a poll succeeds.
- **A heartbeat** is logged at `WARN` and repeated after
  `heartbeatInterval`.
- **An outcome** is written again for up to half the lock timeout, then
  the row alone (ADR 0048), unless it waited for a lock. None of the
  states is a refusal, so `refusedWriteRetryPeriod` does not end the
  repeats.

### A wait for a lock is no failure of a row

Today every answer of the database with an SQL state outside class `08`
counts as one that can come from the row. For `55P03` and `25P03` that
no longer holds:

- **The poll** fails without a pass. No task is set aside and no expired
  lock is tried one by one (this changes ADR 0049 and ADR 0050).
- **A pass that is under way** ends, as it does when the database does
  not answer.
- **An outcome** that failed with `55P03` is written again for as long as
  it fails with it, with the pauses of ADR 0048, at most 5 s. Half the
  lock timeout ends the repeats only after another failure (this changes
  ADR 0048). Today the write waits for the lock just as long.
- **The row alone**, written after another failure, has one try as today.
- **The release of a claim** when a worker stops is repeated like an
  outcome (added after the general review, see the end).

This also holds for a `lock_timeout` the application has set itself.

Narrowed on 2026-12-28: only for a wait that reached its limit, not for a
`55P03` that comes at once. See "Noted in the review of the
implementation".

### A commit without an answer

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
- **A lock that is held** still stops what needs it: a table lock the
  polls and the outcomes, a lock that a trigger waits for the poll that
  promotes the row. The worker goes on once it is released.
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
- the table under a `SHARE` lock for several limits: after the release
  every due task runs, none waits for the end of a time aside, and an
  expired lock is recorded;
- the same lock while a handler ends, for longer than half the lock
  timeout: the task ends `SUCCEEDED` with one attempt;
- a promotion and an outcome that a trigger ends with `57014`: halves and
  the row alone, as today;
- the limit table locked for longer than the limit at the start: the
  worker runs its task after the release;
- a provider written with `by` that overrides `runInTransaction`: its
  override runs in the poll of a worker, and the limit is in effect;
- a transaction that a handler opens has no limit;
- a transaction of the provider stays idle beyond its limit with the
  claim lock: another worker claims;
- a planned cycle and a cycle started by a handler, each with a query
  that takes longer than the limit: both start;
- `DataSourceConnectionProvider`: the limit inside the transaction,
  also in `runInReadTransaction`, smaller settings of the session and of
  the connection kept, a wait for a lock that ends with `55P03`, and all
  as before afterwards; a connection that refuses `setNetworkTimeout`
  runs the block;
- `SpringConnectionProvider`: the same outside a transaction; inside one
  the settings stay.

Without a database:

- `WorkerOptions`: the default is a third of `lockTimeout`, one second at
  2.5 s and half of it at 500 ms; zero is accepted, half the lock timeout
  is accepted and a value above it refused, on the builder as well;
- a store that ignores the element runs a worker as before, the in-memory
  store among them;
- a Java provider runs a worker as before.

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
- **`statement_timeout` without `lock_timeout`.** One setting less. A
  wait for a lock then has the state of a slow statement, and the
  measurement shows healthy tasks set aside and a handler that ran twice.
- **An overload of `runInTransaction` with the limit** on `TaskStore` and
  `ConnectionProvider`. The limit is visible in the signature. A wrapper
  of an application written with `by` is passed by without a sign, and
  `runInReadTransaction` needs an overload as well.
- **Ending the repeats of an outcome behind a lock** at the lock timeout.
  It bounds a stop. The success of the handler is then lost, and the
  handler runs again.
- **`lock_timeout` in place of `statement_timeout`.** It ends the wait
  for a lock and not a slow statement. The client would give up on such a
  statement while the server goes on with it.
- **`transaction_timeout`.** One setting for the whole transaction in
  place of three. PostgreSQL has it from version 17 on, and the library
  supports 15 and 16.
- **A coroutine timeout around the step.** It cancels the coroutine and
  not the thread that waits in the driver. The step would return only
  when the driver does.
- **`Connection.abort` from a watching thread.** It frees the client. It
  needs a thread or a timer per transaction and leaves the session on
  the server, as the network limit does.
- **A limit for every transaction of the provider**, as a parameter of
  its constructor. No element in the context. It would end the query
  of a cycle and calls of the application, which the provider cannot
  tell from a poll.

## Consequences

- A worker with `dataSource(...)` or `SpringConnectionProvider` claims
  again after a silent connection, 21 s and a poll interval later with
  the defaults, provided that a new connection can be opened (derived).
- Workers that wait for the claim lock of a host that disappeared get it
  after 20 s with the defaults, in place of the time the server needs to
  notice (derived).
- A stop during a silent connection can take longer than
  `shutdownTimeout` by the time a write of an outcome takes at its
  limits. With the defaults that is about 63 s (derived: two tries of
  21 s and the write of the row alone), and 21 s more for the next
  occurrence of a schedule. Today it has no bound.
- A stop still has no bound while a lock on the table is held, during the
  start of a planned cycle and during the write of an outcome that starts
  a cycle. On a silent connection the last two hang as today, and so does
  the insert of declared settings at the start.
- **A step whose statement takes longer than the limit now fails each
  time.** A poll that needs 25 s, on a table without the generated
  indexes for example, claims today and would claim nothing, with an
  entry at `ERROR`. The application adds the index, or sets
  `transactionTimeout` to zero. ADR 0050 measured 85 ms for a
  promotion of 10,000 tasks on a table with the indexes. An outcome with
  such a statement, in a trigger for example, is recorded as a failed
  attempt although the handler succeeded.
- A change of the table that holds its lock for longer than the limit
  makes polls, heartbeats and outcomes fail and repeat where they wait
  today. The locks of running tasks are not renewed in either case. After
  the release an outcome follows within its pause, at most 5 s later.
- A poll that fails behind the claim lock rolls its promotion back and
  repeats it, up to 10,000 rows each time (read from the code).
- An application with a `lock_timeout` of its own: a row whose promotion
  always reaches it, behind a trigger for example, is no longer set aside
  and fails every poll until the lock is released.
- Every limited transaction costs 186 µs more on a local server, 37 µs
  if smaller settings were not kept, and no further round trip.
- Louder: polls and heartbeats that hang today log their failure. An
  outcome behind a lock logs one `WARN` per try, about one in 20 s and
  task with the defaults.
- A provider of an application that opens its own connections, a Java
  provider included, has no limit until it sets one.
- A database behind a dialect of an application that does not know the
  settings refuses the transactions of a worker with
  `DataSourceConnectionProvider`. With the option at zero they run as
  today.
- Public API added: `WorkerOptions.transactionTimeout` with its builder
  setter, and `TransactionTimeLimit`. With Spring Boot the key is
  `pendenz.worker.transaction-timeout`. Nothing is removed, and no
  interface changes.
- ADR 0017, ADR 0048, ADR 0049, ADR 0050 and ADR 0080 get a note.
  Documents: the table of worker options and "When the database does not
  answer" in `docs/guide.md`, the stop of a worker in `docs/concepts.md`,
  `docs/spring.md`, the KDoc of `ConnectionProvider`, `TaskStore` and
  `BlockingConnectionProvider`, the changelog.

## Decisions taken with the acceptance (2026-12-28)

All as proposed.

1. The library limits the transactions of a worker, by default.
2. The limit acts on the server and on the network.
3. The default is a third of `lockTimeout`, the largest value half of it,
   and zero turns the limit off.
4. A smaller setting of the session is kept.
5. The sweep and the pass for cycles have the limit of the poll; the
   insert of declared settings has none.
6. A wait for a lock is no failure of a row. This changes ADR 0049 and
   ADR 0050.
7. An outcome behind a lock is written again until the lock is released.
   This changes ADR 0048.
8. The limit reaches the provider as the element `TransactionTimeLimit`
   of the coroutine context; the option is `transactionTimeout`.
9. A Java provider gets no limit, and its KDoc says so.
10. With a driver without a network limit the transaction runs, with one
    `WARN`.

## Noted during implementation

Different from the text above:

- **The limits are set with `SHOW` and `SET LOCAL`, not with
  `SELECT set_config(...)`.** The `SELECT` is a query, and after one
  PostgreSQL refuses `SET TRANSACTION ISOLATION LEVEL`. A provider that
  wraps `DataSourceConnectionProvider` and sets another level as its first
  statement, which ADR 0080 allows, failed at every poll; an existing
  test found it. The first round trip now sets the level, shows the
  three values of the session and sets the three limits. Where a value of
  the session is shorter, a second round trip sets the limits again with
  it. The values in effect are those of the decision.
- **The cost is lower.** Measured on 2026-12-28 against PostgreSQL 17, one
  connection, a transaction of one `SELECT 1` through the provider, median
  of 3,000: 304 µs without a limit, 379 µs with it, 477 µs where the
  session has a shorter `statement_timeout`. One worker with a
  parallelism of 8 and 2,000 tasks with an empty handler, five runs each:
  a median of 1,447 tasks per second without the limit (1,342 to 1,458)
  and 1,389 with it (1,360 to 1,442).
- **The contract test of the stores covers a transaction that commits,
  not one that throws.** The in-memory store has no rollback.

Decided without asking:

- `TimeLimitedTaskStore`, internal, wraps the store of the queue and sets
  the element around each call. The parts of a worker that also run a
  query of the application, `CyclePass` and `OutcomeWriter`, hold both
  stores.
- `ConnectionTimeLimiter`, internal, applies the limit to a connection.
- `RefusedWriteDetector.isDatabaseError` is now `isRowError`, because an
  answer with `55P03` or `25P03` is an error of the database and not of
  the row. `isLockWaitError` is new.
- `TransactionTimeLimit` refuses a duration of zero or less: no element
  means no limit.
- A limit beyond what an `integer` of milliseconds holds, about 24 days,
  is cut to it.

Counter-check: with the limit ignored in the provider 15 of the new tests
fail, with the rule for `55P03` left out 3, and with a limit for the steps
that have none 3, one of them an older test of a slow query. The test of
a connection with a shorter network timeout passes in each case; it holds
behaviour that has not changed.

## Noted in the review of the implementation (2026-12-28)

Found and fixed:

- **`55P03` does not always follow a wait.** A trigger of the application
  that takes a lock with `NOWAIT` gets it at once, and then the row can be
  the cause. With the rule as it was decided, one such row among four due
  ones kept all of them from running, and an outcome that met it stayed
  `RUNNING` and kept the worker from ending; before this ADR the other
  three ran and the outcome became `FAILED`. The rule now holds only when
  the transaction has lasted, from its start on, at least as long as the
  `lock_timeout` in effect in it, the library's or a shorter one of the
  session. Any other `55P03` is treated as before this ADR.
  `DataSourceConnectionProvider` knows that time and marks the exception
  of the database with a suppressed `LockWaitLimitException`; no state is
  kept between transactions.
- **The refresh of the backlog gauges had no limit.** The Spring Boot
  starter runs it beside the worker, and a stop waits for both, so a
  silent connection held the shutdown. The starter now gives it the limit
  of the worker, for which `WorkerOptions.transactionTimeLimit` is
  public. A backlog query that takes longer than the limit fails, and the
  gauges keep their last values.
- A connection the driver has closed no longer adds the log entry
  `could not restore auto-commit`.
- `ServerTimeoutConfig` is now `TransactionTimeoutConfig`: a reader who saw
  the name alone could not tell whether it is read from the server or
  imposed on it.

What stays:

- A transaction that did other work for as long as its `lock_timeout` and
  then gets a `55P03` at once is taken for one that waited. The next
  attempt decides anew.
- A provider that applies `TransactionTimeLimit` itself, or that sets a
  `lock_timeout` where the worker has no limit, does not mark the
  exception. Its `55P03` is treated as before this ADR.
- A row whose write waits for a lock up to the limit each time makes the
  poll fail until the lock is released, as decided.
- `PendenzMetrics.watchBacklog` called by the application has the limit
  only when the scope carries one, and the variant with an executor has
  none; `docs/metrics.md` says so.

Counter-check: against the code before these fixes, five of the six new
tests fail: a promotion, an expired lock and an outcome that answer
`55P03` at once, the refresh of the gauges on a silent connection, and the
log entry about auto-commit. The one of the outcome does not end there,
because the worker cannot be stopped, and was ended after 40 s. The sixth,
a session with a `lock_timeout` below the limit, passes in both; it holds
that the narrower rule still covers such a session.

## Noted in the general review (2026-12-28)

A review of the diff by a reader without this document found three cases.
Each was run against the code before and after this ADR.

- **A stopped worker did not give its tasks back.** The release of a claim
  had one try. With the table locked for longer than the limit, the task
  stayed `RUNNING` until its lock expired, which counts as a failed
  attempt; before, the release waited and the task became `PENDING`. The
  decision named the repeats of an outcome only. The release is now
  repeated in the same way, and the stop waits for it, as before this ADR.
  A release right after a claim that fails for another reason is logged.
  It used to be thrown, which ended a scope of the application that has a
  plain `Job`.
- **A wait for a lock could end as a slow statement.** `lock_timeout`
  counts from the begin of the wait and `statement_timeout` from the begin
  of the statement. With nine tenths of the limit for the wait, one that
  began after a tenth ended with `57014`: an outcome whose trigger worked
  for 0.5 s of a limit of 2 s and then waited was recorded as a failed
  attempt, although the handler had succeeded. A wait may now take half of
  the limit, 10 s with the defaults.
- **A wait for a lock used up the repeats after another failure.** The half
  of the lock timeout for which an outcome is repeated counted from the
  first try, so one deadlock after a long wait ended the repeats. This was
  so before this ADR as well. The time of the waits no longer counts.

A second review, of these fixes, found that the repeated release of tasks
claimed just before the stop ran ahead of the stop of the handlers. A lock
on one such row kept `shutdownTimeout` from beginning, and no handler was
stopped until the row was free, as it was before this ADR. The release now
runs beside the handlers. Measured with a `shutdownTimeout` of 200 ms: the
handler was stopped after 0.2 s, where it was still running after 5 s. The
worker itself ends only when the row is free.

`LockWaitRetryRunner` holds the repeats, for `OutcomeWriter`, `TaskRunner`
and `ClaimReleaseWriter`, which was split from `Worker`.

What stays:

- A statement that works or waits for other locks for more than half of
  the limit before a wait for a lock can still end with `57014`. The
  server does not say what a statement was doing at that moment, so it
  counts as a slow statement.
- A wait of more than half of the limit is given up and started again,
  behind the sessions that wait for the same lock by then. A write that
  is repeated logs one `WARN` per try, about one in 15 s with the
  defaults instead of one in 20 s.
- A `55P03` that comes at once is taken for a wait from half of the limit
  on, not from nine tenths on.

The numbers for `lock_timeout` under "Measured before the decision" are
those of nine tenths.

Counter-check: with the four changes taken back, the five new tests fail,
and so do the two that hold the value of `lock_timeout`. The test of
the second review fails with the release ahead of the stop.

Extended with ADR 0085 (2026-12-28): the read of a payload that the claim
left out is a transaction of the worker too. It has the limit, and one that
waited for a lock is repeated until the lock is released, as the write of
an outcome is.

Note of 2026-12-28: the insert of the limits, rates and recurrences
declared in code has the limit as well, since a failure of it no longer
ends the worker. This changes decision 5
([ADR 0086](0086-the-start-of-a-worker.md)).

## Amended on 2026-12-31: a timeout of the provider after the commit

"A commit without an answer" also describes a provider that puts a
`withTimeout` around its transaction. The timeout does not interrupt the
blocking driver, so the transaction can commit and the
`TimeoutCancellationException` follow. Since a `CancellationException`
that is not the worker's own is handled like any other failure of the
store, the worker writes the outcome again, finds the row with another
version and calls `onOutcomeDropped`, although the outcome is in the row.
Reproduced against PostgreSQL with a transaction that took longer than the
timeout. Nothing is written twice and the handler does not run again.
Before, the exception ended the run without a call of the listener.

The KDoc of `ConnectionProvider` and of `onOutcomeDropped` names the case.
