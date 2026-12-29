# A running task without a deadline

- Status: proposed
- Date: 2026-12-29

## Context

A lock is expired when `locked_until < now`
([ADR 0027](0027-lock-deadline-in-the-row.md)). That is the only
definition, and the worker, the `_stuck` view and the SQL recipes share
it. For a row whose `locked_until` is null the comparison is null, so a
`RUNNING` task without a deadline is expired for none of them.

The library does not write such a row: the claim and the heartbeat set
the deadline, and every statement that clears it changes the status as
well or applies to `CANCELLED` tasks only. SQL can write it, and SQL is a supported way to change tasks (README,
"Principles"). Two statements that do:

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
resource and a limit of 1, a second task of that type due.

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

Each was run once. Nothing here depends on a duration except the 5 s of
the heartbeat.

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
  recipe for the two ways out:
  - set `locked_until = now()` on the row, and the next poll of a worker
    of the type records a failed attempt; the retry policy decides;
  - `cancel` the task, then `restart` it, when it should run again
    whatever the retry policy says.

  Both are for a task nobody works on. The recipe says so first.
- The same page says that SQL which sets a task `RUNNING` sets
  `locked_until` too.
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
  the view, which lists `RUNNING` tasks. By the statements, the
  maintenance sweep does not clear its lock and `restart` refuses it; it
  holds no resource slot. This was read, not run.
- The in-memory store: no SQL reaches it, so it holds no such row.

### Tests

In `PostgresOperatorDdlGeneratorEndToEndTest`, beside the tests of the
view:

- `RUNNING` without a deadline: listed, with a null duration;
- `RUNNING` with a deadline ahead, and with one that expired less than the
  tolerance ago: not listed; one that expired longer ago: listed;
- `PENDING` without a deadline: not listed.

In an end-to-end test of the recipes:

- `RUNNING` without a deadline and a due task behind its resource limit:
  after the statement of the recipe the next `runPending` records the
  failed attempt and runs the other task;
- `RUNNING` without a deadline: `cancel` and `restart` make it `PENDING`.

## Rejected alternatives

- **A worker treats a missing deadline as expired.** The row would release
  itself at the next poll. A deadline cleared under a live worker is
  written again by its heartbeat, after 5 s in the measurement. A poll of
  another worker in between would record a failed attempt, and the retry
  would run beside the handler that is still at work. An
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
- Existing views stay as they are until the application replaces them.
- No signature changes; no statement of a worker changes, so the poll
  costs what it did.
- The row still needs a person. The view shows it, nothing repairs it.

## Open decisions

Each with the proposal this draft follows.

1. What a worker does with the row: nothing (proposed), or treat it as
   expired.
2. The tolerance for a row without a deadline: listed at once (proposed),
   or listed only when `run_at` is older than the tolerance, which hides a
   task that was due recently and not one that waited long.
3. A `CHECK` in the generated table: none (proposed), none but named in
   the documentation as something to add, or generated.
4. `CANCELLED` tasks whose lock has no deadline: left out and named here
   (proposed), or listed in the view as well.
