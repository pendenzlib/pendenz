# The end of a cycle

- Status: proposed
- Date: 2026-12-16

## Context

A cycle is `FINISHED` when every task of it is finished. Nobody
declares that; the pass for cycles derives it (ADR 0016, ADR 0053, ADR
0057). `CyclePass.finish` runs `CycleStore.finishCycles` in a
transaction of its own: one statement locks the cycles that look
finished, a second one sets `status` and `finished_at` where no
unfinished task is left. The store returns how many rows changed, and
the pass writes one line, `n cycle(s) finished`, at `INFO`.

What an application learns of the end:

- **The listener hears the start of a cycle and every operation on
  it**, `onCycleStarted` and `onCycleMoved` (ADR 0032), a cancel
  included. It hears nothing when a cycle becomes `FINISHED`. An
  application that sends a message or writes a report when a run is
  through polls the cycle table for it.
- **A cycle with failed tasks is `FINISHED` like one without** (ADR
  0053). Whether tasks failed is a count over the tasks of the cycle:
  the column `failed` of the generated progress view, or
  `cycles.progress(id)`. ADR 0057 left a condition "only when every
  task succeeded" out for the same reason: the status does not say
  it.
- **The store cannot say which cycles it finished.** `finishCycles`
  returns an `Int`.

### Measured before the decision

On 2026-12-16 against PostgreSQL 17 in a local container, through
`PostgresDatabase`: 100 cycles of 2 000 tasks each, 200 000 task rows,
all `SUCCEEDED` except 4 `FAILED` per cycle, tables with the generated
indexes and analysed, one connection. Medians of 11 runs after 3 runs
of warm-up, where nothing else is said.

- **The progress view for one cycle**, `SELECT id, failed FROM
  <view> WHERE id = ?`: 0.61 ms.
- **The progress view for all 100 cycles**: 44.2 ms. The plan reads
  every row of the task table (sequential scan, 7 303 buffers) and
  joins it to the cycles; the time follows the number of tasks in the
  table, not the number of cycles listed.
- **The failed tasks of 100 cycles in one statement**, `SELECT lane,
  count(*) FROM <task> WHERE lane = ANY (…) AND status = 'FAILED'
  GROUP BY lane`: 0.84 ms. The plan is an index-only scan that reads
  the 400 failed rows (18 buffers).
- **The tasks of 100 cycles by status in one statement**, grouped by
  lane and status: 16.9 ms.
- **`runMaintenance` as it is today**, 7 runs each: 27.0 ms with
  nothing to finish, 29.9 ms when it finishes the 100 cycles, 30.4 ms
  when it finishes one. One run that finished the 100 cycles took
  82 ms; its cause was not looked for.

Not measured: a pass that finishes more than 100 cycles; a database
under load.

## Decision

When the pass marks a cycle `FINISHED`, the listener hears
`onCycleFinished`, once per cycle and after the commit, with the
number of tasks of the cycle that are `FAILED`. The status of a cycle
and the schema stay as they are.

### The event

- **`TaskListener.onCycleFinished(cycle: FinishedCycle<ID>)`**, with
  an empty default as every method of the listener has.
- **`FinishedCycle<ID>`** is a public class with a public constructor,
  so that the test of a listener can build one: `id`, `type`,
  `finishedAt`, the time the pass wrote, and `failed`, the number of
  tasks of the cycle with the status `FAILED`.
- **Delivered under the rules of ADR 0032**: after the transaction
  that finished the cycles has committed, at most once, and a listener
  that throws is logged and ignored. A process that ends between the
  commit and the call loses the events of that pass; the rows say
  `FINISHED` with their `finished_at`.
- **Before the rest of the pass.** A pass finishes cycles, plans for
  the recurrences and starts the cycles that are due, in that order.
  The listener so hears that a cycle has finished before it hears the
  start of a cycle that waited for it.

### What counts as an end

- **Every time a cycle becomes `FINISHED`.** A cycle that a restart
  made `ACTIVE` again (ADR 0053) is reported again when it has
  finished again, with the time and the count of that end.
- **Not a cancel.** `onCycleMoved` reports it with
  `Action.CANCEL_CYCLE`, as today.
- **A cycle without tasks**, whose source returned none, is finished
  by the next pass and reported with `failed = 0`.
- **`failed` is read in the transaction of the finish**, after the
  statement that marks the cycles. A restart in one of these cycles
  waits for that transaction, since it locks the row of the cycle
  first (ADR 0053). A failed task that an operator completes
  afterwards changes the count of the view, not an event that was
  delivered.

### The store

- **`CycleStore.finishCycles` returns the cycles it finished**, as a
  list of `FinishedCycle<ID>`, where it returned their number.
- **`JdbcCycleStore`** takes id and type from the statement that
  marks the cycles, with `RETURNING`, and counts the failed tasks of
  those cycles in one more statement, the third one measured above.
  That statement runs only when a cycle was finished. `CycleSql` gets
  it as one statement more, and its `finishCycles` returns rows.
- **`InMemoryTaskStore`** returns the same list under its lock.
- **Several workers.** The lock of the first statement skips rows
  another transaction holds, as today; the transaction whose statement
  changes the row reports it. One end makes one event.

### When it fails

- A database that refuses the count fails the transaction, and no
  cycle is finished by that pass. The pass logs it as it logs a
  finish that fails today, once per `failureLogInterval` (ADR 0065),
  and the next pass tries again. The count reads the task table, which
  the statement that marks the cycles reads already; it needs no
  privilege that statement does not need.
