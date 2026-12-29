# A running task without a deadline

- Status: accepted
- Date: 2026-12-29

## Context

A lock is expired when `locked_until < now`
([ADR 0027](0027-lock-deadline-in-the-row.md)). That is the only
definition, and the worker, the `_stuck` view and the SQL recipes share
it. For a row whose `locked_until` is null the comparison is null, so a
`RUNNING` task without a deadline is expired for none of them.

The library does not write such a row: the claim and the heartbeat set
the deadline, and every statement that clears it changes the status as
well or applies to `CANCELLED` tasks only. SQL can write it, and SQL is a
supported way to change tasks (README, "Principles"). Two statements that
do:

- `UPDATE pendenz_task SET status = 'RUNNING' WHERE id = 42`, by a script
  that works a task off itself or by an operator who means `PENDING`;
- `UPDATE pendenz_task SET locked_by = NULL, locked_until = NULL WHERE
  id = 42`, by an operator who frees a task and leaves out the status.

No worker takes the row up, and the view that lists what no worker takes
up does not list it. `docs/guide.md` names the case in one place, the
table of rows that hold up a migration: "never by itself".

### Measured before the decision

On 2026-12-29 at commit `a84e7212`, against PostgreSQL 17 through the
test helper of ADR 0004, in a throwaway test. One queue, a type with a fixed
resource and a limit of 1, a second task of that type due. `locked_by` of
the row was null.

| Step | Seen |
|---|---|
| `runPending` | returns 0; the second task stays `PENDING`, because the row holds the slot of the resource |
| `_stuck` | no row |
| `runMaintenance` | the row is unchanged |
| `readBacklog` | counts the row as `RUNNING` |
| `restart`, `complete`, `hold`; the functions `_restart`, `_complete` | `false` |
| `cancel`, then `restart` | both `true`; the next `runPending` runs both tasks |
| `locked_until` set to a time in the past | the next poll records a failed attempt, with `LockExpiredException` as the cause |

The same with a live worker, whose handler was running, and the default
heartbeat interval of 5 s:

| Step | Seen |
|---|---|
| `locked_until` set to null, `version` left alone | the heartbeat wrote a deadline again after 5,032 ms, the handler went on |
| `locked_until` set to null, `version` raised | the worker cancelled its handler; the row stayed `RUNNING` without a deadline, also after the handler had ended |

Each was run once.

Measured again for the review, on the same day and the same way, with a
`locked_by` that names a worker that is gone:

| Step | Seen |
|---|---|
| `cancel`, then `restart` | `cancel` is `true`, `restart` and `_restart` are `false`, also after `runMaintenance`: the row is `CANCELLED` with `locked_by` and without a deadline |
| `locked_until = now()` | the next `runPending` records the failed attempt |
| the row set to `PENDING` with the lock cleared and `version` raised | the next `runPending` runs the task |
| the view as decided below, by `CREATE OR REPLACE VIEW` | lists the row, `locked_until` and `lock_overdue_duration` null |
| plan of the condition of the view, 200,000 finished rows, one `RUNNING` | the old and the new condition scan the claim index and read 4 buffers |

And with two workers, three rounds each: the deadline of a running task
was set to null, `version` left alone.

| A missing deadline | Seen |
|---|---|
| ignored, as today | a deadline again after 5,001 to 5,021 ms; one start |
| treated as expired, in a prototype of the statement | a second start within 45 to 521 ms; two handlers at once in each round |

Not measured before the decision: what a row in the state of the first
line does to a planned cycle (see the review at the end). By the statement that starts cycles, a `CANCELLED` task with
`locked_by` in the predecessor keeps its successor `PLANNED`.

## Decision

The view `_stuck` also lists `RUNNING` tasks without a deadline. No worker
treats them as expired, and the documentation says how to release one.

### The view

`PostgresOperatorDdlGenerator.createViews` writes the condition as

```sql
WHERE status = 'RUNNING'
  AND (locked_until IS NULL OR locked_until < now() - interval '300 seconds')
```

