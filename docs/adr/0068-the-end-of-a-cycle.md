# The end of a cycle

- Status: accepted
- Date: 2026-12-16, read against the code after ADR 0067 and measured
  again on 2026-12-18, accepted 2026-12-18

## Context

A cycle becomes `FINISHED` when it is `ACTIVE` and every task of it is
finished. Nobody declares that; the pass for cycles derives it (ADR
0016, ADR 0053, ADR 0057). `CyclePass.finish` runs
`CycleStore.finishCycles` in a transaction of its own: one statement
locks the cycles that look finished, a second one sets `status` and
`finished_at` where no unfinished task is left. The store returns how
many rows changed, and the pass writes one line, `n cycle(s)
finished`, at `INFO`.

"End" in this document means that: a cycle becoming `FINISHED`. A
cancel ends a cycle too (ADR 0057) and is reported today, and so is
the call-off of a rule's successor by the pass (ADR 0067).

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
  task succeeded" out because retention removes failed tasks after
  their period: a cycle that waits because of them would start by
  itself once they are gone.
- **The store cannot say which cycles it finished.** `finishCycles`
  returns an `Int`. The call-off of ADR 0067 beside it returns its
  cycles, as a list of `CalledOffCycle`, and the pass builds one
  event from each.

### Measured before the decision

On 2026-12-16 against PostgreSQL 17 in a local container, through
`PostgresDatabase`, on tables with the generated indexes, one
connection. Medians of 11 runs after a warm-up, where nothing else is
said. The tables were analysed and not vacuumed after the tasks had
been set to their final status, which is the state of a table right
after a cycle has ended: an index-only scan then still visits the
heap for the rows it counts.

First table: 100 cycles of 2 000 tasks each, 200 000 task rows, all
`SUCCEEDED` except 4 `FAILED` per cycle.

- **The progress view for one cycle**, `SELECT id, failed FROM
  <view> WHERE id = ?`: 0.61 ms.
- **The progress view for all 100 cycles**: 44.2 ms. The plan reads
  every row of the task table (sequential scan, 7 303 buffers) and
  joins it to the cycles; the time follows the number of tasks in the
  table, not the number of cycles listed.
- **The tasks of 100 cycles by status in one statement**, grouped by
  lane and status: 16.9 ms.

Second table: 1 000 cycles of 200 tasks each, 200 000 task rows. The
statement the decision adds, prepared once and run with the ids bound
as one array, 8 runs of warm-up so that the driver uses a prepared
plan:

```sql
SELECT cycle.id, cycle.task_type,
    (SELECT count(*) FROM <task> AS task
     WHERE task.lane = 'cycle:' || cycle.id::text
       AND task.status = ?) AS failed
FROM <cycle> AS cycle
WHERE cycle.id = ANY (?) AND cycle.status = ?
```

- **One failed task per cycle**: 0.62 ms for 100 cycles, 2.33 ms for
  1 000. The plan reads the cycles by their primary key and, per
  cycle, the index on lane and status with an index-only scan (506
  buffers for 100 cycles).
- **Every task failed**: 1.91 ms for 100 cycles, 20.1 ms for 1 000,
  which counts 200 000 rows.

The finish as a whole, on the first table: the statements of
`finishCycles` as the dialect writes them, prepared, with the commit,
the 100 cycles set back to `ACTIVE` before each run. Medians of 15
runs each, the two variants alternating.

- **Two statements, as today**: 1.59 ms; the slowest run 4.70 ms.
- **Three statements, as decided below**: 2.16 ms; the slowest run
  3.91 ms.

The measurements above are of 2026-12-16, before ADR 0067 was
implemented. That change left the statements of `finishCycles` and the
indexes as they were; the call-off it added to the pass is a
transaction of its own after the finish and is not part of these
numbers.

### Measured again on 2026-12-18, with a third variant

On the code after ADR 0067, same database and helper, one connection,
the statements of the dialect prepared, the commit included, the
cycles set back to `ACTIVE` before each run. Medians of 15 runs after
8 rounds of warm-up, the three variants taking turns. The third
variant marks and reads in one statement, the second statement of the
dialect with `RETURNING id, task_type` and the count of failed tasks
as a subquery:

