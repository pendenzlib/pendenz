# The handlers of a predecessor that has ended

- Status: accepted
- Date: 2026-12-13

## Context

A planned cycle can name a predecessor (ADR 0057). It is due when the
predecessor's row has the status its `starts_after_end` asks for:
`FINISHED`, or `FINISHED` or `CANCELLED` for `PredecessorEnd.ANY`.
ADR 0057 gives `ANY` the purpose "keeps two runs from overlapping", and
the recurrence of ADR 0059 plans every cycle behind the last one with
`ANY` for the same reason.

The status of a cycle's row says nothing about handlers that are still
running:

- `cancelCycle` writes `CANCELLED` to the cycle and to every task of
  it that is not finished, in one transaction. A task that was
  `RUNNING` keeps its lock (ADR 0031): the worker cancels its handler
  at the next heartbeat, renews the lock while the handler has not
  returned, and clears it afterwards.
- `cancel` on one running task of an `ACTIVE` cycle does the same to
  that task. `CANCELLED` is a final status, so the next pass for
  cycles marks the cycle `FINISHED` when no other task is open
  (ADR 0053).

In both cases the predecessor has ended by its row while a handler of
it works, and the next pass starts the cycle behind it. The condition
is one expression of `PostgresDialect`, used by `dueCycles` and
`lockDueCycle`:

```sql
cycle.status = 'PLANNED'
  AND (cycle.starts_at IS NULL OR cycle.starts_at <= ?)
  AND (cycle.starts_after IS NULL OR EXISTS (
    SELECT 1 FROM pendenz_cycle AS predecessor
    WHERE predecessor.id = cycle.starts_after
      AND (predecessor.status = 'FINISHED'
        OR (predecessor.status = 'CANCELLED' AND cycle.starts_after_end = 'ANY'))))
```

Two rules of the library already wait for such a handler. The running
count of a resource counts a `CANCELLED` row whose lock is alive
(ADR 0031), so a limit holds across the two cycles when their tasks
share a resource. And `restart` changes no `CANCELLED` row that has a
lock, because a second handler of the task would run beside the first
(ADR 0053). The start of a successor has no such rule. An application
whose second run reads what the first one writes, an export after an
import, has no resource to put a limit on; it has the order of the two
cycles.

Since 2026-12-13 the KDoc of `cancelCycle` and of `PredecessorEnd.ANY`,
the concepts page and a note in ADR 0057 state the gap.

### Measured before the decision

On 2026-12-13, PostgreSQL 17 in a container, a throwaway test that is
not in the repository.

**The overlap.** One worker, heartbeat 2 s, pass for cycles every
100 ms. A cycle with one task whose handler is running, and a planned
cycle behind it. Times count from the call that cancels.

| Case | Predecessor's row | Successor's task started | Handler of the cancelled task returned |
|---|---|---|---|
| `cancelCycle`, the handler reacts to the cancellation, successor asks for `ANY` | `CANCELLED` | 205 ms | 1 688 ms |
| `cancelCycle`, the handler ignores it and returns after 3 s, `ANY` | `CANCELLED` | 88 ms | 3 103 ms |
| `cancel` of the one task, the handler ignores it, successor asks for `FINISHED` | `FINISHED` | 70 ms | 3 084 ms |

In all three the row of the cancelled task had `locked_by` set when
the successor's task started, and `locked_by` was null after the
handler had returned.

**The cost of asking for the lock.** `dueCycles` as it is today
against the same statement with one more condition on the predecessor:
no task of its lane is `CANCELLED` with `locked_by` set. A task table
with the generated indexes, 2 000 finished cycles of 20 tasks beside
the measured ones, `ANALYZE` before the runs, one connection, median
of 50 runs after 10 that are dropped, in ms.

| Planned cycles waiting, each behind a cancelled cycle | Cancelled tasks per predecessor | Rows with a lock | Today | With the condition |
|---|---|---|---|---|
| 1 | 20 | 0 | 0.19 | 0.18 |
| 1 | 20 | 2 | 0.19 | 0.16 |
| 100 | 20 | 0 | 0.28 | 0.28 |
| 100 | 20 | 2 | 0.25 | 0.29 |
| 1 | 100 000 | 0 | 0.21 | 0.19 |
| 1 | 100 000 | 2 | 0.19 | 0.17 |
| 100 | 1 000 | 0 | 0.29 | 0.28 |
| 100 | 1 000 | 2 | 0.20 | 0.31 |