For a row without a deadline `locked_until` and `lock_overdue_duration`
are null. The tolerance does not apply to it, since there is no time to
count from. A row whose deadline was cleared under a live worker is
therefore listed until the next heartbeat.

The columns stay as they are, so `CREATE OR REPLACE VIEW` with the new
text replaces an existing view. `createViews` goes on writing `CREATE
VIEW`.

### The documentation

- `docs/sql-recipes.md`, "Generated views": the view lists these rows,
  with a null duration, and why they do not go by themselves. Beside it a
  recipe with two ways out:
  - `UPDATE ... SET locked_until = now()`: the next poll of a worker that
    registers the type records a failed attempt, and the retry policy
    decides. Without such a worker the row stays, and the view lists it
    again after the tolerance;
  - when it should run again whatever the retry policy says:

    ```sql
    UPDATE pendenz_task
    SET status = 'PENDING', locked_by = NULL, locked_until = NULL, version = version + 1
    WHERE id = 42 AND status = 'RUNNING' AND locked_until IS NULL;
    ```

  Both are for a task nobody works on, and the recipe says so first. A
  worker that is alive after all cancels its handler at the next
  heartbeat, because the version has changed; until then two handlers can
  run.
- The recipe warns of `cancel` for a row that still has `locked_by`. The
  task leaves the view, `restart` refuses it, and a planned cycle behind
  its cycle does not start. For a task in that state it gives the
  statement that sets `locked_by` to null where the status is `CANCELLED`
  and `locked_until` is null.
- The KDoc of `createViews` names the rows without a deadline.
- `docs/sql-recipes.md` also says that SQL which sets a task `RUNNING`
  sets `locked_until` too.
- `docs/guide.md`, the table of rows that hold up a migration: the row
  links to the recipe.
- `CHANGELOG.md`: the view lists these rows. `docs/upgrading.md` stays: it
  drops the views of a table from 0.5 and creates them again already.
- ADR 0027 gets a dated note: the view is wider than the definition of an
  expired lock by the rows without a deadline.

### What stays as it is

- The definition of an expired lock for workers, in both stores.
- The row holds its resource slot until it is released. Giving the slot
  away while somebody may be working on the task would break the limit.
- `restart`, `complete` and `hold` refuse a `RUNNING` task, with or
  without a deadline (ADR 0031, ADR 0053).
- A `CANCELLED` task with `locked_by` and without `locked_until` is not in
  the view, which lists `RUNNING` tasks. `cancel` on a listed row leads
  there. Neither the maintenance sweep nor `restart` releases it; the
  recipe does. By the statement that counts them, it holds no resource
  slot.
- The in-memory store: no SQL reaches it, so it holds no such row.

### Tests

In `PostgresOperatorDdlGeneratorEndToEndTest`, beside the tests of the
view:

- `RUNNING` without a deadline: listed, with a null duration;
- `RUNNING` with a deadline ahead, and with one that expired less than the
  tolerance ago: not listed; one that expired longer ago: listed;
- `PENDING` without a deadline: not listed.

In an end-to-end test of the recipes, each with a `locked_by` that names a
worker that is gone:

- `RUNNING` without a deadline and a due task behind its resource limit:
  after `locked_until = now()` the next `runPending` records the failed
  attempt and runs the other task;
- `RUNNING` without a deadline: after the statement that sets `PENDING`
  the next `runPending` runs it;
- `RUNNING` with a deadline: that statement changes no row;
- `RUNNING` without a deadline, then `cancel`: `restart` returns `false`,
  and `true` after the statement that clears `locked_by`.

## Rejected alternatives

- **A worker treats a missing deadline as expired.** The row would release
  itself at the next poll. A deadline cleared under a live worker is
  written again by its heartbeat, after 5 s in the measurement. A poll
  before that records a failed attempt, and the retry runs beside the
  handler that is still at work, as it did in each of three rounds. An
  application that works tasks off with its own SQL and sets no deadline
  would have its tasks taken away.