- All cycles one pass finishes are in one list and their lanes in one
  statement. Nothing bounds their number.

### The Micrometer module

- **`pendenz.cycles.finished`**, a counter with the tags `type` and
  `failures`, `none` or `some`.

### What stays as it is

- **`CycleStatus` and the cycle table.** A cycle with failed tasks is
  `FINISHED`. In the database the difference is the column `failed`
  of the progress view; a list of many cycles with it costs a read of
  the task table, as measured.
- **`PredecessorEnd`.** A planned cycle cannot ask for a predecessor
  without failed tasks (ADR 0057).
- **The pass decides when.** The event comes up to one
  `cycleInterval` after the last task has ended. `runPending` runs
  no pass and reports no end; `runMaintenance` does.
- **At most once.** The listener stays a hook for metrics, logs and
  messages that may be lost. Work that has to follow a cycle is a
  cycle planned behind it (ADR 0057).
- The line `n cycle(s) finished` at `INFO`.

### Tests

Contract test of the stores, against both:

- `finishCycles` returns a cycle whose tasks are all finished, with
  its type, the time given and the number of its failed tasks; it
  returns nothing for a cycle with an open task, and nothing the
  second time.
- Two cycles finished by one call are both returned, each with its
  own count.

In-memory store, through the public API:

- A cycle whose tasks succeeded: after `runMaintenance` the listener
  has heard one `onCycleFinished` with `failed = 0`.
- A cycle with one failed task of three: `failed = 1`.
- A cycle without tasks: one event with `failed = 0`.
- A cancelled cycle: no `onCycleFinished`.
- A finished cycle, one task restarted and run: a second event.
- A cycle planned behind another: the listener hears the end of the
  first before the start of the second.
- A second `runMaintenance` without a change: no further event.

PostgreSQL:

- A worker's pass finishes a cycle: the listener hears it once, and
  the row is `FINISHED` when it does.
- Two workers with a pass each: one event per cycle.

Micrometer: the counter with both values of `failures`.

Java, in `core-java/src/test/java`: a listener that overrides
`onCycleFinished`, and a `FinishedCycle` built by the test.

## Rejected alternatives

- **Leave it and document the query.** An application reads `WHERE
  status = 'FINISHED' AND finished_at > ?` on a timer. It works today
  and loses nothing; it is a second poll beside the pass, with its
  own interval and its own mark of what it has seen.
- **A status of its own for a cycle with failed tasks.** The status
  would say it without a count. Status names are part of the schema
  API (principle 8): every query of an application or an operator
  that reads `FINISHED` would have to name both, and so would
  `PredecessorEnd`, the due check and the transitions. A failed task
  that is completed or restarted later would have to move the cycle
  between the two.
- **A column with the number of failed tasks, written at the
  finish.** A list of cycles would read it without the task table.
  Every application with cycles would have to add the column, and it
  would be wrong after an operator completes a failed task of a
  finished cycle, which leaves the cycle `FINISHED` and does not run
  the pass over it again; keeping it right needs a write to the cycle
  row in `complete`.
- **The counts of every status in the event.** 16.9 ms for 100 cycles
  where the failed tasks alone take 0.84 ms, and a finished cycle has
  only finished tasks, of which the failed ones are the ones asked
  for.
- **`onCycleMoved` with a new action.** `Action` names what an
  operator or the application does (ADR 0052); a finish is derived by
  the pass and has no actor, and `CycleEvent` has no place for the
  count.
- **One event per pass with all cycles.** One call less per cycle. A
  listener would loop over it in any case, and the other cycle events
  are one per cycle.

## Consequences

- **An application hears the end of a cycle** without a poll of its
  own, and learns from the event whether tasks failed.
- **A pass that finishes cycles runs one statement more**, 0.84 ms
  for 100 cycles in the measurement. A pass that finishes none runs
  what it runs today.
- **Breaking for a store or a dialect of an application**:
  `CycleStore.finishCycles` returns `List<FinishedCycle<ID>>`, and
  `CycleSql` has one statement more and a `finishCycles` with
  `RETURNING`.
- **New public API**: `TaskListener.onCycleFinished`,
  `FinishedCycle`; the counter `pendenz.cycles.finished`.
- **Nothing bounds the cycles of one pass.** After a long downtime
  one pass reports every cycle that finished meanwhile, one call
  after the other on the coroutine of the pass; a slow listener delays
  the planning and the starts of that pass.
- **A list of cycles with their failures still reads the task
  table.**
- Documents: `docs/concepts.md` (cycles, the listener), the guide's
  section on what the listener is for, `docs/metrics.md`,
  `docs/java.md`, the changelog.

## Open decisions

Each with the proposal this draft follows.

1. **What the event carries.** Id, type, time and the number of
   failed tasks (proposed); the counts of every status, at the cost
   measured; id and type only, without a statement more.
2. **Whether the cycle row says that tasks failed.** No, the view and
   the event do (proposed); a column written at the finish and kept
   right by `complete`; a status of its own.
3. **A cycle that finishes again.** Reported again (proposed); only
   the first time, which needs a mark on the row.
4. **A cancel.** Stays with `onCycleMoved` (proposed); also reported
   as an end, so that one method hears every end.
5. **The return value of `finishCycles`.** The list, a break for a
   store of an application (proposed); a second method beside it, and
   the old one kept.
6. **The meter.** `pendenz.cycles.finished` with `type` and
   `failures` (proposed); no meter, and an application counts in its
   listener.