The differences are within the spread of the runs. In every case the
planner read the tasks through `_held_idx`, whose predicate is
`status = 'CANCELLED' AND locked_by IS NOT NULL` (ADR 0031): the index
holds only the rows with such a lock. With two locked rows the
statement returned no due cycle, or 99 of 100.

Without `_held_idx`, the index dropped: 5.7 ms for one waiting cycle
behind 100 000 cancelled tasks, with or without locked rows. The
planner then reads every `CANCELLED` row of the lane through
`_lane_idx`.

The same condition with `locked_until > now()` added measured the same
within the spread (0.16 to 0.33 ms with the index, 5.8 to 6.0 ms
without).

Not measured: `lockDueCycle`, which uses the same expression for one
cycle; many rows in `_held_idx`. Their number is at most the number of
handlers that were running when their tasks were cancelled (derived).

## Decision

A planned cycle with a predecessor is due only when, besides the
status of the predecessor's row, no task of the predecessor is
`CANCELLED` and still has a lock. The rule is part of the condition
the store evaluates in `dueCycles` and `lockDueCycle`; nothing else
changes.

### The rule

- A predecessor **has ended** for the cycle behind it when its row has
  the status `starts_after_end` asks for, as today, **and** no task in
  its lane, `cycle:` and its id, has the status `CANCELLED` with
  `locked_by` set.
- The rule is the same for both ends. Behind a `CANCELLED` predecessor
  it covers `cancelCycle`; behind a `FINISHED` one it covers a task
  that was cancelled by itself while it ran.
- "Has a lock" is `locked_by IS NOT NULL`, the condition under which
  `restart` leaves a `CANCELLED` row alone (ADR 0053). The lock is
  cleared by the worker when the handler has returned, or by the
  maintenance sweep once it has expired (ADR 0031).
- The rule therefore **depends on the maintenance sweep** for every
  lock no worker clears: an expired lock counts until
  `unlockExpiredCancelled` has removed it. `restart` depends on the
  sweep in the same way today. A queue on which no sweep runs, every
  worker with `maintenanceInterval` zero and no call of
  `runMaintenance`, never clears such a lock, and the cycle behind
  stays `PLANNED` (noted in the second general review, see below).
- A cycle without a predecessor is due as today.

### Where it is evaluated

- In the expression `due` of `PostgresDialect`, so in `dueCycles`, the
  read at the beginning of the pass, and in `lockDueCycle`, the read
  again under the row lock of the start. Both statements keep their
  parameters and their order.
- The added condition:

  ```sql
  AND NOT EXISTS (
    SELECT 1 FROM pendenz_task AS task
    WHERE task.lane = 'cycle:' || predecessor.id::text
      AND task.status = 'CANCELLED' AND task.locked_by IS NOT NULL)
  ```

- The tasks are read, not locked. A final row gets no new lock: a
  `CANCELLED` row with a lock is not restarted, and the restart of
  another task in a `FINISHED` cycle makes the cycle `ACTIVE` first
  (ADR 0053), which the status part of the condition sees. Between the
  read and the start, locks can only go away.
- The cancel writes the status of the cycle, the status of its tasks
  and leaves their locks in one statement per table of one
  transaction, so no pass sees an ended predecessor before its locked
  rows.

### How long a successor waits

- **A handler that reacts to the cancellation**: until the worker's
  next heartbeat has cancelled it and it has returned, then until the
  next pass for cycles. With the defaults that is up to 5 s and up to
  one `cycleInterval`, one minute.
- **A handler that ignores the cancellation**: until it returns. The
  execution timeout cancels a handler and does not end one that
  ignores it.
- **A worker that died with a cancelled task**: until the lock has
  expired and the maintenance sweep has cleared it, at most
  `lockTimeout` after the last renewal plus one `maintenanceInterval`,
  then the next pass (derived, not measured).
- **A task whose worker had died before it was cancelled**: its row
  was `RUNNING` with an expired lock, and the cancel leaves that lock
  in place. No handler runs, and the successor still waits for the
  sweep, up to one `maintenanceInterval`, then the next pass (read
  from the statements, not reproduced).
