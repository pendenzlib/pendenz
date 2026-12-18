# Column widths checked at startup

- Status: accepted
- Date: 2026-11-26

## Context

The schema belongs to the application (principle 2): the table is
created by a migration of the application, and the generated DDL is a
starting point. A migration can give a column a smaller width than the
generated `varchar(200)`, `varchar(32)` or `text`.

Some values the library writes into these columns are its own, and it
knows them when the queue is built: the status names, the names of the
registered task types, the worker id, the creator and the idempotency
key of a schedule's occurrences, the lane of a cycle, the text of an
expired lock. A column that is too narrow for one of them is found
today when the value is first written. For some values that is the
first enqueue. For others it is late, and the failure is not at the
place of the cause:

- a `status` column that takes `PENDING` and `SUCCEEDED` and not
  `RETRY_PENDING`, on the first retry;
- a `locked_by` column that takes the host name of a developer's
  machine and not the one of a pod in production;
- a `last_error` column that takes the application's messages and not
  the one of an expired lock, when a worker first dies with a task
  ([ADR 0049](0049-an-expired-lock-that-cannot-be-recorded.md)).

The Spring starter checks at startup that every table of the queue
exists with every column the mapping names (ADR 0023, ADR 0037). It
does not look at types or widths, and an application without the
starter has no check.

### Measured before the decision

Measured on 2026-11-26 against PostgreSQL 17 with today's code. One
worker, poll interval 50 ms, lock timeout 2 s.

- **`status varchar(10)`.** A task whose handler throws, under a retry
  policy of three attempts, beside a task of another type. After 1 s
  the other task was `SUCCEEDED` and the failing one still `RUNNING`:
  the write of `RETRY_PENDING` was refused with SQL state `22001`, and
  so was the second write of ADR 0048. Twenty more tasks of the other
  type, enqueued after the lock had expired, had not run 3 s later:
  every poll failed at the expired lock, which would be recorded as
  `RETRY_PENDING` as well. That was before ADR 0049 was implemented.
  Measured again on 2026-11-28 with ADR 0049 and ADR 0050 in place:
  all twenty tasks ran, and the failing task stayed `RUNNING` with no
  error text. Its expired lock cannot be recorded either, and the
  worker sets it aside.
- **`locked_by varchar(8)`**, with the default worker id: none of
  twenty tasks had run after 2 s; 31 polls failed at the claim with
  `value too long for type character varying(8)`. Measured again on
  2026-11-28 with ADR 0049 and ADR 0050 in place: still none of
  twenty after 2 s.
- **`last_error` too narrow for the text of an expired lock**: measured
  in ADR 0049.
- **What the catalog reports.** `information_schema.columns` gives
  `character varying` and the length for a `varchar(n)`, `character`
  and the length for a `char(n)`, and for a column of a domain over
  `varchar(50)` the base type, the length 50 and the domain's name.

### Measured for the column types and the name of the table

Measured on 2026-11-28 against PostgreSQL 17 with today's code.

- **`status char(32)`.** A task was enqueued and ran, and the column
  held `SUCCEEDED` padded with spaces to 32 characters.
  `Pendenz.tasks` then threw `IllegalArgumentException: No enum
  constant` for the padded name.
- **`timestamp` without time zone** for `run_at`, `locked_until`,
  `created_at` and `finished_at`. A task enqueued for now through a
  session in UTC was not due for a session in `America/New_York`:
  `runPending` returned 0 and reported nothing. Through a session in
  UTC it ran.
- **The table behind a name**, resolved with `to_regclass` and joined
  to `information_schema.columns` by its schema and name. With a table
  `"Task"` in each of two schemas on the search path, the query
  returned the columns of the one in the first schema, and of the
  other after the two schemas had changed places. A name with its
  schema found that table without the search path. A table that does
  not exist, a schema that does not exist and a table outside the
  search path gave no row and no error. A column of a domain over
  `varchar(10)` came back as `character varying`, 10 and the domain's
  name, a `char(5)` as `character` and 5.
- **A column without a privilege.** A role with `SELECT` on two of
  the three columns of a table saw these two in
  `information_schema.columns`. `to_regclass` found the table for
  that role.

Not measured: `char(n)` for a column other than `status`.

## Decision

The core gets a check of the schema that an application can call and
that the Spring starter calls at startup. It reports, as a list of
findings, tables and columns that are missing and columns that are too
narrow for values the queue will write.

### A function in the core

```kotlin
val findings: List<SchemaFinding> = PostgresSchemaCheck.check(dataSource, pendenz)
```

`PostgresSchemaCheck` is a public object in the package `schema`, next
to `PostgresDdl`, with `@JvmStatic`. It takes the queue, because the
queue knows its tables, its registered types, its schedules and its
worker id. For a queue without tables, in memory or on a store of the
application, it returns no findings.

