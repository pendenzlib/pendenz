# Successor cycles

- Status: accepted
- Date: 2026-12-16, accepted 2026-12-18

## Context

A planned cycle can wait for another cycle: `cycles.plan(type) {
startsAfter = id }` inserts a `PLANNED` row that names one cycle, and
the pass for cycles starts it when that cycle has ended (ADR 0057). The
predecessor is one row, named by its id. "Behind every cycle of type A
one of type B" has no form: somebody has to plan the cycle of B again
for each cycle of A.

An application that measures and then computes has this shape. Its
type `scan-repositories` runs once a week by a recurrence (ADR 0059),
and a cycle of `compute-trends` has to follow every scan. Who plans
that cycle depends on who starts the scan:

- **A cycle the application starts itself** with `cycles.start` can be
  followed in the same transaction: both calls have an overload with a
  `Connection`, and a provider that joins the transaction of the
  application does the same.
- **A cycle the pass starts**, planned by hand or by a recurrence, is
  started in a transaction of the pass (`CyclePass.start`). The source
  of the cycle runs inside it, but `cycles.plan` for a cycle behind
  the one being started throws `IllegalStateException` there, because
  the start holds the row (KDoc of `CycleSource`).
- **The documented way is the listener.** The KDoc of `CycleSource`
  says a cycle behind this one is planned "from
  `TaskListener.onCycleStarted` for example". The listener is called
  after the commit and at most once (ADR 0032): a process that ends
  between the commit of the start and the call leaves the scan without
  a cycle of `compute-trends`, and nothing plans it later.
- **A handler's `startCycle`** belongs to one task and is written with
  the outcome of that task (ADR 0047). A scan has many tasks and none
  of them is its end.

The three places that start a cycle all go through `CycleStarter`:
`Cycles.start`, `OutcomeWriter` for a handler's `startCycle`, and
`CyclePass.start` for a planned cycle. Each has the cycle row and its
transaction in hand.

### Measured before the decision

On 2026-12-16 against PostgreSQL 17 in a local container, through
`PostgresDatabase`, on tables with the generated indexes, one
connection, each start committed by itself. 300 runs per variant after
100 runs of warm-up, the two variants alternating.

- **A start of a cycle with one task**, `cycles.start(connection,
  …)` and the commit: median 0.73 ms, 95th percentile 1.11 ms.
- **The same start followed by `cycles.plan(connection, …) {
  startsAfter = id }`** in the same transaction: median 1.16 ms, 95th
  percentile 1.80 ms. `cycles.plan` reads and locks the predecessor
  before it inserts; the decision below needs only the insert, so
  the difference of 0.43 ms is an upper bound for what it adds.
- The slowest single runs were 4.38 ms and 7.69 ms; their cause was
  not looked for.
- A start with 2 000 tasks from a list took 598 ms on the same
  machine and database the same day, one run of
  `cycles.start(type, CycleTasks.of(…))`, measured for
  `docs/concepts.md`. It is what a start that is refused after its
  tasks were inserted has spent.
- **The insert of a planned cycle row alone**, the statement the
  decision adds to a start, in an open transaction and without the
  commit: median 0.16 ms of 300 runs, the slowest 0.34 ms. This is
  the number for what the decision adds; the 0.43 ms above is the
  bound that was derived before it was measured.
- **`runMaintenance` that starts one planned cycle with one task**:
  median 27.9 ms of 40 runs, against 19.2 ms for a `runMaintenance`
  with nothing to do on the same tables.

For the call-off of the pass, a cycle table with 20 000 ended cycles,
every fiftieth of them `CANCELLED`, and the statement as the decision
below describes it, prepared, each run with its commit:

```sql
UPDATE <cycle> AS cycle
SET status = ?, finished_at = ?, version = cycle.version + 1
WHERE cycle.id IN (
    SELECT waiting.id FROM <cycle> AS waiting
    JOIN <cycle> AS predecessor
      ON predecessor.id = waiting.starts_after
    WHERE waiting.status = 'PLANNED' AND waiting.paused IS NOT TRUE
      AND waiting.starts_after_end IS DISTINCT FROM 'ANY'
      AND waiting.created_by LIKE 'successor:%'
      AND predecessor.status = 'CANCELLED'
    FOR UPDATE OF waiting SKIP LOCKED
)
RETURNING cycle.id, cycle.task_type, cycle.created_by
```

- **20 planned cycles, none behind a cancelled one**: median 0.40 ms
  of 21 runs. The plan reads the planned cycles from their partial
  index (ADR 0057) and each predecessor by its primary key, 62
  buffers.
- **1 020 planned cycles, none behind a cancelled one**: 1.51 ms,
  median of 21 runs.
- **1 120 planned cycles, 100 of them called off by the run**:
  2.11 ms, median of 9 runs; the slowest took 6.00 ms.
