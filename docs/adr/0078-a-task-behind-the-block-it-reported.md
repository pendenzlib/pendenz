# A task behind the block it reported

- Status: accepted
- Date: 2026-12-25

## Context

A handler that throws `ResourceUnavailableException` does two things
(ADR 0035): it blocks a resource until a given time, and its own task
becomes `SCHEDULED` with that time as its run time. The other tasks of
the resource stay `PENDING` and wait for the block alone.

When the block goes before its time, the two part. After
`resources.unblock` or a `DELETE` in the block table, the next poll
claims the tasks that are `PENDING`. The task that reported the block
stays `SCHEDULED` until the time its handler gave, and with it every task
that was running and reported the same resource in the meantime: up to
the parallelism of all workers. A partner that announced an hour and is
back after five minutes is served by every task but those that met the
outage.

The documentation says so in `docs/guide.md`, `docs/concepts.md` and
`docs/sql-recipes.md`, and a recipe makes the tasks due with an `UPDATE`
on the task table. That statement cannot tell a task that reported the
resource from one of the same resource that its handler deferred with
`RetryLaterException`: both are `SCHEDULED` with a status reason.

Read from the code:

- The block is written in the transaction that records the outcome, and
  `blocked_until` becomes the later one of the existing and the new time.
  For a task that reports its own resource, the run time therefore never
  lies after the end of the block. The run time has an effect of its own
  only when the block is gone before its time, or for a worker that does
  not read the blocks.
- `RUNNING` to `PENDING` is a legal transition; the release of a stopping
  worker uses it.
- The claims order by the run time. A lane groups tasks for fair turns
  and holds none back behind another.
- A `PENDING` task has no status reason (ADR 0056), and no claim writes
  that column.

ADR 0035 rejected releasing the task to `PENDING` for two reasons: the
release keeps the attempt counted, and "without a run time the task would
be claimed again at the next poll unless a block holds it". The first is
a matter of the statement. The second names the exception this decision
is about.

### Measured before the decision

On 2026-12-25 with `main` at `1d3787c`, PostgreSQL 17.11 in a container,
a throwaway prototype and a throwaway test, both deleted. Workers poll
every 50 ms. "Today" writes `SCHEDULED` with the time of the block; the
two variants write `PENDING`, one with the run time the task had, one
with the time of the report.

A resource with 40 tasks, one worker with a parallelism of 8. The tasks
that run report the resource for an hour; then the row of the block is
deleted with SQL and the handler succeeds:

| | Before the `DELETE` | 3 s after it |
|---|---|---|
| today | 8 `SCHEDULED`, 32 `PENDING` | 32 `SUCCEEDED`, 8 `SCHEDULED` |
| `PENDING`, time of the report | 40 `PENDING` | 40 `SUCCEEDED` |

One task that reports its resource for 300 ms on every run, the oldest of
21, one worker with a parallelism of 1, after 5 s:

| | Others `SUCCEEDED` | Runs of the reporting task |
|---|---|---|
| today | 20 of 20 | 14 |
| `PENDING`, run time kept | 0 of 20 | 15 |
| `PENDING`, time of the report | 20 of 20 | 14 |

400 tasks of one resource that all report it for 500 ms, four workers
with a parallelism of 8, handler calls in 5 s, three runs each in turn:

| | Calls |
|---|---|
| today | 288, 288, 320 |
| `PENDING`, time of the report | 264, 288, 288 |

The following was measured in the review of the draft on the same day,
with the variant that writes the time of the report. Each case ran once.

A task that reports its resource for an hour on every run, while the
handler succeeds for 20 others; `resources.unblock` once after 1 s, 20
more tasks a second later, one worker with a parallelism of 1:

| | `SUCCEEDED` | Runs of the reporting task | Blocks at the end |
|---|---|---|---|
| today | 40 of 40 | 1 | 0 |
| `PENDING`, time of the report | 20 of 40 | 2 | 1 |

A task that reports for 300 ms on every run, one worker with a
parallelism of 1; others that succeeded:

| | Today | `PENDING`, time of the report |
|---|---|---|
| the reporting task has a higher priority, 4 s | 0 of 20 | 0 of 20 |
| it has a lane of its own, the others share one, 4 s | 11 of 20 | 11 of 20 |
| one other task arrives every 20 ms, 5 s | 131 of 153 | 130 of 157 |

Four tasks that all report for 500 ms, one worker that reads the blocks
and one that does not, each with a parallelism of 4, 4 s: 32 handler
calls today, 48 with `PENDING`.

The statement that claims 10 of 100,000 due tasks, 250 runs with and 250
without `status_reason = NULL`, alternating on one connection: a median
of 0.312 ms with it and 0.309 ms without. No row had a status reason.

