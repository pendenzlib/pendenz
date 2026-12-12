# The clocks of a worker and its database

- Status: accepted
- Date: 2026-12-07

## Context

Time in a queue comes from its `Clock`, `Clock.systemUTC()` unless the
builder is given another (principle 1). ADR 0027 decided that for the
lock: the claim and every heartbeat write `locked_until = now +
lockTimeout` with the clock of the worker that holds the lock, and
every worker compares the column with its own clock. It rejected the
database's `now()` because the in-memory store and the time-dependent
tests rely on the injected clock, and it left the rest to the hosts:

> Workers whose clocks differ by more than the lock timeout have the
> same problem now as before. Hosts are expected to run NTP.

Nothing checks that expectation. Several instances of an application
on one table each read their own host's clock, and a task that one of
them holds is judged by the others.

Read from the code, 2026-12-07:

- With the queue's clock: `created_at`, `finished_at`, `locked_until`,
  the run time of a retry, the comparison `run_at <= now` of the
  promotion and the claim, expired locks, the windows of resource
  rates, the end of resource blocks, and the fire times of schedules.
- With the database's `now()`: the generated operator functions
  (`_restart`, `_complete`, `_hold`, `_resume`, `_cancel` and the
  cancel of a cycle) and the `_stuck` view.
- The two meet in a row. `_restart` writes `run_at = LEAST(run_at,
  now())` with the database's time; a worker whose clock is behind
  the database by d claims that task d later. The `_stuck` view
  compares a `locked_until` a worker wrote with `now()`.

### Measured before the decision

Measured on 2026-12-07 against PostgreSQL 17 through Testcontainers,
with today's code and a throwaway test. Two queues on one table, each
with one worker: heartbeat 200 ms, lock timeout 2 s, so a lock that is
confirmed in time has at least 1.8 s left. One task whose handler
takes 4 s; a retry policy of three attempts. The first worker, the
owner, holds the task when the second starts. One queue runs on
`Clock.offset(Clock.systemUTC(), d)`. One run per case, read 9 s
after the start.

| Clock | Runs of the handler | At the same time | Row at the end |
|---|---|---|---|
| The other worker 1 s ahead | 1 | 1 | `SUCCEEDED`, 1 attempt |
| The other worker 1.7 s ahead | 1 | 1 | `SUCCEEDED`, 1 attempt |
| The other worker 2 s ahead | 2 | 2 | `SUCCEEDED`, 2 attempts |
| The other worker 3 s ahead | 2 | 2 | `SUCCEEDED`, 2 attempts |
| The owner 3 s behind | 2 | 2 | `SUCCEEDED`, 2 attempts |
| The other worker 3 s behind | 1 | 1 | `SUCCEEDED`, 1 attempt |

A worker whose clock is ahead of the lock's owner by more than
`lockTimeout - heartbeatInterval` records the live lock as expired
(ADR 0026) and the task is claimed again while its first run goes on.
The row ends `SUCCEEDED` with two attempts and no error text. With
the defaults, 5 s and 60 s, that is a difference of more than 55 s
(derived).

Not measured: the delay of a claim after `_restart` and the reading of
the `_stuck` view under a difference; both are read from the
statements above.

## Decision

A worker compares the clock of its queue with the time of the
database, at its start and then at the pace of its maintenance sweep,
and logs a warning when the difference is larger than a tolerance.
Time still comes from the `Clock`; nothing a worker writes or
compares changes.

### The comparison

- The worker reads its clock, asks the store for the database's time,
  and reads its clock again: `t0`, `D`, `t1`.
- The difference is what the three values **prove**: the clock is
  ahead by `t0 - D` when `D` is before `t0`, behind by `D - t1` when
  `D` is after `t1`, and equal otherwise. A slow answer of the
  database widens the span between `t0` and `t1` and so never shows
  as a difference.
- The two readings of the clock are cut to microseconds, which is
  what a `timestamptz` holds. A clock that reads nanoseconds would
  otherwise be up to a microsecond ahead of a database with the same
  time.
- **`TaskStore.databaseTime(tx): Instant?`** is the seam, with a
  default that returns null. The JDBC store runs the statement of its
  dialect, `SELECT clock_timestamp()` on PostgreSQL, which is the time
  of the call and not of the transaction's start. `SqlDialect` gets
  the statement with a default of null. The in-memory store, a store
  of an application and a dialect that give no time are not compared.