- **Without a call-off, 400 planned cycles behind cancelled ones**
  on that table: `runMaintenance` takes 20.2 ms with them and 19.7 ms
  without, medians of 20 runs. Cycles that wait for good do not show
  in the pass.

Derived, not measured: the start of a planned cycle by the pass with
a rule, as the 27.9 ms and one insert. Not measured: the call-off as
a part of the pass, which takes a connection of its own for it; a
call-off that meets a row another transaction holds, or one that was
changed and committed between the read and the lock of the statement,
which a test cannot force; a database under load.

## Decision

A queue declares in code that every cycle of one type is followed by a
cycle of another. The transaction that starts a cycle of the first
type also inserts the cycle of the second as `PLANNED` behind it, so
the two rows exist together or not at all.

### The rule is registered on the builder

- **`Builder.cycleAfter(predecessor, type, end)`**: after every cycle
  of the task type `predecessor`, plan a cycle of `type`. `end` is a
  `PredecessorEnd` and `FINISHED` by default (ADR 0057).

  ```kotlin
  Pendenz.create(table) {
      enableCycles(cycleTable)
      register(scanRepositories, scanHandler)
      register(computeTrends, trendHandler)
      cycleSource(computeTrends) { CyclePlan(CycleTasks.of(listOf(Unit))) }
      cycleAfter(scanRepositories, computeTrends)
  }
  ```

- **Checked when the queue is built**, each with an
  `IllegalArgumentException`: both types are registered; `type` has a
  cycle source, as every planned cycle needs one (ADR 0057); cycles
  are enabled; the same pair is not registered twice; the rules form
  no circle, a type that follows itself included.
- **A type may have several successors and be the successor of
  several types.** Each rule plans one cycle. Two successors of one
  cycle start side by side when it has ended; nothing waits for two
  cycles. With `a → b`, `a → c`, `b → d` and `c → d` one cycle of
  `a` leads to two cycles of `d`.
- **The check sees the rules of one queue.** Two queues on the same
  tables, or two versions of the code during a deployment, that
  register `a → b` and `b → a` make a circle no check finds: the
  cycles then follow each other without end until one rule is gone.
- **A chain is two rules.** With `cycleAfter(a, b)` and
  `cycleAfter(b, c)` the start of a cycle of `a` plans one of `b`,
  and the start of that one plans one of `c`.

### The successor is inserted by the start

- **Every start counts**: `cycles.start` with and without a
  `Connection`, a handler's `startCycle`, and the start of a planned
  cycle by the pass, whoever planned it: an application, a recurrence,
  another rule, or an `INSERT` of a `PLANNED` row with SQL. A cycle
  that is inserted as `ACTIVE` with SQL is started by nobody and gets
  no successor.
- **In the transaction of the start**, after the tasks are inserted
  and, for a planned cycle, before the stop of the worker is asked for
  the last time and the cycle becomes `ACTIVE`. `CycleStarter` does
  it, the one place all three starts go through; it is built in three
  places and each gets the rules. A start that is rolled back leaves
  no successor; a start that commits has one per rule.
- **After the tasks, not before.** A successor that the database
  refuses is then found only after the source was asked and the tasks
  were inserted, and all of it is rolled back: for a planned cycle
  once per pass, as long as the refusal lasts. The order is chosen for
  the in-memory store, below.
- **The row**: the type of the rule, `PLANNED`, no start time,
  `starts_after` the cycle that is being started, `starts_after_end`
  the `end` of the rule, not paused, no description, no id from the
  caller, `created_at` the time of the start. A cycle table with
  `bigint` ids so needs a default for the id, as `cycles.plan` without
  an id and every recurrence need it; a table that is served only
  with `CycleOptions.id` today refuses the successor. The correlation
  id of the predecessor is not carried over: the tasks of a planned
  cycle have none (ADR 0057).
- **The predecessor is not read and not locked again.** The start has
  inserted its row in this transaction or holds it; the lock
  `cycles.plan` takes against retention (ADR 0057) is not needed.
- **`created_by` is `successor:<type of the predecessor>`**, and the
  tasks of the successor get it when it starts (ADR 0057), as do the
  follow-ups and cycles their handlers start. A planned cycle with
  this creator is a successor of a rule: the call-off below finds it
  by that. `cycles.plan` therefore refuses a `createdBy` of a caller
  that starts with `successor:`, as it refuses `schedule:` and
  `recurrence:`; `enqueue` and `cycles.start` refuse it too, so that
  the three reserved marks are treated alike. Who started the
  predecessor is on the predecessor's row.
- **The schema check knows the creators** (ADR 0051). It reports a
  `created_by` column of the cycle table or of the task table that
  is too narrow for `successor:<type>` of a registered rule, as an
  error: the rule is code, so the value will be written, and a cycle
  table that refuses it fails every start of the predecessor type.