| Table | Two statements | Three statements | `RETURNING` |
|---|---|---|---|
| 100 cycles of 2 000 tasks, 4 failed each | 1.35 ms | 1.95 ms | 1.73 ms |
| the same, an earlier run of the test | 1.85 ms | 3.03 ms | 2.32 ms |
| 1 000 cycles of 200 tasks, 1 failed each | 5.98 ms | 8.67 ms | 8.48 ms |
| 1 000 cycles of 200 tasks, all failed, the tasks of a cycle next to each other in the table | 6.28 ms | 24.83 ms | 21.71 ms |
| the same, the tasks of a cycle spread over the table | 5.96 ms | 72.37 ms | 74.19 ms |

- **The two runs of the first table differ by more than the variants
  do in either.** The slowest single runs of `RETURNING` on that table
  were 6.09 ms and 10.04 ms, those of the three statements 3.42 ms
  and 4.02 ms; the cause was not looked for.
- **The plan of the `RETURNING` statement** on the first table reads
  the cycles by their primary key and counts from the index on lane
  and status with an index-only scan that visits the heap, 918
  buffers for 100 cycles.
- **Where the rows of a cycle lie decides the worst case.** With all
  200 tasks of each of 1 000 cycles failed, the third statement alone
  took 16.3 ms when the tasks of a cycle were inserted one after the
  other, and 67.2 ms when the rows of the cycles alternate in the
  table: each counted row is then in a block of its own (200 000 heap
  blocks), and the plan is a bitmap heap scan per cycle. The 20.1 ms
  of 2026-12-16 fit the first layout; which layout that table had was
  not recorded. A table whose tasks were updated while several cycles
  ran is between the two, and a vacuumed one needs no heap visit for
  the count.

Not measured: more than 1 000 cycles in one pass; a table with other
column names, for which the same index is generated; the first
execution of the statement on a connection, before the driver uses a
prepared plan, which is every execution with a `DataSource` that does
not pool; a database under load.

## Decision

When the pass marks a cycle `FINISHED`, the listener hears
`onCycleFinished`, once per cycle and after the commit, with the
number of tasks of the cycle that are `FAILED`. The status of a cycle
and the schema stay as they are.

### The event

- **`TaskListener.onCycleFinished(cycle: FinishedCycle<ID>)`**, with
  an empty default as every method of the listener has.
- **`FinishedCycle<ID>`** in `io.github.pendenzlib.cycle`, a class
  with a `toString` as `CycleEvent` is, not a data class: `id`,
  `type`, `finishedAt`, and `failed`, an `Int` as the counts of
  `CycleEvent` are: the number of tasks of the cycle with the status
  `FAILED`. `finishedAt` is the time the pass
  gave the store; the row holds it in the precision of its column.
  The constructor is public: a store of an application builds the
  value, and so does the test of a listener.
- **The listeners of the library forward it**: the one that calls
  every registered listener, and the Micrometer module's.
- **Delivered under the rules of ADR 0032**: after the transaction
  that finished the cycles has committed, at most once, and a listener
  that throws is logged and ignored. A process that ends between the
  commit and the call loses the events of that pass; the rows say
  `FINISHED` with their `finished_at`.
- **The finish does not give way to a stop.** The pass asks whether
  the worker is stopped, then runs the transaction and delivers its
  events without being cancelled, as the start of a planned cycle,
  the planning of a recurrence and the call-off of successors do (ADR
  0057, ADR 0059, ADR 0067). Today a stop
  that arrives while the transaction commits loses only the line in
  the log; without this rule it would lose the events of cycles that
  are finished. The same holds for `runMaintenance`, which runs the
  pass on the coroutine of its caller: a timeout or a cancel around
  it takes effect after the finish and its events, as it does for a
  start and a plan.
- **In the pass that marked the cycle, before the rest of that
  pass.** A pass finishes cycles, calls off the successors of rules
  behind cancelled cycles (ADR 0067), plans for the recurrences and
  starts the cycles that are due, in that order. Its listener so
  hears that a cycle has finished before it hears that this pass
  starts a cycle that waited for it, the successor of a rule
  included. Between workers there is no order: another
  worker can start the waiting cycle and report that before this one
  has delivered the end, and a listener hears only the ends that a
  pass of its own process marked.

