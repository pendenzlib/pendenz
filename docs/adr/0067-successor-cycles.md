# Successor cycles

- Status: proposed
- Date: 2026-12-16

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
- A start with 2 000 tasks from a list takes about 600 ms on the same
  machine (measured the same day for the documentation); the row of
  the successor does not show beside it.

Not measured: the start of a planned cycle by the pass, which adds the
same one insert to a transaction that also asks the source; a database
under load.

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
  cycles.
- **A chain is two rules.** With `cycleAfter(a, b)` and
  `cycleAfter(b, c)` the start of a cycle of `a` plans one of `b`,
  and the start of that one plans one of `c`.

### The successor is inserted by the start

- **Every start counts**: `cycles.start` with and without a
  `Connection`, a handler's `startCycle`, and the start of a planned
  cycle by the pass, whoever planned it: an application, a recurrence
  or another rule.
- **In the transaction of the start**, after the tasks are inserted
  and, for a planned cycle, before it becomes `ACTIVE`. `CycleStarter`
  does it, the one place all three starts go through. A start that is
  rolled back leaves no successor; a start that commits has one.
- **The row**: the type of the rule, `PLANNED`, no start time,
  `starts_after` the cycle that is being started, `starts_after_end`
  the `end` of the rule, not paused, no description, an id the
  database generates, `created_at` the time of the start.
- **The predecessor is not read and not locked again.** The start has
  inserted its row in this transaction or holds it; the lock
  `cycles.plan` takes against retention (ADR 0057) is not needed.
- **`created_by` is `successor:<type of the predecessor>`**, and the
  tasks of the successor get it when it starts (ADR 0057). `enqueue`,
  `cycles.start` and `cycles.plan` refuse a `createdBy` of a caller
  that starts with `successor:`, as they refuse `schedule:` and
  `recurrence:`. Who started the predecessor is on the predecessor's
  row, which `starts_after` names.
- **The listener hears `onCycleMoved` with `Action.PLAN_CYCLE`** for
  every successor, after `onCycleStarted` of the predecessor and under
  the rules of ADR 0032: after the commit, at most once. The Micrometer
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
- **Behind a predecessor that is cancelled after its start**, a
  successor with `FINISHED` stays `PLANNED` and is not started, as ADR
  0057 decided for every planned cycle: nothing runs that was planned
  behind a run somebody stopped. It keeps the row of the predecessor
  from retention until somebody cancels it or points it elsewhere.
  With `end = PredecessorEnd.ANY` the successor starts behind a
  cancelled predecessor too.

### When the insert fails

- The insert is a statement of the start. A database that refuses it
  fails the start: `cycles.start` throws and nothing is written; a
  handler's outcome is not written and its lock expires as for any
  failure of that transaction (ADR 0047); a planned cycle stays
  `PLANNED`, and the pass logs it with the failed starts of the pass,
  once per `failureLogInterval` (ADR 0065).
- The statement is the insert of a cycle row, with the privilege and
  the columns every start of a cycle and every `cycles.plan` already
  needs. A table that accepts those accepts this one.

### Several workers and several queues

- One transaction starts a cycle (ADR 0016, ADR 0057), so one
  successor per rule is planned however many workers run the pass.
- **The rule is read from the queue that starts the cycle.** An
  instance whose code does not have the rule yet, during a rolling
  deployment, or another `Pendenz` on the same tables without it,
  starts cycles of the first type without a successor. Nothing plans
  one later.

### The in-memory store

- The start of a planned cycle is one call under the lock of the
  store, and `startOfPlannedCycle` removes the tasks of a start that
  failed (ADR 0057). It removes the cycle rows such a start inserted
  as well.
- `cycles.start` and a handler's `startCycle` run without a rollback
  there, as today (`InMemoryTaskStore.transaction` runs its block and
  undoes nothing). The successor is inserted last, so a start that
  fails before leaves none; a cycle row and tasks of the failed start
  stay, as they do today.
- The contract test of the stores runs the cases of the start for
  both stores.

### What stays as it is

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
- **A successor behind a cancelled predecessor waits** until an
  operator acts, as above.
- The start time of the successor, its pause, its retention and the
  delay of up to one `cycleInterval` before the pass starts it are
  those of ADR 0057 and ADR 0064. One pass marks the predecessor
  `FINISHED` and starts the successor, up to one `cycleInterval`
  after the last task of the predecessor has ended.
