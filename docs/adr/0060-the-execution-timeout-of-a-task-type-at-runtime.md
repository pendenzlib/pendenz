# The execution timeout of a task type at runtime

- Status: accepted
- Date: 2026-12-12

## Context

How long one run of a handler may take is set in code: the worker has
`WorkerOptions.executionTimeout`, ten minutes by default, and a task
type can carry its own `TaskType.executionTimeout`, which wins in both
directions (ADR 0039). Both change with a deploy.

An application whose operators set the timeout of a task type while it
runs, because a partner's interface is slow this week or a monthly
run takes longer than the daily one, has one way today: a
`TaskInterceptor` (ADR 0036) that reads the application's own setting
and wraps the handler in a timeout.

- The interceptor runs inside the timeout of the queue (ADR 0039: the
  timeout covers interceptors, payload decoding and the handler). It
  can shorten the time a handler gets and cannot lengthen it. An
  application that wants to lengthen at runtime sets a large timeout
  in code and enforces the real one itself.
- `TaskContext.deadline` (ADR 0042) is computed from the queue's
  timeout and so does not show the one the interceptor enforces.
- Every application writes the table, the read and the cache again.

Limits, rates and blocks of a resource are data in a table that the
poll reads (ADR 0017, ADR 0035, ADR 0040). The timeout of a type is
the remaining setting of this kind that only code can change.

Read from the code, 2026-12-12:

- `TaskRunner.execute` asks
  `TaskRegistry.executionTimeout(type, options.executionTimeout)`
  once, when the run starts, and computes the deadline of the context
  and the `withTimeout` around the handler from it.
- `Worker.pollInOneTransaction` runs one transaction per poll: it
  promotes due tasks, records expired locks, reads the limits, rates
  and blocks under the claim lock of the limits, and claims. A
  statement of it that fails rolls all of that back; the worker logs
  the poll at `ERROR` with the exception and polls again after the
  poll interval.

### Measured before the decision

Measured on 2026-12-12 against PostgreSQL 17 through Testcontainers
with a throwaway test: a table with the type as its primary key and
an `interval`, read whole in one statement that returns the interval
in milliseconds, inside a transaction that is already open, as the
poll's is. The median of 200 runs after one that is not counted, in
milliseconds, with the slowest run in brackets.

| Rows | One read |
|---|---|
| 0 | 0.23 (5.32) |
| 20 | 0.24 (3.58) |
| 200 | 0.27 (4.26) |

Not measured: a poll as a whole with and without the read. The read
is one statement more in a poll that claimed a task.

## Decision

An optional table holds an execution timeout per task type. A poll
that has claimed at least one task reads the table in its transaction,
and the tasks it claimed run under what it read. A type without a row
keeps the timeout from code.

```kotlin
Pendenz.create(table) {
    dataSource(dataSource)
    enableExecutionTimeouts()
    register(importOrders, ImportOrdersHandler(partner))
}

pendenz.setExecutionTimeout(importOrders, Duration.ofMinutes(30))
```

```sql
UPDATE pendenz_execution_timeout SET execution_timeout = interval '45 minutes' WHERE task_type = 'import-orders';
DELETE FROM pendenz_execution_timeout WHERE task_type = 'import-orders';  -- back to the value from code
```

### The table

- **`Builder.enableExecutionTimeouts(table = ExecutionTimeoutTable())`**.
- One row per task type, `pendenz_execution_timeout` by default, the
  names mapped as for the other tables (principle 2): `task_type`,
  `varchar(200)`, the primary key; `execution_timeout`, `interval NOT
  NULL` with a check for at least one millisecond, the bound of
  ADR 0039, and for no months or years.
- An `interval` with months or years has no fixed length: the queue
  computes with a `Duration`, as the in-memory store has to. Days
  count as 24 hours.
- `PostgresDdl.createExecutionTimeoutTable` generates it.
  `Pendenz.tables` reports it, so the schema check covers it
  (ADR 0037, ADR 0051).
- The table holds what differs from code. It is empty until somebody
  sets a timeout, and nothing is seeded into it: the value in code is
  what applies without a row.

### Which timeout a run gets

- In this order: the row of the type; `TaskType.executionTimeout`;
  `WorkerOptions.executionTimeout`.
- The row wins in both directions, as the type's value wins over the
  worker's (ADR 0039).
- The timeout is fixed **when the task is claimed**. A run that has
  started keeps its timeout; a change holds for tasks claimed after
  it. `TaskContext.deadline` is computed from the timeout the run got.
- A row for a type that this queue does not register is not used by
  it.

### In the poll

- A poll that claimed at least one task reads all rows with one
  statement before its transaction ends. A poll that claimed nothing
  reads nothing.
- **The poll hands every task it claimed its timeout**, and the
  runner starts the run with it. The worker keeps no timeouts between
  two polls. `ClaimedTask` is unchanged; the pairing is internal.