It reads the catalog on a connection of the `DataSource` and writes
nothing. The `DataSource` is to be the one the queue was built on:
the check then sees what the queue's statements see, the same user and
the same search path. With another one it checks what that one
reaches.

Each table name is resolved once, with `to_regclass` and the name as
the queue's statements quote it, and the columns of that one table are
read from `information_schema`. Today's check of the starter matches
the name in every schema of the search path and takes the columns of
all tables of that name together.

`information_schema` shows a user only the columns it may use, as
measured above. A column the user of the connection has no privilege
on is reported as missing.

A `SchemaFinding` names the table, the column where there is one, a
severity and a message that says what would not fit:

- `ERROR`: a value the queue will write does not fit, or a table or
  column is missing.
- `WARNING`: a value the queue may write does not fit, and the queue
  goes on without it; or a column has a type under which the queue
  works only as long as every session has the same time zone.

The function returns the findings and does not throw for them. When
the catalog cannot be read, it throws the `SQLException` of the
connection. The core
does not call it by itself: not when the queue is built and not when a
worker starts.

### What is compared

Widths are compared for columns the catalog reports with a length,
`varchar(n)` and `char(n)`, also through a domain. A `text` column and
a `varchar` without a length take every value.

| Column | Must take | Severity |
|---|---|---|
| `status` of the task table | the longest status name, `AWAITING_APPROVAL` | error |
| `status` of the cycle table | the longest cycle status name | error |
| task type, in the task table and the cycle table | the longest registered type name | error |
| `locked_by` | the worker id of this queue | error |
| `created_by`, in the task table and the cycle table | `schedule:` and the longest schedule name | error |
| `idempotency_key` | `schedule:`, the longest schedule name, `@` and a point in time of 30 characters, when a schedule is registered | error |
| `lane` | `cycle:` and the longest id of the id type, when cycles are on | error |
| `resource`, and the name columns of the limit, rate, start and block tables | the longest resource name fixed on a registered type | error |
| `last_error` | the class name of `LockExpiredException`, which is what ADR 0049 writes when the text is refused | error |
| `last_error` | the message of an expired lock that names a worker id as long as this queue's | warning |

The message of an expired lock names the worker that held the lock,
which is another node's. Its id is taken to be as long as this
queue's; the warning is an estimate. With an `ErrorDescription` of the
application (ADR 0043), which writes the text in place of the message,
the warning is left out.

A cycle started by a handler takes the creator of the handler's task
(ADR 0047), so the creator of a schedule reaches the cycle table.

Two column types are findings whatever the width:

| Column | Type | Severity |
|---|---|---|
| `status` of the task table and of the cycle table | `char(n)` | error: the status is read back padded and is no status name |
| every column the generated DDL gives `timestamptz` | `timestamp without time zone` | warning |

The missing tables and columns the starter checks today become findings
of the same function, with the messages they have now.

Not compared, because the queue does not know the values: idempotency
keys of the application, correlation ids, actors, lanes and resources
computed from a payload, the texts of the application's exceptions,
payload columns.

Not looked at: `CHECK` constraints, triggers, policies, and the type of
a column beyond its length and the two cases above. Nor the archive
table of `Retention.archive`: it is named in the retention of a task
type and is not among the tables the queue reports
(`Pendenz.tables`).

### In the Spring starter

The startup check of the starter calls the function. Findings of
severity error fail the startup, all of them in one message; warnings
are logged at WARN. `pendenz.schema-check=false` turns both off, as it
turns the check off today.

A missing table or column keeps the wording it has today. Today the
startup fails at the first of them; with the function the message
lists them all.

With more than one queue in the context no queue is checked, as today
(ADR 0037).

### Tests

On PostgreSQL, one test per row of the table above: the column narrowed
by `ALTER TABLE`, the finding with its column and severity, and no
finding at the width that just fits. A table of the generated DDL has
no findings. A domain over a narrow `varchar` is found, and so is a
narrow `char(n)`; a `text` column is not.

Further on PostgreSQL: a `status` of `char(n)` wide enough is an
error; a `run_at` of `timestamp` is a warning; a queue with a schedule
and a narrow `idempotency_key` is an error, the same column without a
schedule is none; a queue with cycles and a narrow type column or
`created_by` in the cycle table; an application's `ErrorDescription`
leaves the warning for `last_error` out; a table named with its
schema; two tables of one name in two schemas of the search path, of
which the one in the first schema is checked; a column the user of
the connection has no privilege on is a finding like a missing one; a
table that does not exist is a finding, and a catalog that cannot be
read throws.