### What counts

- **Every time a cycle becomes `FINISHED` by the pass.** A cycle that
  a restart made `ACTIVE` again (ADR 0053) is reported again when it
  has finished again, with the time and the count of that end. The
  reopening itself is no cycle event; the listener hears the restart
  as `onOperatorMove`.
- **Not a cancel.** `onCycleMoved` reports it with
  `Action.CANCEL_CYCLE`, as today. That includes the successor of a
  rule that the pass calls off behind a cancelled cycle (ADR 0067):
  it goes from `PLANNED` to `CANCELLED`, and the finish reads only
  cycles that are `ACTIVE`.
- **The end is reported per end, the successor is planned per
  start.** A cycle with a rule of `cycleAfter` that is reopened and
  finishes again is reported twice and still has the one successor
  its start planned (ADR 0067).
- **Not a cycle that is `PAUSED`**, also when all its tasks are
  finished: the pass finishes it after it was resumed. And not a row
  that somebody sets to `FINISHED` with SQL.
- **A cycle without tasks**, whose source returned none, is finished
  by the next pass and reported with `failed = 0`.
- **`failed` is what the statement finds**, in the transaction of the
  finish and after the cycles are marked. A restart in one of these
  cycles waits for that transaction, since it locks the row of the
  cycle first (ADR 0053). Two things change the number without that
  lock: an operator who completes a failed task, and retention, which
  removes failed tasks by type and age whatever the state of their
  cycle (ADR 0045). A cycle that ran longer than the retention of its
  tasks, or was reopened after it, reports fewer failed tasks than it
  had.
- **The event describes the commit, not the present.** A restart that
  waited for the finish makes the cycle `ACTIVE` right after it, and
  can do so before the listener runs.

### The store

- **`CycleStore.finishCycles` returns the cycles it finished**, as a
  list of `FinishedCycle<ID>`, where it returned their number. The
  call-off returns a class of the store package, `CalledOffCycle`,
  from which the pass builds a `CycleEvent`. Here the store returns
  the value the listener receives. Of its properties the store reads
  id, type and the count; `finishedAt` is the time the pass handed
  in, which the store copies into the value. A class of the store
  package would hold the three, and the pass would add the time.
- **`JdbcCycleStore`** keeps its two statements as they are and adds a
  third, the one measured above: for the ids the first statement locked,
  it reads id, type and the number of failed tasks of those that are
  `FINISHED` now. The first statement locks only cycles in the statuses
  a cycle may finish from, which the store binds from
  `CycleStatusTransitions` and which is `ACTIVE` alone today; `FINISHED`
  is never one of them. A locked cycle that is `FINISHED` afterwards was
  so finished by this transaction. The third statement runs only when
  the second changed a row. The dialect builds it from the mapped column
  names and the lane expression of the two statements before it, and the
  store reads the count by the column name in the new constant
  `CycleSql.FAILED`, as it reads `MOVED_FROM` and `LATEST_END`.
- **`CycleSql` gets the statement as a parameter of its primary
  constructor, and loses its second constructor.** That one leaves the
  two statements of the recurrences out (ADR 0059) and was meant for a
  dialect written before them. It protects no released dialect: since
  0.5.0 the class has moved to another package, and ADR 0057, ADR 0064
  and ADR 0067 added statements to both constructors, all in the version
  that is not released yet. ADR 0067 was implemented first; this
  decision follows it, so the new statement joins `callOffSuccessors` in
  the one constructor that is left. Giving it the new statement as one
  that may be null would let a dialect compile whose store can finish
  cycles but not say which. This takes back a consequence of ADR 0059,
  which kept that constructor. The two statements of the recurrences
  stay nullable in the primary constructor.
- **`InMemoryTaskStore`** returns the same list under its lock.
- **Several workers.** The lock of the first statement skips rows
  another transaction holds, as today; the transaction whose statement
  changes the row reports it. One end makes one event.

### When it fails

