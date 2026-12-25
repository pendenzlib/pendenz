# Guide

From a task type to a running worker, what happens when a handler
fails, and what to do with the rows afterwards. The concepts behind each step are in
[`concepts.md`](concepts.md); Java and Spring have pages of their own,
[`java.md`](java.md) and [`spring.md`](spring.md).

## Declare a task type

A task type has a name and a payload. The payload is one JSON column by
default; spread it over typed columns instead and SQL can read, write and
join the fields:

```kotlin
data class SendInvoice(val invoiceId: Long, val customer: String)

val sendInvoiceType = TaskType.columns<SendInvoice>(
    "send-invoice",
    columns = listOf(PayloadColumn("invoice_id", SqlType.BIGINT), PayloadColumn("customer", SqlType.TEXT)),
    toColumnValues = { mapOf("invoice_id" to it.invoiceId, "customer" to it.customer) },
    toPayload = { SendInvoice(it.getLong("invoice_id"), it.getString("customer")) },
)
```

With kotlinx-serialization, `TaskType.json<SendInvoice>("send-invoice")`
keeps the payload in one `jsonb` column. Without it, a `PayloadCodec`
does the conversion, such as Jackson's in `pendenz-serialization-jackson`.

`TaskType.columns` needs at least one column. A task type whose tasks
carry no data, such as one computation per cycle, is a JSON type with
`Unit` as its payload: `TaskType.json<Unit>("compute-trends")`,
enqueued with `Unit` or, in a cycle, as `CycleTaskDefinition.of(listOf(Unit))`.

A payload column has one of the types of `SqlType`. `toColumnValues`
gives a value of the class in the table, and `toPayload` reads it with
the accessor beside it, which throws when the column is null; each has a
counterpart that returns null instead, such as `getLongOrNull`:

| `SqlType` | Class | Accessor |
|---|---|---|
| `BIGINT` | `Long` | `getLong` |
| `INTEGER` | `Int` | `getInt` |
| `TEXT` | `String` | `getString` |
| `BOOLEAN` | `Boolean` | `getBoolean` |
| `NUMERIC` | `BigDecimal` | `getDecimal` |
| `TIMESTAMPTZ` | `Instant` | `getInstant` |
| `DATE` | `LocalDate` | `getDate` |
| `UUID` | `UUID` | `getUuid` |
| `JSONB` | `String`, the document as text | `getJson` |

## Create the table

The table is yours (principle 2): Pendenz generates the DDL, your
migration tool runs it. Pass the task types that live in the table, so
their payload columns are included:

```kotlin
println(PostgresDdlGenerator.createTable(TaskTable(name = "billing_task"), sendInvoiceType))
```

The id column is `bigint` by default; `TaskTable(IdType.UUID, "billing_task")`
gives you UUIDs instead, and `enqueue` accepts an id of your own either way.

