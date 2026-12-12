# The execution timeout of a task type at runtime

- Status: proposed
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

Read from the code, 2026-12-12: `TaskRunner.execute` asks
`TaskRegistry.executionTimeout(type, options.executionTimeout)` once,
when the run starts, and computes the deadline of the context and the
`withTimeout` around the handler from it.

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
  ADR 0039.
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
- The worker keeps what the last such poll read, as one value that is
  replaced as a whole, and the runner reads it when a run starts. Its
  size is the number of rows of the table.
- `runPending` claims one task per poll and so reads once per task.
- **A row the worker cannot use** is skipped, and the timeout from
  code applies: a value below one millisecond in a table without the
  check, or an interval with months or years, whose length depends on
  a date. The worker logs it at `WARN` once per type and value, not
  once per poll.
- **A read the database refuses**, because the table or a column is
  missing, fails the poll like any other statement of it: the claim
  is rolled back, the poll is logged at `ERROR` and repeated after
  the poll interval, as today for a missing limit table. The schema
  check reports the table at startup.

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
  task a running worker claims; a row with `interval '1 month'` is
  skipped and the task runs under the value from code; a table
  without the check and a row of zero the same.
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
- A table that goes missing while a worker runs fails its polls, as a
  missing limit table does.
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

## Open decisions

Each with the proposal this draft follows.

1. When the table is read: in every poll that claimed a task
   (proposed); or when each run starts; or at the pace of the
   maintenance sweep.
2. When a change holds: for tasks claimed after it (proposed); or
   also for runs that are under way.
3. The row wins in both directions over the value in code
   (proposed); or the value in code is an upper bound that a row can
   only lower.
4. A table of its own (proposed); or a column beside the recurrence
   of ADR 0059; or one table of settings per type.
5. A row the worker cannot use is skipped with one `WARN` per type
   and value (proposed); or it fails the poll, which stops every
   claim of that worker until the row is corrected.
6. Nothing is seeded from code (proposed); or the type's value is
   inserted at startup where no row exists.
7. The names: `pendenz_execution_timeout`, `execution_timeout`,
   `enableExecutionTimeouts`, `setExecutionTimeout` (proposed); or
   others.