- **The listener hears `onCycleMoved` with `Action.PLAN_CYCLE`** for
  every successor, after `onCycleStarted` of the predecessor and under
  the rules of ADR 0032: after the commit and at most once, and for
  the overloads with a `Connection` when the call returns, before the
  caller's commit and also when the caller rolls back. The Micrometer
  module counts it with `action=plan` as it counts every plan.

### What the successor is afterwards

- **A planned cycle like any other.** The pass starts it when the
  predecessor has ended as `end` asks; `cycles.replan`, `cycles.pause`
  and `cycles.cancel` act on it; the progress view shows it.
- **A restart in the predecessor** that makes it `ACTIVE` again (ADR
  0053) is no start: no second successor is planned. A successor that
  is still `PLANNED` waits until the predecessor has ended again; one
  that has started runs beside it (ADR 0057).
- **A planned cycle of the first type that is called off** was never
  started and gets no successor.
- **A predecessor without tasks**, whose query found no row, is
  `ACTIVE` and finished by the next pass (ADR 0057). Its successor
  starts in that pass: a scan that found nothing is followed by its
  trends.
- **A type that is a successor and has a recurrence of its own** gets
  both kinds of cycle. The recurrence counts only the cycles it
  planned itself (ADR 0059), so the two can overlap.
- **With `end = PredecessorEnd.ANY`** the successor starts behind a
  cancelled predecessor too.

### Behind a cancelled predecessor the pass calls the successor off

- A planned cycle that waits for `FINISHED` behind a cancelled cycle
  is never started (ADR 0057). For a cycle somebody planned, ADR 0057
  leaves it to that person: it stays `PLANNED`, keeps the row of its
  predecessor from retention, and an operator cancels it or points it
  elsewhere. Nobody planned the successor of a rule. Left alone, one
  such pair of rows would stay for every cancelled cycle of a type
  with a rule.
- **The pass cancels these successors**: every `PLANNED` cycle that
  is not paused, whose creator starts with `successor:`, whose
  `starts_after_end` is not `ANY`, and whose predecessor is
  `CANCELLED`, in one statement, the one measured above, in a
  transaction of its own. The cycle becomes `CANCELLED` with the time
  of the queue's clock as `finished_at`, and its version counts up,
  as for every change of a cycle row.
- **`starts_after_end` is read as the due check reads it**: null, or
  a value that is no `PredecessorEnd`, counts as `FINISHED` (ADR
  0057). A row an operator wrote with SQL is so treated alike by
  both.
- **A cancelled cycle does not come back.** No transition leaves
  `CANCELLED`, and `restart`, in the API and as generated function,
  changes nothing in a cancelled cycle. The call-off does not wait
  for handlers of the predecessor that still run (ADR 0061): its
  successor could not start in any case.
- **Rows that another transaction holds are skipped**, as the other
  statements of the pass skip them: a `cycles.replan` or a pause in a
  transaction of the application that is still open, or a start of
  the successor that began before its predecessor was reopened and
  cancelled. The next pass reads the row again, and then as that
  transaction left it. The statement so waits for nobody and takes
  part in no deadlock: it changes only rows its own transaction has
  locked. A successor that was changed and committed between the read
  and the lock is checked again in its new state when it is locked,
  as PostgreSQL does under `READ COMMITTED`, and is left out when it
  no longer fits. The predecessor is taken as it was read, which is
  safe because `CANCELLED` is final.
- **Where in the pass**: after the cycles are finished and before
  the recurrences are planned, and only on a queue with at least one
  rule. The pass asks whether the worker is stopped, then runs the
  transaction and delivers its events without being cancelled, as
  the start of a planned cycle does. When the part fails it is
  logged once per `failureLogInterval` by a worker (ADR 0065), the
  other parts still run, and the next pass tries again.
- **With the first pass that finds the row free**, as a rule within
  one `cycleInterval` after the cancel, whoever cancelled the
  predecessor and by which way: `cycles.cancel`, the generated
  function or an `UPDATE`. On a table where only `runMaintenance`
  runs the pass, with the next such call.
- **Every successor of a rule, not only of this queue's rules.** The
  condition reads the prefix. A queue with one rule also calls off
  the successors that another queue on the same tables planned, or a
  rule that is gone from the code since; its listener then hears a
  type it may not have registered. A queue whose last rule was
  removed calls nothing off any more: successors that are left behind
  cancelled cycles then wait, as planned cycles of ADR 0057 do.
- **The listener hears `onCycleMoved` with `Action.CANCEL_CYCLE`**
  for each, from `PLANNED` to `CANCELLED`, without tasks, after the
  commit. The actor is the creator of the row, `successor:<type>`,
  as for the plan of the same row and for the plan of a recurrence.
  A listener can tell the call-off from a cancel by an operator by
  it, as long as no caller passes such an actor to `cycles.cancel`,
  which checks none.