- With resource limits the read lies under their claim lock, which
  is held to the end of the transaction (ADR 0017).
- `runPending` claims one task per poll and so reads once per task.
- **A row the worker cannot use** is skipped, and the timeout from
  code applies: a value below one millisecond, or an interval with
  months or years, in a table without the check. The worker logs it
  at `WARN` when it differs from what it logged last for that type:
  once per wrong value, not once per poll. It keeps one value per
  type for that.
- `runPending` builds its worker per call and so logs a wrong row
  once per call.
- **A read the database refuses**, because the table or a column is
  missing or the queue's user may not read it, fails the poll like
  any other statement of it. **The whole transaction is rolled back:
  the claim, and with it the promotion of due tasks and the record of
  expired locks.** The poll is logged at `ERROR` with the exception
  and repeated after the poll interval, 500 ms by default, as today
  for a limit table that cannot be read. A worker in that state
  claims nothing until the table can be read; when every worker of a
  table is in it, no task of the table runs.
- The schema check reports a missing table or column at startup
  (ADR 0051). It does not see a missing privilege.

### Changing a timeout

- **With SQL**: `INSERT`, `UPDATE` and `DELETE` on the table, read by
  the next poll that claims.
- **Through the API**: `setExecutionTimeout(type, timeout)` writes the
  row, `removeExecutionTimeout(type)` deletes it and returns whether
  there was one, `executionTimeouts()` lists the rows. The first
  refuses a type that is not registered and a timeout below one
  millisecond. The Java facade has the same three.
- The core checks no permission (ADR 0052). The calls record no actor
  and the listener does not hear them, as for limits and rates. The
  application decides who may call them.

### The in-memory store

- `InMemoryTaskStore` keeps the timeouts in memory, always enabled,
  like its limits and rates. `runPending` applies them, so a test sets
  a timeout and sees a run end at it (principle 9).
- Nothing of this decision rests on a lock.

### What stays as it is

- The timeout ends an attempt as a failure for the retry policy, and
  a blocking handler that ignores the cancel is still waited for
  (ADR 0039).
- `lockTimeout`, `heartbeatInterval`, `shutdownTimeout` and
  `refusedWriteRetry` stay in code. They are checked against each
  other when the options are built.
- No timeout per task, per lane or per cycle.
- A queue that does not call `enableExecutionTimeouts` runs no
  further statement.
- The pass for cycles and its sources are not under the execution
  timeout (ADR 0057).

### Tests

- Through the public API on the in-memory store with `runPending`:
  a handler that suspends for 200 ms under a timeout of 50 ms from
  the table fails with the timeout, although the type allows ten
  seconds in code; the same handler under a timeout of ten seconds
  from the table succeeds, although the type allows 50 ms in code;
  without a row the value of the type applies, and without that the
  worker's; after `removeExecutionTimeout` the value from code
  applies again; `TaskContext.deadline` is the start plus the timeout
  from the table; a row for a type of another queue changes nothing;
  `setExecutionTimeout` refuses a type that is not registered, zero
  and half a millisecond, and takes one millisecond.
- A worker on the in-memory store: a task that is running when the
  timeout is shortened ends under the timeout it started with; the
  next task of the type runs under the new one.
- In the contract test of the stores, against PostgreSQL and the
  in-memory store: set, overwrite, remove and list.
- End-to-end on PostgreSQL: a timeout set with SQL holds for the next
  task a running worker claims; in a table without the check, a row
  with `interval '1 month'` is skipped and the task runs under the
  value from code, and a row of zero the same; the generated table
  refuses both rows; a task that is enqueued after the table was
  renamed while a worker runs stays `PENDING`, and it runs once the
  table has its name again.
- DDL and schema check: the generated table is accepted; a table
  without a column is reported as an error.
- In Java: the three calls and the builder method through
  `PendenzJava`.
- The `WARN` line is not tested; the tests prove that the value from
  code applies.

## Rejected alternatives

- **Leave it to an interceptor of the application.** It can shorten
  and not lengthen, and the deadline of the context does not show
  it; see the context.
- **Read the row when each run starts.** Always the newest value, at
  one statement and one connection per task instead of one statement
  per poll that claims.
- **Read in a transaction of its own after the poll has committed.**
  A read that fails then stops no claim. The tasks of that poll have
  to run under some timeout: the one from code, which is not what an
  operator set and can end a run that was given more time, or the
  last one read, which the worker would have to keep and whose age
  nothing shows. See the open decisions.
- **Read before the claim**, outside the claim lock of the limits.
  Every poll would then read, also the two a second of an idle
  worker that find nothing.
- **Read at the pace of the maintenance sweep**, in a coroutine of
  its own. No statement in the poll, and a failed read would leave
  the last values in place. A change then takes up to a minute, a
  worker with a `maintenanceInterval` of zero never sees one, and the
  worker keeps a value whose age nothing shows.
