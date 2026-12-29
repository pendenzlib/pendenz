# SQL recipes

Pendenz treats SQL as a supported interface. The statements below that
change a task or a cycle are safe to run while workers are active,
because each of them guards on the current status and bumps the version
column. A worker that finishes a task after you changed it finds a
different version and drops its outcome instead of overwriting yours.
The tables of limits, rates, blocks, recurrences, execution timeouts and
pauses have no version column; their statements change the row directly.

The statements and the generated functions run at `READ COMMITTED`, the
default of PostgreSQL. In a session at `REPEATABLE READ` or
`SERIALIZABLE`, the cancel of a cycle can miss a task that is restarted
at the same moment: the cycle is `CANCELLED`, and the task is `PENDING`
and runs. `SHOW transaction_isolation` tells the level of a session, and
`BEGIN ISOLATION LEVEL READ COMMITTED` sets it for one transaction.

Replace `pendenz_task` and the column names with your mapping.

Restart, complete, hold, resume and cancel of a task, and the cancel of
a cycle, also exist as generated functions with a version check, see
[Generated functions](#generated-functions) at the end. What failed,
what is stuck and what is on hold have generated views, see
[Generated views](#generated-views).

## Enqueue a task

Payload fields live in the columns the task type declares, so an insert is
an ordinary insert. A JSON task type takes its document in the `payload`
column instead.

```sql
INSERT INTO pendenz_task (task_type, status, run_at, invoice_id, customer)
VALUES ('send-invoice', 'PENDING', now(), 4711, 'Globex');
```

The same shape creates a task per row of a query:

```sql
INSERT INTO pendenz_task (task_type, status, run_at, invoice_id, customer)
SELECT 'send-invoice', 'PENDING', now(), i.id, c.name
FROM invoice i JOIN customer c ON c.id = i.customer_id
WHERE i.sent_at IS NULL;
```

An insert passes by the code of the task type:

- The hold rule is not asked. A task that needs a second pair of eyes is
  inserted with the status `ON_HOLD` and a `status_reason`; with
  `PENDING` it runs. Whoever may insert into the table can therefore run
  every registered type.
- `payload_version` is 1 unless the insert names it. For a type with a
  higher version, the insert names the version its values are written in;
  otherwise the migrator of the type treats them as version 1.
- `resource`, `preview` and `created_by` stay empty unless they are
  given, so a limit on the resource of the type does not count the task.

## Restart a failed task

```sql
UPDATE pendenz_task
SET status = 'PENDING', locked_by = NULL, locked_until = NULL, finished_at = NULL,
    status_reason = NULL, run_at = LEAST(run_at, now()), version = version + 1
WHERE id = 42 AND status IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
  AND (status <> 'CANCELLED' OR locked_by IS NULL);
```

The next poll claims it. Every finished task can be restarted; a
succeeded task runs its handler again. A task that is `ON_HOLD` is not
restarted but resumed ([Hold a task and resume it](#hold-a-task-and-resume-it)). The last line
leaves a cancelled task alone whose handler has not returned: the worker
clears `locked_by` when it has.

For a task of a cycle (`lane` starts with `cycle:`), use the generated
function `pendenz_task_restart(id, version)` instead
([Generated functions](#generated-functions)): it locks the cycle row
first, changes nothing in a cancelled cycle and sets a finished cycle
to `ACTIVE` again. The plain statement would leave a finished cycle
with a task that runs. A restart runs the task now: a run time that still
lay ahead, as for a scheduled task that was cancelled, becomes now, so
`PENDING` always means due. To put a task back for later, postpone it
instead (see below). `attempts` keeps counting, so the row tells the
whole story. Reset it to 0 if you want the retry policy to start over.

`status_reason` holds the reason given for the status the task
leaves, the reason of a cancel or of a refused result, and is cleared;
`last_error` holds what the last failed attempt left and stays until the
next outcome
([ADR 0056](adr/0056-the-reason-for-the-status-of-a-task.md)).

## Restart every failed task of one type

```sql
UPDATE pendenz_task
SET status = 'PENDING', locked_by = NULL, locked_until = NULL, finished_at = NULL,
    status_reason = NULL, run_at = LEAST(run_at, now()), version = version + 1
WHERE task_type = 'send-invoice' AND status = 'FAILED';
```

## Mark a task as done without running it

```sql
UPDATE pendenz_task
SET status = 'SUCCEEDED', locked_by = NULL, locked_until = NULL, finished_at = now(),
    status_reason = NULL, version = version + 1
WHERE id = 42 AND status IN ('FAILED', 'ON_HOLD');
```

`finished_at` is what retention counts from; a finished row without it
is retained from `created_at` instead.

## Cancel a task

Works in every status that is not finished, including a running one. A running handler is
cancelled at its next heartbeat and its result is discarded. The lock stays
in place: the worker keeps it while the handler has not returned, so the
task's resource slot stays taken, and clears it afterwards. A handler that
cannot be interrupted, a blocking call to a mail server for instance, would
otherwise share the server with the next task the limit lets in.

```sql
UPDATE pendenz_task
SET status = 'CANCELLED', finished_at = now(), version = version + 1
WHERE id = 42 AND status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED');
```

To record why, add `status_reason = 'not this month'` to the `SET` list,
as `cancel(id, reason, actor)` and `pendenz_task_cancel(id, version,
reason)` do. Without it the column keeps what it holds: the reason a
held task was held for, the reason of a deferral or of a report that the
resource is unavailable, or nothing.

Clearing `locked_by` and `locked_until` as well frees the slot at once, while
the handler may still be running. The query that
[brings the queue to rest](guide.md#bring-the-queue-to-rest) does not find
that handler any more, so a cancel before a migration leaves both in place.

## Hold a task and resume it

A task that waits to run is held with a reason. It stays `ON_HOLD`,
with the reason in `status_reason`, until an operator resumes, completes or
cancels it ([ADR 0054](adr/0054-one-status-for-a-task-that-is-held.md)).
The error of an earlier attempt stays in `last_error`.

```sql
UPDATE pendenz_task
SET status = 'ON_HOLD', status_reason = 'held back until ticket #123 is fixed', finished_at = NULL,
    version = version + 1
WHERE id = 42 AND status IN ('PENDING', 'SCHEDULED');
```

A failed task is finished and stays where it is; nothing runs it unless
an operator restarts it.

Resuming gives the task back to the queue with the run time it has:
`PENDING` when it is due, `SCHEDULED` when the run time lies ahead. The
reason is cleared, and who resumed it and when is recorded. The same
statement resumes a task the rule of its type held at the enqueue, one
an operator held and one its handler handed over.

```sql
UPDATE pendenz_task
SET status = CASE WHEN run_at > now() THEN 'SCHEDULED' ELSE 'PENDING' END,
    status_reason = NULL, resumed_by = 'manager', resumed_at = now(), version = version + 1
WHERE id = 42 AND status = 'ON_HOLD';
```

Neither the recipe nor the generated `_resume` function compares who
resumes with the creator; add `AND created_by IS DISTINCT FROM
'manager'` where the four-eyes rule is wanted. To resume everything
that is held for one reason, replace the condition on the id by
`status_reason = 'second pair of eyes'`, with the lane or the type as
needed.

## Postpone a task

```sql
UPDATE pendenz_task
SET status = 'SCHEDULED', run_at = now() + interval '1 hour', status_reason = NULL, version = version + 1
WHERE id = 42 AND status = 'PENDING';
```

A `PENDING` task has a `status_reason` when its handler reported its
resource as unavailable. Left in the row, it would make the postponed
task read as one its handler deferred.

The other way round, a statement that makes a `SCHEDULED` task due by
hand sets `status_reason = NULL` beside the status: a task its handler
deferred carries the handler's reason there, and the promotion of a due
task clears it.

```sql
UPDATE pendenz_task
SET status = 'PENDING', run_at = now(), status_reason = NULL, version = version + 1
WHERE id = 42 AND status = 'SCHEDULED';
```

## Which tasks keep deferring?

A task its handler defers is `SCHEDULED` with the handler's reason in
`status_reason`; one that reported its own resource as unavailable is
`PENDING` with the reason and waits behind the block
([ADR 0078](adr/0078-a-task-behind-the-block-it-reported.md)). Neither
counts as an attempt, so nothing ends a task that does so every time.
Those that were created more than a day ago:

```sql
SELECT id, task_type, status, status_reason, created_at, run_at, attempts
FROM pendenz_task
WHERE status IN ('SCHEDULED', 'PENDING') AND status_reason IS NOT NULL
  AND created_at < now() - interval '1 day'
ORDER BY created_at;
```

`created_at` stays when a task is restarted, so a task that was
restarted long after it was created is listed at its first deferral.

## What is stuck?

Running tasks whose worker stopped sending heartbeats. Each claim and each
heartbeat writes the lock's deadline into `locked_until`; once it has passed,
one of the next polls of a worker for the task's type records the attempt as
failed and the retry policy takes over. Rows with a deadline that stay here
have no live worker for their type, or their table does not take the failed
attempt: a worker then logs the exception of the write and reports the row
to `TaskListener.onExpiredLockNotRecorded`
([ADR 0049](adr/0049-an-expired-lock-that-cannot-be-recorded.md)).

```sql
SELECT id, task_type, locked_by, locked_until, attempts
FROM pendenz_task
WHERE status = 'RUNNING' AND (locked_until < now() OR locked_until IS NULL);
```

A row without `locked_until` was written by SQL, not by a worker, and no
worker takes it up; see the next recipe.

## Release a running task without a deadline

A task that is `RUNNING` without `locked_until`, and that no worker is
running, stays as it is
([ADR 0091](adr/0091-a-running-task-without-a-deadline.md)): its lock never
expires, `restart`, `complete` and `hold` refuse it, and it holds the slot
of its resource. Workers do not write such a row. Other SQL does when it
sets a task `RUNNING` without a deadline, or clears `locked_until` and
leaves the status. SQL that sets a task `RUNNING` sets `locked_until` as
well.

The statements are for a task nobody works on; `locked_by`, where it is
set, names the worker that had it. A worker that is alive and still runs
the task writes a new deadline with its next heartbeat, and no statement
is needed. Run before that, a statement can let the task start a second
time beside the first handler, which the heartbeat then cancels.

To record the run as a failed attempt, let the lock expire. One of the next
polls of a worker that registers the type records it, and the retry policy
decides what comes next. Without such a worker the row stays:

```sql
UPDATE pendenz_task
SET locked_until = now()
WHERE id = 42 AND status = 'RUNNING' AND locked_until IS NULL;
```

To run the task again whatever the retry policy says, now also when its
run time lies ahead:

```sql
UPDATE pendenz_task
SET status = 'PENDING', locked_by = NULL, locked_until = NULL, finished_at = NULL,
    status_reason = NULL, run_at = LEAST(run_at, now()), version = version + 1
WHERE id = 42 AND status = 'RUNNING' AND locked_until IS NULL;
```

`cancel` is no way out while `locked_by` names a worker that is gone, nor
is the cancel of its cycle: the task is `CANCELLED` and keeps the lock, so
`restart` refuses it, and a planned cycle behind its cycle does not start.
For a task that was cancelled in this state, clear the lock:

```sql
UPDATE pendenz_task
SET locked_by = NULL, version = version + 1
WHERE id = 42 AND status = 'CANCELLED' AND locked_by IS NOT NULL AND locked_until IS NULL;
```

## Which open transactions hold back a vacuum?

While one of these sessions keeps its transaction open, no vacuum
removes the row versions the queue leaves behind, and the polls get
slower ([guide](guide.md#when-a-transaction-stays-open)). The oldest one
comes first:

```sql
SELECT pid, usename, application_name, client_addr, state,
       now() - xact_start AS open_for,
       now() - state_change AS in_this_state_for,
       left(query, 80) AS last_query
FROM pg_stat_activity
WHERE datname = current_database()
  AND backend_type = 'client backend'
  AND pid <> pg_backend_pid()
  AND (backend_xid IS NOT NULL OR backend_xmin IS NOT NULL)
ORDER BY xact_start;
```

Sessions of a worker show up here for the length of one statement or
transaction. One that is `idle in transaction` for minutes is waiting for
its client. `SELECT pg_terminate_backend(pid)` closes the connection of a
session and rolls its transaction back. A role sees the sessions of other
roles only with the privileges of `pg_read_all_stats`.

How many dead versions the table holds, as PostgreSQL estimates it, and
when it was last vacuumed:

```sql
SELECT n_live_tup, n_dead_tup, last_vacuum, last_autovacuum
FROM pg_stat_user_tables
WHERE relid = 'pendenz_task'::regclass;
```

When the first statement lists nothing and the dead versions still grow,
a prepared transaction (`pg_prepared_xacts`) or a replication slot
(`xmin` in `pg_replication_slots`) can hold them as well.

## How far is a cycle?

The generated view, named after the cycle table with `_progress`, has
one row per cycle, `task_count`, a count per task status
such as `pending_count`, `oldest_due_at` and `last_finished_at`, and at
its end the plan and the start of the cycle: `starts_at`,
`predecessor_id`, `awaited_predecessor_end`, `started_at` and `paused`.
A planned cycle is a row with zero tasks. `oldest_due_at` is the run
time of the oldest `PENDING` task; a `SCHEDULED` task whose time has
passed is not in it until a worker has promoted it, whereas
`Backlog.oldestDueAt` counts it.

The view counts the tasks of every cycle before a `LIMIT` applies. For
the cycles without their counts, `cycles.read` from code
([ADR 0075](adr/0075-the-list-of-cycles.md)) and a query on the cycle
table read the cycles alone.

```sql
SELECT id, description, status, task_count, succeeded_count, pending_count,
       running_count, failed_count, on_hold_count, cancelled_count
FROM pendenz_cycle_progress
WHERE status IN ('ACTIVE', 'PAUSED')
ORDER BY created_at DESC;
```

## Which cycles ended with failed tasks?

A cycle whose tasks are all finished is `FINISHED`, with or without
failed ones ([ADR 0053](adr/0053-a-finished-task-can-run-again.md)).
The difference is a count over its tasks. The progress view has it in
`failed_count`, but reads every task of the table for a list of cycles. This
query counts per cycle from the index on lane and status: for 100
cycles of 2 000 tasks each it took 0.6 ms where the view took 44 ms,
measured on a local PostgreSQL 17.

```sql
SELECT c.id, c.task_type, c.finished_at,
    (SELECT count(*) FROM pendenz_task t
     WHERE t.lane = 'cycle:' || c.id AND t.status = 'FAILED') AS failed
FROM pendenz_cycle c
WHERE c.status = 'FINISHED'
ORDER BY c.finished_at DESC
LIMIT 50;
```

The count holds for as long as the failed tasks are in the table:
retention removes them by the rule of their type, and a task that is
restarted or completed is no longer `FAILED`. A listener receives the
same count at the moment a cycle is marked `FINISHED`, as
[`onCycleFinished`](concepts.md#the-end-of-a-cycle).

## Which cycles did a schedule start?

A cycle a handler started inherits the creator of the starting task
([ADR 0047](adr/0047-start-a-cycle-from-a-handler.md)); for an occurrence of a schedule
that is `schedule:` and the schedule's name. The cycle's tasks name the
occurrence as their parent.

```sql
SELECT id, description, status, created_at, finished_at
FROM pendenz_cycle
WHERE created_by = 'schedule:weekly-invoices'
ORDER BY created_at DESC;

SELECT DISTINCT lane FROM pendenz_task WHERE parent_id = 42 AND lane LIKE 'cycle:%';
```

## Which cycles are planned?

A planned cycle is a row without tasks
([ADR 0057](adr/0057-planned-cycles.md)). `awaited_predecessor_end` says which
end of the predecessor counts; null, and a value that is neither
`FINISHED` nor `ANY`, reads as `FINISHED`.

```sql
SELECT c.id, c.task_type, c.description, c.paused, c.starts_at, c.predecessor_id, c.awaited_predecessor_end,
       p.status AS predecessor
FROM pendenz_cycle c
LEFT JOIN pendenz_cycle p ON p.id = c.predecessor_id
WHERE c.status = 'PLANNED'
ORDER BY c.starts_at NULLS FIRST, c.id;
```

A row with `paused` true is not started, whatever its conditions,
until it is [resumed](#pause-a-planned-cycle)
([ADR 0064](adr/0064-pausing-a-planned-cycle.md)); the cycles planned
behind it wait with it. Nothing ends a pause by itself, and neither of
the two lists below shows a cycle that has been paused for long: this
one does.

A row with `predecessor_id` set and `predecessor` null waits for a cycle
whose row is gone. Retention keeps a cycle that a planned cycle names,
and `cycles.plan` and `cycles.replan` lock the cycle they name against a
delete until they are committed; no foreign key does, so only a
`DELETE` with SQL leaves such a row.
It is never due and is in neither of the two lists below; it is
[moved or cancelled](#move-a-planned-cycle) like any planned cycle:

```sql
SELECT c.id, c.task_type, c.description, c.predecessor_id
FROM pendenz_cycle c
WHERE c.status = 'PLANNED' AND c.predecessor_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM pendenz_cycle p WHERE p.id = c.predecessor_id);
```

Two planned cycles that wait for each other, which two `cycles.replan`
calls at the same moment can leave, show here as rows whose predecessor
is `PLANNED` and names them in turn.

## Which planned cycles are overdue?

Planned cycles that are due and were not started for five minutes: the
source of their type throws, no worker runs the pass for cycles, or no
queue has a source for the type. The log of the workers names the
failure.

A row with `handlers_running` above zero waits for something else:
tasks of its predecessor were cancelled while they ran, and their
handlers have not returned
([ADR 0061](adr/0061-the-handlers-of-a-predecessor-that-has-ended.md)).
The cycle starts once they have. For a handler that will not return,
stop its worker, the `locked_by` of the task, or take the predecessor
out of the plan as shown further down. A lock whose `locked_until` has
passed is cleared by the next maintenance sweep; when it stays, the
sweep is failing and the log says why.

A paused cycle is not late and is left out. Lateness is counted from
the start time, the end of the predecessor and the creation of the
row, none of which a resume changes: a cycle that was paused past its
time is listed from its resume until the next pass starts it, at most
one `cycleInterval`.

```sql
SELECT c.id, c.task_type, c.description, c.starts_at, p.finished_at AS predecessor_ended,
       (SELECT count(*) FROM pendenz_task t
        WHERE t.lane = 'cycle:' || p.id AND t.status = 'CANCELLED' AND t.locked_by IS NOT NULL) AS handlers_running
FROM pendenz_cycle c
LEFT JOIN pendenz_cycle p ON p.id = c.predecessor_id
WHERE c.status = 'PLANNED'
  AND c.paused IS NOT TRUE
  AND (c.starts_at IS NULL OR c.starts_at <= now())
  AND (c.predecessor_id IS NULL
       OR p.status = 'FINISHED'
       OR (p.status = 'CANCELLED' AND c.awaited_predecessor_end = 'ANY'))
  AND greatest(c.starts_at, p.finished_at, c.created_at) < now() - interval '5 minutes'
ORDER BY c.id;
```

## Switch a recurrence off, change it, add one

The rows of `pendenz_cycle_recurrence` say which task types get their
cycles by themselves ([ADR 0059](adr/0059-recurring-cycles.md),
[ADR 0069](adr/0069-recurring-cycles-at-a-fixed-interval.md)). The
next pass for cycles reads a change. A cycle that is planned already
stays as it is: it starts at its time unless it is cancelled, and a new
rule holds from the cycle after it.

```sql
-- No further cycle after the one that is planned:
UPDATE pendenz_cycle_recurrence SET enabled = false WHERE task_type = 'import-orders';

-- Four hours after the end of the last cycle instead of two:
UPDATE pendenz_cycle_recurrence SET interval = interval '4 hours' WHERE task_type = 'import-orders';

-- Every fourteen days from a Monday at three UTC, whatever the length of a run:
UPDATE pendenz_cycle_recurrence
SET interval = interval '14 days', anchor = '2027-01-04 03:00+00'
WHERE task_type = 'import-orders';

-- The same series a day later; a later anchor holds the series until then:
UPDATE pendenz_cycle_recurrence SET anchor = '2027-01-05 03:00+00' WHERE task_type = 'import-orders';

-- Back to fourteen days after the end of the last cycle:
UPDATE pendenz_cycle_recurrence SET anchor = NULL WHERE task_type = 'import-orders';

-- Every night at three, Berlin time, instead of an interval; a row with an anchor has to lose it:
UPDATE pendenz_cycle_recurrence
SET interval = NULL, anchor = NULL, cron = '0 3 * * *', zone = 'Europe/Berlin'
WHERE task_type = 'import-orders';

-- A recurrence for a type that has a cycle source in the application:
INSERT INTO pendenz_cycle_recurrence (task_type, interval) VALUES ('send-reminder', interval '1 day');
```

A day in `interval` is 24 hours. An `interval` with an `anchor` starts
cycles at the anchor and every interval after it, an `interval` alone so
long after the end of the last cycle. The generated table refuses a row with
both rules or none, an `interval` with months or years, a `zone`
without a `cron`, and an `anchor` without an `interval` or one that is
infinite. A `cron` or a `zone` that cannot be read is not
refused by the table: the workers log it at `ERROR` in every pass and
plan nothing for that type.

## Which recurrences have no cycle ahead?

Recurrences that are switched on and have no cycle that is planned or
running: the type name is misspelt, no queue has a cycle source for the
type, the row cannot be read, or no worker runs the pass for cycles.
A pass that finishes a cycle plans the next one at once; after
`cycles.cancel` the recurrence is listed until the next pass. A planned
cycle that is paused counts as a cycle ahead: a series that waits for
a resume is not listed here.

```sql
SELECT r.task_type, r.interval, r.anchor, r.cron, r.zone
FROM pendenz_cycle_recurrence r
WHERE r.enabled
  AND NOT EXISTS (
      SELECT 1 FROM pendenz_cycle c
      WHERE c.task_type = r.task_type
        AND c.created_by = 'recurrence:' || r.task_type
        AND c.status IN ('PLANNED', 'ACTIVE', 'PAUSED'));
```

## Which planned cycles wait behind a cancelled cycle?

A cycle planned behind a cycle that was cancelled, and that does not
ask for `ANY`, is not started and not cancelled. It is called off with
the cancel below or pointed at another cycle with the next recipe. The
end is read as the pass reads it: every value but `ANY`, and no value,
count as `FINISHED`.

The successor of a rule of `cycleAfter`, created by `successor:` and a
type, is left out unless it is paused: the next pass of a queue with a
rule calls it off ([concepts](concepts.md#successor-cycles)).

```sql
SELECT c.id, c.task_type, c.description, c.predecessor_id, p.finished_at AS cancelled_at
FROM pendenz_cycle c
JOIN pendenz_cycle p ON p.id = c.predecessor_id
WHERE c.status = 'PLANNED' AND p.status = 'CANCELLED'
  AND c.awaited_predecessor_end IS DISTINCT FROM 'ANY'
  AND (c.paused IS TRUE OR c.created_by IS NULL OR c.created_by NOT LIKE 'successor:%');
```

## Move a planned cycle

`cycles.replan` of the API checks the new predecessor and refuses a
circle; the `UPDATE` checks nothing, and the listener does not hear it.
The guard on the status leaves a cycle alone that a worker has started.
With all three columns null the next pass starts the cycle, unless it
is paused.

```sql
-- another start time
UPDATE pendenz_cycle SET starts_at = '2027-01-02 06:00+01', version = version + 1
WHERE id = 9 AND status = 'PLANNED';

-- behind another cycle, whatever its end
UPDATE pendenz_cycle SET predecessor_id = 8, awaited_predecessor_end = 'ANY', version = version + 1
WHERE id = 9 AND status = 'PLANNED';

-- start with the next pass
UPDATE pendenz_cycle SET starts_at = NULL, predecessor_id = NULL, awaited_predecessor_end = NULL, version = version + 1
WHERE id = 9 AND status = 'PLANNED';
```

A cycle is planned with SQL by an insert; the worker that starts it
needs a cycle source for the type:

```sql
INSERT INTO pendenz_cycle (task_type, status, description, starts_at)
VALUES ('send-invoice', 'PLANNED', 'February invoices', '2027-02-01 06:00+01');
```

## Pause a planned cycle

The mark keeps a planned cycle, and every cycle planned behind it,
from starting; the conditions of the plan stay
([ADR 0064](adr/0064-pausing-a-planned-cycle.md)). The guard on the
status leaves a cycle alone that a worker has started: an `UPDATE` that
changes no row means the cycle runs, and it is paused as shown in the
next section. The listener does not hear these statements.

```sql
-- pause
UPDATE pendenz_cycle SET paused = true, version = version + 1
WHERE id = 9 AND status = 'PLANNED';

-- resume: due when its conditions hold, at the next pass at the earliest
UPDATE pendenz_cycle SET paused = false, version = version + 1
WHERE id = 9 AND status = 'PLANNED';

-- plan a cycle that waits for a resume
INSERT INTO pendenz_cycle (task_type, status, description, paused)
VALUES ('send-invoice', 'PLANNED', 'February invoices', true);
```

## Pause a cycle

The cycle row changes status, its waiting tasks are put `ON_HOLD`
with the reason the library uses, and running tasks finish.
Resuming releases exactly the tasks that carry that reason. A cycle's
tasks share the lane `cycle:` plus the cycle's id. Each of the cycle
recipes changes two tables and belongs in one transaction, as the library
runs it; in psql with autocommit, `BEGIN` and `COMMIT` make it one.

```sql
BEGIN;

UPDATE pendenz_cycle SET status = 'PAUSED', version = version + 1
WHERE id = 7 AND status = 'ACTIVE';

UPDATE pendenz_task
SET status = 'ON_HOLD', status_reason = 'cycle paused', version = version + 1
WHERE lane = 'cycle:7' AND status IN ('PENDING', 'SCHEDULED');

COMMIT;
```

## Resume a cycle

```sql
BEGIN;

UPDATE pendenz_cycle SET status = 'ACTIVE', version = version + 1
WHERE id = 7 AND status = 'PAUSED';

UPDATE pendenz_task
SET status = CASE WHEN run_at > now() THEN 'SCHEDULED' ELSE 'PENDING' END,
    status_reason = NULL, version = version + 1
WHERE lane = 'cycle:7' AND status = 'ON_HOLD' AND status_reason = 'cycle paused';

COMMIT;
```

## Cancel a cycle

The generated function `pendenz_cycle_cancel` does the same in one call,
see below. A planned cycle is cancelled the same way; it has no tasks,
and the second statement changes nothing.

```sql
BEGIN;

UPDATE pendenz_cycle SET status = 'CANCELLED', finished_at = now(), version = version + 1
WHERE id = 7 AND status IN ('PLANNED', 'ACTIVE', 'PAUSED');

UPDATE pendenz_task
SET status = 'CANCELLED', finished_at = now(), version = version + 1
WHERE lane = 'cycle:7' AND status IN ('SCHEDULED', 'PENDING', 'RUNNING', 'ON_HOLD');

COMMIT;
```

## Who is at their limit?

The limit table holds exact names or `LIKE` patterns; the longest match
wins. Running counts per resource value tell who is at the limit; a task
cancelled while running counts until its handler has returned and its
worker cleared the lock.

```sql
SELECT resource, count(*) AS running
FROM pendenz_task
WHERE resource IS NOT NULL
  AND (status = 'RUNNING' OR (status = 'CANCELLED' AND locked_by IS NOT NULL AND locked_until > now()))
GROUP BY resource
ORDER BY running DESC;
```

## Change a limit while the mail server struggles

Effective at the next poll, on every worker, without a restart.

```sql
UPDATE pendenz_resource_limit SET max_running = 1 WHERE name = 'mail-server';

INSERT INTO pendenz_resource_limit (name, max_running) VALUES ('customer:%', 2)
ON CONFLICT (name) DO UPDATE SET max_running = EXCLUDED.max_running;
```

## How much of a rate is used?

Every claim of a task whose resource has a rate is a row in the start
table. The starts of the last minute per resource value, beside the rate
that matches it:

```sql
SELECT s.resource, count(*) AS starts, r.name AS rate, r.max_starts, r.period
FROM pendenz_resource_start s
CROSS JOIN LATERAL (
    SELECT name, max_starts, period FROM pendenz_resource_rate
    WHERE s.resource LIKE name ORDER BY length(name) DESC, name LIMIT 1
) r
WHERE s.started_at > now() - r.period
GROUP BY s.resource, r.name, r.max_starts, r.period
ORDER BY starts DESC;
```

## Change a rate

Effective at the next poll, on every worker.

```sql
INSERT INTO pendenz_resource_rate (name, max_starts, period) VALUES ('partner:%', 100, interval '1 minute')
ON CONFLICT (name) DO UPDATE SET max_starts = EXCLUDED.max_starts, period = EXCLUDED.period;
```

## Change the execution timeout of a task type

With `enableExecutionTimeouts()`
([ADR 0060](adr/0060-the-execution-timeout-of-a-task-type-at-runtime.md))
a row of `pendenz_execution_timeout` goes before the timeouts in code,
shorter or longer. It holds for the tasks claimed after the change, on
every worker; a run that has started keeps its timeout.

```sql
-- 45 minutes for the runs of one type:
INSERT INTO pendenz_execution_timeout (task_type, execution_timeout)
VALUES ('import-orders', interval '45 minutes')
ON CONFLICT (task_type) DO UPDATE SET execution_timeout = EXCLUDED.execution_timeout;

-- Back to the value from code:
DELETE FROM pendenz_execution_timeout WHERE task_type = 'import-orders';

-- What differs from code at the moment:
SELECT task_type, execution_timeout FROM pendenz_execution_timeout ORDER BY task_type;
```

A day counts as 24 hours. The generated table refuses a timeout below
one millisecond and one with months or years.

## Pause the queue or a task type

With `enablePauses()` ([ADR 0087](adr/0087-the-pause-of-a-queue.md)) a row
of `pendenz_pause` keeps every worker that reads the table from claiming
tasks of the type and from starting its planned cycles. `*` in place of
the type pauses every type. Running tasks finish.

```sql
-- One type, until the row is deleted; an existing pause keeps its reason:
INSERT INTO pendenz_pause (task_type, reason, paused_by)
VALUES ('import-orders', 'wrong prices in the file', 'ada')
ON CONFLICT (task_type) DO NOTHING;

-- The whole queue:
INSERT INTO pendenz_pause (task_type, reason, paused_by) VALUES ('*', 'migration', 'ada')
ON CONFLICT (task_type) DO NOTHING;

-- What is paused, by whom and why:
SELECT task_type, reason, paused_by, paused_at FROM pendenz_pause ORDER BY task_type;

-- Resume the queue; a type with a row of its own stays paused:
DELETE FROM pendenz_pause WHERE task_type = '*';
```

The type is compared as it stands, without a pattern; a name no worker
registers has no effect. A poll that read the table before the row was
committed can still claim once. The guide says
[how to wait for it](guide.md#bring-the-queue-to-rest).

## Which resources are blocked?

Handlers block a resource that reported itself unavailable, until the
time it gave ([ADR 0035](adr/0035-decisions-a-handler-reports.md)). Rows whose time has passed no longer block, and
the maintenance sweep deletes them.

```sql
SELECT name, blocked_until, reason, blocked_at
FROM pendenz_resource_block
WHERE blocked_until > now()
ORDER BY blocked_until;
```

## Lift or set a block

Effective at the next poll, on every worker. Running tasks of the
resource go on either way. A block needs `enableResourceBlocks()` on the
builder of every worker, and it stops the tasks whose `resource` column
it matches: those of a type that names the resource, or that were
enqueued with it.

```sql
DELETE FROM pendenz_resource_block WHERE name = 'partner-api';

INSERT INTO pendenz_resource_block (name, blocked_until, reason)
VALUES ('customer:%', now() + interval '2 hours', 'CRM maintenance window')
ON CONFLICT (name) DO UPDATE SET blocked_until = EXCLUDED.blocked_until, reason = EXCLUDED.reason;
```

The row of a block that a handler reported has `%`, `_` and the backslash
in the name escaped with a backslash
([ADR 0077](adr/0077-the-name-of-a-block-a-handler-reports.md)). For the
resource `shop_1`:

```sql
DELETE FROM pendenz_resource_block WHERE name = 'shop\_1';
```

Lifting a block, here or with `resources.unblock`, frees every task that
waits behind it, the one that reported it included.

When the block is back soon after it was lifted, a task ran into it
again. Either the resource is still unavailable, or the handler of a
single task reports it although the others reach it. The tasks whose
handlers have reported the resource they wait for, those that have
waited longest first:

```sql
SELECT id, task_type, status_reason, created_at, run_at AS reported_at
FROM pendenz_task
WHERE resource = 'partner-api' AND status = 'PENDING' AND status_reason IS NOT NULL
ORDER BY created_at;
```

[Hold](#hold-a-task-and-resume-it) a task that is found to report on every run, then
lift the block: the others run.

A task that reported another resource than its own does not wait behind
that block. It is `SCHEDULED` until the time its handler gave. This
statement makes the deferred tasks of a resource due, also those
deferred with `RetryLaterException`; a task that waits for a retry or
for a run time of its own has no `status_reason` and is left alone:

```sql
UPDATE pendenz_task
SET status = 'PENDING', run_at = now(), status_reason = NULL, version = version + 1
WHERE resource = 'partner-api' AND status = 'SCHEDULED' AND status_reason IS NOT NULL;
```

## The whole chain of a task

A handler's follow-ups carry the chain's correlation id and the id of the
task that spawned them.

```sql
SELECT id, task_type, status, parent_id, created_at
FROM pendenz_task
WHERE correlation_id = 'welcome-ada'
ORDER BY created_at;

SELECT id, task_type, status FROM pendenz_task WHERE parent_id = 42;
```

## What did a task produce, and what produced it?

A handler's result and the provenance it attached are JSON in the row;
the preview is what the task was going to do, computed when it was
enqueued.

```sql
SELECT id, status, preview, result, provenance ->> 'model' AS model, status_reason
FROM pendenz_task
WHERE (status = 'FAILED' AND result IS NOT NULL) OR status = 'ON_HOLD'
ORDER BY created_at;
```

A `FAILED` task with a result is one whose result the validator refused;
`status_reason` holds the validator's reason, and `last_error` is null.

## What finished in the last hour, and how long did it take?

```sql
SELECT id, task_type, status, finished_at - created_at AS age, attempts
FROM pendenz_task
WHERE finished_at > now() - interval '1 hour'
ORDER BY finished_at DESC;
```

## Which payload versions are still in the table?

Tells you when an upgrade step in a task type can be retired.

```sql
SELECT task_type, payload_version, count(*)
FROM pendenz_task
GROUP BY task_type, payload_version
ORDER BY task_type, payload_version;
```

## Who is waiting, and how long is the line?

Lanes take turns at the workers, so the length of a lane tells how long
its newest task waits, not how long a single task waits.

```sql
SELECT task_type, lane, priority, count(*), min(run_at) AS waiting_since
FROM pendenz_task
WHERE status = 'PENDING'
GROUP BY task_type, lane, priority
ORDER BY priority DESC, count(*) DESC;
```

## Make a task urgent

Priority is a strict tier: as long as anything of a higher priority is
due, nothing below it runs.

```sql
UPDATE pendenz_task
SET priority = 10, version = version + 1
WHERE id = 42 AND status IN ('PENDING', 'SCHEDULED');
```

## When does each schedule run next?

Occurrences of a schedule are ordinary tasks created by `schedule:` and the
schedule's name ([ADR 0033](adr/0033-recurring-tasks.md)). The open one is the next run.
Follow-ups and the tasks of a cycle inherit that creator; only an occurrence has an
idempotency key that begins with `schedule:`.

```sql
SELECT created_by, task_type, status, run_at
FROM pendenz_task
WHERE idempotency_key LIKE 'schedule:%'
  AND status IN ('SCHEDULED', 'PENDING', 'RUNNING', 'ON_HOLD')
ORDER BY run_at;
```

## Skip tonight's run

Cancel the waiting occurrence. Its idempotency key keeps the fire time
taken, so no worker inserts it again; once the fire time has passed, the
next check inserts the one after it, and the schedule goes on. The
condition on the key leaves the follow-ups of earlier occurrences alone,
which have the same creator.

```sql
UPDATE pendenz_task
SET status = 'CANCELLED', finished_at = now(), version = version + 1
WHERE created_by = 'schedule:nightly-report' AND idempotency_key LIKE 'schedule:%'
  AND status = 'SCHEDULED';
```

Retention must not remove the cancelled row before its fire time, or the
key is free again and the occurrence comes back.

## Refuse a row by a trigger

A trigger that enforces a rule of the application on the task table
names an error code of class 23; classes 22 and 42 count the same. A
worker whose write it refuses then records the failure after
`refusedWriteRetryPeriod`, 300 ms by default, set per worker or per
task type ([ADR 0048](adr/0048-an-outcome-that-cannot-be-written.md)):

```plpgsql
RAISE EXCEPTION 'the invoice of this task is closed' USING ERRCODE = 'check_violation';
```

Without the code PostgreSQL reports `P0001`, which the worker treats
like a lost connection: it repeats the write for half the lock timeout.
The first line of the message goes into `last_error`.

## Generated views

`PostgresOperatorDdlGenerator.createViews(taskTable)` creates three views named after the
table. `pendenz_task_failures` groups failed tasks by type, error and
status reason, so results a validator refused for one reason are one row;
`pendenz_task_stuck` lists running tasks whose lock expired more than five
minutes ago (the period is a parameter), with the time since then in
`lock_overdue_duration`, and at once those without `locked_until`, for
which the duration is null
([how to release one](#release-a-running-task-without-a-deadline));
`pendenz_task_on_hold` lists every task that is `ON_HOLD`, with the reason
in `status_reason`.
Failed tasks are finished and appear in `pendenz_task_failures` only.

```sql
SELECT * FROM pendenz_task_failures ORDER BY task_count DESC;
SELECT * FROM pendenz_task_stuck;
SELECT * FROM pendenz_task_on_hold ORDER BY created_at;
```

## Generated functions

`PostgresOperatorDdlGenerator.createFunctions(taskTable, cycleTable)` creates functions that
take the id and the version the caller saw, apply the legal transition
and return whether the row changed. A `false` means another caller got
there first, or the task was not in a state the operation applies to.

```sql
SELECT pendenz_task_restart(42, 3);
SELECT pendenz_task_complete(42, 3);
SELECT pendenz_task_hold(42, 3, 'held back until ticket #123 is fixed');
SELECT pendenz_task_resume(42, 3, 'manager');
SELECT pendenz_task_cancel(42, 3, NULL);
SELECT pendenz_task_cancel(42, 3, 'not this month');
SELECT pendenz_cycle_cancel(7, 1);
```

The allowed source states come from the library's transition table, and
each function changes the same columns as the recipe above for the same
operation. Generated with a cycle table, `_restart` also looks at the
cycle of its task, as `restart` of the API does: it returns false in a
cancelled cycle and sets a finished cycle to `ACTIVE` again.

## What is on hold, and why?

```sql
SELECT task_type, status_reason, count(*)
FROM pendenz_task
WHERE status = 'ON_HOLD'
GROUP BY task_type, status_reason
ORDER BY task_type, count(*) DESC;
```

Failed tasks wait for nobody. What failed, and why:

```sql
SELECT task_type, last_error, status_reason, count(*), max(finished_at) AS last_failed_at
FROM pendenz_task
WHERE status = 'FAILED'
GROUP BY task_type, last_error, status_reason
ORDER BY count(*) DESC;
```

`last_error` is what the handler threw on the last attempt;
`status_reason` is what a validator said when it refused the result, and
such a row has no error.