- **A paused successor is left alone.** A pause is somebody's act
  (ADR 0064), and it gives an operator a way that does not race the
  pass: pause the successor, cancel the predecessor, replan the
  successor to `ANY`, to another cycle or to no predecessor, and
  resume it. `replan` keeps the pause, and refuses the cancelled
  cycle as predecessor when `FINISHED` is asked. One that is resumed
  without a replan is called off by the next pass.
- **`ANY` or no predecessor takes a successor out for good.** A
  successor that `cycles.replan` pointed at another cycle and that
  still asks for `FINISHED`, which is what `replan` stores when no
  end is given, is called off when that cycle is cancelled. To keep
  the second run of a first one that is about to be cancelled, an
  operator replans the successor to `ANY` before the cancel, or
  pauses it.
- **Afterwards both rows are final**, and retention removes them by
  the rules of their types.
- **Several workers.** The row a statement has locked is skipped by
  the others and is `CANCELLED` when they read it next. One call-off
  makes one event; a `cycles.cancel` of the successor at the same
  moment makes one event too, from whichever changed the row.
- **A recurrence is not concerned.** The next cycle of the first
  type waits for the cancelled one with `ANY` (ADR 0059) and gets a
  successor of its own.
- **Stores.** `CycleStore` gets a method for it that returns id, type
  and creator of the cycles it called off. It has no default, as the
  method of ADR 0064 has none: a store of an application that
  compiled unchanged would leave the successors waiting without
  anybody noticing. `CycleSql` gets the statement as a parameter of
  its constructors. ADR 0068, proposed beside this one, adds a
  statement too and removes the second constructor; the one that is
  implemented second follows the other. `InMemoryTaskStore` applies
  the same condition under its lock.

### When the insert fails

- The insert is a statement of the start. A database that refuses it
  fails the start:
  - `cycles.start` throws and nothing is written.
  - A handler's `startCycle` is part of the write of its outcome. That
    write is repeated and then given up as ADR 0048 decided: the
    attempt is recorded as failed with `OutcomeNotRecordedException`,
    the retry policy of the type decides what follows, and neither
    cycle exists. A handler that succeeded so runs again where the
    policy grants an attempt, and its task is `FAILED` where not.
  - A planned cycle stays `PLANNED`, and a worker logs it with the
    failed starts of the pass, once per `failureLogInterval` (ADR
    0065).
- The statement needs the privilege every start of a cycle already
  needs. It writes two things a start does not write today: a creator
  the application did not choose, which the schema check covers, and
  a row without an id from the caller, as above. The schema check
  does not read whether the id column has a default, for a rule as
  little as for a recurrence: a table without one is found at the
  first start.

### Several workers and several queues

- One transaction starts a cycle (ADR 0016, ADR 0057), so one
  successor per rule is planned however many workers run the pass.
- **The rule is read from the queue that starts the cycle.** An
  instance whose code does not have the rule yet, during a rolling
  deployment, or another `Pendenz` on the same tables without it,
  starts cycles of the first type without a successor. Nothing plans
  one later. The same holds the other way round: a rule that was
  removed from the code still applies on the instances that have it.

### The in-memory store

- The start of a planned cycle is one call under the lock of the
  store, and `startOfPlannedCycle` removes the tasks of a start that
  failed, found by the lane of the cycle (ADR 0057). It also removes
  the `PLANNED` rows that name this cycle in `starts_after` and did
  not exist before the start. Other cycles the source started while
  it was asked stay, as they do today.
- `cycles.start` and a handler's `startCycle` run without a rollback
  there, as today (`InMemoryTaskStore.transaction` runs its block and
  undoes nothing). The successor is inserted last, so a start that
  fails before leaves none; a cycle row and tasks of the failed start
  stay, as they do today.
- `cycles.start` is several calls on that store. A pass on another
  thread can mark the new cycle `FINISHED` between its row and its
  first task, as it can today, and would then start the successor
  early. The store is for tests that run one thing at a time.
- The contract test of the stores gets two cases, for both stores:
  `startOfPlannedCycle` whose block inserts tasks and a planned cycle
  behind the one being started and then throws leaves neither; and
  the call-off, which returns and cancels exactly the planned cycles
  that fit its condition.

### What stays as it is

- **`cycles.cancel` and the generated cancel function** do not touch
  the successor; the pass does, afterwards.
- **A cycle somebody planned behind a cancelled one** with `FINISHED`
  waits as ADR 0057 decided.
- **A successor whose predecessor row was deleted by hand** stays
  `PLANNED` and is never due, as every planned cycle in that state
  (ADR 0057); the call-off does not find it. Retention does not
  delete a row a planned cycle names.