- **A column in the recurrence table of ADR 0059**, or one table of
  settings per type. A row would mean two things, and a deployment
  with one of them would carry the other; ADR 0040 kept rates out of
  the limit table for the same reason. Types without cycles have
  timeouts.
- **Change the timeout of a run that is under way.** Needs a timer
  that is re-armed while a handler runs, and makes the deadline the
  handler was given wrong.
- **Seed the table from `TaskType.executionTimeout`.** The value
  would exist twice, and a deploy that changes the code would not
  change what applies.
- **Other options of the worker in the table as well.** Each of them
  is checked against the others when the options are built
  (`lockTimeout` against `heartbeatInterval` and `refusedWriteRetry`);
  a row that changes one at runtime would need those checks at every
  read.

## Consequences

- An operator changes how long the runs of a type may take with one
  statement, in both directions, effective for the next task that is
  claimed.
- A new optional table. With it, a poll that claimed runs one more
  statement, 0.24 ms for 20 rows (measured above), and `runPending`
  one per task. Without it nothing changes.
- **A table that cannot be read stops the claims of the worker.**
  Its polls are rolled back whole, the promotion of due tasks and the
  record of expired locks included, and each is one `ERROR` line with
  the exception per poll interval, as for a limit table that cannot
  be read. A privilege that is missing on the new table has this
  effect from the first poll that claims; the schema check does not
  report it.
- With resource limits, the claim lock is held for the read as well:
  0.24 ms longer per poll that claimed (measured above for the read
  alone).
- A row the worker cannot use is one `WARN` line per wrong value and
  worker, and one per call for an application that drives the queue
  with `runPending`.
- The timeout a run had is not stored in the task row. A row that
  ended with the timeout's error says so in `last_error`, without the
  value.
- Public API added: `Builder.enableExecutionTimeouts`,
  `ExecutionTimeoutTable` with its columns,
  `Pendenz.setExecutionTimeout`, `removeExecutionTimeout` and
  `executionTimeouts`, `PostgresDdl.createExecutionTimeoutTable`; the
  same calls on `PendenzJava`.
- `TaskStore` gains a half for the timeouts that is null unless
  enabled, and `SqlDialect` its statements with a default that
  refuses, as for rates (ADR 0040). A store or a dialect of an
  application compiles unchanged and cannot enable the table until it
  implements them.
- Documents: the guide (worker options, enabling, the table for a
  deployment that adds it), the SQL recipes, `docs/java.md`, the
  changelog; a note in ADR 0039.

## Decisions taken with the acceptance (2026-12-12)

All as proposed.

1. The table is read in every poll that claimed a task.
2. The read runs in the transaction of the poll: a table that cannot
   be read stops the claims of the worker, with an `ERROR` per poll.
3. A change holds for tasks claimed after it.
4. The row wins in both directions over the value in code.
5. The timeouts have a table of their own.
6. A row the worker cannot use is skipped with one `WARN` per wrong
   value.
7. Nothing is seeded from code.
8. The names are `pendenz_execution_timeout`, `execution_timeout`,
   `enableExecutionTimeouts` and `setExecutionTimeout`.

## Noted during implementation

Decided without asking:

- **`ExecutionTimeoutSetting`** is what `executionTimeouts()` lists:
  the type, the timeout, `byCalendar` for an interval with months or
  years, and `usable`, which says whether a worker runs tasks under
  the row. The list shows every row, also those a worker skips.
- **An upper bound.** The statement that reads the table returns
  microseconds in a `bigint`, so that a row below one millisecond is
  told from zero. An interval of more than about 292 000 years does
  not fit, and a row such as `interval '2000000000 days'`, which the
  generated check accepts, would have failed the read and with it
  every poll that claims. The statement therefore returns at most a
  hundred thousand years of 365 days, and `setExecutionTimeout`
  refuses more than that with an `IllegalArgumentException`. A longer
  row runs tasks under that bound.
- A negative interval counts as below one millisecond and is skipped.
- `removeExecutionTimeout` takes the name of a type and also removes
  the row of a type the queue does not register, as
  `removeCycleRecurrence` does.
- **The schema check** reports a type column that is too narrow for
  the longest registered type name as a warning, not an error: the
  queue writes a row only when `setExecutionTimeout` is called.
- **Which rows count as logged.** The worker keeps the last row it
  skipped per type. Only a poll that read the table changes that
  memory: a row that is gone or usable again leaves it, so the same
  wrong value is logged again when it comes back. The line is written
  after the transaction of the poll.
- The in-memory store guards its rows with a lock of their own, not
  with the lock of the store: no rule of this decision rests on one.
- A queue built with `store()` reads timeouts when its store has the
  half; `enableExecutionTimeouts()` is for the tables of the database
  store, like the other `enable` methods.