Not measured: versions of PostgreSQL other than 17, and the in-memory
store. The prototype did not clear the status reason.

## Decision

A task that reports its own resource as unavailable waits behind the
block, like every other task of the resource. It becomes `PENDING`
instead of `SCHEDULED`, and the block alone decides when it runs again.
Whatever ends the block frees it: `resources.unblock`, a `DELETE` or an
`UPDATE` of an operator, or its time. `unblock` itself does not change.

### When it applies

All of the following hold; otherwise the task is `SCHEDULED` at
`unavailableUntil`, as today:

- The queue has `enableResourceBlocks()`.
- The task has a resource.
- The exception names no resource, or the one of the task. The names are
  compared as they are, before the escaping of ADR 0077.

A handler that names another resource, a shared gateway for example,
keeps its run time: the block it writes does not hold its own task.

### What is written

In the transaction that writes the block, as today:

- the status `PENDING`;
- the time of the report as the run time, not the one the task had. The
  task then stands behind every task of its priority and lane that was
  due before it reported. A task that reports on every run would otherwise
  be the oldest one after each block and keep the others from running;
- the reason of the handler as the status reason;
- `attempts` set back to the value before the claim, and the provenance.

The error column keeps what an earlier attempt left.

The task is still open, as a deferred one is: a schedule gets no next
occurrence, and the follow-ups and cycle starts the handler collected are
dropped. The next run collects them again.

### The status reason of a `PENDING` task

ADR 0056 leaves the column null while a task is `PENDING`. This decision
adds one case: it is not null when the handler of the task reported its
resource. Without it, a task that reports again and again would have no
trace of that in its row, since the attempt does not count.

The claim clears the column. A task that is `RUNNING` has no status
reason, as before. A cancel without a reason keeps the column, a hold and
the pause of a cycle replace it, and a resume clears it, all as ADR 0056
decided.

### The store seam

`TaskRunOutcome` gets `Blocked(reason, provenance)` beside `Deferred`.
`TaskStore.finish` writes it as described, with its `now` as the run
time. The statement `defer` of `SqlDialect` serves both outcomes with the
same parameters. The three claim statements set the status reason to
null.

The in-memory store follows the same rule for the row. It has no
transaction over several calls: the outcome and then the block are
written under its lock one after the other. A second worker that polls
between the two can claim the task once more. Today the task is
`SCHEDULED` at that moment and only the others of its resource can be
claimed. `runPending` called from one place does not meet this. It is
documented as a limit; the block cannot go first, because it is not
written when the outcome is dropped.

### What stays as it is

- `RetryLaterException`: the task is `SCHEDULED` at its time, whether or
  not its resource is blocked, and lifting a block does not free it.
- `ResourceUnavailableException` without `enableResourceBlocks()`, or for
  a task without a resource.
- `onDeferred(task, runAt, reason)` with `unavailableUntil` as `runAt`,
  followed by nothing new, and `onResourceBlocked` before it.
  `pendenz-micrometer` counts the outcome `deferred` for both.
- A time that is not after now is a failed attempt.
- A block that lasts longer than the reported time holds the task for as
  long as it lasts, as it does today.
- A lifted block does not mean that the resource is back. A task that
  runs into it again reports it again.
- Priority goes before the run time. A task with a higher priority that
  reports on every run is the first one after each block and keeps those
  below it from running, today and with this decision.
- A poll that read the blocks just before a report commits can claim the
  task once more. It can claim any other task of the resource in the same
  way today (ADR 0035).

### Tests

In the contract tests, or with both stores through `runPending`:

- a handler reports the task's own resource, unnamed and named: `PENDING`,
  the reason in the status reason, `attempts` as before the claim, an
  error of an earlier attempt kept, the run time that of the report;
- the same task while the block lasts: not claimed; at the end of the
  block: it runs, and has no status reason while it runs;
- `resources.unblock` before the time: the reporting task and a waiting
  one both run at the next poll;
- the exception names another resource: `SCHEDULED` at
  `unavailableUntil`, and `unblock` of that resource leaves it so;
- without the block table, and for a task without a resource:
  `SCHEDULED`;
- `RetryLaterException` on a blocked resource: `SCHEDULED`, and `unblock`
  leaves it so;
- a task that reports on every run beside older due ones of its priority:
  the others run;
- a task of a schedule reports its resource: the schedule has no further
  occurrence, and one after the task has succeeded;
- a handler collects a follow-up and then reports: no follow-up is
  stored;
- a cancel without a reason keeps the reason of the report; a hold and a
  resume leave none;