- **A sweep that fails**: `unlockExpiredCancelled` is one statement
  over all such rows. While the database refuses it, expired locks
  stay, and every cycle behind a predecessor with one stays `PLANNED`.
  The sweep logs its failure at ERROR once per `maintenanceInterval`,
  as today; nothing names the waiting cycles.
- **A handler that never returns on a worker that lives**: without an
  end. An operator stops the worker, after which the lock expires and
  is cleared, or removes the predecessor from the plan with
  `replanCycle`.
- Nothing is logged for a cycle that waits. A pass does not log cycles
  that are not due today either. The recipe for overdue cycles shows
  them, see the consequences.

### The in-memory store

- `InMemoryTaskStore` applies the same rule in `isDue`, under the lock
  it holds for every call: no row of the predecessor's lane is
  `CANCELLED` with `lockedBy` set. It keeps the lock of a cancelled
  running row and clears it as the PostgreSQL store does (ADR 0031),
  so the guarantee is the same.
- With `runPending` a handler runs on the caller's thread. The rule
  shows there only when another thread or the handler itself cancels
  while it runs.

### What stays as it is

- `PredecessorEnd` keeps its two values, the cycle table its columns,
  `CycleStore` and `CycleSql` their signatures. No status is added.
- A cycle that asks for `FINISHED` behind a `CANCELLED` predecessor
  stays `PLANNED` (ADR 0057).
- `cancelCycle` returns at once and the cycle is `CANCELLED` at once.
  Progress, retention and the recurrence's "all have ended" read the
  status as today. The next cycle of a recurrence is planned as today
  and waits through this rule, because it names the last cycle as its
  predecessor.
- A cycle with a start time and no predecessor starts at its time,
  whatever runs.
- Only the tasks of the cycle named in `starts_after` count, not
  those of cycles further back. A planned cycle that is called off is
  `CANCELLED` and has no tasks; a cycle planned behind it with `ANY`
  is due at once, whatever still runs in the cycle before. This is so
  for the status since ADR 0057 and holds for the handlers as well.
  It reaches a recurrence when its planned cycle is cancelled while a
  handler of the cycle before still runs: the next cycle is planned
  behind the cancelled one and starts beside that handler (noted in
  the general review of the diff, see below).
- Tasks outside the predecessor's lane do not count: a follow-up a
  handler enqueued into another lane, or a task of another cycle that
  shares a resource.
- A lock the worker could not renew expires while the handler runs
  (ADR 0031); the successor then starts beside it. The rule is as
  exact as the lock.
- A worker that is being stopped waits for the handler of a cancelled
  task and no longer renews its lock: the renewal runs in a coroutine
  the stop cancels. A handler that goes on for longer than
  `lockTimeout` after the stop loses the lock to the sweep of another
  worker, and the successor starts beside it (read from `TaskRunner`,
  not reproduced).
- Retention removes a `CANCELLED` task by its `finished_at`, the time
  of the cancel, whether or not it has a lock. With a retention for
  `CANCELLED` shorter than a handler goes on after the cancel, the row
  and its lock are gone and the successor starts (read from the
  statement, not reproduced).
- A `CycleStore` or dialect of an application decides its own
  condition. Without the added part it behaves as today.
- The schema check does not look for `_held_idx`; it checks no index
  (ADR 0051).

### Tests

Store contract, against PostgreSQL and the in-memory store:

- predecessor `CANCELLED`, one task of it `CANCELLED` with a lock,
  successor with `ANY`: `dueCycles` does not list it, `lockDueCycle`
  returns null;
- the same after `unlockCancelled`: listed, and locked;
- the same with the lock expired and the sweep not yet run: not
  listed; after `unlockExpiredCancelled` has run: listed;
- a task that was `RUNNING` with an expired lock when its cycle was
  cancelled: the successor is not listed before the sweep and listed
  after it;
- predecessor `FINISHED` with one such task, successor with
  `FINISHED`: not listed; listed after the unlock;
- a locked `CANCELLED` task in the lane of another cycle: the
  successor is listed;
- predecessor `CANCELLED` without tasks, and with `CANCELLED` tasks
  that never ran: listed, as today;