- Internal names: `PolledTimeouts` reads and filters the rows for a
  poll, `Polled` pairs what a poll claimed with the timeout per type,
  and `TaskRunner.runSafely` takes the timeout of the table as a
  second argument.
- `Pendenz` exceeded the class size detekt allows. The seeding of
  limits, rates and recurrences moved to an internal class `Seeds`,
  in a commit of its own before this change, without a change in
  behaviour.
- `QueueTables` has eight constructor parameters, one per table; the
  suppression of detekt's limit says so.

Tests beyond the list above: a queue without
`enableExecutionTimeouts()` does not read a table that has a row for
its type; `runPending` with nothing due returns although the table
cannot be read, which is the rule that a poll without a claim reads
nothing; `runPending` with a task due throws the `SQLException` and
leaves the task `PENDING`; the bound from both sides.

Run with the mechanism switched off, of the 44 tests in the two new
test classes: 11 failed when the poll never reads, 5 when rows a
worker cannot use are used, 1 when every poll reads. The other 27
pass either way: they call the new API, check the generated table, or
describe a case in which the value from code applies. Among them is
the run that keeps its timeout when the row changes; it would fail
only against a worker that re-arms a running timeout.

Not tested: the `WARN` line, as decided; that the read lies under the
claim lock of the limits, which shows in no state; a missing
privilege, for which the renamed table stands. Not measured: a poll
as a whole with and without the read.

## Noted in the review of the implementation (2026-12-12)

No behaviour was found that differs from the decision. Fixed:

- **The schema check did not look at the type of the timeout
  column.** With a column of `integer`, `bigint` or `varchar` the
  check reported nothing, and the read failed with `function
  pg_catalog.extract(unknown, integer) does not exist`: every poll
  that claims, on every worker, which is the state the check is there
  to report at startup. Confirmed with a throwaway test. The decision
  named a missing table or column only. The check now reports a
  timeout column that is not an `interval` as an error; a domain over
  `interval` passes. The `interval` columns of the rate table and the
  recurrence table are not checked this way; that was not looked at.
- The test of a table that gets its name back renamed it right after
  the enqueue, so the worker may never have met the missing table. It
  now waits the fixed time in which the task stays `PENDING` first.
- The KDoc of `WorkerOptions.executionTimeout` and
  `TaskType.executionTimeout` names the row of the table.
- The guide said that a worker which cannot read the table promotes
  nothing and records no expired lock. A poll that claims nothing
  does not read the table and commits both; the guide now says what
  the decision says.
- Four tests carried the label `// Act and Assert`, which the test
  conventions do not have; they catch the exception in the Act.

A limit the decision did not name, now in the guide:

- **A read that waits.** A `LOCK TABLE` or an `ALTER TABLE` on the
  timeout table makes the read wait, and the poll with it, in its
  transaction: with the rows it claimed and, with resource limits,
  with their claim lock, behind which the other workers of the table
  wait. Read from the code, not run. The limit table has the same
  effect today. Rows that operators insert, update or delete do not
  make the read wait.

Left as it is: the `ERROR` line of a failed seeding comes from the
logger of `Seeds` since the refactoring, not from that of `Pendenz`;
the line is unreleased. The commit of the core alone compiles and
passes the API check, ktlint and detekt; its tests were run with the
commits after it.

Run without the new rule of the check, the three cases of a column
that is no interval failed; the case of the domain passes either way.

## Noted in the general review of the diff (2026-12-12)

Two findings, both fixed.

- **A row whose timeout is `NULL` was read as the longest timeout.**
  A table without `NOT NULL`, which an application may have written,
  can hold `('import-orders', NULL)`. The statement bounds the
  interval with `LEAST` and `GREATEST`, which ignore `NULL` in
  PostgreSQL, so the row came back as a hundred thousand years: the
  type ran without a timeout that could end a run, the row was listed
  as usable and nothing was logged. The fault came with the upper
  bound that the implementation added. The bound stays, since without
  it one long interval fails every poll; a `NULL` is now read as
  zero, which is a row below one millisecond: skipped, logged once
  and listed as not usable.
- **The schema check did not look at the type of `every` and of
  `per`.** The review of the implementation had added the rule for
  the timeout column and left the other two `interval` columns
  unchecked. With `every bigint` in the recurrence table the check
  reported nothing, a queue with a declared recurrence failed at the
  start of its worker and every pass logged an error. The rate
  table's `per` is computed with as an interval in the same way; read
  from its statements. Both are now reported as an error when they
  are not an `interval`
  ([ADR 0059](0059-recurring-cycles.md),
  [ADR 0040](0040-rate-limits-per-resource.md)).

Run against the code before the fixes, the four new tests failed: the
run under a row of `NULL`, the list with such a row, and the check of
each of the two columns.