- A database that refuses the third statement fails the transaction,
  and no cycle is finished by that pass: the count is part of the
  finish, although only the event needs it. Cycles planned behind
  them and recurrences wait meanwhile. A worker logs it as it logs a
  finish that fails today, once per `failureLogInterval` (ADR 0065),
  and the next pass tries again; `runMaintenance` builds its pass per
  call and logs every time. The statement reads the task table by
  lane and status, as the two statements before it do; it needs no
  privilege and no index they do not need.
- All cycles one pass finishes are in one list and their ids in one
  array, as the ids of the second statement are today. Nothing bounds
  their number, as nothing bounds it today; new is one call of the
  listener for each, in a part of the pass that a stop does not
  interrupt. The call-off of ADR 0067 has the same property for the
  successors one pass cancels.

### The Micrometer module

- **`pendenz.cycles.finished`**, a counter with the tags `type` and
  `failures`, `none` or `some`. It counts ends: a cycle that finishes
  twice is counted twice.

### What stays as it is

- **`CycleStatus` and the cycle table.** A cycle with failed tasks is
  `FINISHED`. In the database the difference is a count of its
  failed tasks, for as long as retention has not removed them: the
  column `failed` of the progress view, which reads the task table
  for a list of many cycles, as measured, or a query by lane and
  status, which reads the index.
- **`PredecessorEnd`.** A planned cycle cannot ask for a predecessor
  without failed tasks (ADR 0057).
- **The pass decides when.** The event comes with the pass that
  finishes the cycle: as a rule the first one after the last task has
  ended, a later one when the row was held by another transaction or
  the finish failed, and none on a table where no worker runs the
  pass. `runPending` runs no pass and reports no end; `runMaintenance`
  does.
- **At most once, and quick.** The listener stays a hook: the pass
  waits for it, and an event can be lost. A message that may be lost
  fits; work that has to follow a cycle is a cycle planned behind it,
  by a call (ADR 0057) or by a rule for every cycle of a type (ADR
  0067).
- **A reopening is not reported as a cycle event.**
- The line `n cycle(s) finished` at `INFO`.

### Tests

Contract test of the stores, against both:

- `finishCycles` returns a cycle whose tasks are all finished, with
  its type, the time given and the number of its failed tasks; it
  returns nothing for a cycle with an open task, nothing for a
  `PAUSED` cycle, nothing for a `PLANNED` cycle and nothing for a
  `CANCELLED` cycle without tasks, which is what the successor of a
  rule is before its start and after a call-off (ADR 0067), and
  nothing the second time.
- Two cycles finished by one call are both returned, each with its
  own count.

In-memory store, through the public API:

- A cycle whose tasks succeeded: after `runMaintenance` the listener
  has heard one `onCycleFinished` with `failed = 0`.
- A cycle with one failed task of three: `failed = 1`; the same cycle
  after an operator completed that task before the pass: `failed =
  0`.
- A cycle without tasks: one event with `failed = 0`.
- A cancelled cycle: no `onCycleFinished`. The successor of a rule
  that the pass calls off behind it: none either, and one
  `CANCEL_CYCLE` as before.
- A finished cycle with a failed task, that task restarted and run:
  a second event with `failed = 0` and the later time.
- A cycle planned behind another: the listener hears the end of the
  first before the start of the second. The same for the successor
  of a rule of `cycleAfter`.
- A cycle with a rule that is reopened by a restart and finishes
  again: two events, one successor.
- Two cycles finish in one pass and the listener throws for the
  first: it still hears the second.
- A second `runMaintenance` without a change: no further event.
- `runPending` alone: no event.

PostgreSQL:

- A worker's pass finishes a cycle: the listener hears it once, and a
  read from the listener sees the row as `FINISHED`.
- A cycle whose row another transaction holds with `FOR UPDATE`: the
  pass reports nothing and the cycle stays `ACTIVE`; after the
  release the next pass reports it once.
- A dialect whose third statement the database refuses: the cycle
  stays `ACTIVE` and nothing is reported.