- a cycle without a predecessor while a `CANCELLED` task of any cycle
  has a lock: listed.

End to end, against PostgreSQL with a worker:

- `cancelCycle` while a handler that ignores the cancellation runs:
  the successor stays `PLANNED`; after the handler has returned it is
  started and its task runs;
- `cancel` of the one running task of a cycle, the handler ignoring
  it: the cycle becomes `FINISHED`, the successor stays `PLANNED`
  until the handler has returned;
- a recurrence whose cycle is cancelled while a handler runs: the next
  cycle is planned and starts only after the handler has returned.

In-memory mode: `cancelCycle` from a second thread while `runPending`
runs a handler, then a pass: the successor stays `PLANNED`.

Plan test: with the generated indexes, the lock condition reads the
task table through `_held_idx`.

Java: none; no signature changes.

## Rejected alternatives

- **Leave it and document it**, as done on 2026-12-13. An application
  can then wait for the locks itself, with a source that looks at the
  predecessor's rows, or put both types on one resource with a limit
  of one. Not taken: `ANY` exists to keep two runs apart, the
  recurrence relies on it, and the gap shows only when somebody
  cancels, which is when it is least expected.
- **A status between `ACTIVE` and `CANCELLED`**, written by the cancel
  and replaced when the last handler has returned. It would show the
  state in the cycle's row. Not taken: a sixth status changes the
  schema, the transition table, the views and every recipe that reads
  the status, and something has to write the second status, a part
  that can fail.
- **Let `cancelCycle` wait for the handlers.** Not taken: the call
  runs in the caller's transaction, and a handler that ignores the
  cancellation would hold it open.
- **Only behind a `CANCELLED` predecessor with `ANY`.** Smaller, and
  the case that was reported. Not taken: a task cancelled by itself
  leaves the same handler beside the successor of a `FINISHED` cycle
  (measured, third case).
- **A lock that is alive, `locked_until` in the future**, as the
  running count has it. The rule would not depend on the sweep: the
  successor of a dead worker's cycle would start up to one
  `maintenanceInterval` earlier, and a sweep that fails would hold
  nothing back. Not taken: `dueCycles` and `lockDueCycle` would bind
  the time a second time, which changes what `CycleSql` documents for
  both statements, and a dialect of an application that returns its
  statements of today would fail when the store binds one parameter
  more, at runtime and not when it is compiled. `restart` already
  decides the same question with `locked_by`, with the same
  dependency.
- **A value of `PredecessorEnd` that does not wait for handlers.** Not
  taken: nobody has asked for the overlap; a plan without a
  predecessor and with a start time gives it.

## Consequences

- **For an application**: a planned cycle starts later than today
  after a cancel, by the times under "How long a successor waits". A
  handler that ignores the cancellation and does not return keeps
  every cycle behind its cycle `PLANNED`.
- **Cancelling no longer gets a run past a handler that hangs.**
  Today an operator who cancels a cycle because a handler of it does
  not return gets the next run: the cycle planned behind it, or the
  next cycle of the recurrence, starts with the next pass. With this
  decision that cycle waits for the handler. The operator stops the
  worker that runs it, named in `locked_by`, or removes the
  predecessor from the plan with `replanCycle`. This is the largest
  change for an application that works today.
- **For an operator**: a planned cycle can wait behind a predecessor
  whose row has ended. The recipe "Which planned cycles are overdue?"
  in `docs/sql-recipes.md` repeats the status part of the condition
  and keeps it; it gains a column with the number of the
  predecessor's tasks that hold a lock. A cycle that has waited for a
  handler for five minutes is listed there with that number above
  zero, and the text of the recipe names the cause and the two
  remedies. The same recipe shows an expired lock the sweep does not
  clear.
- **For a recurrence**: after its cycle was cancelled, the next one
  waits for the handlers as well as for its time.
- **The sweep**: a failure of `unlockExpiredCancelled`, which so far
  kept a slot of a resource taken and a task from being restarted,
  now also keeps cycles from starting.
- **Limits**: the rule does not see a handler whose lock has expired
  on a worker that is being stopped, nor one whose row retention has
  removed.