- **`Pendenz.clockDifference(): Duration?`** returns the difference:
  positive when the queue's clock is ahead, negative when it is
  behind, zero when the values prove none, null when the store gives
  no time. An application can show it or act on it.

### The tolerance

- **`WorkerOptions.clockTolerance: Duration?`**, null by default,
  which means a tenth of `lockTimeout`: 6 s with the defaults. A value
  given must not be negative.
- Two workers with the same options that both stay within the
  tolerance differ from each other by at most a fifth of the lock
  timeout. A live lock has at least `lockTimeout - heartbeatInterval`
  left, which is at least half the lock timeout, since `lockTimeout`
  is at least twice `heartbeatInterval`. The rest, three tenths of
  the lock timeout, is left for a heartbeat that comes late.

### When, and what is logged

- **The comparison is the worker's**, which lives long enough to
  know what it logged last: at the start of `runWorker`, before the
  first poll, and then each time its maintenance sweep is due. A
  worker with a `maintenanceInterval` of zero compares at its start
  only.
- **`runMaintenance` and `runPending` do not compare.** Each call
  builds its own sweep or worker and keeps nothing between calls, so
  an application that calls `runMaintenance` every minute would be
  warned every minute. It calls `clockDifference()` where it wants
  the value.
- A database that does not answer delays the start of the worker by
  the timeout of its connection, once; the first poll would wait for
  the same timeout.
- A difference beyond the tolerance is logged at `WARN` with the
  worker's id, the difference, its direction and the tolerance, and
  says that tasks may run twice when workers disagree by more than
  their lock timeout allows.
- **Logged when the state changes**: the first comparison that is
  beyond the tolerance, at `WARN`; the first one that is within it
  again, at `INFO`. A difference that lasts is one line, not one per
  sweep.
- A comparison that fails, because the database refuses the statement
  or does not answer, is logged at `DEBUG` and changes no state. The
  poll reports a database that does not answer, as today.
- The comparison never stops a worker and never keeps it from
  claiming.

### What stays as it is

- Every time a queue writes or compares comes from its `Clock`, as
  ADR 0027 decided. Workers whose clocks differ by more than the lock
  timeout allows still run a task twice; they now say so in the log
  of each worker whose clock is off against the database.
- The generated SQL functions and the `_stuck` view keep the
  database's `now()`.
- The warning compares a worker with the database, not workers with
  each other. Two workers with different lock timeouts each measure
  by their own tolerance: a worker with a lock timeout of ten minutes
  tolerates 60 s, more than the 55 s that a lock of a worker with the
  defaults has left. An application with such workers sets
  `clockTolerance` on the long one.
- A clock that is right and a database host whose clock is off give
  the same warning on every worker; the message names the difference,
  not which side is wrong.
- A queue built with a fixed or shifted clock on PostgreSQL, as the
  tests of an application may do, logs the warning once per worker.
  A large `clockTolerance` on those workers keeps it out of the log.
  In this repository six test files start a worker on PostgreSQL
  with a `MutableClock` (read on 2026-12-07).
- With a short lock timeout the default tolerance is short: 50 ms
  for a lock timeout of 500 ms. Hosts that agree to within some tens
  of milliseconds are then warned although no task can run twice.
  Such a worker sets `clockTolerance`.
- No listener event and no metric.

### Tests

- Through the public API with a store that wraps the in-memory store
  and answers `databaseTime` with a time the test sets, and a
  `MutableClock`: a clock 30 s ahead gives `clockDifference()` of
  30 s; 30 s behind gives minus 30 s; a database time between the two
  readings of the clock gives zero; the in-memory store alone gives
  null.
- `WorkerOptions`: a negative `clockTolerance` throws
  `IllegalArgumentException`.
- The worker, with the wrapping store: a worker whose clock is beyond
  the tolerance starts, claims and finishes a task; a store whose
  `databaseTime` throws does the same; a worker asks for the
  database's time at its start, and `runMaintenance` and
  `runPending` do not ask for it.