- **No rule in the database.** The rule is code, as the source of a
  planned cycle is. An operator cannot switch it off while the
  application runs; cancelling the planned successor skips one.
- **No start without the successor.** A cycle of the first type that
  is to run without one is started, and its successor cancelled.
- **Nothing waits for two cycles, and nothing branches** (ADR 0057).
- **A recurrence does not wait for the successors.** The cycle a
  recurrence plans names the last cycle of its own type as its
  predecessor (ADR 0059). With a short interval the next scan can
  start while the trends of the last one are still computed.
- **A cycle started by an instance without the rule gets no
  successor**, as above.
- The start time of the successor, its pause, its retention and the
  delay of up to one `cycleInterval` before the pass starts it are
  those of ADR 0057 and ADR 0064. One pass marks the predecessor
  `FINISHED` and starts the successor, up to one `cycleInterval`
  after the last task of the predecessor has ended.
- The insert of the successor is `CycleStore.insertCycle`; no
  statement is added for it.

### Tests

In-memory store, through the public API:

- `cycles.start` of a type with a rule: a cycle of the successor type
  is `PLANNED`, names the started cycle and `FINISHED`, and has the
  creator `successor:<type>`; a type without a rule: no second cycle.
- The successor starts in the pass after the predecessor's tasks are
  done, with the tasks of its source, and those tasks carry the
  creator.
- A handler's `startCycle` of a type with a rule: the successor is
  planned when the task has succeeded, and not when the handler
  failed.
- A planned cycle of a type with a rule: no successor before its
  start, one after it; a planned cycle that is called off: none.
- A source that stops the worker while it is asked: the start is
  given up after the tasks and the successor were inserted, the cycle
  stays `PLANNED`, and neither tasks nor a successor are left.
- A cycle the recurrence of the first type planned: it gets a
  successor when the pass starts it, and the next cycle of the
  recurrence gets its own.
- A chain of two rules: three cycles run one after the other;
  `cycles.start` of the middle type plans the third only.
- Two successors of one type: both are planned.
- A predecessor without tasks: the pass that finishes it starts the
  successor.
- A queue without the rule on the same store starts a cycle of the
  first type: no successor.
- `end = ANY`: the successor starts behind a cancelled predecessor.
- The default, predecessor cancelled: after the next pass the
  successor is `CANCELLED` with a finish time and a higher version,
  and the listener has heard one `CANCEL_CYCLE` for it with the
  creator as actor; a second pass reports nothing.
- A successor that was replanned to `ANY` behind a cancelled cycle:
  the pass does not call it off and starts it. A cycle planned by
  hand with `FINISHED` behind the same cancelled cycle stays
  `PLANNED` through the pass.
- A successor that was replanned behind another cycle without an
  end, that cycle then cancelled: called off.
- A paused successor behind a cancelled predecessor: stays `PLANNED`
  through the pass, and is called off by the pass after its resume.
- A queue without a rule on the same store: its pass calls nothing
  off.
- A caller's `createdBy` that starts with `successor:` is refused by
  `enqueue`, `cycles.start` and `cycles.plan`.
- A restart in a finished predecessor: still one successor, and it
  is not started while the predecessor is `ACTIVE` again.
- A successor that is cancelled while it is planned: the predecessor
  ends and nothing of the second type runs.
- The listener hears the plan after the start, with the action
  `PLAN_CYCLE` and the creator as actor: for `cycles.start`, for a
  handler's `startCycle` and for the pass.
- The builder refuses: a successor type without a source, a type that
  is not registered, the same pair twice, a circle of two rules, a
  circle of three, a type after itself, a rule without cycles
  enabled. It accepts `a → b`, `a → c`, `b → c`.

PostgreSQL:

- `cycles.start(connection, …)` rolled back by the caller: neither
  cycle exists; committed: both exist.
- A worker's pass starts a planned cycle of a type with a rule from a
  query: the successor is planned in the same transaction, shown by a
  cycle table that refuses the successor (a `CHECK` on the type):
  the planned cycle stays `PLANNED` without tasks.
- A handler's `startCycle` of a type with a rule on a cycle table
  that refuses the successor: the task is recorded as a failed
  attempt with `OutcomeNotRecordedException`, and no cycle exists.
- Two workers run the pass for one due cycle: one successor.
- A predecessor cancelled with the generated function and with an
  `UPDATE`: the pass of a worker calls the successor off, and
  retention then removes both rows.
- A successor whose `starts_after_end` an `UPDATE` set to null,
  behind a cancelled predecessor: called off.
- A successor whose row another transaction holds with `FOR UPDATE`:
  the pass returns without it and the row is unchanged; after the
  release the next pass calls it off. One that the other transaction
  replanned to `ANY` with a start time ahead before its commit stays
  `PLANNED`.