- **Cost**: one more index read per planned cycle with a predecessor,
  per pass; not measurable with `_held_idx` (0.16 to 0.31 ms against
  0.19 to 0.29 ms). `PostgresDdl.indexes` has generated that index
  since 0.5.0, and the guide lists it. A task table whose indexes the
  application wrote without it pays a read of every `CANCELLED` row
  of the predecessor's lane: 5.7 ms for 100 000 rows.
- **For a custom store or dialect**: nothing breaks and nothing
  changes until it adds the condition. The KDoc of
  `CycleStore.dueCycles`, `CycleStore.lockDueCycle` and of the two
  properties of `CycleSql` states the rule.
- **Public API**: none added, none broken. `pendenz-core.api` does not
  change.
- **Documents**: the KDoc of `cancelCycle` and `PredecessorEnd`, the
  concepts page and the note of 2026-12-13 in ADR 0057 say today that
  the successor can start beside the handlers; they are rewritten. The
  recipe for overdue cycles, a note in ADR 0059. The changelog names
  the change under "Changed".

## Decisions taken with the acceptance (2026-12-13)

The maintainer accepted the draft with its proposals.

1. **Which ends the rule covers.** Both, `FINISHED` and `CANCELLED`.
2. **What "has a lock" means.** `locked_by` is set, as for `restart`;
   the rule depends on the maintenance sweep for locks no worker
   clears.
3. **Where the rule is evaluated.** In the store's condition, for
   `dueCycles` and `lockDueCycle`.
4. **Which tasks count.** Those in the predecessor's lane.
5. **Whether a plan can ask not to wait.** No. A cancel no longer gets
   the next run past a handler that hangs.
6. **How a waiting cycle is seen.** In the recipe for overdue cycles,
   through a new column.
7. **The in-memory store.** The same rule.
8. **A task table without `_held_idx`.** Named in the consequences and
   the changelog; the schema check does not look for the index.

## Noted during implementation

Deviations from the text above:

- **The contract tests are a group of their own**,
  `HandlersOfAPredecessor` in `TaskStoreContractTest`, next to the
  group for tasks cancelled while running. The contract has no group
  for planned cycles on `main` yet.
- **"Listed, and locked" after `unlockExpiredCancelled`** is tested
  for `dueCycles` only; `lockDueCycle` is tested from both sides with
  `unlockCancelled`. Both statements share one expression.
- **The end-to-end case for a `FINISHED` predecessor** checks that the
  successor stays `PLANNED`; that it starts after the unlock is in the
  contract test, for `FINISHED` and for `ANY`.
- **The in-memory case has a second test**: after the handler has
  returned, the pass starts the successor.

Decided without asking:

- The condition is written with literals, `'CANCELLED'` and
  `locked_by IS NOT NULL`, not bound: the planner then sees the
  predicate of `_held_idx`, as it does for the planned cycles.
- The plan tests ask for `_held_idx` and for the absence of
  `_lane_idx`, on 2 000 cancelled tasks of which two have a lock, for
  both statements. This also answers what the draft left unmeasured
  for `lockDueCycle`.
- The handlers of the tests block on a latch for at most ten seconds
  instead of ignoring the cancellation without a bound, so a failing
  test ends.
- The recipe's new column is named `handlers_running`.
- No test in the repository executes the changed recipe, as none
  executes any recipe today. It was run once against the default
  schema in a throwaway test: a planned cycle behind a cancelled one
  with one locked task is listed with `handlers_running` 1.

Counter-check: with the condition switched off in both stores, 17 of
the 27 new test cases fail. The ten that pass are the cases in which
the cycle is due; they hold the rule from its other side.

Found and not changed:

- `docs/guide.md` describes `_held_idx` as serving "resource limits,
  the sweep of locks left by dead workers"; it now also serves the
  pass for cycles. The row is updated with the documentation.
- Not tested: a worker that is being stopped, and retention of a
  locked row. Both are limits the decision names, not rules.

## Noted in the review of the implementation (2026-12-13)

No behaviour differs from the decision.

One suspicion was run and dropped, wrongly; the general review
below found it again and it was confirmed there. A worker that is
stopped right after `cancelCycle`, before its heartbeat has seen the
cancel, ends the handler through the stop; `release` then changes no
row, because the task is no longer `RUNNING`. Read from `TaskRunner`,
the lock seemed to stay until it expired. The throwaway test used a
heartbeat of 20 s and the default `shutdownTimeout` of 30 s: the
worker waited for the handler, the heartbeat saw the cancel within
that wait and cleared the lock. The test did not reach the path it
was written for.

