# Column widths checked at startup

- Status: proposed
- Date: 2026-11-26

## Context

The schema belongs to the application (principle 2): the table is
created by a migration of the application, and the generated DDL is a
starting point. A migration can give a column a smaller width than the
generated `varchar(200)`, `varchar(32)` or `text`.

Some values the library writes into these columns are its own, and it
knows them when the queue is built: the status names, the names of the
registered task types, the worker id, the creator of a schedule's
occurrences, the lane of a cycle, the text of an expired lock. A column
that is too narrow for one of them is found today when the value is
first written. For some values that is the first enqueue. For others it
is late, and the failure is not at the place of the cause:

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
  `RETRY_PENDING` as well.
- **`locked_by varchar(8)`**, with the default worker id: none of
  twenty tasks had run after 2 s; 31 polls failed at the claim with
  `value too long for type character varying(8)`.
- **`last_error` too narrow for the text of an expired lock**: measured
  in ADR 0049.
- **What the catalog reports.** `information_schema.columns` gives
  `character varying` and the length for a `varchar(n)`, `character`
  and the length for a `char(n)`, and for a column of a domain over
  `varchar(50)` the base type, the length 50 and the domain's name.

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
to `PostgresDdl`, with `@JvmStatic`. It reads `information_schema` and
writes nothing. It takes the queue, because the queue knows its tables,
its registered types, its schedules and its worker id. For a queue
without tables, in memory or on a store of the application, it returns
no findings.

A `SchemaFinding` names the table, the column where there is one, a
severity and a message that says what would not fit:

- `ERROR`: a value the queue will write does not fit, or a table or
  column is missing.
- `WARNING`: a value the queue may write does not fit, and the queue
  goes on without it.

The function returns the findings and does not throw for them. The core
does not call it by itself: not when the queue is built and not when a
worker starts.

### What is compared

Only columns the catalog reports with a length, `varchar(n)` and
`char(n)`, also through a domain. A `text` column and a `varchar`
without a length take every value.

| Column | Must take | Severity |
|---|---|---|
| `status` of the task table | the longest status name, `AWAITING_APPROVAL` | error |
| `status` of the cycle table | the longest cycle status name | error |
| task type | the longest registered type name | error |
| `locked_by` | the worker id of this queue | error |
| `created_by` | `schedule:` and the longest schedule name | error |
| `lane` | `cycle:` and the longest id of the id type, when cycles are on | error |
| `resource`, and the name columns of the limit, rate, start and block tables | the longest resource name fixed on a registered type | error |
| `last_error` | the class name of `LockExpiredException`, which is what ADR 0049 writes when the text is refused | error |
| `last_error` | the message of an expired lock with this queue's worker id | warning |

The missing tables and columns the starter checks today become findings
of the same function, with the messages they have now.

Not compared, because the queue does not know the values: idempotency
keys, correlation ids, actors, lanes and resources computed from a
payload, the texts of the application's exceptions, payload columns.

Not looked at: `CHECK` constraints, triggers, policies, the type of a
column beyond its length.

### In the Spring starter

The startup check of the starter calls the function. Findings of
severity error fail the startup, all of them in one message; warnings
are logged at WARN. `pendenz.schema-check=false` turns both off, as it
turns the check off today.

### Tests

On PostgreSQL, one test per row of the table above: the column narrowed
by `ALTER TABLE`, the finding with its column and severity, and no
finding at the width that just fits. A table of the generated DDL has
no findings. A domain over a narrow `varchar` is found; a `text` column
is not.

In the starter: a narrow `status` fails the startup naming the column;
a `last_error` that takes the class name and not the message starts and
logs the warning; with the property off, neither. The existing tests of
missing tables and columns stay.

In Java: the function is called and a finding is read.

## Rejected alternatives

- **Leave it to the first write.** For the columns above the first
  write that fails is late, and with `status` and `locked_by` it stops
  a worker.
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
- Constraints, triggers and values of the application are not covered;
  ADR 0049 and
  [ADR 0050](0050-a-promotion-that-fails.md) treat what the worker does
  when a write is refused all the same.
- Public API: `PostgresSchemaCheck`, `SchemaFinding` and its severity
  in the core, visible in `core/api/*.api`. The starter's own check
  becomes a caller of the function; its bean signature stays.
- Documentation: the guide under "Create the table", the Spring
  documentation on `pendenz.schema-check`, the Java documentation with
  the call.

## Open decisions

Each with the proposal this draft follows.

1. **Where the check lives.** A function in the core that the starter
   calls (proposed), or the starter alone.
2. **What it returns.** A list of findings (proposed), or an exception.
3. **Whether the core calls it by itself.** No (proposed), or when a
   worker starts.
4. **Errors and warnings.** As in the table (proposed); in particular a
   `last_error` narrower than the message of an expired lock is a
   warning and not an error.
5. **PostgreSQL only.** An object next to `PostgresDdl` (proposed), or
   a method of `SqlDialect`.
6. **The names.** `PostgresSchemaCheck.check` and `SchemaFinding`
   (proposed).
7. **Column types.** Not compared beyond the length (proposed), or
   also whether a column has the type the generated DDL gives it.