- End-to-end on PostgreSQL: `clockDifference()` of a queue on the
  system clock is below one second; of a queue on a clock shifted by
  one hour it is one hour, to within a second, in both directions.
- In Java: `clockDifference()` is called through `PendenzJava`.
- The log lines are not tested: no test of this repository reads the
  log. The tests prove the difference the lines are built from.

## Rejected alternatives

- **Leave it at the sentence about NTP.** A host without time
  synchronisation, or a container whose clock stopped while its host
  slept, then shows as tasks that ran twice, in rows that say
  `SUCCEEDED`.
- **The database's time for the lock**, `locked_until = now() +
  lockTimeout` and `locked_until < now()` in SQL. It removes the
  double run, because one clock judges every lock. ADR 0027 rejected
  it: the in-memory store and the tests that move a `MutableClock`
  past a lock timeout have no database. It would also leave two
  sources of time in one row, the lock by the database and the run
  time by the queue.
- **The database's time for everything.** Removes the `Clock` from
  principle 1 and from every time-dependent test.
- **Refuse to start, or stop claiming, beyond the tolerance.** The
  clock that is off may be the database host's, and then no worker
  runs. A test of an application that runs a fixed clock on
  PostgreSQL would not start its worker.
- **Compare the workers with each other**, through a row per worker
  with its clock. A table of the library's own (principle 2) for a
  difference the database's time shows as well.
- **Compare in every poll.** One more statement every 500 ms on every
  worker for a value that changes over minutes.
- **A warning at every sweep while the difference lasts.** One line a
  minute per worker; an application's tests with a shifted clock and
  a short maintenance interval would log it many times a second.

## Consequences

- An operator reads in the log of a worker that its clock and the
  database's differ, before or instead of finding tasks that ran
  twice. Nothing else changes for an application that does not call
  `clockDifference()`.
- One statement more at the start of a worker and one each time its
  maintenance sweep is due, by default one a minute per worker, in a
  transaction of its own. `runMaintenance` and `runPending` run none.
- Public API added: `Pendenz.clockDifference()`,
  `WorkerOptions.clockTolerance` with its builder method,
  `TaskStore.databaseTime` and the statement on `SqlDialect`, both
  with defaults, so a store or a dialect of an application compiles
  unchanged and is not compared; the same call on `PendenzJava`.
- Louder: one `WARN` line per worker for a queue on a shifted clock
  against PostgreSQL, tests included.
- ADR 0027 gets a note that names this decision. Documents: the
  worker options in `docs/guide.md`, a paragraph on clocks of several
  instances there, `docs/java.md`, the changelog.

## Decisions taken with the acceptance (2026-12-12)

All as proposed.

1. A difference beyond the tolerance is a warning in the log; the
   worker starts and claims.
2. The default tolerance is a tenth of `lockTimeout`.
3. `WorkerOptions.clockTolerance` sets another one.
4. The worker compares at its start and at the pace of its
   maintenance sweep; `runMaintenance` and `runPending` do not.
5. One line when a difference begins and one when it ends.
6. `Pendenz.clockDifference()` is public API.
7. The seam is `TaskStore.databaseTime`, with a default of null.

## Noted during implementation

Decided without asking:

- The statement of the dialect is a property, `SqlDialect.databaseTime:
  String?`, with the same name as the function of the store. It
  returns one row with one column; the JDBC store reads it as an
  `OffsetDateTime`.
- The comparison reads through `TaskStore.readTransaction`, so a
  `ConnectionProvider` that sends reads to a replica asks the replica
  for its time.
- The worker compares in a coroutine of its own, every
  `maintenanceInterval`, not inside the sweep: a sweep that takes long
  does not delay the comparison, and a comparison that waits for a
  connection does not delay the sweep. The first comparison runs
  before the schedule check of the start.
- The classes are `ClockComparison`, which computes the difference,
  and `ClockWatch`, which holds what the worker logged last; both
  internal. The logger is `io.github.pendenzlib.ClockWatch`.
- A difference equal to the tolerance is within it. A tolerance of
  zero is allowed and warns at any difference the readings prove.
- `PendenzJava.clockDifference()` returns `Optional<Duration>`, empty
  where the Kotlin function returns null, as `find` and `findCycle` do.
- The Spring Boot starter gets `pendenz.worker.clock-tolerance` with
  its configuration metadata, because it passes every other worker
  option on. The ADR did not name the starter.
- The constructor of `WorkerOptions` takes `clockTolerance` as its
  last parameter; the changelog names that under "Changed", as for the
  options before it.

Tests beyond the list above: a database that answers late with a time
before the first reading gives the difference to the first reading; a
clock 500 ns past the microsecond the database returns gives zero and
a clock one microsecond ahead gives one microsecond; a worker with a
short maintenance interval asks again, one with an interval of zero
asks once; a worker on PostgreSQL with a clock one hour ahead finishes
a task; the starter fails to start with a negative tolerance.

Counter-check: with the comparison removed from the worker, three of
the eighteen new tests of the core fail; with a comparison added to
`runPending`, the failure of the store not caught and the readings not
cut to microseconds, three others; with the JDBC store giving no time,
the three that read the difference on PostgreSQL. The starter's test
fails when the property is not passed on. Two tests pass in every
case: a worker beyond the tolerance finishes its task, on the
in-memory store and on PostgreSQL. They fail only for a worker that
stops or refuses, which was not built.

Not done:

- The bound of the tolerance and the two log lines have no test, as
  decided above; the state that chooses between them is read from the
  code only.
- No measurement of the statement's cost. It is one `SELECT
  clock_timestamp()` per worker and maintenance interval.
- `pendenz-mcp`, `pendenz-micrometer`, `pendenz-spring` and the
  examples are unchanged.

## Noted in the review of the implementation (2026-12-12)

Found and fixed:

- The comparison rethrew every `CancellationException`. One that the
  store throws while the worker is still active, a `withTimeout` of a
  connection provider for example, ended the worker at its start
  without a log line and ended the comparison at the sweep's pace for
  good, against "the comparison never stops a worker". It is now a
  failed comparison at `DEBUG`; only the worker's own stop is
  rethrown, as the pass for cycles and the poll do it. The start was
  reproduced with a test before the fix, the pace was read from the
  code; both have a test that fails without the fix.
- The maintenance sweep had the same fault since before this ADR, in
  its schedule check at the start of a worker and in its sweeps. Fixed
  in a commit of its own, with two tests that fail without it. Both
  use one internal function, `rethrowWhenStopped`; the pass for cycles
  keeps its own copy of it.

Found and left:

- The commit of the starter links from `docs/spring.md` to a section
  of the guide that the next commit adds.
- The commits of the Java facade and of the starter were built
  together, not one by one; neither module depends on the other.
- On the in-memory store the worker opens a transaction every
  maintenance interval for an answer that is always null.

Checked without a finding: the comparison reads through a read
transaction, so `clockDifference()` can be called inside a read-only
transaction of an application; the state of what was logged last is
used by one coroutine at a time; a difference equal to the tolerance
does not warn; the worker's comparison runs in its coroutine and does
not delay the start of a Spring application.

## Noted in the general review of the diff (2026-12-12)

Two findings, both fixed in one commit, because they change the same
class and its test.

- **The wait for a connection could hide a difference.** The two
  readings of the clock were taken around the whole transaction. A
  clock 10 s ahead read as equal when the connection took 11 s to
  arrive; a worker that had warned then logged that the clocks agree
  again, and warned once more at the next comparison. The readings are
  now taken inside the transaction, right around the statement. What
  is left in the span is the answer of the database, as the decision
  says. No hysteresis was added before the `INFO` line; that would be
  a mechanism of its own.
- **The worker's comparison ran in a read transaction.** With a
  connection provider that sends reads to another host, the start of a
  worker waited for a path that no poll uses, and the warning measured
  that host. The worker now asks in a transaction that may write: its
  start waits for nothing its first poll would not wait for, and every
  worker of a table measures against the same database.
  `Pendenz.clockDifference()` stays on the read transaction, because
  `SpringConnectionProvider` refuses a writing transaction inside a
  read-only transaction of the application. This replaces the note
  under "Noted during implementation" and the check without a finding
  above, which both name the read transaction for the worker.

Tests: a clock 10 s ahead with a connection that takes 11 s gives
10 s; `clockDifference()` asks in a read transaction; the worker asks
first, in a transaction that may write. The first and the third fail
without the fix.