- `onDeferred` has the time the handler gave.

On PostgreSQL:

- a `DELETE` of the row, and an `UPDATE` that sets `blocked_until` to the
  past: the reporting task runs at the next poll;
- the block table refuses the row and the type has `NoRetryPolicy`: the
  task is `FAILED`, and the table has no block (ADR 0048).

## Rejected alternatives

- **Leave it and document it.** This is the state today, with a recipe.
  An operator has to know that two tables hold the wait, and the
  statement also frees tasks deferred for a time of their own.
- **`resources.unblock` moves the tasks as well.** It would have to find
  them: the row says neither that a report was the cause nor which
  resource was reported, so tasks of `RetryLaterException` would be moved
  with them. A `DELETE` by an operator would go on leaving them behind,
  although SQL is a supported interface (principle 3), and the call would
  write to the task table, of which it knows nothing today.
- **A column for the reported resource.** `unblock` could then find the
  tasks, also those that named another resource. Every task table would
  need the column for a wait the block table already describes, and a
  `DELETE` would still not free them.
- **A public operation that makes a `SCHEDULED` task due.** It would
  serve a retry as well, and may be worth a decision of its own. For a
  lifted block the caller would still have to find the tasks.
- **Keep the run time the task had.** Measured above: with a parallelism
  of 1, one task that reports on every run keeps 20 others from running.
- **No status reason for the waiting task.** The claims would stay as
  they are, and the block has the reason of the latest report. The row of
  a task that reports for days would look like one that never ran, and
  `get_task` of `pendenz-mcp` would show an agent no reason.
- **A status of its own**, such as `BLOCKED`. The status names are public
  schema (principle 8), and ADR 0035 rejected it. The other tasks of the
  resource wait as `PENDING` too.

## Consequences

- Lifting a block frees every task it held, by whichever way it is
  lifted. The recipe that makes the reporting tasks due is needed only
  for tasks that named another resource.
- One task can undo the lifting of a block. When the resource is
  available and the handler of a single task still reports it, that task
  runs again after `unblock` and writes the block again, for all tasks of
  the resource. Today it waits apart until the time it gave, and the
  others run. This is accepted as a price: such a handler reports a
  condition of one task as one of the resource, for which
  `RetryLaterException` exists. The documentation says so, and a recipe
  lists the tasks of the resource that are `PENDING` with a status
  reason. The operator puts the task on hold before lifting the block.
- A block that is lifted while the resource is still unavailable costs up
  to as many runs as there are free slots, as today; the reporting tasks
  are now among them.
- After the block, the reporting task runs behind those of its priority
  and lane that were due before its report, and before those that became
  due after it. Today it runs behind those as well that became due while
  the block lasted.
- `TaskContext.dueAt` of the next run is the time of the report, today the
  end of the block. `claimedAt - dueAt` then contains the wait behind the
  block, as it does for the other tasks of the resource, and so does the
  timer `pendenz.tasks.wait` of `pendenz-micrometer`.
- The backlog counts the task as `PENDING` instead of `SCHEDULED`, and
  the age of the oldest due task counts it from its report on. The
  progress view of a cycle counts it in `pending_count`.
- With `pendenz-postgres-notify`, the trigger announces the task when it
  becomes `PENDING`, so each report wakes the listening workers for one
  poll. The notification arrives after the commit, when the block is
  visible, and that poll claims no task of the resource.
- `run_at` of the task no longer shows when it runs again. The block
  does, in the table and through `readBlocks`.
- A query for deferred tasks, `status = 'SCHEDULED' AND status_reason IS
  NOT NULL`, no longer finds these tasks. The recipe "Which tasks keep
  deferring?" reads both statuses.
- An operator's statement that moves a `PENDING` task to `SCHEDULED`
  leaves the reason in the row, and the task reads as deferred. The
  recipe sets the column to null.
- Every worker on the table needs `enableResourceBlocks()`, which the
  documentation asks for already. One without it claims the task at once;
  when its handler reports the resource, that worker defers the task to
  the given time as `SCHEDULED`, so it does not loop. Measured above: 48
  instead of 32 handler calls.
- A custom `TaskStore` has one more outcome to write, a custom
  `SqlDialect` one more column to clear in its claims. A dialect that
  does not clear it leaves the reason in the row until the next outcome.
- Neither the block table nor `ResourceUnavailableException` is in 0.5.0,
  so no released behaviour changes. A task that a build of `main`
  deferred stays `SCHEDULED` until its time.
- With the in-memory store and several workers, a task can run once more
  right after its report.