- A table with other column names: the event carries the count.
- A worker that is stopped while the transaction of the finish is
  under way, held before its commit by a `ConnectionProvider` of the
  test: the cycle is `FINISHED`, the listener has heard it, and then
  the worker ends. A worker that is stopped before the finish begins
  finishes nothing.
- A cycle row that is set to `FINISHED` with an `UPDATE`: the pass
  reports nothing for it.

Micrometer: the counter with both values of `failures` and the tag
`type`.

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
  finish.** A list of cycles would read it without the task table,
  and it would keep the number after retention has removed the failed
  tasks, which the view does not. Every application with cycles would
  have to add the column, and it would be wrong after an operator
  completes a failed task of a finished cycle: `complete` neither
  reads nor writes the cycle row, and the cycle stays `FINISHED`, so
  the pass does not pass over it again. Keeping it right needs a
  write to the cycle row in `complete`.
- **The counts of every status in the event.** 16.9 ms for 100 cycles
  of 2 000 tasks, where the failed tasks alone are read from the
  index.
- **Count after the commit**, in a read of its own. A count that
  fails would then lose events and no longer keep cycles `ACTIVE`.
  The read would not be covered by the lock that holds a restart off,
  and it is a transaction more.
- **`onCycleMoved` with a new action.** `CycleEvent` has no place for
  the count: its `tasks` are the tasks the operation touched. And a
  new constant of `Action` arrives in every existing consumer of
  `onCycleMoved`; the Micrometer module, for one, builds its `action`
  tag from the name of the constant.
- **One event per pass with all cycles.** One call less per cycle. A
  listener would loop over it in any case, and the other cycle events
  are one per cycle.

## Consequences

- **An application hears the end of a cycle** without a poll of its
  own, and learns from the event whether tasks failed.
- **A pass that finishes cycles runs one statement more**: the
  finish of 100 cycles took 2.16 ms where it takes 1.59 ms today. The
  statement alone took 0.62 ms for 100 cycles and 2.33 ms for 1 000
  with one failed task each, and 20.1 ms for 1 000 cycles in which
  all 200 000 tasks failed. Measured again on 2026-12-18, that last
  case took 16.3 ms with the tasks of a cycle next to each other in
  the table and 67.2 ms with them spread over it. A pass that
  finishes none runs what it runs today.
- **A count that fails keeps cycles `ACTIVE`**, and what waits for
  their end waits with them.
- **A stop of a worker waits for the events of a finish that has
  begun.** It waits for the transaction already today; new are the
  listener calls of the cycles that transaction finished. Nothing
  bounds that wait: `shutdownTimeout` starts to count after the pass
  has ended, and the queue sets no timeout on its statements.
- **Breaking for a store or a dialect of an application**:
  `CycleStore.finishCycles` and the public
  `InMemoryTaskStore.finishCycles` return `List<FinishedCycle<ID>>`,
  so a store that was compiled against the old interface fails when
  the pass calls it, not only when it is compiled again. `CycleSql`
  has one statement more and loses its older constructor.
  `SqlDialect` itself is unchanged. ADR 0067 breaks both in the same
  unreleased version, with a method and a statement of its own.
- **A store that is not compiled again ends the worker.** The call
  fails with an `AbstractMethodError`, which the pass does not catch
  as it catches a part that fails. The pass runs in the scope of the
  worker, so the worker ends at its first pass for cycles, and
  `runMaintenance` throws the error to its caller. For the method of
  ADR 0067 that holds on a queue with a rule; here it holds on every
  queue with cycles, in the first part of the pass.
- **`CycleSql.FAILED`** is a public constant more.
- **Not breaking for a listener.** The new method has a default in
  Kotlin and in Java. A listener that forwards to another one by
  hand does not forward the new event until it is given the method.
- **New public API**: `TaskListener.onCycleFinished`,
  `FinishedCycle`; the counter `pendenz.cycles.finished` and its
  constants in the Micrometer module.
- **Nothing bounds the cycles of one pass.** After a long downtime
  one pass reports every cycle that finished meanwhile, one call
  after the other on the coroutine of the pass; a slow listener delays
  the planning and the starts of that pass, and a stop.
