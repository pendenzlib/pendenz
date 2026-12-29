# Upgrading

What an existing table needs before workers of a new version run on it.
A table created with the DDL of the current version needs nothing from
this page; the [changelog](../CHANGELOG.md) names every other change of
a version.

## A table created by an earlier version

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
`awaiting approval` is an example: it is what `cycles.resumeHeldTasks` is called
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
(see [When a step of the worker keeps failing](guide.md#when-a-step-of-the-worker-keeps-failing)). A queue
that does not call `enableExecutionTimeouts()` needs no such table and
runs as before.

The pause of the queue and of a task type
([ADR 0087](adr/0087-the-pause-of-a-queue.md)) needs a table as well,
which `enablePauses()` turns on and
`PostgresDdlGenerator.createPauseTable(PauseTable())` generates:

```sql
CREATE TABLE pendenz_pause (
    task_type varchar(200) PRIMARY KEY,
    reason text NOT NULL,
    paused_by varchar(200),
    paused_at timestamptz NOT NULL DEFAULT now()
);
```

The table stays empty until something is paused. The user of the queue
needs `SELECT` on it, and `INSERT` and `DELETE` when the application
pauses and resumes. Every poll reads the table, so it is created
**before** the build that calls `enablePauses()` is deployed: without it a
worker claims nothing. While instances with and without `enablePauses()`
run beside each other, a pause stops only those that have it. A queue
that does not call it needs no such table and runs as before.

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
[Retention](guide.md#retention).