- A successor that `cycles.cancel` has cancelled: a pass afterwards
  reports nothing for it.
- A successor whose `starts_after_end` an `UPDATE` set to a value
  that is no `PredecessorEnd`: called off, as for null.
- A predecessor cancelled while a handler of it still runs: the
  successor is called off by the next pass.
- A queue with a rule of its own and, on the same tables, the
  successor of a rule it does not have behind a cancelled cycle: its
  pass calls that one off and its listener hears the type.
- A call-off that the database refuses, by a dialect with a statement
  that is not valid: a planned cycle that is due is still started by
  that pass.
- The schema check on a table whose `created_by` is narrower than
  the creator of a registered rule: an error that names column and
  rule; on the generated table: none.

Java, in `core-java/src/test/java`: a rule registered through the
builder of the facade, with and without `end`.

## Rejected alternatives

- **Leave it to the listener and document the limit.** No new API. A
  process that ends between commit and call loses the successor, and
  the application would have to find scans without trends by a query
  of its own to repair it.
- **Let the source plan.** The source runs in the transaction of the
  start, so a `cycles.plan` from it would be atomic. It covers only
  cycles the pass starts, not `cycles.start`, and the source would
  need the transaction of the start in hand, which `CycleSource` does
  not give it; the call it can make today takes a transaction of its
  own and is refused with an `IllegalStateException`, because it
  would wait for the row the start holds.
- **A successor named in the plan or the start**, `cycles.plan(a) {
  then(b) }`. The rest of the chain would have to be stored on the row
  until the start, in a column of its own, and a recurrence, which
  plans its cycles itself, would need the same setting again.
- **The rule in the recurrence table** (ADR 0059), switched by an
  operator while the application runs. The successor type needs a
  source in code in any case; a start would read the table once more;
  and a cycle started with `cycles.start` on a queue without
  recurrences would have no rule to read.
- **Plan the successor when the predecessor ends**, in the transaction
  that marks it `FINISHED`. A cancelled predecessor would get none,
  which is what `FINISHED` asks for. But a cycle can end more than
  once (ADR 0053), so the pass would have to know whether a successor
  exists already, and that row may be gone by retention; and nothing
  of the chain is in the database while the predecessor runs (ADR
  0057 rejected a task after the cycle for the same reason).
- **Catch up from the state**: the pass plans a successor for every
  started cycle of the first type that has none. It would cover
  instances without the rule. Whether a cycle "has none" cannot be
  told from the table once retention has removed a successor that ran,
  and types can have different retention: a predecessor that is kept
  longer than its successor would get a new one.
- **Plan the successor when the predecessor is planned.** The whole
  chain would be visible earlier. A planned predecessor that is called
  off or replanned would then need a rule for the cycles behind it.
- **Let a recurrence wait for the successors of its last cycle.** The
  recurrence would name the last cycle of the chain as predecessor.
  ADR 0059 decided that it names the last cycle of its own type; a
  chain that was changed by hand, and the time `every` counts from,
  would each need a rule. It stays a limit, named above.
- **Allow a circle of rules**, as a run that repeats without a
  pause. A recurrence with `every` does that with a row an operator
  can switch off (ADR 0059); a circle in code could only be stopped
  by cancelling a planned cycle at the right moment.
- **Insert the successor before the tasks.** A refusal would be found
  before the tasks are inserted. On the in-memory store a
  `cycles.start` that fails later would then leave a planned
  successor behind, since nothing is rolled back there.
- **A default for the new method of `CycleStore`** that calls nothing
  off. A store of an application would compile unchanged and leave
  successors waiting without a sign; ADR 0064 rejected a default for
  its method for that reason.

## Consequences

- **An application declares the chain once** and no longer plans from
  a listener. The successor exists with the commit of the start.
- **One insert more per rule and start** of a cycle whose type has
  rules: 0.16 ms for the statement, measured.
- **One transaction with one statement more per pass** on a queue
  with rules: 0.40 ms with 20 planned cycles and 1.51 ms with 1 020,
  measured for the statement and its commit on a connection that is
  open. A queue without rules does nothing more than today.
- **A reserved creator prefix more.** An application whose callers
  pass a `createdBy` that starts with `successor:`, or whose
  `CallerDefaults` give such an actor, is refused with an
  `IllegalArgumentException` at the call. Planned cycles with such a
  creator that it has behind cancelled cycles are called off by the
  first pass of a queue with a rule.
- **Breaking for a store or a dialect of an application**:
  `CycleStore` has one method more, without a default, and `CycleSql`
  one statement more in its constructors. A store that was compiled
  against the older interface and is not compiled again fails in the
  pass of a queue with a rule with an `AbstractMethodError`; that is
  an `Error`, which the pass does not catch as it catches a part that
  fails.