The names of the table and of its columns are the application's choice:
`TaskColumnMapping` maps every concept to a column, for example
`TaskTable(IdType.UUID, "billing_job", TaskColumnMapping(status = "state"))`.
The values are not. The
`status` column holds the seven names of the
[status model](concepts.md#tasks-and-their-status) as text, so a table
that holds other values there, such as `pending` or `finished`, is
migrated to these names, with everything that reads it, before a queue
works on it.

A migration written in SQL takes the generated text once: print the
DDL, from a test or a `main`, and paste it into the migration file; the
optional tables, the views and the functions come the same way. A table
written by hand, for example with the application's names for
constraints and indexes, serves as well when its columns and their
types are those of the generated one. The
[schema check](#check-the-schema-against-the-queue) then finds a column
that is missing or too narrow. It does not compare indexes or
constraints: the [indexes](#indexes-the-queries-expect) are copied from
`PostgresDdlGenerator.createIndexes(taskTable)`, and one that is missing or misspelt shows
only as a slow query.
The table and its DDL, `TaskTable`, `IdType`, `PostgresDdlGenerator` and
`PostgresOperatorDdlGenerator`, are in the package `io.github.pendenzlib.schema`.
A queue of JSON task types with default settings needs nothing else
beside the root package `io.github.pendenzlib`; the types of a feature
and the parts an application replaces have a package each below it
([ADR 0062](adr/0062-the-packages-of-the-core.md)):

| Package | Holds |
|---|---|
| root | `Pendenz`, `WorkerOptions`, `TaskType`, the handler and its context, results, `HoldOnEnqueueRule`, `Retention`, the retry policy, the exceptions a handler throws, `EnqueueOptions`, `EnqueueRequest`, the status model and the read model |
| `payload` | `PayloadCodec`, `PayloadMapping` and its columns, `PayloadMigrator` |
| `schedule` | `Schedule`, `ScheduleState` |
| `cycle` | `CycleService`, `CycleOptions`, `PlanOptions`, `CycleTaskDefinition`, `CycleSource`, `CyclePlan`, `CycleResource`, `CycleRecurrence`, `CycleRecord`, `CycleStatus` and the other types of cycles |
| `resource` | `ResourceService`, `TaskResourceAssignment`, `ResourceLimit`, `ResourceRate`, `ResourceBlock` |
| `claim` | `ClaimStrategy`, `FairClaimStrategy`, `FifoClaimStrategy` |
| `listener` | `TaskListener`, `TaskInterceptor`, `LastErrorFormatter`, `CallerContextProvider`, `OperatorMove`, `QueueOperation` |
| `connection` | `ConnectionProvider` |
| `schema` | the table mappings, the DDL generators, the schema check |
| `store` | the store SPI: `TaskStore`, `CycleStore` and the types they exchange |
| `store.jdbc` | `JdbcTaskStore`, `SqlDialect`, `PostgresSqlDialect` |
| `store.memory` | `InMemoryTaskStore` |

The other modules have packages of their own beside these:
`io.github.pendenzlib.javaapi` holds the Java facade `PendenzJava`,
`io.github.pendenzlib.spring` the connection provider for Spring and
`io.github.pendenzlib.spring.boot` the starter's `TaskRegistration`,
`ScheduleRegistration` and `PendenzCustomizer`.

`PostgresOperatorDdlGenerator` generates views and functions for operators, see
[`concepts.md`](concepts.md#operating-with-sql). The optional tables for
cycles, resource limits, resource blocks and resource rates come from
`PostgresDdlGenerator.createCycleTable`, `createResourceLimitTable`,
`createResourceBlockTable`, `createResourceRateTable` and
`createResourceStartTable`; those for recurring cycles and for execution
timeouts from `createCycleRecurrenceTable` and
`createExecutionTimeoutTable`. Each takes the mapping of its table, the
one the `enable...()` call on the builder gets as well:
`createResourceStartTable` takes a `ResourceStartTable`, and so on. A `main` that
prints the schema of a queue with cycles and limits:

```kotlin
val tasks = TaskTable(IdType.BIGINT, "billing_task")
val cycles = CycleTable(IdType.BIGINT, "billing_cycle")    // the id type of the task table

fun main() {
    println(PostgresDdlGenerator.createTable(tasks, sendInvoiceType))
    println(PostgresDdlGenerator.createCycleTable(cycles))
    println(PostgresDdlGenerator.createCycleProgressView(tasks, cycles))
    println(PostgresDdlGenerator.createResourceLimitTable(ResourceLimitTable("billing_resource_limit")))
    println(PostgresOperatorDdlGenerator.createViews(tasks))
    println(PostgresOperatorDdlGenerator.createFunctions(tasks, cycles))
}
```

### A column of your own

A column the application adds is filled in one of two ways:

- **As a payload column.** A type made with `TaskType.columns` lists the
  column, and the enqueue writes what `toColumnValues` returns for it. A
  `tenant` that support staff filter by is a field of the payload then.
  Two types that list a column of the same name and type share it.
- **By the database.** A column that no type lists is not named by any
  statement that inserts a task, so its default, a generated column or a
  trigger fills it. With a JSON payload, a generated column makes a
  field of the document a column:

  ```sql
  ALTER TABLE billing_task ADD COLUMN tenant text GENERATED ALWAYS AS (payload->>'tenant') STORED;
  ```

A foreign key, a check or an index on such a column is the
application's. `NOT NULL` on a payload column refuses the tasks of every
type that does not list the column, and on any other column without a
default it refuses every task. An archive table of
`Retention.archive` takes the rows by position and needs the same
columns in the same order, a generated one as a plain column.

The worker writes three things to a row without a handler having run:
the promotion of a due task to `PENDING`, the claim, and the failed
attempt of an expired lock. A constraint or a trigger of the
application has to let these through. A row that refuses its claim
fails the poll that meets it, and the workers of its type claim nothing
until the row is repaired. A row that refuses its promotion and an
expired lock that cannot be written are set aside, see
[When the promotion of a due task is refused](#when-the-promotion-of-a-due-task-is-refused)
and
[When an expired lock cannot be recorded](#when-an-expired-lock-cannot-be-recorded).
A rule the database checks at the commit, such as a deferred constraint
trigger, is met by neither: the commit of the poll throws, and the poll
fails until the row is repaired.

An existing table is brought to a new version of the status model with
the statements under
[A table created by an earlier version](#a-table-created-by-an-earlier-version).

`pendenz.schema` reports which of these tables a queue on the database
store uses: the task table, and each optional table only when its
`enable...()` call turned it on; it is null for `inMemory()` and for a
`store(...)` of the application.

### Check the schema against the queue

A migration of the application can leave a table out or give a column
less room than the generated DDL. `PostgresSchemaCheck` compares the
tables of a queue with what the queue will write into them and returns
what it finds
([ADR 0051](adr/0051-column-widths-checked-at-startup.md)):

```kotlin
val findings = PostgresSchemaCheck.check(dataSource, pendenz)
check(findings.none { it.severity == SchemaFinding.Severity.ERROR }) { findings.joinToString("\n") }
```

It reads the catalog and writes nothing, and nothing in the core calls
it: an application calls it at startup or in a test of its migrations.
The Spring starter calls it at startup, see [`spring.md`](spring.md).
The `DataSource` is the one the queue was built on, so that a table
named without its schema is the one the queue's statements reach.

| Finding | Severity |
|---|---|
| a table the queue uses, a column its mapping names, or a payload column of a registered task type is missing | error |
| `status` cannot take the longest status name, 9 characters as in `SCHEDULED` | error |
| the type column cannot take the longest registered task type | error |
| `locked_by` cannot take the worker id of this queue | error |
| `created_by` or `idempotency_key` of the task table cannot take what a registered schedule writes | error |
| `created_by` of the cycle table cannot take the creator of a schedule, which a cycle started by a scheduled task gets | warning |
| `lane` cannot take `cycle:` and an id, with cycles on | error |
| `resource` of the task table cannot take a resource name fixed on a task type | error |
| the limit or rate table cannot take a name the queue seeds there when a worker starts | error |
| the start or block table cannot take a resource name fixed on a task type | warning |
| `last_error` cannot take the class name written for an expired lock | error |
| `last_error` cannot take the text of an expired lock | warning |
| `status_reason` cannot take `cycle paused`, the reason the pause of a cycle writes, with cycles on | warning |
| a status column is `char(n)`: the status comes back padded with spaces | error |
| a time column is `timestamp` without time zone | warning |

Widths are compared for `varchar(n)` and `char(n)`, also through a
domain; `text` takes everything. The idempotency key of a schedule is
measured on its next occurrences: 20 characters for the fire time of a
schedule on whole seconds, more for one with a fraction. The worker id is compared for the
queue that is checked, so a node with a longer host name can have a
finding where another has none. A column the user of the connection has
no privilege on is reported as missing.

The check knows only values the queue knows when it is built. It does
not look at idempotency keys, actors or error texts of the application,
at `CHECK` constraints, indexes, triggers or policies, nor at the
archive table of a retention rule. A write the table refuses all the same is treated
as the sections on a refused
[outcome](#when-the-outcome-cannot-be-written),
[promotion](#when-the-promotion-of-a-due-task-is-refused) and
[expired lock](#when-an-expired-lock-cannot-be-recorded) describe.

### Indexes the queries expect

`createTable` ends with the indexes the library's own queries rely on;
`PostgresDdlGenerator.createIndexes(taskTable)` prints them alone, for a table you write
yourself or one you add Pendenz to. Names are the table name plus the
suffix, shortened with a hash when they would exceed 63 bytes
([ADR 0028](adr/0028-indexes-on-the-task-table.md)).

| Suffix | Columns | Used by |
|---|---|---|
| `_claim_idx` | `(status, task_type, lane, priority, run_at, id) INCLUDE (resource)` | every poll: due groups, claims |
| `_due_idx` | `(run_at) WHERE status IN ('SCHEDULED')` | every poll: promoting due tasks |
| `_running_idx` | `(resource) WHERE status = 'RUNNING'` | resource limits, expired locks |
| `_held_idx` | `(resource) WHERE status = 'CANCELLED' AND locked_by IS NOT NULL` | resource limits, the sweep of locks left by dead workers, the pass for cycles (ADR 0061) |
| `_lane_idx` | `(lane, status) WHERE lane IS NOT NULL` | cycles |
| `_retention_idx` | `(task_type, finished_at) WHERE status IN ('SUCCEEDED', 'FAILED', 'CANCELLED')` | retention |
| `_creator_idx` | `(created_by, created_at DESC, id DESC) WHERE created_by IS NOT NULL` | `readTasks(TaskQuery)` by creator, the MCP listing |
| `_correlation_idx` | `(correlation_id) WHERE correlation_id IS NOT NULL` | follow-ups by correlation |
| `_idempotency_idx` | unique `(task_type, idempotency_key)` | idempotency keys |

Two are left to you: with `FifoClaimStrategy`, add `(status, priority DESC,
run_at, id)`; to list tasks without a creator filter on a large table,
add `(created_at DESC, id DESC)`. `locked_until` has no index on
purpose, so the heartbeat stays a cheap update.

A poll with `FairClaimStrategy` first reads which groups of priority,
type and lane have due tasks ([ADR 0076](adr/0076-the-read-of-the-due-groups.md)).
With up to 250 groups the store walks the claim index from one group to
the next, and the time does not follow the number of tasks that wait.
Tasks that wait for a full or blocked resource are the exception: the walk
passes over them one by one, so its time grows with their number. With
more groups the store reads every due task, so a long backlog slows the
polls; with many tasks on full resources in addition, such a poll takes
up to about twice as long as that read alone. Every lane with due tasks counts, and so does each priority
within a lane; cycles and tenants are lanes. Measured with one worker, an
empty handler and 200,000 due tasks: 501 tasks per second with 250 lanes,
63 with 251.

The walk needs a valid B-tree index without a predicate that begins with
status and type, in either order, followed by lane and priority, all
ascending with nulls last and with the collation and the default
operator class of the column. The status and the type column have to be
`text` or `varchar`; with another type, such as an enum, the store reads
every due task. A store looks for one in the catalog once,
before its first read of the groups. Without one it reads every due task
on every poll and logs one entry at INFO that names the columns. An index
created or dropped later counts from the next start of the application;
restart it after dropping the claim index, because until then each read
of the groups can take seconds. `resource` in the index is optional: it
spares the read of the rows when many tasks wait for a full resource.

### Privileges of the queue's user

The queue runs no DDL, so the user of its connections does not have to
own a table. It needs `USAGE` on the schema and the privileges below,
each on the whole table. The first line of a table is what a worker
needs as soon as the table is enabled; the lines after it come with
what the application uses.

| Table | Privileges | Needed for |
|---|---|---|
| task table | `SELECT`, `INSERT`, `UPDATE` | enqueue, claim, heartbeat, outcome, every call that reads or moves a task |
| | `DELETE` | a task type with a retention rule that deletes or archives |
| archive table of a retention rule | `INSERT` | moving finished tasks into it |
| cycle table (`enableCycles`) | `SELECT`, `INSERT`, `UPDATE` | starting, planning, pausing, finishing and cancelling cycles; the pass for cycles locks rows with `FOR UPDATE` |
| | `DELETE` | a task type with a retention rule, whose finished cycles go with their tasks |
| recurrence table (`enableRecurringCycles`) | `SELECT`, `UPDATE` | the pass for cycles, which locks the row with `FOR UPDATE` while it plans; it writes nothing into it |
| | `INSERT` | a recurrence declared on the builder; `cycles.setRecurrence` |
| | `DELETE` | `cycles.removeRecurrence` |
| limit table (`enableResourceLimits`) | `SELECT` | every poll |
| | `INSERT` | a limit declared on a task type; with `UPDATE`, `resources.setLimit` |
| | `DELETE` | `resources.removeLimit` |
| rate table (`enableResourceRates`) | `SELECT` | every poll |
| | `INSERT` | a rate declared on a task type; with `UPDATE`, `resources.setRate` |
| | `DELETE` | `resources.removeRate` |
| start table (`enableResourceRates`) | `SELECT`, `INSERT`, `DELETE` | every poll counts and records starts, the maintenance sweep deletes old ones |
| block table (`enableResourceBlocks`) | `SELECT`, `DELETE` | every poll reads the blocks, the maintenance sweep deletes expired ones; `resources.unblock` |
| | `INSERT`, `UPDATE` | a handler that throws `ResourceUnavailableException`; `resources.block` |
| timeout table (`enableExecutionTimeouts`) | `SELECT` | every poll that claimed a task |
| | `INSERT`, `UPDATE` | `setExecutionTimeout` |
| | `DELETE` | `removeExecutionTimeout` |

The ids of the generated tables are identity columns or
`gen_random_uuid()`; neither needs a privilege on a sequence. A table
written with `bigserial` needs `USAGE` on its sequence for the user
that inserts.

Three things run with privileges this list does not name:

- A cycle started from a query (`CycleTaskDefinition.query`) reads the tables
  of the application in the queue's statement; its user needs `SELECT`
  on them.
- The calls that take a `Connection` of the application, such as
  `enqueue` in its transaction, run as the user of that connection.
- The generated views and functions of `PostgresOperatorDdlGenerator` run with
  the privileges of whoever calls them: an operator who calls
  `_restart` needs `UPDATE` on the task table.

The schema check does not compare privileges. A table or column the
user may not use at all is reported as missing; a table it may read
and not write gives no finding. What a missing privilege does depends
on where it is missing: a call of the application throws the
`SQLException` of the database, a poll that fails claims nothing and
is logged at `ERROR` every poll interval, and a part of the
maintenance sweep or of the pass for cycles that fails is logged at
`ERROR` while the other parts run. A limit, rate or recurrence
declared in code that cannot be inserted ends `runWorker` with the
exception of the database before the first poll.

### A table created by an earlier version

The status model changed after 0.5
([ADR 0053](adr/0053-a-finished-task-can-run-again.md),
[ADR 0054](adr/0054-one-status-for-a-task-that-is-held.md),
[ADR 0055](adr/0055-the-status-of-a-task-between-two-attempts.md)), and
the reason for a status has a column of its own
([ADR 0056](adr/0056-the-reason-for-the-status-of-a-task.md)). A table that an
earlier version created needs the following before workers of this
version start; workers of the earlier version are stopped first, since
one that still runs writes the old names. The statements are shown for
a table `billing_task`.

```sql
-- The reason for a status has a column of its own, beside last_error
ALTER TABLE billing_task ADD COLUMN status_reason text;
-- with Retention.archive: the archive table takes the rows by position and needs the column as well
ALTER TABLE billing_task_archive ADD COLUMN status_reason text;

-- TaskStatus no longer has REJECTED: a refused result is FAILED and keeps its result.
-- The validator's reason moves to the new column; last_error holds only what an attempt left.
UPDATE billing_task SET status = 'FAILED', status_reason = last_error, last_error = NULL, version = version + 1
WHERE status = 'REJECTED';

-- Retention reads failed rows through the index
DROP INDEX billing_task_retention_idx;
CREATE INDEX billing_task_retention_idx ON billing_task (task_type, finished_at)
    WHERE status IN ('SUCCEEDED', 'FAILED', 'CANCELLED');

-- Views and functions are created without OR REPLACE: drop them, then run the generated DDL again
DROP VIEW billing_task_failures, billing_task_stuck, billing_task_needs_human;
DROP FUNCTION billing_task_restart, billing_task_complete, billing_task_quarantine,
    billing_task_cancel, billing_task_approve, billing_task_decline;
DROP FUNCTION billing_cycle_cancel;  -- with a cycle table
DROP VIEW billing_cycle_progress;    -- with a cycle table: it has a column per status

-- AWAITING_APPROVAL and QUARANTINED are one status, ON_HOLD, with the reason in status_reason.
-- The generated CHECK refuses the new name, so it goes first and comes back with the current list.
ALTER TABLE billing_task DROP CONSTRAINT billing_task_status_check;
UPDATE billing_task SET status = 'ON_HOLD', status_reason = 'awaiting approval', last_error = NULL,
    version = version + 1
WHERE status = 'AWAITING_APPROVAL';
-- The reason of a quarantine moves; a held task has a reason, so a row without a text gets one
UPDATE billing_task SET status = 'ON_HOLD', status_reason = COALESCE(last_error, 'quarantined'),
    last_error = NULL, version = version + 1
WHERE status = 'QUARANTINED';

-- decline wrote its reason to last_error of the CANCELLED row. A task that never ran has no error,
-- so its text is that reason; for a task that ran before, the two cannot be told apart.
UPDATE billing_task SET status_reason = last_error, last_error = NULL, version = version + 1
WHERE status = 'CANCELLED' AND attempts = 0 AND last_error IS NOT NULL;

-- TaskStatus no longer has RETRY_PENDING: a task that waits for its next attempt is SCHEDULED
UPDATE billing_task SET status = 'SCHEDULED', version = version + 1 WHERE status = 'RETRY_PENDING';

ALTER TABLE billing_task ADD CONSTRAINT billing_task_status_check CHECK (status IN (
    'PENDING', 'SCHEDULED', 'ON_HOLD', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED'));

-- The mapping names who resumed a task; either rename the columns or map the concepts to the old names
ALTER TABLE billing_task RENAME COLUMN approved_by TO resumed_by;
ALTER TABLE billing_task RENAME COLUMN approved_at TO resumed_at;
-- with Retention.archive: the archive table takes the rows by position, so these two change only
-- what its columns are called. With the mapping to the old names they are left out.
ALTER TABLE billing_task_archive RENAME COLUMN approved_by TO resumed_by;
ALTER TABLE billing_task_archive RENAME COLUMN approved_at TO resumed_at;
```

Instead of the two renames, `TaskColumnMapping(resumedBy = "approved_by",
resumedAt = "approved_at")` keeps the columns as they are. The reason
`awaiting approval` is an example: it is what `cycles.resumeHeld` is called
with for these rows, and a rule of this version writes the reason it
returns. Rows that were `QUARANTINED` keep the reason they have, now in
`status_reason`; those of a paused cycle carry `cycle paused` there and
are given back by `cycles.resume` as before. The text `quarantined` for a
row without one is an example as well. A `REJECTED` row that keeps its
text in `last_error` is `FAILED` with a result and no reason: neither
the view `_failures` nor `pendenz-mcp` shows it as refused. A task that
was declined after it had run keeps the reason of the decline in
`last_error`, where it stands beside the errors of attempts: the
statement moves the text only for tasks that never ran. A row that
waits with `deferred until ...` in `last_error`, written by an earlier
version, keeps that text until its next outcome and runs as every
`SCHEDULED` row. The archive table needs the new column at the same
position as the task table, since rows are archived with `INSERT ...
SELECT *`; with the column in the task table alone the queue starts and
every sweep of a type with `Retention.archive` fails and is logged,
without losing a row. Until the rows are renamed and the `CHECK`
replaced, an enqueue that is held and the pause of a cycle fail at the
caller with the error of the database.

Recurring cycles ([ADR 0059](adr/0059-recurring-cycles.md),
[ADR 0069](adr/0069-recurring-cycles-at-a-fixed-interval.md)) need a
table of their own, which `enableRecurringCycles()` turns on and
`PostgresDdlGenerator.createCycleRecurrenceTable(CycleRecurrenceTable())`
generates:

```sql
CREATE TABLE pendenz_cycle_recurrence (
    task_type varchar(200) PRIMARY KEY,
    enabled boolean NOT NULL DEFAULT true,
    interval interval CHECK (interval >= interval '1 millisecond'
                             AND extract(year FROM interval) = 0 AND extract(month FROM interval) = 0),
    cron varchar(200),
    zone varchar(64),
    anchor timestamptz,
    CHECK ((interval IS NULL) <> (cron IS NULL)),
    CHECK (zone IS NULL OR cron IS NOT NULL),
    CHECK (anchor IS NULL OR (interval IS NOT NULL AND isfinite(anchor)))
);
```

A row with `interval` and an `anchor` starts cycles at the anchor and
every interval after it; a row with `interval` alone starts the next
cycle so long after the end of the last one. A table that was created
before the column `anchor` existed, from a build between 0.5.0 and
0.6.0, also has the interval under its earlier name `every`
([ADR 0073](adr/0073-the-default-names-of-the-schema.md)). Instances of
the earlier build are stopped first, because they read `every`; then
both statements run, **before** the build that knows the columns is
deployed:

```sql
ALTER TABLE pendenz_cycle_recurrence RENAME COLUMN every TO interval;
ALTER TABLE pendenz_cycle_recurrence
    ADD COLUMN anchor timestamptz,
    ADD CHECK (anchor IS NULL OR (interval IS NOT NULL AND isfinite(anchor)));
```

Without the column `anchor` a queue that declares a recurrence on its
builder throws when a worker starts and at `runPending`, so it runs no
task; any other queue plans for no recurrence; the schema check reports
the column as an error.

A queue that does not call `enableRecurringCycles()` needs no such
table and runs as before. The cycles of a recurrence and their tasks
carry `recurrence:` and the name of the type in `created_by`; the
schema check reports a column that is too narrow for it as a warning.

The cycles a rule of `cycleAfter` plans and their tasks carry
`successor:` and the name of the predecessor type in `created_by`
([concepts](concepts.md#successor-cycles)). A column that is too narrow
for it fails every start of the predecessor type, so the schema check
reports it as an error, on the task table and on the cycle table. The
rule needs no table of its own; a cycle table with `bigint` ids needs
a default for the id, as the generated one has, because the queue
inserts the successor without an id.

Execution timeouts that operators change while the application runs
([ADR 0060](adr/0060-the-execution-timeout-of-a-task-type-at-runtime.md))
need a table of their own, which `enableExecutionTimeouts()` turns on
and `PostgresDdlGenerator.createExecutionTimeoutTable(ExecutionTimeoutTable())`
generates:

```sql
CREATE TABLE pendenz_execution_timeout (
    task_type varchar(200) PRIMARY KEY,
    execution_timeout interval NOT NULL
        CHECK (execution_timeout >= interval '1 millisecond'
               AND extract(year FROM execution_timeout) = 0 AND extract(month FROM execution_timeout) = 0)
);
```

The table is empty until an operator sets a timeout; nothing is inserted
from code. The user of the queue needs `SELECT` on it, and `INSERT`,
`UPDATE` and `DELETE` when the application calls `setExecutionTimeout`
or `removeExecutionTimeout`. The schema check reports a missing table
or column at startup, and it does not see a missing privilege: a
worker that may not read the table claims nothing and logs the poll
that failed at `ERROR`, once per `failureLogInterval` while it lasts
(see [When a step of the worker keeps failing](#when-a-step-of-the-worker-keeps-failing)). A queue
that does not call `enableExecutionTimeouts()` needs no such table and
runs as before.

A cycle table needs more, also in an application that plans no cycle
([ADR 0057](adr/0057-planned-cycles.md)): four columns, the status
`PLANNED` in its check, and an index on the planned cycles. The
statements are shown for a table `billing_cycle` with `bigint` ids; with
`uuid` ids `predecessor_id` is a `uuid`.

```sql
ALTER TABLE billing_cycle
    ADD COLUMN starts_at timestamptz,
    ADD COLUMN predecessor_id bigint,
    ADD COLUMN awaited_predecessor_end varchar(32),
    ADD COLUMN started_at timestamptz;

-- A cycle that exists got its tasks when its row was inserted
UPDATE billing_cycle SET started_at = created_at;

ALTER TABLE billing_cycle DROP CONSTRAINT billing_cycle_status_check;
ALTER TABLE billing_cycle ADD CONSTRAINT billing_cycle_status_check CHECK (status IN (
    'PLANNED', 'ACTIVE', 'PAUSED', 'FINISHED', 'CANCELLED'));

-- The pass for cycles reads the planned cycles through it
CREATE INDEX billing_cycle_planned_idx ON billing_cycle (id) WHERE status = 'PLANNED';

-- The cancel function takes a planned cycle, the progress view shows the four columns:
-- drop both, as above, then run the generated DDL again
```

Without the four columns every read of a cycle row fails, and with it
`cycles.find` and the pause, the resume and the cancel of a cycle; the
pass for cycles logs the failed read at `ERROR` once per interval, and
the schema check reports each missing column as an error. A row the
`UPDATE` is not run for shows no start time. A status check that still
has four values refuses the insert of a planned cycle and nothing else;
without the index the pass reads the whole cycle table.

A cycle table of a version before
[ADR 0064](adr/0064-pausing-a-planned-cycle.md) needs one column more,
again also in an application that pauses no planned cycle. Workers of
the earlier version are stopped first: one that still runs does not
know the column and starts a paused cycle, without an error.

```sql
ALTER TABLE billing_cycle ADD COLUMN paused boolean NOT NULL DEFAULT false;

-- The progress view shows the column at its end: drop it, then run the generated DDL again
DROP VIEW billing_cycle_progress;
```

Without the column every statement that names it fails: the insert of
`cycles.start` and `cycles.plan`, every read of a cycle row, and the
pass for cycles, which logs it at `ERROR` once per interval. The
schema check reports the missing column as an error.

A build between 0.5.0 and 0.6.0 generated four columns under earlier
names ([ADR 0073](adr/0073-the-default-names-of-the-schema.md)); 0.5.0
has none of them. Instances of the earlier build are stopped first,
because they read the old names:

```sql
ALTER TABLE pendenz_cycle RENAME COLUMN starts_after TO predecessor_id;
ALTER TABLE pendenz_cycle RENAME COLUMN starts_after_end TO awaited_predecessor_end;
-- Not where it ran already, before the column anchor was added
ALTER TABLE pendenz_cycle_recurrence RENAME COLUMN every TO interval;
ALTER TABLE pendenz_resource_rate RENAME COLUMN per TO period;
```

Or the application keeps a name and maps it, for example with
`CycleColumnMapping(predecessorId = "starts_after")`; both builds can
then run side by side. The views are dropped and generated again as
above to get their new column names.

`PostgresDdlGenerator.createIndexes(taskTable)`,
`PostgresDdlGenerator.createCycleProgressView(taskTable, cycleTable)`,
`PostgresOperatorDdlGenerator.createViews(taskTable)` and
`PostgresOperatorDdlGenerator.createFunctions(taskTable, cycleTable)` print the
current definitions. A `CHECK` constraint that still lists `REJECTED` or
`RETRY_PENDING` beside the current names takes everything this version
writes, and a `_due_idx` whose predicate still names both `SCHEDULED`
and `RETRY_PENDING` keeps serving the promotion; it may be dropped and
generated anew. A row left as `RETRY_PENDING` is not promoted, and
`find` and `readTasks` cannot read it. Before the first
sweep, look at the retention rules: `Retention.delete` and
`Retention.archive` now remove failed rows as well, see
[Retention](#retention).

## Register handlers and start a worker

```kotlin
val pendenz = Pendenz.create(TaskTable(name = "billing_task")) {
    dataSource(dataSource)
    register(sendInvoiceType) { context, payload ->
        invoiceService.send(payload.invoiceId)
    }
}

val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
pendenz.startWorker(applicationScope)
```

Handlers are instances: build them with whatever wiring the application
already has. The worker runs as a coroutine in the scope you pass, one
that lives as long as the application; the `SupervisorJob` keeps a
failure there from cancelling the application's other coroutines. Cancel
the scope, or the job `startWorker` returns, to stop the worker; running
handlers get `shutdownTimeout` to finish, see [`concepts.md`](concepts.md#stopping-a-worker).

In a process without a framework that stops the worker, a shutdown hook
does it, so that Ctrl-C or a `SIGTERM` lets running handlers finish:

```kotlin
fun main() {
    val worker = pendenz.startWorker(CoroutineScope(SupervisorJob() + Dispatchers.Default))
    Runtime.getRuntime().addShutdownHook(Thread { runBlocking { worker.cancelAndJoin() } })
    runBlocking { worker.join() }
}
```

A handler that runs longer than `shutdownTimeout` is cancelled, so the
option is at least as long as the longest run that is to finish, and
whatever stops the process has to wait longer than that before it kills
it.

### Enqueue in one process, work in another

A process that starts no worker runs no handler. It still registers
every type it enqueues: `enqueue` refuses a type that is not registered,
and a registration includes a handler. Where the real one needs what the
process does not have, one that throws takes its place:

```kotlin
val pendenz = Pendenz.create(TaskTable(name = "billing_task")) {
    dataSource(dataSource)
    register(sendInvoiceType) { _, _ -> error("this process runs no worker") }
}
```

Both processes use the same declaration of the type: its resource, its
hold rule and its payload version are applied at the enqueue. With
Spring Boot, `pendenz.worker.enabled=false` is such a process
([Spring](spring.md#the-worker)).

## When a handler fails

Whatever a handler throws is a failed attempt, and the task type's
`RetryPolicy` decides whether the task runs again and when. The default
is `ExponentialBackoffRetryPolicy()`: five attempts in all, the retries
after about 1, 2, 4 and 8 seconds. After the last attempt the task is
`FAILED`. That is a finished status: nothing happens to the task by
itself, the type's [retention](#retention) applies, and an operator can
[restart](#read-and-steer-from-code) it as long as the row exists
([ADR 0053](adr/0053-a-finished-task-can-run-again.md)).

Between two attempts the task is `SCHEDULED` with the run time the
policy gave. `attempts` says that it ran before, and `last_error` holds
the error of the failed attempt
([ADR 0055](adr/0055-the-status-of-a-task-between-two-attempts.md)):

```sql
SELECT id, task_type, attempts, run_at, last_error
FROM billing_task
WHERE status = 'SCHEDULED' AND attempts > 0;
```

```kotlin
val sendInvoiceType = TaskType.json<SendInvoice>(
    "send-invoice",
    retryPolicy = ExponentialBackoffRetryPolicy(maxAttempts = 8, initialDelay = Duration.ofSeconds(30), maxDelay = Duration.ofHours(2)),
)
val importFileType = TaskType.json<ImportFile>("import-file", retryPolicy = NoRetryPolicy)
```

| `ExponentialBackoffRetryPolicy` parameter | Default | Meaning |
|---|---|---|
| `maxAttempts` | 5 | attempts in all, the first one included |
| `initialDelay` | 1 second | delay after the first failure |
| `multiplier` | 2.0 | growth of the delay per failure |
| `maxDelay` | 1 hour | upper bound for one delay |
| `jitter` | 0.2 | share of the delay that is randomised in both directions; 0 in tests |

`NoRetryPolicy` makes the first failure the last attempt. A policy of your own is one
function. It gets a `FailedAttempt`: the attempt that failed, counted
from 1, the time, what was thrown, and the task as `TaskContext` with
its resource, lane, priority and creator. It returns the next run time
or `null` to give up:

```kotlin
val chargeType = TaskType.json<Charge>("charge", retryPolicy = RetryPolicy { failure ->
    if (failure.cause is CardDeclinedException || failure.attempt >= 3) null
    else failure.failedAt.plus(Duration.ofMinutes(5))
})

// One type for every partner; the slow partner gets more time between attempts
val callPartnerType = TaskType.json<PartnerCall>("call-partner", retryPolicy = RetryPolicy { failure ->
    val delay = if (failure.task.resource == "partner-api:slow") Duration.ofMinutes(30) else Duration.ofMinutes(1)
    if (failure.attempt >= 5) null else failure.failedAt.plus(delay)
})
```

The context also carries `createdAt`, the time the task was enqueued, so
a policy can give up by age instead of by attempts:

```kotlin
val syncLedgerType = TaskType.json<SyncLedger>("sync-ledger", retryPolicy = RetryPolicy { failure ->
    val age = Duration.between(failure.task.createdAt, failure.failedAt)
    if (age > Duration.ofDays(1)) null else failure.failedAt.plus(Duration.ofHours(1))
})
```

A policy that throws gives up: the exception is logged and the task
becomes `FAILED` with the handler's error. The context in a
`FailedAttempt` cannot enqueue follow-ups.

- A handler that runs longer than its execution timeout is cancelled,
  and the timeout counts as a failed attempt; the retry policy gets
  kotlinx-coroutines' `TimeoutCancellationException` as its cause. A
  policy that retries only the failures it names has to name this one
  to retry after a timeout.

  The cancellation reaches a handler where it suspends. A handler that
  blocks its thread, in a JDBC call, in `Mono.block()` or in a blocking
  HTTP client, is not stopped by it: it runs to its end past the
  timeout, and what it returns is recorded as a success. Two ways let
  the timeout interrupt the thread instead, for code that honours an
  interrupt:

  ```kotlin
  // inside a suspending handler
  register(countStarsType) { _, repository -> runInterruptible(Dispatchers.IO) { github.countStars(repository) } }

  // or a blocking handler as a whole, with pendenz-core-java
  register(countStarsType, JavaTaskHandler<Long, Repository> { _, repository -> github.countStars(repository) }.asTaskHandler())
  ```

  The second form is what `PendenzJava` and `TaskRegistration.blocking`
  of the Spring Boot starter register ([Java](java.md),
  [Spring](spring.md)). Either way the policy gets the
  `TimeoutCancellationException` after a timeout, and an exception the
  blocking code throws as it is, not wrapped.

  The timeout is the task type's own `executionTimeout` when it sets
  one, shorter or longer, and the worker's otherwise:

  ```kotlin
  val sendMailType = TaskType.json<Mail>("send-mail", executionTimeout = Duration.ofSeconds(30))
  val monthlyReportType = TaskType.json<Report>("monthly-report", executionTimeout = Duration.ofHours(1))
  ```

  With `enableExecutionTimeouts()` a row of the timeout table goes
  before both, shorter or longer, so that an operator changes the
  timeout of a type without a deploy
  ([ADR 0060](adr/0060-the-execution-timeout-of-a-task-type-at-runtime.md)):

  ```kotlin
  pendenz.setExecutionTimeout(monthlyReportType, Duration.ofHours(3))
  pendenz.removeExecutionTimeout("monthly-report") // back to the value from code
  ```

  A poll that claimed a task reads the table in its transaction, and
  the tasks it claimed run under what it read: a change holds for
  tasks claimed after it, and a run that has started keeps its
  timeout. A row with months or years or below one millisecond, which
  only a table without the generated check can hold, is skipped: the
  timeout from code applies and the worker logs the row at `WARN`,
  once per wrong value. A table that cannot be read fails every poll
  that claimed: its transaction is rolled back as a whole, the claim
  and with it the promotion of due tasks and the record of expired
  locks, and it is one `ERROR` line. The worker claims nothing until
  the table can be read again. A read that has to wait, behind a
  `LOCK TABLE` or an `ALTER TABLE` on the timeout table, holds the
  poll for that long, with the rows it claimed and, with resource
  limits, with their claim lock, behind which the other workers wait.

  The handler reads when its run's timeout ends from
  `context.deadline`, for example to give an HTTP client no more time
  than the run has left
  ([ADR 0042](adr/0042-creation-time-and-deadline-in-the-task-context.md)).
- A worker that dies with a task leaves a lock that expires; the next
  worker asks the policy with a `LockExpiredException` as the cause.
- An outcome the worker cannot write, for example because a follow-up
  violates a constraint, is recorded as a failed attempt with the error
  of the write; see
  [When the outcome cannot be written](#when-the-outcome-cannot-be-written).
- A payload version the handler cannot read fails the task at once,
  without asking the policy ([Payload versions](#payload-versions)).
- `RetryLaterException`, `ResourceUnavailableException` and
  `HandOverException` are decisions, not failures; the policy is not
  asked and the attempt does not count, see
  [`concepts.md`](concepts.md#decisions-a-handler-reports).

### What `last_error` says

`last_error` holds what the last failed attempt left, and nothing else.
No operator action writes it: a task that is held, resumed, cancelled or
deferred keeps the error of the attempt before. The next failed attempt
replaces it, and a success or a refused result clears it; a run that
ends in a hand-over or a deferral keeps it. The reason given for the status of a
task is in `status_reason`: the reason of a hold, of a cancel, of a
deferral or of a report that the resource is unavailable, and the
validator's reason of a refused result, which has no error
([ADR 0056](adr/0056-the-reason-for-the-status-of-a-task.md)).

A failed attempt stores `Throwable.toString()` of what was thrown in
`last_error`, on a retry and on `FAILED`. That column is read by
operators with SQL, by the views, by code through `readTasks()`, and
sometimes by agents, and exception messages can quote what the code
was working on: values a constraint refused, a URL with its query
string, parser input. One `LastErrorFormatter` per queue decides the text
instead
([ADR 0043](adr/0043-error-text-of-a-failed-attempt.md)):

```kotlin
val iban = Regex("[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}")

val pendenz = Pendenz.create {
    dataSource(dataSource)
    lastErrorFormatter { _, error ->
        // Name the innermost cause next to the outer exception, without IBANs, at most 2000 characters
        val root = generateSequence(error) { it.cause }.last()
        "${error.javaClass.name} caused by $root".replace(iban, "<iban>").take(2000)
    }
}
```

It receives the task's context, so a rule can differ by `context.type`,
and it applies to every exception that ends an attempt: what the handler
threw, its timeout, an unreadable payload, an expired lock and an
outcome that could not be written. Reasons
given on purpose, for a rejection, a deferral, a hand-over or by an
operator, are stored as given. A description that throws is logged, and
the attempt keeps only the exception's class name. Listeners still
receive the exception itself.

A failed task comes back with `restart`, from code or SQL. Its attempts
are kept, so after five failures under the default policy the restarted
task gets one more attempt, not five; set `attempts` to 0 with SQL for
a fresh start ([`sql-recipes.md`](sql-recipes.md#restart-a-failed-task)).

### When the outcome cannot be written

A handler's outcome is written in one transaction: the task's row, the
follow-ups it enqueued, the cycles it started. That write can fail
while the handler has done its work: a follow-up violates a foreign key
of the schema, a cycle's query names a table that does not exist, the
table refuses the error text by a length limit. The worker repeats the
write and then records the attempt with what the database reported,
without the follow-ups and cycles
([ADR 0048](adr/0048-an-outcome-that-cannot-be-written.md)).

How long it repeats depends on the failure. A write the database
refuses, SQL state class 22, 23 or 42, does not change by waiting and
is repeated for `refusedWriteRetryPeriod`, 300 ms by default. Any other
failure, such as a lost connection, is repeated for half the lock
timeout.

| The attempt | The write | Repeated for | Recorded then | `last_error` |
|---|---|---|---|---|
| had failed already | refused | `refusedWriteRetryPeriod` | the status the retry policy had chosen | class name of the exception |
| had failed already | failed otherwise | half the lock timeout | the status the retry policy had chosen | the handler's error |
| succeeded, was rejected, deferred or handed over | refused | `refusedWriteRetryPeriod` | a failed attempt; `FAILED` under `ExponentialBackoffRetryPolicy` | `outcome SUCCEEDED could not be recorded: ...` |
| succeeded, was rejected, deferred or handed over | failed otherwise | half the lock timeout | a failed attempt; the next attempt under `ExponentialBackoffRetryPolicy` | `outcome SUCCEEDED could not be recorded: ...` |

A task whose handler reported the task's own resource as unavailable is
to wait as `PENDING` behind the block, and a table can refuse that, by a
trigger or a rule such as `UNIQUE (customer_id) WHERE status = 'PENDING'`
while another task of the customer waits. When the database answers that
write with an error, the worker at once writes the task as `SCHEDULED`
at the time the handler gave, together with the block, and logs it at
WARN. Lifting the block does not free this task. When that write fails
as well, the two are repeated together as described above
([ADR 0078](adr/0078-a-task-behind-the-block-it-reported.md)).

The second write carries the provenance the handler attached. When the
database refuses it too, the row is written once more without the
provenance, and that is logged at WARN: a provenance the table does not
take, for example one with a NUL character, does not bring the handler
back. When the last of these writes fails as well, the row stays
`RUNNING` until its lock expires, and when an operator changed the row meanwhile, it stays
as the operator left it.

A failover of the database is such a failure for its whole length:
the connection is gone, or the database takes no write yet and answers
with SQL state 25006, read-only. Both writes fail when it lasts longer
than half the lock timeout, counted from the first try of the write.
The lock then expires, the attempt is recorded as one whose lock
expired, and the handler runs again where the retry policy allows
another attempt, although its work was done. `lockTimeout` of the
worker is the setting: 60 s by default, which covers 30 s. A longer
lock timeout covers a longer failover, and the tasks of a worker that
died wait as much longer before another worker takes them.

The retry policy and the listener receive an
`OutcomeNotRecordedException`. Its `isRefused` tells a refusal from any
other failure, and its `cause` is the exception of the write.
`ExponentialBackoffRetryPolicy` gives up on a refused write, whatever its number of
attempts, because the handler would run again for a write that is
refused again. Once the cause is removed, `restart` brings the task
back, and the handler runs again. A policy of the application decides
for itself:

```kotlin
val backoff = ExponentialBackoffRetryPolicy()
val closeInvoiceType = TaskType.json<CloseInvoice>("close-invoice", retryPolicy = RetryPolicy { failure ->
    val cause = failure.cause
    if (cause is OutcomeNotRecordedException && cause.isRefused) failure.failedAt.plus(Duration.ofMinutes(5))
    else backoff.calculateNextAttemptTime(failure)
})
```

The stored text carries the first line of what the database reported.
For a constraint violation that is the constraint's name without the
values of the row; a data exception can quote the refused value there.
A `LastErrorFormatter` receives the exception and decides otherwise.

The log has more than the stored text. Every failed try is logged with
the exception of the write, at `WARN` while the write is repeated and at
`ERROR` when the attempt is recorded without it. That exception is the
driver's: for a violated constraint its message quotes the values of the
refused row, the payload of a follow-up or the result of the task
included. A `LastErrorFormatter` does not change what is logged. Where
the row must not be in the log, `logServerErrorDetail=false` in the JDBC
URL makes the PostgreSQL driver leave out the detail that quotes it, for
every exception on these connections. The first line of a data exception
can still name a value: `invalid input syntax for type integer: "..."`.

While the write is repeated, the worker keeps the handler's result and
the task keeps its place among the worker's `parallelism`. A task type
whose handler is costly to run again sets a longer `refusedWriteRetryPeriod`,
up to half the worker's lock timeout: when the cause is removed within
it, by a migration or by correcting a row, the same write succeeds and
the handler does not run again.

```kotlin
val monthlyReportType = TaskType.json<Report>("monthly-report", refusedWriteRetryPeriod = Duration.ofSeconds(30))
```

An exception a trigger raises without an error code has SQL state
`P0001` in PostgreSQL and is not a refusal; see
[`sql-recipes.md`](sql-recipes.md#refuse-a-row-by-a-trigger). The
in-memory store does not take this path: it has no rollback, so a
follow-up that fails there leaves the task `SUCCEEDED` without it.

### When an expired lock cannot be recorded

A worker that dies with a task leaves a lock that runs out. The next
poll of a worker for the task's type records the lost attempt as failed,
with the message of a `LockExpiredException` in `last_error`: `lock
expired: worker billing-1 stopped confirming its lock, which ran until
...`. That message has up to 97 characters plus the worker id, and the
table can refuse it, or the row, like any other write
([ADR 0049](adr/0049-an-expired-lock-that-cannot-be-recorded.md)).

A poll that fails at an expired lock is rolled back. The worker then
records the expired locks one by one, each in a transaction of its own,
and polls again at once:

| The write of the failed attempt | Then | The row |
|---|---|---|
| is refused, SQL state class 22, 23 or 42 | written again with the class name `io.github.pendenzlib.LockExpiredException` as the text | the status the retry policy chose |
| the second write fails too, or the database answers with another error, such as `P0001` of a trigger | set aside for one lock timeout, then tried again | stays `RUNNING` |
| fails without an answer of the database | nothing is set aside; the next poll tries again | stays `RUNNING` |

A row that is set aside is logged at ERROR and reported to
`TaskListener.onExpiredLockNotRecorded` with the exception of the
write, once per worker and lock timeout for as long as it lasts. That
exception is the driver's: for a violated constraint its message quotes
the values of the row, so it belongs in a log and not in a place
outside callers read. It
keeps the slot of its resource and, as an occurrence of a schedule,
holds the next one back, so it needs a person: remove what refuses the
write, or move the row with SQL
([`sql-recipes.md`](sql-recipes.md#what-is-stuck)).

### When the promotion of a due task is refused

A task that waits for its run time is `SCHEDULED`, whether it was
planned for later, waits for its next attempt or was deferred by its
handler. Every poll first moves what has become
due to `PENDING`, for the whole table and not only for the task types
of its worker: it reads the ids of up to `promotionBatchSize` due rows,
the longest due first, and promotes them. A poll that moved a full
batch is followed by the next one without waiting
([ADR 0050](adr/0050-a-promotion-that-fails.md)).

The table can refuse that write: a trigger, a `CHECK` over the status,
or a rule such as `UNIQUE (customer_id) WHERE status = 'PENDING'` when
two tasks of one customer become due. The poll is rolled back. The
worker then promotes the ids of the batch in halves, each in a
transaction of its own, down to single rows, and polls again:

| The promotion of a row | Then | The row |
|---|---|---|
| throws with an answer of the database, whatever its SQL state | set aside for one lock timeout, then part of a batch again | keeps its status and its run time |
| is held by another transaction at that moment | skipped; a later poll reads it again | keeps its status |
| fails without an answer of the database | the pass ends and the poll fails; rows set aside before stay so | keeps its status |

A row that is set aside is logged at ERROR, with the stack trace the
first time and with the message of the database when it is refused
again. There is no listener event: the row is overdue and shows in
`Pendenz.readBacklog()` and in the gauge `pendenz.tasks.backlog.oldest`.
Each worker on the table finds such a row for itself. The logged
exception is the driver's: for a violated constraint its message quotes
the values of the row.

Two bounds keep a database that refuses every write, read-only after a
failover for example, from setting aside a whole batch:

- a pass sets aside at most 100 rows. When it promoted at least one
  row, the next pass follows at once, up to ten in a row; when it
  promoted none, the poll fails and the poll after the poll interval
  starts the next pass;
- a worker has at most 1 000 rows set aside. A poll that fails at the
  promotion beyond that fails as it did before, and its ERROR entry
  names the bound.

A rule that lets only one task per customer wait works with this as a
queue per customer, with an ERROR entry for each task that has to wait
and up to one lock timeout between them. A limit of 1 on a resource per
customer states the same rule without a refused write, see
[`concepts.md`](concepts.md#resource-limits).

When the database cancels the promotion at its statement timeout, the
WARN entry of the poll names `promotionBatchSize`: a batch then takes
longer than the timeout allows, and a smaller batch size ends that.

### Keep the errors of earlier attempts

`last_error` holds the error of the latest failed attempt; the next
failure overwrites it. An application that wants every failed attempt
keeps them in a table of its own, written by a listener. The table
belongs to the application like the task table does:

```sql
CREATE TABLE billing_task_attempt (
    task_id   bigint      NOT NULL REFERENCES billing_task (id) ON DELETE CASCADE,
    attempt   integer     NOT NULL,
    failed_at timestamptz NOT NULL DEFAULT now(),
    error     text        NOT NULL
);
CREATE INDEX billing_task_attempt_task_idx ON billing_task_attempt (task_id, failed_at);
```

```kotlin
class AttemptHistory(private val dataSource: DataSource) : TaskListener<Long> {
    override fun onRetryScheduled(task: TaskContext<Long>, error: Throwable, nextAttemptTime: Instant) = record(task, error)

    override fun onFailed(task: TaskContext<Long>, error: Throwable) = record(task, error)

    private fun record(task: TaskContext<Long>, error: Throwable) {
        dataSource.connection.use { connection ->
            val insert = "INSERT INTO billing_task_attempt (task_id, attempt, error) VALUES (?, ?, ?)"
            connection.prepareStatement(insert).use { statement ->
                statement.setLong(1, task.id)
                statement.setInt(2, task.attempt)
                statement.setString(3, error.toString())
                statement.executeUpdate()
            }
        }
    }
}

val pendenz = Pendenz.create(TaskTable(name = "billing_task")) {
    dataSource(dataSource)
    listener(AttemptHistory(dataSource))
}
```

A task that failed three times then reads, oldest attempt first:

```sql
SELECT a.attempt, a.failed_at, a.error
FROM billing_task t JOIN billing_task_attempt a ON a.task_id = t.id
WHERE t.id = 42
ORDER BY a.failed_at;
```

What the recipe does and does not give:

- The two events cover every attempt that counts as failed: an
  exception from the handler, its timeout, a lock that expired
  because the worker died, reported by the worker that found it with a
  `LockExpiredException`, and an outcome that could not be written,
  with an `OutcomeNotRecordedException`. Rejections, deferrals and hand-overs have
  events of their own, `onRejected`, `onDeferred` and `onHandedOver`.
- The listener receives the exception itself, not the text an
  `LastErrorFormatter` made of it. A history that must leave out the same
  values applies the same rule before it writes.
- The row is written after the attempt's outcome has committed, in a
  transaction of its own. A process that dies between the two leaves an
  attempt that is counted in `attempts` and missing from the history; a
  listener that throws, for example because the database is unreachable,
  is logged and changes nothing about the task.
- The worker waits for the listener, so the insert adds its duration to
  every failed attempt.
- `attempt` is not unique per task: `restart` keeps the count, but an
  operator who sets `attempts` to 0 starts it again from 1. `failed_at`
  gives the order.
- Retention removes the history with its task through the foreign key,
  for `Retention.delete` and for `Retention.archive` alike, since both
  delete the row from the task table. To keep the history of archived
  tasks, drop the foreign key and remove old rows on a schedule of the
  application.

## Worker options

`startWorker`, `runWorker`, `runPending` and `runMaintenance` take
`WorkerOptions`; every option has a default:

```kotlin
pendenz.startWorker(applicationScope, WorkerOptions(parallelism = 8, executionTimeout = Duration.ofMinutes(2)))
```

| Option | Default | Meaning |
|---|---|---|
| `parallelism` | 4 | tasks one worker runs at the same time |
| `pollInterval` | 500 ms | wait after a poll that found nothing |
| `heartbeatInterval` | 5 s | how often a running task renews its lock |
| `lockTimeout` | 60 s | how long others wait for a missing heartbeat before they take the task over; at least twice `heartbeatInterval` |
| `executionTimeout` | 10 min | how long one handler run may take, for task types without a timeout of their own and without a row in the timeout table ([ADR 0060](adr/0060-the-execution-timeout-of-a-task-type-at-runtime.md)) |
| `shutdownTimeout` | 30 s | how long a stopping worker lets running handlers finish before it cancels them and releases their tasks |
| `maintenanceInterval` | 1 min | how often the sweep runs: schedules, retention; zero turns it off on this worker, any other value is at least 1 ms |
| `cycleInterval` | `maintenanceInterval` | how often the pass for cycles runs: it finishes the cycles whose tasks are all finished, plans the next cycle of every recurrence ([ADR 0059](adr/0059-recurring-cycles.md)) and starts the planned cycles that are due; zero turns it off on this worker, any other value is at least 1 ms ([ADR 0057](adr/0057-planned-cycles.md)) |
| `clockTolerance` | a tenth of `lockTimeout` | how far the clock of the queue may differ from the time of the database before the worker logs a warning; compared at the start of the worker and every `maintenanceInterval` ([ADR 0058](adr/0058-the-clocks-of-a-worker-and-its-database.md)) |
| `failureLogInterval` | 1 min | how often a step the worker repeats writes its log entry while it keeps failing; zero logs every failure, the most is a day ([ADR 0065](adr/0065-the-log-of-a-step-that-keeps-failing.md)) |
| `retentionBatchSize` | 1000 | rows one retention statement removes at most |
| `promotionBatchSize` | 10 000 | due tasks one poll moves to `PENDING` at most, the longest due first; a full batch is followed by the next poll at once ([ADR 0050](adr/0050-a-promotion-that-fails.md)) |
| `wakeUpStrategy` | `WorkerWakeUpStrategy.POLLING` | how the worker waits; `PostgresNotifyWorkerWakeUpStrategy` wakes it on commit ([ADR 0014](adr/0014-wait-instead-of-poll.md)) |
| `claimStrategy` | `FairClaimStrategy()` | which due tasks a poll takes; `FifoClaimStrategy` for arrival order ([ADR 0015](adr/0015-claim-strategy.md)) |
| `refusedWriteRetryPeriod` | 300 ms | how long the write of an outcome is repeated when the database refuses it, at most half `lockTimeout`; a task type can set its own ([ADR 0048](adr/0048-an-outcome-that-cannot-be-written.md)) |

Values that cannot work, such as a `lockTimeout` shorter than two
heartbeats, are refused when the options are built. From Java,
`WorkerOptions.builder()` sets them one at a time; with Spring Boot they
are the properties `pendenz.worker.*`.

The name a worker writes into `locked_by` is set on the queue's builder,
not in the options: `workerId("billing-1")`. The default is the host
name plus a random suffix, new at every start; a fixed name makes the
rows of one instance easy to find with SQL. All workers of one queue
share it, and every instance needs a name of its own, because a worker
recognises the locks it holds by that name.

### How fast a dead worker is replaced

A worker that is stopped finishes its tasks or hands them back. One that
is killed leaves them `RUNNING` until their locks expire, and another
worker, which has to be running, takes them over. The wait is made of

- the rest of the lock: each heartbeat sets it to `lockTimeout`, so at
  the crash between `lockTimeout` minus `heartbeatInterval` and
  `lockTimeout` are left, 55 to 60 seconds by default;
- the next poll of the other worker, `pollInterval` at most when it has
  nothing to do;
- the pause of the retry policy: the crash counts as a failed attempt
  with a `LockExpiredException`, and the default policy waits about a
  second after the first. After the last attempt the policy allows, the
  task is `FAILED` instead.

`WorkerOptions(lockTimeout = Duration.ofSeconds(10), heartbeatInterval = Duration.ofMillis(2500))`
shortens it to about ten seconds. A short lock has a price: the
heartbeats write more often, a failover of the database is covered for
[half the lock timeout](#when-the-outcome-cannot-be-written) only, and
the clocks of the instances have to agree more closely, as the next
section describes. A handler that is still running when its lock expires
[runs twice](concepts.md#handlers-that-run-twice-for-the-same-row).

### The clocks of several instances

Every time a queue writes or compares comes from its `Clock`, the
system clock unless the builder is given another. Several instances on
one table each read the clock of their host, and a lock that one of
them holds is judged by the others
([ADR 0027](adr/0027-lock-deadline-in-the-row.md)). A worker whose
clock is ahead of the lock's owner by more than `lockTimeout` minus
`heartbeatInterval`, 55 s with the defaults, takes a task over while
its first run goes on. The hosts are expected to synchronise their
clocks.

A worker on PostgreSQL compares its clock with the time of the database
at its start and then every `maintenanceInterval`
([ADR 0058](adr/0058-the-clocks-of-a-worker-and-its-database.md)). A
difference beyond `clockTolerance`, a tenth of `lockTimeout` unless it
is set, is one line at `WARN` when it begins and one at `INFO` when it
ends. The line names the difference and its direction, not which of the
two clocks is wrong. The worker runs as before; nothing it writes or
compares changes.

```kotlin
val difference = pendenz.measureClockDifference() // positive: the queue's clock is ahead; null without a database
```

`measureClockDifference()` returns the same value to code, for a health check
or a screen. `runMaintenance` and `runPending` do not compare; an
application that drives the queue with them calls `measureClockDifference()`
where it wants the value.

- Workers with different lock timeouts each measure by their own
  tolerance. A worker with a `lockTimeout` of ten minutes tolerates
  60 s, more than a lock of a worker with the defaults has left; such a
  worker sets `clockTolerance`.
- With a short `lockTimeout` the default tolerance is short, 50 ms for
  500 ms. Such a worker sets `clockTolerance` when its hosts agree less
  closely than that.
- A queue on a fixed or shifted clock against PostgreSQL, as a test may
  run it, logs the warning once per worker. A large `clockTolerance`
  on those workers keeps it out of the log.
- The generated SQL functions and the `_stuck` view use the database's
  `now()`. After `_restart`, a worker whose clock is behind the
  database claims the task later by the difference.

### When a step of the worker keeps failing

A worker repeats its steps whatever they throw: the poll, the wait for
work, each part of the maintenance sweep and each part of the pass for
cycles. A fault that lasts, a database that restarts or a privilege
that is missing, would fill the log at the pace of the step, two
entries a second for a poll. Each step therefore writes its entry at
most once per `failureLogInterval`
([ADR 0065](adr/0065-the-log-of-a-step-that-keeps-failing.md)):

```text
09:00:00.0 ERROR worker w1 could not poll, retrying after PT0.5S
           org.postgresql.util.PSQLException: the database system is starting up
09:01:00.0 ERROR worker w1 could not poll, retrying after PT0.5S; 119 more failure(s) since the entry before were not logged
           org.postgresql.util.PSQLException: the database system is starting up
09:01:05.5 INFO  worker w1 polls again; 10 failure(s) since the last entry were not logged
```

- Every entry is at `ERROR`, has today's text and carries the
  exception of that failure with its stack trace. Nothing about the
  failures is compared: a fault that turns into another shows with the
  next entry, at most one interval later.
- The line at `INFO` says that the step ran without a failure, not
  that the fault is over; for the starts of planned cycles it is a
  pass in which no start failed. It is written only when failures were
  left out.
- The pace of the steps does not change, and the interval is elapsed
  time, not the clock of the queue.
- An alert that counts `ERROR` entries sees at most one per step and
  interval. `failureLogInterval` zero logs every failure.
- Not limited: what a worker logs about one task or one row, and the
  two `WARN` entries of a poll that repairs itself, `could not promote
  due tasks in its poll` and `could not record expired locks in its
  poll`, which a database that refuses writes causes at every poll
  while rows are due.
- `runPending` and `runMaintenance` keep nothing between calls and log
  every failure.

### When a transaction stays open

Every claim, heartbeat and outcome updates the row of the task, and
PostgreSQL keeps the version before the update until a vacuum removes
it. A vacuum removes no version that a transaction in the same database
could still read. While such a transaction is open, the dead versions
pile up, and the statements of the poll pass over them. The transaction
need not touch the queue's tables: a console, a report or another
application that began one and does nothing has this effect.

Measured with PostgreSQL 17, one worker, handlers that do nothing and a
foreign transaction that had read and then stayed idle: 1,160 tasks per
second before it, 360 after it had been open for 40 seconds, and 1,300
soon after it ended. The same run without it kept its pace. No task was
lost. The library logs nothing about it, because every statement
succeeds and only takes longer.

Of the open transactions, these hold back a vacuum:

- one that has written;
- one with the isolation level `REPEATABLE READ` or `SERIALIZABLE` that
  has read;
- one with a statement still running or a cursor open;
- one of a JDBC application in `READ COMMITTED` whose last statement was
  a query. The PostgreSQL driver leaves that query open on the server
  until the next statement or the end of the transaction, unless
  `preferQueryMode` is `simple`. The same transaction in `psql` holds
  nothing back.

[A recipe](sql-recipes.md#which-open-transactions-hold-back-a-vacuum)
lists the sessions concerned.

PostgreSQL can end an idle one by itself. The setting takes effect for
new sessions of the role:

```sql
ALTER ROLE reporting SET idle_in_transaction_session_timeout = '5min';
```

- PostgreSQL closes the connection of such a session, and its
  transaction is rolled back. A task enqueued in it does not exist.
- The setting ends no statement that runs long. `statement_timeout`
  bounds one statement, and from PostgreSQL 17 on `transaction_timeout`
  the whole transaction.
- A worker holds no transaction open while a handler runs, so a long
  handler is not affected. A handler or an enqueue inside a transaction
  of the application is, when that transaction waits longer than the
  setting between two statements.

## Around every handler

An interceptor encloses every handler run: a logging context, a span, an
identity for the duration of the run, or an exception of a client
library turned into a decision such as `RetryLaterException`. With
`kotlinx-coroutines-slf4j`, the task's id and correlation go into the
MDC for every line the handler logs:

```kotlin
val pendenz = Pendenz.create(TaskTable(name = "billing_task")) {
    dataSource(dataSource)
    interceptor { context, proceed ->
        val mdc = mapOf("task.id" to context.id.toString(), "task.type" to context.type) +
            listOfNotNull(context.correlationId?.let { "correlation.id" to it })
        withContext(MDCContext(MDC.getCopyOfContextMap().orEmpty() + mdc)) { proceed() }
    }
    register(sendInvoiceType) { _, payload -> invoiceService.send(payload.invoiceId) }
}
```

The first interceptor registered is the outermost. They run inside the
execution timeout and before the outcome is written; what one throws
counts as if the handler had thrown it. An interceptor sees the task's
context, not its payload, and calls `proceed` exactly once: a run it
skips, or runs twice, is a failed attempt. `runPending()` goes through
the same interceptors
([ADR 0036](adr/0036-interceptors-and-caller-defaults.md)).

## Who calls

`enqueue`, `cycles.start`, `cycles.plan` and the operator actions take the
caller's identity as `createdBy` or `actor`, and `enqueue` and
`cycles.start` a `correlationId`. In a web application both are usually known from the
request. `CallerContextProvider` supplies them where a call leaves them out:

```kotlin
val pendenz = Pendenz.create(TaskTable(name = "billing_task")) {
    dataSource(dataSource)
    callerContextProvider(object : CallerContextProvider {
        override fun resolveActor() = currentUser.get()?.email
        override fun resolveCorrelationId() = MDC.get("traceId")
    })
    register(sendInvoiceType) { _, payload -> invoiceService.send(payload.invoiceId) }
}
```

- A value passed in the call wins; null from the defaults leaves the
  field empty.
- The filled actor is the one stored in `created_by` and reported to
  listeners.
- The defaults are read on the caller's thread before anything else, so
  thread-local state of the request is visible. What they throw reaches
  the caller, and nothing is written.
- `resume` and `cycles.resumeHeld` always take their actor explicitly, because
  it is recorded: `resumed_by` of a resumed task always names an actor.
- `cycles.replan` takes no actor and writes none: the row of a planned
  cycle keeps the `created_by` of `cycles.plan`, and the event a listener
  gets for the change carries the actor of the defaults, null without
  them. The tasks of a planned cycle get the cycle's `created_by` when
  it starts ([ADR 0057](adr/0057-planned-cycles.md)).
- Follow-ups and cycles a handler starts keep the creator and
  correlation of the handler's task, and schedule occurrences carry the
  schedule's mark; none of them asks the defaults.

## Enqueue in your transaction

Enqueue inside your own transaction, so the task appears exactly when the
business change commits, and disappears with it on rollback:

```kotlin
connection.autoCommit = false
invoiceRepository.markSent(connection, invoiceId)
pendenz.enqueue(connection, sendInvoiceType, SendInvoice(invoiceId, customer))
connection.commit()
```

Without a connection, `enqueue` uses a transaction of its own. With
Spring, an enqueue inside a `@Transactional` method joins that
transaction, see [`spring.md`](spring.md).

### The optional attributes of an enqueue

Beside the type and the payload an enqueue takes eight optional
attributes. A Kotlin caller sets them in a block, or passes an
`EnqueueOptions` that is kept as a value
([ADR 0063](adr/0063-the-operations-of-a-queue.md)):

```kotlin
pendenz.enqueue(sendInvoiceType, invoice)
pendenz.enqueue(sendInvoiceType, invoice) { runAt = tomorrow; idempotencyKey = "invoice-42" }
pendenz.enqueue(connection, sendInvoiceType, invoice) { lane = "tenant-7" }

val nightly = EnqueueOptions<Long>(lane = "nightly", priority = -1)
pendenz.enqueue(sendInvoiceType, invoice, nightly)
pendenz.enqueue(sendInvoiceType, invoice, nightly.toBuilder().apply { priority = 9 }.build())
```

| Attribute | Default | Meaning |
|---|---|---|
| `runAt` | now | when the task is due |
| `id` | generated | the id to store the task under |
| `idempotencyKey` | none | a key unique per task type, see [Idempotency](#idempotency) |
| `createdBy` | `CallerContextProvider.resolveActor()` | who or what enqueues, see [Who calls](#who-calls) |
| `lane` | none | the fairness group within the type, for example a tenant |
| `priority` | 0 | higher runs first, strictly |
| `resource` | the type's choice | what the task runs against, for limits and rates |
| `correlationId` | `CallerContextProvider.resolveCorrelationId()` | ties the task and its follow-ups together |

- Inside the block the names of the attributes are those of the
  builder, and a value with the same name needs care. With a parameter
  or a local `val lane`, `{ lane = lane }` does not compile, because the
  local name comes first; `{ this.lane = lane }` sets the attribute.
  With a property `lane` of the surrounding class, `{ lane = lane }`
  compiles without a warning, assigns the builder's property to itself
  and sets nothing; `{ lane = this@Billing.lane }` sets it. In both
  cases the options object, `EnqueueOptions(lane = lane)`, reads the
  value outside the builder.
- `cycles.start` and `cycles.plan` take a `CycleOptions` and a
  `PlanOptions` the same way, as an object or in a block.
- A follow-up, `ctx.enqueue(type, payload) { ... }`, takes the block
  only. Its builder starts with the lane and the priority of the running
  task; `lane = null` leaves the lane. `id`, `createdBy` and
  `correlationId` cannot be set there: the call throws an
  `IllegalArgumentException` that names the attribute, and the attempt
  fails. `ctx.startCycle(type, tasks) { ... }` starts with the priority
  of the running task and refuses `createdBy` and `correlationId`.

## Enqueue many tasks at once

`enqueueAll` takes a list of `EnqueueRequest`s and enqueues them in one
transaction, of its own or the caller's, and returns the ids in the order
of the list. The database store writes them as one JDBC batch:

```kotlin
val ids =
    pendenz.enqueueAll(
        orders.map { EnqueueRequest(importOrder, it, EnqueueOptions(idempotencyKey = "order-${it.number}")) },
        createdBy = "order-import",
    )
```

A request is a type, a payload and the `EnqueueOptions` of a single
enqueue; requests of different types may share a list. `EnqueueRequest`
has the id type of the queue as its first type parameter. Kotlin infers
it where the request is built in the call of `enqueueAll`; a list that
is built before names it, `listOf<EnqueueRequest<Long, *>>(...)`. The
creator of a task is the one in the options of its request, else the
`createdBy` of the call, else that of `CallerContextProvider`. The
result is that of calling `enqueue` for each request in order: a taken
key returns the existing task's id, or replaces a waiting task when the
type says so, also when the key appears twice in the list. Every
request is checked before the first row is written, so a type that
is not registered stores nothing of the list. Rows that are
already in a table become tasks through a [cycle](concepts.md#cycles)
instead ([ADR 0046](adr/0046-enqueue-many-tasks-at-once.md)).

## Idempotency

Callers that retry pass an idempotency key. A repeat with the same key for
the same task type inserts nothing and returns the existing task's id:

```kotlin
pendenz.enqueue(sendInvoiceType, SendInvoice(invoiceId, customer)) { idempotencyKey = "invoice-$invoiceId" }
```

The key stays taken as long as the row exists, also after the task
succeeded ([ADR 0009](adr/0009-idempotency-key.md)).

The key keeps a second task from being stored. It does not keep the
handler of one task from running twice, after a retry, an expired lock
or a restart; see
[handlers that run twice for the same row](concepts.md#handlers-that-run-twice-for-the-same-row).

The first enqueue wins by default. For work where the latest call
describes the work better, a task type replaces the waiting task
instead: `DuplicateKeyAction.REPLACE`. While the task with that key is
`PENDING` or `SCHEDULED`, a repeat replaces its payload, run time, lane
and priority, and with them the resource and the preview; the status
follows from the new values, so the hold rule of the type is asked
again and its reason written. A task that is running, on hold, failed
or finished stays as it is ([ADR 0044](adr/0044-repeat-enqueue-replaces-a-waiting-task.md)).

```kotlin
// Every change to a product enqueues a reindex; one task per product waits, with the latest fields,
// and runs 30 seconds after the last change
val reindexType = TaskType.json<Reindex>("reindex-product", duplicateKeyAction = DuplicateKeyAction.REPLACE)

pendenz.enqueue(reindexType, Reindex(product.id, changedFields)) {
    runAt = Instant.now().plusSeconds(30)
    idempotencyKey = "product-${product.id}"
}
```

A replacement keeps the task's id, creation time, creator and
correlation id, and fires no second `onEnqueued`. Schedule occurrences
are never replaced.

A task that waits for its next attempt is `SCHEDULED` and is replaced
as well. The new run time takes the place of the retry time, so a
repeat that asks for "now" ends the backoff; `attempts` and
`last_error` stay, and the retry policy goes on counting from the
earlier attempts
([ADR 0055](adr/0055-the-status-of-a-task-between-two-attempts.md)).

## Retention

A task type says what happens to its finished rows, those in
`SUCCEEDED`, `FAILED` and `CANCELLED`, and workers apply the rule during
their maintenance sweep:

```kotlin
val sendInvoiceType = TaskType.json<SendInvoice>("send-invoice", retention = Retention.delete(retentionPeriod = Duration.ofDays(30)))
val archiveOrderType = TaskType.json<ArchiveOrder>("archive-order", retention = Retention.archive(Duration.ofDays(7), "order_task_archive"))
```

`Retention.byStatus` gives each of the three statuses a rule of its
own, for example to drop successes soon, keep failures until an operator
has looked at them, and keep cancellations, with who cancelled, for a
year ([ADR 0045](adr/0045-retention-per-final-status.md),
[ADR 0053](adr/0053-a-finished-task-can-run-again.md)). Every part is
required:

```kotlin
val sendInvoiceType = TaskType.json<SendInvoice>(
    "send-invoice",
    retention = Retention.byStatus(
        succeeded = Retention.delete(Duration.ofDays(1)),
        failed = Retention.keep(),
        cancelled = Retention.archive(Duration.ofDays(365), "billing_task_archive"),
    ),
)
```

`Retention.delete` and `Retention.archive` alone cover all three
statuses, failed rows included: a failure nobody has read within the
period is gone with it. The default, `Retention.keep()`, removes
nothing. A row that retention removed cannot be restarted, and its
idempotency key is free again. Rows that are `ON_HOLD` are not
finished and are never removed; cancelling one hands it to the rule
for `CANCELLED`
([ADR 0011](adr/0011-retention.md)).

The sweep runs beside the claim loop every `maintenanceInterval` (one
minute by default), the first time one interval after the worker starts.
An interval of zero turns it off on that worker, for applications that
leave retention to one worker or call `pendenz.runMaintenance()` on a
schedule of their own. The same sweep checks the schedules of recurring
tasks ([ADR 0033](adr/0033-recurring-tasks.md)); with schedules, keep it on in at least one worker or call
`runMaintenance()` regularly; otherwise a series an operator broke is
repaired only when a worker starts or `runPending()` runs.

Cycles are not finished by the sweep but by the pass for cycles, which
has an interval of its own, `cycleInterval`, and runs at the pace of
the sweep unless that is set
([ADR 0057](adr/0057-planned-cycles.md)). A worker with a
`maintenanceInterval` of zero and no `cycleInterval` finishes and starts
no cycle. `runMaintenance()` runs the sweep and then the pass.

The row of a cycle follows the rule of its type too. The sweep deletes
it once the cycle has ended, is older than the period and has no task
left in its lane; it is never archived, and a cycle that a planned
cycle names as its predecessor stays. No rule removes the tasks and
keeps their cycles. A table of the application that refers to the
cycle decides with its foreign key what the sweep does to it: with
`ON DELETE CASCADE` its rows go with the cycle, with `ON DELETE SET
NULL` they stay without it. A key with neither refuses the delete: the
tasks are removed, the cycle row stays, and every sweep logs the
refusal as an error for the type. The expired cycles of a type are
deleted in one statement, so the refusal keeps the others of that
sweep as well. An application that keeps what belongs to a cycle for
longer than the tasks gives the type `Retention.keep()` and removes old
tasks with a statement of its own.

## Payload versions

A payload class changes over time, while rows written by the old class
still wait in the table. The task type carries a `version`, and every
row stores the version it was written with. For each step from an old
version to the next, an upgrade converts the values that were read before
the handler gets them; the row keeps what was written:

```kotlin
@Serializable
data class SendInvoice(val invoiceId: Long, val customer: String, val currency: String)

val sendInvoiceType = TaskType.json<SendInvoice>(
    "send-invoice",
    version = 2,
    payloadMigrators = mapOf(
        1 to PayloadMigrator.json { v1 -> JsonObject(v1 + ("currency" to JsonPrimitive("EUR"))) },
    ),
)
```

- The map is keyed by the version an upgrade starts from; `1 to ...`
  turns version 1 into version 2. Every step up to `version` needs one.
- An upgrade works on the stored values, not on the old class, which
  may no longer exist. `PayloadMigrator.json` hands over the parsed JSON
  document; a `PayloadMigrator` of your own gets the map of column values,
  for a JSON type the document text under `payload`.
- A row with a version newer than the handler, or older without a path
  up, fails at once with `UnsupportedPayloadVersionException`; no retry
  can fix it. Deploy the handler that reads a new version before
  anything enqueues it, and restart such tasks once it is out.
- SQL that builds a payload is changed by hand with the class: the query
  of a [cycle](concepts.md#cycles) yields the new version, since the
  tasks it inserts are stored with the version of the type. The compiler
  does not find a field that is missing there; the handler's first
  attempt fails on it.
- A row of the current version that the codec cannot read, a document
  with a field the class does not know for example, is a failed
  attempt like any other: the retry policy is asked, and the default
  policy tries again although no retry can fix it. A policy that gives
  up on the codec's exception ends such a task at once and leaves
  every other failure to the policy it wraps:

  ```kotlin
  val backoff = ExponentialBackoffRetryPolicy()
  val stopOnUnreadablePayload = RetryPolicy { failure ->
      if (failure.cause is SerializationException) null else backoff.calculateNextAttemptTime(failure)
  }
  ```

  `kotlinx.serialization` throws a `SerializationException` for a JSON
  type; a codec of the application throws its own. The policy sees
  only the exception: a handler that throws the same class itself, when
  it decodes the answer of a partner for example, is ended as well.
- [`sql-recipes.md`](sql-recipes.md#which-payload-versions-are-still-in-the-table)
  shows which versions are still in the table. From Java a
  `PayloadMigrator` is a lambda over the same map; with Jackson,
  `JacksonPayloadMigratorFactory` hands over the parsed document, see
  [`java.md`](java.md).
  ([ADR 0010](adr/0010-payload-versioning.md))

## Read and steer from code

What the SQL recipes do, the queue also does from code, with listener
events. `find` reads one task, `readTasks` lists them
newest first:

```kotlin
val task: TaskRecord<Long>? = pendenz.find(42)

val query = TaskQuery(types = setOf("send-invoice"), statuses = setOf(TaskStatus.FAILED), limit = 100)
val page = pendenz.readTasks(query)
val nextPage = pendenz.readTasks(query.continueAfter(page.last()))
```

`TaskQuery` filters by `createdBy`, `types`, `statuses`,
`correlationId`, `lane` and `parentId`, all optional; `limit` is 50 by
default and at most 1000. `query.continueAfter(lastTask)` asks for the
next page; pages neither skip nor repeat a task while new ones arrive.
`TaskQuery.builder()` sets the
same filters one at a time, and its `cycle(id)` asks for the tasks of
one cycle: `TaskQuery.builder().cycle(october).build()`. A `TaskRecord` has every mapped
column: status, attempts, `lastError`, `statusReason`, run and creation
times, lock, creator, who resumed it, lane, resource, correlation and
result. Its `payload`
is the map of stored column values; `sendInvoiceType.decode(task.payload, task.payloadVersion)`
turns it into the payload class and upgrades an older version on the way.
Cycles have a list of their own, `cycles.read(CycleQuery)`, described in
[concepts.md](concepts.md#cycles).

The operator actions move a task the way the status model allows and
return whether it moved; a task in another status is left alone:

| Call | From | To |
|---|---|---|
| `restart(id)` | `SUCCEEDED`, `FAILED`, `CANCELLED` | `PENDING`, to run now; attempts kept |
| `complete(id)` | `FAILED`, `ON_HOLD` | `SUCCEEDED`, without running |
| `hold(id, reason)` | `SCHEDULED`, `PENDING` | `ON_HOLD`, with the reason in `status_reason` |
| `resume(id, actor)` | `ON_HOLD` | `PENDING`, or `SCHEDULED` when the run time lies ahead; the reason cleared |
| `cancel(id, reason = null)` | every status that is not finished | `CANCELLED`; a running task at its next heartbeat |

All but `resume` take an optional `actor`, filled from `CallerContextProvider`
when left out ([Who calls](#who-calls)). Every move is reported to
listeners as `onOperatorMove`
([ADR 0031](adr/0031-status-transitions-of-operator-actions.md)).

A held task has three ways out
([ADR 0054](adr/0054-one-status-for-a-task-that-is-held.md)):

- `resume` gives it back to the queue with the run time it has, and
  records the actor and the time in `resumedBy` and `resumedAt`. The
  two columns name the latest resume and are not a history: a second
  resume overwrites them, and they stay through a cancel and a
  restart until a replacement of the task
  ([ADR 0044](adr/0044-repeat-enqueue-replaces-a-waiting-task.md))
  clears them. It
  takes every held task alike: one the rule of its type held at the
  enqueue, one an operator held, one its handler handed over, and a
  single task of a paused cycle. A held task whose run time lies ahead
  and that should run now is resumed and then given an earlier run
  time ([recipe](sql-recipes.md#postpone-a-task)).
- `complete` ends it as `SUCCEEDED` without running it.
- `cancel` ends it as `CANCELLED`. Its `reason`, when given, is written
  to `status_reason`, for a held task and for every other task it
  cancels; without one the column keeps its text, the reason of the
  hold for a held task.
- `hold` of a task that is held already returns false, and the first
  reason stays. A running task is not held by an operator; its handler
  hands it over.
- `cycles.resumeHeld(cycleId, reason, actor)` resumes every task of an
  `ACTIVE` cycle that is held with exactly this reason and returns how
  many; in a paused cycle it returns 0. `cycles.resume` gives back only
  the tasks its pause held.

A restart takes every finished task
([ADR 0053](adr/0053-a-finished-task-can-run-again.md)):

- A restarted `SUCCEEDED` task runs its handler again, with everything a
  success writes: the result is replaced and follow-ups are enqueued
  again. A follow-up with an idempotency key meets its earlier row; one
  without is inserted a second time.
- A `CANCELLED` task whose handler has not returned is not restarted:
  `restart` returns false until the worker has cleared the lock.
- A task that was cancelled while it was held runs after a restart
  without having been resumed, and the rule of its type is not asked
  again. Who may restart is checked where
  [who may resume](#who-may-do-what) is.
- In a cycle that is `FINISHED`, the restart makes the cycle `ACTIVE`
  again in the same transaction, and the pass for cycles finishes it
  once the task has ended; the listener then hears
  [`onCycleFinished`](concepts.md#the-end-of-a-cycle) a second time. In a `CANCELLED` cycle `restart` returns
  false; in a `PAUSED` one the task runs.
- `attempts`, `last_error`, the result and the provenance stay until the
  next outcome overwrites them; `status_reason`, the reason of a cancel
  or of a refused result, is cleared by the restart. A task whose attempts were used up has
  one attempt after a restart.

### When a call returns false

Every operator action returns `false` and changes nothing when the row
is not in a status the action starts from. Nothing is thrown. The
reasons, per call:

| Call | Returns false when |
|---|---|
| every action on a task or a cycle | the id does not exist |
| every action on a task | the task is in a status that is not in the "From" column above |
| `restart` | the task is `CANCELLED` and its handler has not returned: `lockedBy` of the record is still set. The same call succeeds once the handler has returned and the worker has cleared the lock; the lock of a worker that died is cleared by a maintenance sweep after it has expired |
| `restart` | the task belongs to a cycle that is `CANCELLED` |
| `hold` | the task is held already; the first reason stays |
| `cycles.pause` | the cycle is `PAUSED`, a `PLANNED` cycle that is paused already, or has ended |
| `cycles.resume` | the cycle is neither `PAUSED` nor a `PLANNED` cycle that is paused |
| `cycles.cancel` | the cycle is `FINISHED` or `CANCELLED` |
| `cycles.replan` | the cycle is not `PLANNED` any more |

A second caller that was faster is the usual cause: the row is read,
shown, and has moved on when the button is pressed. `find` or
`cycles.find` after a `false` shows where it is now.

An interface that offers only what can succeed asks the tables of the
status model instead of repeating them:

```kotlin
val task = pendenz.find(id) ?: return
val cycle = cycleOfTheTask?.let { pendenz.cycles.find(it) }    // the cycle the screen shows the task under, if any
val canRestart = task.status in TaskStatusTransitionUtils.restartableStatuses &&
    task.lockedBy == null && cycle?.status != CycleStatus.CANCELLED
val canComplete = task.status in TaskStatusTransitionUtils.completableStatuses
val canHold = task.status in TaskStatusTransitionUtils.holdableStatuses
val canCancel = task.status in TaskStatusTransitionUtils.cancellableStatuses

val canPause = cycle != null && CycleStatusTransitionUtils.isAllowed(cycle.status, CycleStatus.PAUSED)
```

`restartableStatuses` contains `CANCELLED`. Two conditions the set does not
carry: the lock of a handler that has not returned, and the cycle of
the task, which must not be `CANCELLED`. A task of a cycle has the lane
`cycle:` followed by the cycle's id. The answer holds for the moment
of the read, so the call can still return `false`.

### Stop work for a while

There is no switch for a whole queue. What stops which work:

| Means | Stops | Does not stop |
|---|---|---|
| `resources.setLimit(name, 0)` | the claim of every task whose resource matches, until the limit is raised | running tasks; tasks without a resource; a resource for which a longer limit row matches, whose own value counts |
| `resources.block(name, blockedUntil, reason)` | the same, until the time has passed | running tasks; tasks without a resource |
| `cycles.pause(id)` | the waiting tasks of one cycle: they are `ON_HOLD` until `cycles.resume` | running tasks of the cycle; tasks that are held already keep their own reason |
| `cycles.pause(id)` on a planned cycle | its start, and with it the start of every cycle planned behind it, until `cycles.resume` ([ADR 0064](adr/0064-pausing-a-planned-cycle.md)) | a start that is running: the pause waits for it and pauses the started cycle |
| `hold(id, reason)` | one task that waits | a running task |
| `HoldOnEnqueueRule.always(reason)` on the task type | every task of the type from its enqueue on, until it is resumed | tasks enqueued before the type had the rule |
| stopping the workers | everything on that queue | nothing; tasks stay as they are and run when a worker starts |

Of several limit rows that match a resource the longest name wins:
with `customer:%` at 0 and `customer:42` at 2, the tasks of customer 42
go on. A block is not overridden that way; every row whose time lies
ahead blocks. Limits and blocks need their tables
([resource limits](concepts.md#resource-limits),
[blocks](concepts.md#decisions-a-handler-reports)). A task type has no
pause of its own: a type whose tasks all name one resource is stopped
through that resource, and otherwise by a worker that does not register
the type.

### Who may do what

The queue records who called and refuses nobody
([ADR 0052](adr/0052-permissions-belong-to-the-application.md)). Whether
a user may resume, restart or cancel a task is checked by the code
that calls the queue, which knows the user, the session and the roles:

```kotlin
suspend fun resume(taskId: Long, user: User) {
    val task = pendenz.find(taskId) ?: throw NotFound(taskId)
    if (!user.may("resume", task.type)) throw Forbidden()
    if (task.createdBy == user.name) throw Forbidden("the creator may not resume")
    pendenz.resume(taskId, actor = user.name)
}
```

- Type and creator of a task do not change after the insert, also not
  when a repeat enqueue replaces it, so reading them before the call is
  enough. The call itself still refuses a task that is not in the
  status it expects.
- `restart` runs a task that was cancelled while it was held, without
  a resume. An application that holds tasks for a second pair of eyes
  checks who may restart as it checks who may resume;
  `task.resumedBy` is null and `task.status` is `CANCELLED` for such a
  task.
- The second check is the four-eyes rule. The queue does not apply it:
  `resume` called with the creator's name releases the task. For a
  cycle, `cycles.find(id)` returns the creator to compare with before
  `cycles.resumeHeld`.
- `cycles.plan` and `cycles.replan` are checked the same way. A planned
  cycle becomes tasks without a further call: who may plan a cycle of
  a type decides that the source of the type runs, and who may replan
  one decides when and behind which cycle. `cycles.replan` records
  nobody in the row, so an application that needs to know who moved a
  cycle writes that down itself or takes it from the listener's event.
- `cycles.setRecurrence` and `cycles.removeRecurrence` take no actor and
  the listener does not hear them, as for limits and rates. Who may
  call them decides that cycles of a type start by themselves and when
  ([ADR 0059](adr/0059-recurring-cycles.md)). The cycles a recurrence
  plans carry `recurrence:<type>` as their creator, and the listener
  hears each as `onCycleMoved` with that actor.
- A rule of `cycleAfter` is code on the builder and takes no actor. The
  cycles it plans carry `successor:<predecessor type>` as their
  creator, and the listener hears the plan and a call-off by the pass
  as `onCycleMoved` with that actor
  ([ADR 0067](adr/0067-successor-cycles.md)). Who may start or cancel
  a cycle of the first type so decides whether one of the second runs.
- `setExecutionTimeout` and `removeExecutionTimeout` take no actor and
  the listener does not hear them either. Who may call them decides
  how long the runs of a type may take, in both directions
  ([ADR 0060](adr/0060-the-execution-timeout-of-a-task-type-at-runtime.md)).
- `task.statusReason` of a held task is the reason it is held for. A check
  that depends on why a task is held, for example that only a manager
  resumes what the rule of the type held, reads it there.
- The check belongs at every entry point that reaches the queue: a
  controller, a job, a tool of the application's own.
- The generated SQL functions check nothing of this either. A user
  interface that calls `_resume` and needs the four-eyes rule wraps
  the call in a function of its own.

Resource limits, rates and blocks have their calls too, beside the SQL:
`resources.setLimit(name, maxRunning)`, `resources.removeLimit(name)` and
`resources.readLimits()`; `resources.setRate(name, maxStarts, period)`,
`resources.removeRate(name)` and `resources.readRates()`;
`resources.block(name, blockedUntil, reason)`, `resources.unblock(name)` and
`resources.readBlocks()`. A name in these calls is an exact resource or a
`LIKE` pattern, and `_` in it matches any character unless it is escaped
as `\_`. `resources.unblock("shop_1")` also lifts the block a handler
reported for the resource `shop_1`, whose row is `shop\_1`. The task
whose handler reported its own resource runs again with the others; one
whose handler reported another resource than its own keeps its run time
([`concepts.md`](concepts.md#decisions-a-handler-reports)).
`readBacklog()` counts what waits per type and status, `readSchedules()`
says where every schedule stands.

## Test without a database

The in-memory store keeps tasks in a map, and `runPending()` runs whatever
is due right there in the test:

```kotlin
val pendenz = Pendenz.create {
    inMemory()
    register(sendInvoiceType) { _, payload -> sent += payload.invoiceId }
}

pendenz.enqueue(sendInvoiceType, SendInvoice(42, "Globex"))
pendenz.runPending()
assertThat(sent).containsExactly(42L)
```

`runPending()` returns when nothing is due any more, so it also runs the
follow-ups a handler enqueues. A retry is due later: a `Clock` the test
moves forward, set with `clock(...)`, brings it on. `MutableClock` below
is a class of the test, a `Clock` whose `advance` adds to its time:

```kotlin
val clock = MutableClock(Instant.parse("2027-01-04T09:00:00Z"))
val pendenz = Pendenz.create {
    inMemory()
    clock(clock)
    register(sendInvoiceType) { _, _ -> throw IOException("mail server is down") }
}

val id = pendenz.enqueue(sendInvoiceType, SendInvoice(42, "Globex"))
pendenz.runPending()
assertThat(pendenz.find(id)?.status).isEqualTo(TaskStatus.SCHEDULED)
clock.advance(Duration.ofMinutes(1))
pendenz.runPending()
assertThat(pendenz.find(id)?.attempts).isEqualTo(2)
```

The in-memory store brings cycles, recurrences, resource limits, rates,
blocks and execution timeouts with it. The `enable...()` calls configure
the tables of the database store, and the builder refuses them beside
`inMemory()`; code that builds the queue for production and for tests
keeps them with `dataSource(...)`. A cycle whose tasks come from a query
needs the database.

## Operate with SQL

A failed task comes back with one statement, a new one is a plain insert;
[`sql-recipes.md`](sql-recipes.md) has the rest:

```sql
UPDATE billing_task SET status = 'PENDING', finished_at = NULL, status_reason = NULL, version = version + 1
WHERE id = 42 AND status = 'FAILED';

INSERT INTO billing_task (task_type, status, run_at, invoice_id, customer)
VALUES ('send-invoice', 'PENDING', now(), 4711, 'Globex');
```

## Observe

Metrics and logs hook in through a listener; with Micrometer,
`pendenz-micrometer` does it for you. See [`metrics.md`](metrics.md).
The listener also hears when a cycle has finished, with the number of
its failed tasks: the place for a message that a run is through. Like
every event it arrives at most once
([the end of a cycle](concepts.md#the-end-of-a-cycle)).

## Leaving Pendenz

Everything Pendenz keeps lives in tables your migration created
(principle 6); it has no tables, schema or process of its own. Removing
it takes four steps; the examples use the tables `billing_task` and
`billing_cycle`.

**Stop what creates tasks by itself.** Schedules, recurrences and
successor rules go on inserting work while the workers run:

- Remove the `schedule(...)` registrations. Each schedule's open
  occurrence stays as a row; cancel it so no worker runs it on the way
  out, also when it has failed and waits for its next attempt. The
  condition is on the idempotency key: the follow-ups of an occurrence
  and the tasks of a cycle it started carry `schedule:` in
  `created_by` as well, but no such key, and are work that is still
  open:

  ```sql
  UPDATE billing_task
  SET status = 'CANCELLED', finished_at = now(), version = version + 1
  WHERE idempotency_key LIKE 'schedule:%' AND status IN ('SCHEDULED', 'PENDING');
  ```

- Switch every [recurrence](concepts.md#recurring-cycles) off, with
  `cycles.setRecurrence(..., enabled = false)` or
  `UPDATE pendenz_cycle_recurrence SET enabled = false`. A row that is
  deleted instead comes back when a queue that still declares it with
  `cycleRecurrence` starts.
- Remove the `cycleAfter(...)` rules.

The cycles that are planned already stay, and a worker starts them when
they are due. Those and the cycles that have not ended show in the cycle
table:

```sql
SELECT id, task_type, status, paused, starts_at, predecessor_id, created_by
FROM billing_cycle
WHERE status IN ('PLANNED', 'ACTIVE', 'PAUSED')
ORDER BY id;
```

Let an `ACTIVE` one finish or cancel it, resume or cancel a `PAUSED` one,
and cancel a `PLANNED` one unless its run is still wanted:
`cycles.resume` and `cycles.cancel`, or
[with SQL](sql-recipes.md#cancel-a-cycle).

**Let the open tasks finish.** Send new work to whatever replaces the
queue and keep the workers running until nothing is due. What is left
shows in SQL:

```sql
SELECT status, task_type, count(*), min(run_at)
FROM billing_task
WHERE status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
GROUP BY status, task_type
ORDER BY status, task_type;
```

- Tasks of a resource that is [blocked](sql-recipes.md#which-resources-are-blocked),
  or whose limit is 0, are due and stay `PENDING`, and a cycle they
  belong to does not finish. Lift the block or raise the limit, or
  decide about these tasks as about the ones below.
- Tasks that are `ON_HOLD` and tasks with a run time far ahead do not
  finish on their own. Decide per group. A held task is resumed and
  runs, or is completed without running. A task that waits for its run
  time is [made due](sql-recipes.md#postpone-a-task) and runs; `complete`
  returns false for it until it is held. Both can be cancelled
  ([`sql-recipes.md`](sql-recipes.md)). Work that is handed to the
  replacement is completed or cancelled here in the same way, so that
  no worker runs it as well. `FAILED` tasks are finished; look through them the same
  way if their work is still owed. Their payload is JSON or plain columns,
  so a query reads it; writing into another library usually goes
  through that library's API.
- A row keeps the [payload version](#payload-versions) it was written
  with. The upgrades between versions are code of the queue and go with
  it, so whatever reads the open rows afterwards reads every version
  that is [still in the table](sql-recipes.md#which-payload-versions-are-still-in-the-table).

**Drop what acts on the table.** The generated views, functions and the
notify trigger are plain SQL and keep working without the library: a
`billing_task_restart` would set a task to `PENDING` that no worker
claims any more, and the trigger calls `pg_notify` on every write that
makes a task due. Drop them in the migration that removes the
dependency, as far as you created them:

```sql
DROP TRIGGER billing_task_notify ON billing_task;
DROP FUNCTION billing_task_notify();
DROP FUNCTION billing_task_restart, billing_task_complete, billing_task_hold,
    billing_task_resume, billing_task_cancel;
DROP VIEW billing_task_failures, billing_task_stuck, billing_task_on_hold;
```

With cycles, the cycle table has a function and a view of its own:

```sql
DROP FUNCTION billing_cycle_cancel;
DROP VIEW billing_cycle_progress;
```

Names longer than 63 bytes are shortened with a hash,
as for the [indexes](#indexes-the-queries-expect); `\df billing_*`
and `\dv billing_*` in `psql` list what is there.

**Keep or drop the tables.** The task table stays readable as an
archive: payload in JSON or plain columns, the status names as
documented, no binary data. The indexes served the workers' queries;
an archive keeps only those its readers use. The cycle, cycle
recurrence, execution timeout, resource limit, resource block, resource
rate and resource start tables hold queue state; drop them, or keep the
cycle table for its descriptions. Archive
tables written by retention are ordinary tables of yours. With every
feature enabled and the default names for all but the cycle table:

```sql
DROP TABLE billing_cycle, pendenz_cycle_recurrence, pendenz_execution_timeout,
    pendenz_resource_limit, pendenz_resource_block, pendenz_resource_rate,
    pendenz_resource_start;
```