- `CycleStore`, `CycleSql` and `SqlDialect` are unchanged: the insert
  is `CycleStore.insertCycle`.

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
- A source that throws: the cycle stays `PLANNED` and no successor
  row is left.
- A chain of two rules: three cycles run one after the other.
- Two successors of one type: both are planned.
- `end = ANY`: the successor starts behind a cancelled predecessor;
  the default: it stays `PLANNED`.
- A restart in a finished predecessor: still one successor.
- The listener hears the plan after the start, with the action
  `PLAN_CYCLE` and the creator as actor.
- The builder refuses: a successor type without a source, a type that
  is not registered, the same pair twice, a circle of two rules, a
  type after itself, a rule without cycles enabled.
- A caller's `createdBy` that starts with `successor:` is refused by
  `enqueue`, `cycles.start` and `cycles.plan`.

PostgreSQL:

- `cycles.start(connection, …)` rolled back by the caller: neither
  cycle exists; committed: both exist.
- A worker's pass starts a planned cycle of a type with a rule from a
  query: the successor is planned in the same transaction, shown by a
  cycle table that refuses the successor (a `CHECK` on the type):
  the planned cycle stays `PLANNED` without tasks.
- Two workers run the pass for one due cycle: one successor.
- Retention leaves the predecessor while the successor is `PLANNED`.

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
  own and waits for the row the start holds.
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

## Consequences

- **An application declares the chain once** and no longer plans from
  a listener. The successor exists with the commit of the start.
- **One insert more per start** of a cycle whose type has a rule:
  0.43 ms at the median in the measurement above, as an upper bound.
  A queue without rules does nothing more than today.
- **New public API**: `Pendenz.Builder.cycleAfter` in the core and
  the same method on the builder of the Java facade. No change for a
  store or a dialect of an application.
- **A reserved creator prefix more.** An application whose callers
  pass a `createdBy` that starts with `successor:` is refused with an
  `IllegalArgumentException` at the call.
- **`InMemoryTaskStore.startOfPlannedCycle`** removes the cycle rows
  of a failed start.
- **Operators see one planned cycle per running cycle** of a type
  with a rule, and one that waits for good behind every such cycle
  that was cancelled, unless the rule says `ANY`.
- **A rolling deployment that adds a rule** has a window in which
  instances with the older code start cycles without a successor.
- Documents: `docs/concepts.md` (cycles: the rule, the creator, the
  cancelled predecessor), `docs/java.md`, `docs/spring.md` (where the
  rule is registered), the KDoc of `CycleSource`, which names the
  listener as the way, and the changelog.

## Open decisions

Each with the proposal this draft follows.

1. **Where the rule lives.** In code on the builder (proposed); in
   the recurrence table, changeable at runtime; in the plan or start
   of each cycle.
2. **When the successor is planned.** With the start of the
   predecessor (proposed); when the predecessor is planned; when it
   ends.
3. **The default of `end`.** `FINISHED` (proposed): nothing runs
   behind a cancelled cycle, and the planned successor waits there
   until an operator acts. `ANY`: nothing is left waiting, and the
   successor runs on what a cancelled cycle left.
4. **What a cancel of the predecessor does with a successor of a
   rule.** Nothing, as for every planned cycle of ADR 0057
   (proposed). `cycles.cancel` and the generated cancel function call
   off the planned successors a rule inserted with `FINISHED`: no
   cycle is left waiting, and the generated function changes for
   every application with cycles.
5. **The creator of the successor.** `successor:<type of the
   predecessor>`, reserved for the queue (proposed); the creator of
   the predecessor, so that a chain a person started carries that
   person's name.
6. **Circles.** Refused when the queue is built (proposed); allowed,
   as a run that repeats without a pause.
7. **Whether a recurrence waits for the successors of its last
   cycle.** No (proposed): the next cycle names the last one of its
   own type, as ADR 0059 decided. Yes: the recurrence names the last
   cycle of the chain instead, which needs a rule for chains that
   were changed by hand and for the time `every` counts from.
8. **The name.** `cycleAfter(predecessor, type, end)` (proposed);
   `cycleSuccessor`; an option of `cycleSource`.