- **New public API**: `Pendenz.Builder.cycleAfter` in the core and
  the same method on the builder of the Java facade; the method of
  `CycleStore` with the class of what it returns, and the same method
  on `InMemoryTaskStore`. The `.api` files of `core` and `core-java`
  change.
- **The schema check reports a `created_by` column that is too
  narrow** for the creator of a rule, on both tables, as an error.
  The generated columns are `varchar(200)`.
- **A cycle table with `bigint` ids needs a default for the id**
  before a rule is registered.
- **A database that refuses the successor fails every start of the
  predecessor type**: calls of `cycles.start`, the outcome of handlers
  that start such a cycle, which then run again, and the starts of
  the pass, which asks the source and inserts the tasks each time
  before it fails.
- **`InMemoryTaskStore.startOfPlannedCycle`** removes the planned
  cycles a failed start inserted behind its cycle.
- **Operators see one planned cycle per running cycle** of a type
  with a rule. Behind a cancelled one it is `CANCELLED` after the next
  pass, unless the rule says `ANY` or the successor is paused. An
  operator who wants it to run replans it to `ANY` or pauses it
  before the cancel, and plans a new cycle when that was missed.
- **A successor of a rule and a cycle planned by hand behave
  differently** behind a cancelled predecessor: the first is called
  off, also after a replan that kept `FINISHED`; the second waits.
- **Nothing bounds how many successors one pass calls off**: all
  that fit, in one transaction, with one event each, as many as
  predecessors with a rule were cancelled since the last pass. A
  worker that is stopped meanwhile waits for those listener calls.
- **The statement reads every planned cycle**, not only successors:
  1.51 ms at 1 020, as measured.
- **A database that refuses writes fails the call-off in every
  pass**, also when nothing fits, as it fails the finish today.
- **A rolling deployment that adds a rule** has a window in which
  instances with the older code start cycles without a successor.
- Documents: `docs/concepts.md` (cycles: the rule, the creator, the
  cancelled predecessor), `docs/guide.md` and `docs/sql-recipes.md`
  (the creators; the recipe for cycles behind a cancelled one, which
  reads the end with `coalesce` today and is to read it as the due
  check does, and to leave out the successors of rules),
  `docs/metrics.md` (what `action=plan` and `action=cancel` count),
  the KDoc of `PredecessorEnd.FINISHED`, `CycleEvent.actor`,
  `CyclePass`, `Pendenz.runMaintenance`, `CycleStore` and `CycleSql`,
  `docs/java.md`,
  `docs/spring.md` (where the rule is registered), the KDoc of
  `CycleSource`, which names the listener as the way, of
  `TaskListener.onCycleMoved`, `Cycles.start`, `Cycles.cancel` and
  `Builder.cycleSource`, and the changelog.

## Decisions taken with the acceptance (2026-12-18)

The maintainer took the proposals; each is marked `(proposed)`.

1. **Where the rule lives.** In code on the builder (proposed); in
   the recurrence table, changeable at runtime; in the plan or start
   of each cycle.
2. **When the successor is planned.** With the start of the
   predecessor (proposed); when the predecessor is planned; when it
   ends.
3. **The default of `end`.** `FINISHED` (proposed): nothing runs
   behind a cancelled cycle, and the successor is called off there.
   `ANY`: the successor runs on what a cancelled cycle left.
4. **What becomes of a rule's successor behind a cancelled
   predecessor.** The pass calls it off (proposed): that covers a
   cancel by any way and leaves the generated function alone, costs a
   transaction per pass, gives `created_by` a meaning in a statement,
   and adds a method to the store. It waits, as every planned cycle
   of ADR 0057 does: nothing more in the pass and the store, and two
   rows stay for every cancelled predecessor until an operator acts;
   the section on the call-off, the method of the store and its event
   then fall away together. `cycles.cancel` and the generated cancel
   function call it off: at once, and the generated function changes
   for every application with cycles. With the call-off, two more
   choices:
   - **Whose successors.** Every row with the prefix (proposed), so
     that what a removed rule or another queue left is cleared too,
     and a listener can hear a type its queue has not registered.
     Only the successors of the rules of this queue, bound as pairs
     of type and creator: the others wait.
   - **A paused successor.** Left alone until it is resumed
     (proposed); called off like the others, and an operator who
     wants to keep it has to replan it before the cancel.
5. **The creator of the successor.** `successor:<type of the
   predecessor>`, reserved for the queue since the call-off reads it,
   and the actor of the call-off event (proposed); the creator of the
   predecessor, so that a chain a person started carries that
   person's name, which needs another mark for the call-off.
6. **The name.** `cycleAfter(predecessor, type, end)` (proposed);
   `cycleSuccessor`; an option of `cycleSource`.