- No table and no index changes.
- Documents that change: `docs/concepts.md` (statuses, status reason,
  decisions a handler reports), `docs/guide.md`, `docs/agents.md` and
  `docs/java.md` (the status reason, the decisions of a handler), the
  status table of the README, `docs/sql-recipes.md` ("Postpone a task",
  "Which tasks keep deferring?", "Lift or set a block"), the KDoc of
  `ResourceUnavailableException`, `resources.unblock`, `onDeferred`,
  `TaskContext.dueAt`, `TaskRecord.statusReason` and `TaskStore.finish`,
  `CHANGELOG.md`, and notes in ADR 0035 and ADR 0056.

## Decisions taken with the acceptance (2026-12-25)

All seven as proposed.

1. The reporting task waits as `PENDING` behind the block. That a task
   which always reports writes a lifted block again is accepted.
2. Its run time is the time of the report.
3. The status reason stays while the task is `PENDING`, and the claim
   clears it.
4. A report that names another resource than the task's leaves the task
   `SCHEDULED`.
5. The store seam gets the outcome `Blocked`.
6. `onDeferred` reports both, with the time the handler gave.
7. The in-memory store has a documented limit between the outcome and the
   block.

## Noted during implementation

- `HandlerDecisionMapper` chooses between the two outcomes: `Blocked`
  when it requests a block and the reported resource is the task's own,
  `Deferred` otherwise. A store that has no block store therefore never
  gets `Blocked`.
- `TaskRunOutcome.Blocked` has no time. The worker passes the time of
  the block the handler asked for to `onDeferred`.
- The status `PENDING` in place of `SCHEDULED` is a value the statement
  `defer` binds. It has the same text and the same number of parameters.
- A worker that stops right after a claim releases the task, which the
  claim has left without its status reason. The task is `PENDING` without
  a reason until it reports again.
- On one clock reading, the report and a task that became due at the same
  instant have equal run times, and the id decides. Tests of the order
  move the clock in the handler.
- `unblock - reported resource, by its own name and by the row's`, a test
  of ADR 0077, used a handler that reports on every run, and failed: the
  reporting task ran first and wrote the lifted block again. This is the
  price named under "Consequences". The handler of the test now reports
  once per task.
- The worker listed the outcomes that leave a task open, and its schedule
  without a next occurrence, by exclusion. It is now a `when` over all
  outcomes, so a further outcome does not compile until it is placed.
- The recipe for a task that reports on every run lists all tasks of the
  resource whose handlers reported it. The row does not say how often a
  task has reported.

## Noted in the review of the implementation (2026-12-25)

- **A table that refuses the row as `PENDING`.** The decision did not
  cover it. With a rule such as `UNIQUE (customer_id) WHERE status =
  'PENDING'`, which the guide names, a task that reported its resource
  while another one of the customer waited ended as `FAILED`, and the
  block was lost with the refused transaction. As `SCHEDULED` the row
  was accepted before this ADR. Reproduced on PostgreSQL with both
  states of the code.

  Decided by the maintainer: when the database answers the write of
  `Blocked` with an error, the worker at once writes `Deferred` at the
  time of the block, with the block. The row is then what it was before
  this ADR, and lifting the block does not free it. When that write
  fails too, the repeats of ADR 0048 cover both writes together, and what
  follows them is unchanged. It applies to any answer and not only to
  the SQL states ADR 0048 calls refused, since a trigger that raises an
  exception without an error code has none of them.
- **The first form of this was replaced.** It wrote `Deferred` once,
  after the repeats of `Blocked`. A code review found that a trigger
  without an error code delayed the block by up to half the lock
  timeout, 30 s by default, and that a brief failure of the single write
  ended the task as a failed attempt without the block.
- The price: a passing error, such as a deadlock on the row of the
  block, also leads to `SCHEDULED`. The task runs at the time its
  handler gave; only the lifting of the block does not free it.
- **Schedules read as overdue.** `ScheduleState.nextRunTime` and the
  gauge `pendenz.schedules.next.run` read the run time. For an
  occurrence that waits behind the block it reported, that is the time of
  the report, where it was the end of the block. The alert on an overdue
  occurrence that `docs/metrics.md` names fires during a longer block, as
  it did for an occurrence that became due while its resource was
  blocked. Both are now documented; the value stays what the row says.
- On a table with one `PENDING` row per customer, a task that waits
  behind its block counts as the one
  `PENDING` row of the customer: the insert of another one is refused
  for as long as the block lasts. As `SCHEDULED` it did not count. The
  same holds today for a task that never ran and waits for the block.
- The test of a hold followed by a resume was missing and is added. The
  sentence of `docs/concepts.md` that a hand-over lets the next
  occurrence of a schedule come contradicted ADR 0054 and is corrected.