- **The same after a tolerance.** The row carries no time to count from:
  `run_at` and `created_at` say nothing about the start of the run. A
  worker would have to remember since when it has seen the row, and
  `runPending` keeps nothing between calls.
- **A `CHECK` that a `RUNNING` task has a deadline.** It refuses the
  statement where the mistake is made. It also refuses it to an
  application that sets no deadline on purpose, needs a migration of every
  existing table that fails while such a row exists, and the schema
  belongs to the user. An application can add it; the library does not
  need it.
- **`cancel` and `restart` as the recipe.** It needs no SQL, and works
  only where `locked_by` is null.
- **A log entry of the worker.** It costs a statement per poll or per
  maintenance sweep in every queue, for a row the library does not write.
- **Leave it and document it.** The view is the place where an operator
  looks for tasks that no worker takes up, and it would go on showing
  none.

## Consequences

- An operator finds the row in `_stuck`. A query or an alert on the view
  that computes with `lock_overdue_duration` meets null there; `ORDER BY
  lock_overdue_duration DESC` puts these rows first.
- An application that sets tasks `RUNNING` without a deadline on purpose
  sees them in the view while it works on them. A deadline ahead takes
  them out.
- A task whose deadline is cleared under a live worker is in the view until
  the next heartbeat, 5 s with the default.
- `cancel` on a row that names a worker ends in a state that only SQL
  leaves. The recipe says so; the library does not prevent it.
- Existing views stay as they are until the application replaces them.
- No signature changes; no statement of a worker changes, so the poll
  costs what it did.
- The row still needs a person. The view shows it, nothing repairs it.

## Decisions taken with the acceptance (2026-12-29)

All four as proposed.

1. A worker does nothing with a `RUNNING` task without a deadline.
2. The view lists it at once, without a tolerance.
3. The generated table has no `CHECK` for it.
4. A `CANCELLED` task whose lock has no deadline, which `cancel` on a
   listed row leads to, is left out of the view; the recipe has a warning
   and a statement for it.

## Noted during implementation (2026-12-29)

- The query under "What is stuck?" in `docs/sql-recipes.md` left these
  rows out as the view did. It lists them now.
- The recipe is a section of its own after that query, "Release a running
  task without a deadline", and the text about the views links to it.
- Every statement of the recipe has `locked_until IS NULL` in its
  condition, also the one that sets `locked_until = now()`. On a task
  whose worker has written a deadline meanwhile it changes nothing.
- `RunningWithoutDeadlineEndToEndTest` reads the statements from the page
  and runs them on a task, so that the page and the test do not differ.
- Of the new tests only the one for the row in the view fails against the
  old view. The others show what stays, and that the recipe works.
- The text of the recipe was compared with the code. It differs from the
  decision in one place: after `locked_until = now()` a worker that is
  alive does not always cancel its handler. When its heartbeat comes before
  a poll, it writes a new deadline and goes on, since that statement leaves
  `version` alone.

## Noted in the review of the implementation (2026-12-29)

No fault in the view. Three gaps in the documentation, corrected:

- `cycles.cancel` leads to the state that the recipe warned of for
  `cancel` alone. A planned cycle behind the cancelled one stayed
  `PLANNED` through three runs of `runMaintenance` and started with the
  first one after the recipe; behind a task whose deadline had expired it
  started by itself. A test covers it.
- The statement that clears the lock of a `CANCELLED` task also changed
  one without a lock, raised its version and reported a row. It asks for
  `locked_by IS NOT NULL` now.
- The table of rows that hold up a migration in `docs/guide.md` left out
  the `CANCELLED` task without a deadline, which its query lists.

Seen with a live worker, once for each of the two statements on a
`RUNNING` task: two handlers ran at once, and one of them was cancelled.
The recipe says so.

The general review of the diff found one fault, in the recipe: the
statement that sets `PENDING`, as the decision above has it, left
`run_at`, `status_reason` and `finished_at` as they were. A task planned
for the next day that SQL had set `RUNNING` was `PENDING` afterwards and
not due. The statement sets the three columns as the recipe "Restart a
failed task" does, and a test runs it on such a task.