Fixed:

- ADR 0031 describes who reads the lock of a cancelled task; it gets
  a note that names the third reader.
- Two contract tests read "not due" in their Arrange and asserted
  "due" afterwards. Each is now two tests, one per behaviour; the
  group has 13 cases per store instead of 10, and the change 33
  instead of 27.

Left as it is:

- The helper of the tests, a queue whose handler goes on after a
  cancel until a latch opens, exists in three test classes with a few
  lines each.
- The in-memory store looks at every task row for each planned cycle
  whose predecessor has ended, as its other operations on a lane do.
- Only the final state of the branch was built; the commit with the
  code holds all code and tests, the other two hold documents.

## Noted in the general review of the diff (2026-12-13)

Two findings.

**A worker that stops between a cancel and its next heartbeat left
the lock.** When the stop ends the handler before a heartbeat has
seen that the task was cancelled, `TaskRunner.release` finds no
`RUNNING` row, and nothing gave up the lock: the row stayed
`CANCELLED` with `locked_by` set until the lock expired and the sweep
of another worker cleared it. Run with a heartbeat of 20 s and a
`shutdownTimeout` of 200 ms: the stop took 215 ms, the row kept its
`locked_by`, and the successor was `PLANNED` after a pass. The
behaviour is that of ADR 0031, where it kept a resource slot taken
for as long; with this decision it also holds the cycle behind.

Fixed: when `release` has changed no row, the worker gives up the
lock of a cancelled task of its own, with the statement the heartbeat
uses for it. A row in any other state is not touched. The test is in
`WorkerResilienceTest`; without the fix it fails on `locked_by`.

**The wait does not reach past a cycle that was called off.** The
condition looks at the tasks of the direct predecessor. With A
cancelled and its handler running, B planned behind A and called
off, and C planned behind B with `ANY`, C is due: B is `CANCELLED`
and has no tasks. A recurrence gets there when an operator cancels
its planned cycle, because the next one names the newest cycle as
its predecessor. Read from `RecurrencePlanning` and the condition,
not run.

Left as a limit, the maintainer's choice: it is the meaning
`starts_after` has had since ADR 0057, where calling B off also
frees C while A is still `ACTIVE`. The two other ways were not
taken. A recurrence that names the last cycle with tasks needs a new
read in `CycleStore`, which breaks the stores of applications. A
condition that follows the chain through cycles that never started
is a recursive query in a statement every pass runs. The limit is in
"What stays as it is", in `docs/concepts.md` and in the KDoc of
`PredecessorEnd`.

## Noted in the second general review of the diff (2026-12-13)

The review read the branch with the fix above. Two findings, neither
caused by that fix.

**The second place where a worker gives tasks back had the same
fault.** `Worker.keepOrGiveBack` releases the tasks of the poll
during which the worker was stopped. A task cancelled between that
claim and the release is `CANCELLED` with the lock of the claim;
`release` changes nothing, and no handler and no heartbeat exist that
would clear it. Read from the code; the test written for it fails on
`locked_by` without the fix.

Fixed: in the transaction of the give-back, each task `release` did
not change gets `unlockCancelled`. `TaskRunner.release` and
`keepOrGiveBack` are the only callers of `release`.

**Without a maintenance sweep an expired lock stays for good.**
`WorkerOptions` allows `maintenanceInterval` zero together with a
pass for cycles. When no worker of the queue sweeps and nothing
calls `runMaintenance`, the lock of a dead worker is never cleared,
and the cycle behind it, with a recurrence every cycle after it,
never starts. Nothing is logged, because nothing fails. Read from
`WorkerOptions` and the condition, not run.

Left as a requirement, the maintainer's choice: it follows from
decision 2. It is stated under "The rule", in the KDoc of
`WorkerOptions.cycleInterval` and in `docs/concepts.md`. A warning
at the start of a worker with a pass for cycles and no sweep was not
taken: it would also be written where another worker sweeps.
Comparing `locked_until` with the time stays rejected for the reason
given under "Rejected alternatives".