In the starter: a narrow `status` fails the startup naming the column;
a `last_error` that takes the class name and not the message starts;
with the property off, the narrow `status` starts too. Two missing
tables are both named in the one message. The existing tests of
missing tables and columns stay.

In Java: the function is called and a finding is read.

## Rejected alternatives

- **Leave it to the first write.** For the columns above the first
  write that fails is late. With `locked_by` it is the claim and stops
  the workers of the queue. With `status` the task stays `RUNNING`:
  since ADR 0049 the workers go on, and each of them sets the row
  aside again once per lock timeout.
- **Check when the queue is built or a worker starts.** No call to
  forget. The core would read the catalog of a database without being
  asked, on a connection the application may not want used at that
  point, and a finding could only be an exception.
- **Throw at the first finding.** The application would repair one
  column per start. A list lets it decide what an error is.
- **A method of `SqlDialect`.** Another database behind the dialect
  could then be checked the same way. The comparison reads PostgreSQL's
  `information_schema` and belongs with the PostgreSQL DDL until a
  second dialect exists.
- **A trial run**: insert a row in a transaction, move it through the
  transitions, roll back. It would also meet constraints and triggers.
  The library does not know valid values for the application's `NOT
  NULL` columns, a trigger's effects outside the transaction would not
  be rolled back, and a rule that depends on other rows would pass.
- **Report every constraint and trigger on the table.** They are the
  application's and allowed; the library cannot tell which of them
  refuses one of its writes.
- **Read through the queue's store instead of a `DataSource`.** The
  check could then not be given another database than the queue's.
  The read transaction of a store suspends, so the function would
  suspend too: Java would need a method of the facade for it, the
  starter would block on it at startup, and the starter's bean method
  would lose its `DataSource`, a second change to the signature of
  ADR 0037.
- **`char(n)` as an error for every column.** Measured for the status
  only. For the other columns the draft keeps the comparison of the
  width until a value read back padded is shown to fail.
- **`timestamp` without time zone as an error.** An application whose
  sessions all have one time zone works with it and would no longer
  start.
- **Keep the check in the starter only.** An application on the core
  alone would stay without it.

## Consequences

- An application with the starter whose schema has such a column no
  longer starts, where today it starts and fails later. The changelog
  names it; the property turns the check off.
- An application without the starter calls the function in its startup
  or in a test of its migrations and decides what to do with the
  findings.
- The check runs at startup. A migration that narrows a column while
  the application runs is not seen.
- The worker id is compared per queue, so a node with a longer host
  name can fail to start where another one starts.
- A `CHECK` on the status that lacks a status name is not found, also
  not the one copied from the generated DDL of a version that had
  fewer statuses. Finding it needs a write, which the trial run among
  the rejected alternatives would be.
- An archive table that is narrower than the task table is not found;
  it fails the retention sweep.
- An application whose time columns are `timestamp` gets a warning at
  every start until the columns are changed or the check is off.
- Constraints, triggers and values of the application are not covered;
  ADR 0049 and
  [ADR 0050](0050-a-promotion-that-fails.md) treat what the worker does
  when a write is refused all the same.
- Public API: `PostgresSchemaCheck`, `SchemaFinding` and its severity
  in the core, visible in `core/api/*.api`. The starter's own check
  becomes a caller of the function, and its bean method keeps the
  signature ADR 0037 gave it. The message of a failed startup can name
  several findings where it named one.
- An application that gives the function another `DataSource` than
  the queue's gets the findings of that one.
- Documentation: the guide under "Create the table", the Spring
  documentation on `pendenz.schema-check`, the Java documentation with
  the call.

## Decisions taken with the acceptance (2026-11-28)

All as proposed.

1. The check is a function in the core that the starter calls.
2. It returns a list of findings.
3. The core does not call it by itself.
4. Errors and warnings are as in the table; a `last_error` narrower
   than the message of an expired lock is a warning.
5. The check is for PostgreSQL only, an object next to `PostgresDdl`.
6. The names are `PostgresSchemaCheck.check` and `SchemaFinding`.
7. Beyond the length, two column types are findings: `char(n)` for a
   status as an error and `timestamp` without time zone as a warning.
8. The check reads on a `DataSource` given beside the queue.
9. The archive table is not checked.

## Noted during implementation

Deviations from the text above:

- **The text of an expired lock is the class name and the message.**
  The default `ErrorDescription` stores `Throwable.toString()`, so the
  warning for `last_error` compares 149 characters for a worker id of
  nine, not the message alone. The table of the decision says "the
  message"; the check uses what is written.
- **The message for a missing table does not name the property.** In
  the core it ends with the `PostgresDdl` function that creates the
  table; the starter appends "or set pendenz.schema-check=false" to
  the one message that fails the startup. A missing column is a
  finding of its own, where the starter's message listed the columns
  of a table together.
- **One finding per column.** A `last_error` too narrow for the class
  name is reported as that error and not also as the warning.
- **A table that exists and shows no column** to the user of the
  connection is reported with every column missing, not as a missing
  table: the check asks `to_regclass` first and reads the columns
  after it.

Decided without asking:

- `SchemaFinding` has the properties `severity`, `table`, `column` and
  `message`, an enum `SchemaFinding.Severity` with `ERROR` and
  `WARNING`, and no public constructor.
- The time columns compared are, per table: `run_at`, `locked_until`,
  `created_at`, `finished_at` and `approved_at` of the task table,
  `created_at` and `finished_at` of the cycle table, `blocked_until`
  and `blocked_at` of the block table, `started_at` of the start
  table.
- The longest id of the lane is 20 characters for `bigint`, a negative
  number with its sign, and 36 for `uuid`.
- What the queue knows of its values reaches the check through an
  internal property of `Pendenz`; nothing of it is public.
- The starter logs each warning as one WARN entry that begins with
  "pendenz schema check".
- The test helper `PostgresDatabase.dataSourceAs` gives a data source
  for another user or search path; the driver is on the classpath of
  the test fixtures only.

Counter-checks: with the comparison of widths and types switched off,
28 of the 53 tests of the check fail. With the table's name matched in
every schema of the search path, as the starter did, the two tests of
that case fail. Of the four new tests of the starter, the two that
expect a failed startup fail against the starter's old check; the two
that expect a start, with the property off and with a warning only,
pass against it, since it did not look at widths at all.

Not verified: `char(n)` for a column other than a status, as before;
the check on an embedded PostgreSQL, where the test with another role
has run only against the container; what the WARN entries of the
starter say, since no test reads the log.

## Noted in the reviews of the implementation (2026-11-28)

A review against this decision and a review of the diff by readers who
did not know it. Neither found behaviour that loses or hides work.
They found places where the check reported too much or too little, and
the table of the decision changes in five rows:

| Column | Now | Before |
|---|---|---|
| `idempotency_key` | the longest key among the next ten occurrences of each schedule | `schedule:`, the name, `@` and 30 characters |
| name columns of the limit and rate tables | the longest name the queue seeds there: fixed names and patterns of task types that declare a limit or a rate | the longest fixed resource name |
| resource and name columns of the start and block tables | as before, as a warning | an error |
| `created_by` of the cycle table | as before, as a warning | an error |
| `last_error`, the warning | the text with a deadline in microseconds, 146 characters for a worker id of nine | with nanoseconds, 149 |

- **The key of a schedule was taken too long.** `Schedule.cron`,
  `daily` and `every` on whole seconds give fire times of 20
  characters. With 30, a column that took every key was an error, and
  an application with the starter did not start.
- **Values the queue may write were errors.** A fixed resource name
  reaches the limit and rate tables only when its type declares a
  limit or a rate, the start table only under a rate, the block table
  only when a handler reports the resource unavailable, and the
  creator of a schedule the cycle table only when a scheduled task
  starts a cycle. The first is not compared any more; the others are
  warnings, by the definition of the two severities above. A
  `last_error` too narrow for the class name stays an error.
- **A pattern the queue seeds was not compared.** A resource per
  payload with a limit or a rate seeds it under its pattern when a
  worker starts; a name column too narrow for it failed there.
- **The estimate for an expired lock was three characters long.** The
  deadline in the text is read from a `timestamptz` column, which
  keeps microseconds.
- **A status of `char(n)` that was also too narrow** gave two findings
  for one column. It gives the one for the type now.
- **Payload columns are among the columns that must exist.** The
  starter's check had not looked at them either; a missing one failed
  the first enqueue of its type. Their types and widths are still not
  compared, also not for the warning on `timestamp` without time
  zone, which covers the columns of the queue's own mappings.
- **A table is resolved with one statement**, where the first
  implementation asked `to_regclass` twice.
- **Tests added:** the five time columns that had none, a narrow
  `lane` without cycles, a table that shows the user no column, a
  schedule whose fire times carry milliseconds.

With each corrected rule switched back in turn, the tests for it fail.

Left as it is: the role of the test with column privileges is not
dropped, it goes with the test server; with more than one queue in the
context the starter checks none, as before.

Note of 2026-12-18: [ADR 0067](0067-successor-cycles.md) adds a value
the queue writes by itself: the creator `successor:<type>` of the cycle
a rule plans, and of that cycle's tasks. The check reports a
`created_by` column of the cycle table or of the task table that is
too narrow for the creator of a registered rule, as an error.