7. **Which starts count.** All three (proposed); only the starts of
   the pass, since an application that starts a cycle itself can plan
   behind it in the same transaction.
8. **How the schema check rates a `created_by` that is too narrow
   for a rule.** An error on both tables (proposed); an error on
   the cycle table and a warning on the task table, where only the
   start of the successor fails. And whether it also reads the
   default of the id column: no, as for a recurrence (proposed);
   yes, as an error for a queue with a rule.

## Noted during implementation

Deviations from the text above:

- **The statement of the call-off binds the prefix.** The measured
  statement compares with `created_by LIKE 'successor:%'`. The
  implemented one takes the prefix as a parameter and compares with
  `starts_with(created_by, ?)`, so that the store does not repeat a
  constant of the queue and a prefix needs no escaping for `LIKE`.
  Neither form uses an index; the statement reads every planned cycle
  as measured. The time of the implemented form was not measured
  again.
- **The test of a call-off the database refuses** uses a `CHECK` on
  the cycle table that refuses a cancelled successor, not a dialect
  with a statement that is not valid: the failure then comes from
  PostgreSQL through the statement of the dialect as it is.
- **The recipe for cycles behind a cancelled one** leaves out the
  successors of rules unless they are paused: a paused successor is
  not called off and waits there like a cycle planned by a caller.
- **Cancelled with the generated function, and with an `UPDATE`**
  are two tests. The first runs the pass of a worker and reads the
  listener; the second runs the pass with `runMaintenance` on a clock
  of the test and shows that retention then removes both rows.

Decided without asking:

- The method of the store is `CycleStore.callOffSuccessors(tx,
  creatorPrefix, now)` and returns `CalledOffCycle(id, type,
  createdBy)`, a public class beside the store. `CycleSql` takes the
  statement `callOffSuccessors` after `deleteFinishedCycles`.
- The prefix lives in the internal `SuccessorMark`, beside
  `ScheduleMark` and `RecurrenceMark`. The internal
  `ReservedCreators.requireNone` checks all three prefixes for
  `enqueue`, `cycles.start` and `cycles.plan`.
- `CycleStarter.start` and `startPlanned` return the internal
  `StartedCycle`, the event of the start with the events of the
  plans, and its `report` calls the listener in that order for all
  three starts.
- The same pair twice is refused by the call of `cycleAfter`; the
  other refusals come from `build()`, where every registration is
  known. The message of a circle names its types in order.
- The pass runs the call-off when the queue has at least one rule,
  as a part of its own that is isolated like the others: a call-off
  that fails is logged and the pass goes on with the recurrences and
  the starts.
- The call-off of the in-memory store reports a row without a
  creator with an empty one; no such row fits its condition.
- The schema check takes the longest creator of the rules of the
  queue and names it with `cycleAfter` in the finding.

Found and not changed:

- The contract test of the stores does not show that the call-off of
  a store was switched off in the counter-check; the tests through
  the queue do.
- `micrometer`, `spring`, `spring-boot`, `mcp`, `postgres-notify` and
  the examples needed no code: none implements a `CycleStore` or a
  dialect, the meter of cycle operations takes its `action` tag from
  the event, and a rule reaches the starter through a
  `PendenzCustomizer`.

## Noted in the review of the implementation (2026-12-18)

The review by the author went through the criteria of the project; a
second review read the diff without the first and ran the statement of
the call-off against PostgreSQL with a change committed between its
read and its lock: a replan to `ANY` or to another predecessor, a
pause, a cancel and a start each leave the row alone, and a change
that still fits is cancelled once.

Fixed:

- **A rule on a queue without cycles** was refused with the message
  of a missing cycle source when the successor type had none, and the
  message of `cycleAfter()` could not be reached. The check for
  cycles now comes first, and its test reads that message.
- **The statement of the call-off had no plan test** (ADR 0028). It
  has one: the planned cycles are read from their partial index.
- **Tests with more than one trigger in their Act block** keep one.
- The changelog says that planned cycles which carry the prefix from
  before the reservation are called off as well.

Left as it is:

- `cycleAfter` compares the pair of a rule by the names of its types
  and `build()` compares registrations by instance. Two instances of
  one name in two rules are refused at the call as a rule registered
  twice, not at `build()` as a type that is not registered. Both
  refuse; the first message is the less exact one.
- A follow-up or a cycle that the handler of a successor's task
  starts inherits the creator `successor:<type>`, as the decision
  says. Such a cycle is `ACTIVE`, and the call-off reads `PLANNED`
  rows only.

Note of 2026-12-22: [ADR 0073](0073-the-default-names-of-the-schema.md) renames the
columns `starts_after` and `starts_after_end` to `predecessor_id` and
`awaited_predecessor_end`, and the parameter `end` of `cycleAfter` to
`awaitedPredecessorEnd`.