- **`failed` can be lower than the number of tasks that failed**,
  after a `complete` or after retention, and nothing in the database
  keeps the number once retention has run.
- **A list of cycles with their failures does not need the view.**
  A query by lane and status counts the failed tasks per cycle from
  the index, the way the third statement does. A recipe for it in
  `docs/sql-recipes.md` is written apart from this decision, which
  does not depend on it. The column `failed` of the progress view
  stays what it is and reads the task table.
- Documents: `docs/concepts.md` (cycles, the listener), the guide's
  section on what the listener is for, `docs/sql-recipes.md` (the
  query for finished cycles), `docs/metrics.md`, `docs/java.md`, the
  KDoc of `TaskListener`, which calls its methods hooks for metrics
  and logs, and the changelog.

## Decisions taken with the acceptance (2026-12-18)

The maintainer took the proposals; each is marked `(proposed)`.

1. **What the event carries.** Id, type, time and the number of
   failed tasks (proposed); the counts of every status, at the cost
   measured; id and type only, without a statement more. With them
   the creator of the cycle, by which a listener tells the cycle of
   a rule or a recurrence (`successor:<type>`, `recurrence:<type>`)
   from one somebody started, as `CycleEvent.actor` and
   `CalledOffCycle.createdBy` carry it: not carried (proposed, the
   draft as it stands); carried, as a fifth property that may be
   null and one more column read from the same row. And what the
   store returns: the value of the event itself (proposed); a class
   of the store package with id, type and count, to which the pass
   adds the time, as ADR 0067 does for the call-off. The pass and
   not the store of an application then sets `finishedAt`.
2. **Whether the cycle row says that tasks failed.** No, the view and
   the event do (proposed); a column written at the finish and kept
   right by `complete`, which also survives retention; a status of
   its own.
3. **A cycle that finishes again.** Reported again (proposed); only
   the first time, which needs a mark on the row.
4. **A cancel.** Stays with `onCycleMoved` (proposed); also reported
   as an end, so that one method hears every end.
5. **The return value of `finishCycles`.** The list, a break for a
   store of an application, which ends the worker of every queue
   with cycles when the store is not compiled again (proposed); a
   second method beside it, and the old one kept.
6. **The second constructor of `CycleSql`.** Removed, which takes
   back a consequence of ADR 0059 and breaks no dialect written
   against a release (proposed); kept, with the new statement null as
   the statements of ADR 0059 are there, and such a dialect then
   finishes cycles without reporting them.
7. **Where the count is read.** In the transaction of the finish
   (proposed): consistent with a restart, and a count that fails
   holds the finish back. After the commit: a failure loses only
   events.
8. **A stop during the finish.** The finish and its events complete
   first (proposed); the finish stays cancellable as today, and a
   stop at that moment loses the events of cycles that are finished.
9. **A reopening.** Not a cycle event (proposed); reported with
   `onCycleMoved`, so that a listener that tracks open cycles needs
   only the cycle events.
10. **How many cycles one pass finishes.** As many as are ready, as
    today (proposed); a limit in the statement that locks them, which
    bounds what a stop waits for and changes an existing statement of
    every dialect.
11. **The meter.** `pendenz.cycles.finished` with `type` and
    `failures` (proposed); `action=finish` on
    `pendenz.cycles.operations`; no meter.
12. **How the store reads what it finished.** A third statement
    after the two of today (proposed): the two keep their contract,
    and a dialect that is given the new parameter is complete. Or
    `RETURNING` on the second statement, with the count as a
    subquery: one statement and one round trip less, and the store
    need not conclude from a lock which cycles it finished. The
    contract of the existing property `CycleSql.finishCycles` then
    changes, and the author of a dialect who adds no parameter gets
    no sign at compile time that this statement must return rows.
    Measured on 2026-12-18, the two are closer to each other than
    two runs of the same variant: 1.95 ms and 1.73 ms for 100
    cycles, 8.67 ms and 8.48 ms for 1 000. The reason the earlier
    draft gave against `RETURNING`, a dialect that still compiles
    and fails at the read, does not hold: this decision removes a
    constructor of `CycleSql`, so no dialect compiles unchanged.

## Noted during implementation

Decided without asking:

- **Names.** The statement is the property `CycleSql.finishedCycles`.
  The Micrometer module names the counter `CYCLES_FINISHED` and its
  tag `FAILURES` with the values `FAILURES_NONE` and `FAILURES_SOME`.
- **The constructor of `FinishedCycle` is public**, for a store of an
  application, which returns the value, and for the test of a
  listener, as the constructors of `CycleEvent` and `OperatorMove`
  are.
- **The statement binds** the `FAILED` task status, the locked ids
  and the `FINISHED` cycle status, in that order.

Tests:

- **Counter-check.** With the call of the listener taken out of the
  pass, 15 of the 22 tests of `CycleEndTest` and
  `CycleEndEndToEndTest` failed; the other 7 show that nothing is
  reported. With the block that does not give way to a stop made
  cancellable, the test of the held commit failed. Without the
  question for the stop before the finish, the test of the cancelled
  caller failed.
- **A stop before the finish** is tested in the in-memory mode, with
  `runMaintenance` called from a coroutine that is already cancelled.
  The same test on PostgreSQL passed without the question for the
  stop, because a transaction of the JDBC store is refused in a
  cancelled coroutine before the finish is reached; it was removed.
- **The dialect of the test** that the database refuses delegates to
  `PostgresDialect` and builds `CycleSql` with the one constructor
  that is left; its third statement divides the count by zero.
- **The condition `status = FINISHED` of the third statement** had
  no test at first; the review of the implementation showed how to
  write one, see below.

Found and not changed:

- **A cycle table whose id or type column is named `failed`** gives
  the result of the third statement two columns of that name, and
  the store reads by name. This was not tried; the same holds for
  `moved_from` and `latest_end`.
- **Not measured on the code as built**: the time of the finish. The
  statement is the one measured on 2026-12-18.

## Noted in the review of the implementation (2026-12-18)

The review by the criteria of the project, done by a reader who had
not written the code, found no fault in the main code. Fixed:

- **A test that could fail by timing.** The test in which a listener
  reads the row waited for the first listener and then read what the
  second had recorded, which does a query before it records. It now
  waits for both.
- **The guide** said that the maintenance sweep finishes a reopened
  cycle; it is the pass for cycles.
- **Documents the consequences name**: the KDoc of `TaskListener`,
  the section "Observe" of the guide and the recipe for cycles with
  failed tasks now name the event, and ADR 0053 has its note.
  `docs/java.md` has no passage on listeners and was left; the test
  in Java shows the use.
- **A test for the condition `status = FINISHED` of the third
  statement.** A dialect of the test whose first statement locks
  every `ACTIVE` cycle reaches a cycle that is locked and not marked
  without a second transaction. Without the condition the test
  reports the cycle with open tasks as finished; it was run so. The
  dialect breaks the contract of the first statement, and its KDoc
  says so.
- **One Act per test.** Two tests ran `runPending` and the pass, one
  of them twice, as their Act, and one test checked the paused and
  the resumed cycle together. Each has one pass as its Act now, and
  the last is two tests.

Left as it is:

- **No plan test for the third statement.** It counts from the index
  on lane and status, whose use the plan test of `countLane` shows
  (ADR 0028); its own plan is in the measurements above. A plan test
  would need a table large enough for the planner to choose the
  index.
- **A listener that throws is logged once per finished cycle**, at
  ERROR with its stack trace, as for every event (ADR 0032);
  `WorkerOptions.failureLogInterval` does not bound it. After a
  downtime that is one entry per cycle and listener in one pass.
  Bounding it would add state to the delivery of events, which is a
  decision of its own.
- **`runMaintenance` inside a transaction the provider joins.** The
  events wait for the outer commit and are dropped with a rollback
  (ADR 0032), but the line `n cycle(s) finished` is logged when the
  inner block returns, also when the outer transaction rolls back
  afterwards, and a refused third statement aborts the caller's
  transaction while `runMaintenance` returns. Both hold for every
  part of the pass. Read from the code, not run.

Not run by the review: the full build, the counter-checks of the
implementation and each commit alone. The general review of the diff
is a step of its own and has not run.
