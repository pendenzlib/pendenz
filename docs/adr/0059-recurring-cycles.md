# Recurring cycles

- Status: accepted
- Date: 2026-12-12

## Context

A cycle is a run of one task type over a stock of rows (ADR 0016). Since
ADR 0057 a cycle can be planned: a row with the status `PLANNED` that
the pass for cycles starts when its time has come, with tasks from the
cycle source that is registered in code for its type. An operator sees
the planned run in the cycle table and can move it or call it off.

What plans the row is a call: `planCycle` from code, or an `INSERT`.
Nothing in the library plans the next run when one has ended. An
application whose runs repeat, the invoices every night, a
reconciliation two hours after the last one ended, has two ways today:

- **A recurring task that plans the cycle** (ADR 0033 with ADR 0047 or
  ADR 0057): a schedule in code whose handler calls `ctx.startCycle`
  or `planCycle`. The schedule is code and changes with a deploy. It
  fires at fixed times and knows nothing of the end of the last run;
  "two hours after the end" is arithmetic in the handler. Switching it
  off at runtime needs a flag that the handler reads.
- **A tick task of the application**: a schedule with a short interval
  whose handler reads the application's own settings table and decides
  whether a run is due. It works, and every application writes it
  again: the table, the question whether a run is open, the lock
  against two instances that decide at once, the handler that only
  ticks.

ADR 0033 left a table for schedules open and named what it would need:
a payload stored outside a task row, and a meaning for a row whose
handler no instance has. A planned cycle needs neither. Its tasks come
from the source in code (ADR 0057), so a row that says *when* carries
no payload and no SQL, and a row for a type without a source on a
queue is skipped by that queue, as a planned cycle is.

Read from the code, 2026-12-12:

- `CyclePass.run` finishes the cycles whose tasks are all finished and
  then starts the planned cycles that are due, each part isolated,
  every `WorkerOptions.cycleInterval`.
- A cycle row has `created_by`, `created_at`, `starts_at`,
  `started_at` and `finished_at`. A planned cycle that is cancelled
  gets a `finished_at`.
- The tasks of a planned cycle are inserted with the `created_by` of
  the cycle row.
- `planCycle` refuses a `createdBy` that starts with `schedule:`.
- The cycle table has its primary key and a partial index on the id
  `WHERE status = 'PLANNED'`, and no other index.

### Measured before the decision

Measured on 2026-12-12 against PostgreSQL 17 through Testcontainers
with a throwaway test: a cycle table from `PostgresDdl.createCycleTable`
with finished cycles of ten types, one in five of each type created by
`recurrence:<type>`. The statement reads the newest cycle of one type
with that creator (`WHERE task_type = ? AND created_by = ? ORDER BY
created_at DESC, id DESC LIMIT 1`). One connection, one transaction per
run, the median of 20 runs after one that is not counted, in
milliseconds, with the slowest run in brackets.

| Cycle rows | Generated indexes only | With an index on type, creator, creation time |
|---|---|---|
| 2 000 | 1.18 (1.47) | 0.68 (0.88) |
| 20 000 | 2.41 (5.89) | 0.61 (0.96) |
| 200 000 | 9.98 (14.38) | 0.50 (0.58) |

Without the index the plan is a sequential scan with a sort, parallel
at 200 000 rows. The decision runs this statement once per recurrence
and pass, by default once a minute.

Not measured: the transaction that plans a cycle as a whole. It adds
the lock of one row of the recurrence table and the insert of one
cycle row, both as `planCycle` and the limits run them today.

## Decision

A table holds one rule per task type by which the cycles of that type
recur: an interval after the end of the last one, or fixed times as a
cron expression, with a switch. The pass for cycles keeps one planned
cycle ahead for every rule that is switched on. The row is data:
operators change it with SQL or through the API, and a change holds
from the next cycle that is planned.

```kotlin
Pendenz.create(table) {
    dataSource(dataSource)
    enableCycles(cycleTable)
    enableRecurringCycles()
    register(sendInvoice, SendInvoiceHandler(mail))
    cycleSource(sendInvoice) { CycleTasks.query(UNSENT_INVOICES) }
}

pendenz.setCycleRecurrence(sendInvoice, CycleRecurrence.afterEnd(Duration.ofHours(2)))
```

```sql
UPDATE pendenz_cycle_recurrence SET every = interval '4 hours' WHERE task_type = 'send-invoice';
UPDATE pendenz_cycle_recurrence SET enabled = false WHERE task_type = 'send-invoice';

SELECT id, status, starts_at FROM billing_cycle WHERE created_by = 'recurrence:send-invoice' ORDER BY created_at DESC;
--  58 | PLANNED  | 2026-12-12 16:40:00+00
--  57 | FINISHED | 2026-12-12 12:10:00+00
```

### The recurrence table

- **`Builder.enableRecurringCycles(table = CycleRecurrenceTable())`**.
  It requires `enableCycles`; a queue built with the one and without
  the other fails with a message that says so.
- One row per task type, `pendenz_cycle_recurrence` by default, the
  names mapped as for the other tables (principle 2):
  - `task_type`, `varchar(200)`, the primary key;
  - `enabled`, `boolean NOT NULL DEFAULT true`;
  - `every`, nullable `interval`;
  - `cron`, nullable `varchar(200)`, and `zone`, nullable
    `varchar(64)`.
- A check constraint asks for exactly one of `every` and `cron`, an
  `every` above zero and without months or years, and a `zone` only
  beside a `cron`. A `cron` without a `zone` is read in UTC.
- An `interval` with months or years has no fixed length: the queue
  computes with a `Duration`, as the in-memory store has to. Days
  count as 24 hours. A recurrence by the calendar is a `cron`.
- `PostgresDdl.createCycleRecurrenceTable` generates it.
  `Pendenz.tables` reports it, so the schema check covers it
  (ADR 0037, ADR 0051).
- The primary key makes it **one recurrence per type**. The table has
  no foreign key and no payload.

### Two rules

- **`every`: so long after the end of the last cycle.** The next
  cycle's `starts_at` is the `finished_at` of the last one plus
  `every`. A run that takes long moves the next one.
- **`cron` and `zone`: at fixed times.** The five fields that
  `Schedule.cron` reads (ADR 0033), with the same rules for daylight
  saving. "Every day at three" is `0 3 * * *`.
- In code the two are `CycleRecurrence.afterEnd(Duration)` and
  `CycleRecurrence.cron(expression, zone)`. The second refuses an
  expression that `Schedule.cron` refuses.

### One planned cycle ahead

- A cycle that a recurrence plans has **`created_by =
  'recurrence:<type>'`**. Its tasks get the same creator when it
  starts (ADR 0057). `enqueue`, `startCycle` and `planCycle` refuse a
  `createdBy` of a caller that starts with `recurrence:`, as they
  refuse `schedule:`.
- For every row that is enabled and whose type has a cycle source on
  this queue, the pass reads **the newest cycle of the type with that
  creator**. While that cycle is `PLANNED`, `ACTIVE` or `PAUSED`,
  nothing is planned. Otherwise the pass inserts one `PLANNED` cycle
  with the creator above and a `starts_at`:
  - `every`: the `finished_at` of that cycle plus `every`; the time
    of the queue's clock when there is no such cycle yet.
  - `cron`: the first fire time after the later of the queue's clock
    and that cycle's `starts_at`; after the queue's clock when there
    is no such cycle yet or its `starts_at` is null.
- **The planned cycle names that cycle as its predecessor**, in
  `starts_after` with `PredecessorEnd.ANY` (ADR 0057); the first
  cycle of a recurrence names none. It is so due when its time has
  come **and** the last cycle is `FINISHED` or `CANCELLED`. A restart
  in the last cycle that makes it `ACTIVE` again (ADR 0053) holds the
  planned one until it has ended again, and its `starts_at` stays
  what it was: the first end plus `every`. Retention keeps the last
  cycle for as long as the planned one names it (ADR 0057). The pass
  locks the predecessor as `planCycle` does; one that is gone by then
  is not named.
- A restart in the last cycle after the planned one has started
  changes nothing, as ADR 0057 decided for every predecessor: the
  two then run side by side.
- A `starts_at` in the past is due at once. After a downtime one
  cycle runs, late; the fire times in between are not caught up, as
  for recurring tasks.
- **Calling off the planned cycle skips one run.** `cancelCycle` gives
  it a `finished_at`. With `every` the next cycle is planned `every`
  after the cancel. With `cron` it is planned for the fire time after
  the one that was cancelled.
- A planned cycle that `replanCycle` moved keeps what it was given.
  The call gives the whole plan (ADR 0057): one that leaves the
  predecessor out removes it, and that cycle no longer waits for the
  last one. The cycle after it is computed from it as above.
- **A `cron` cycle that is moved to start earlier does not replace
  the run at the fixed time.** A cycle planned for three that is
  started at ten the evening before is followed by one for three that
  night, because its row no longer holds the fire time. Calling that
  one off skips it.
- Cycles of the type that somebody started or planned by hand are not
  counted: they are not "the last cycle" and they do not hold the
  recurrence.

### In the pass for cycles

- The pass does three things in this order: it finishes, it **plans
  for the recurrences**, it starts what is due. A cycle that ends so
  gets its successor in the same pass, and a successor that is due at
  once starts in it.
- The pass reads the enabled rows of the types with a source on this
  queue in one statement. Then, **for each row in a transaction of
  its own**: it locks the row with `FOR UPDATE SKIP LOCKED` and reads
  it again, reads the newest cycle, and inserts the planned cycle.
- Of two queues that run the pass at once, one holds the row and
  plans; the other skips the row and finds the planned cycle in its
  next pass. An `UPDATE` of the row by an operator waits for those
  two statements.
- The start of the next cycle is at most one `cycleInterval` later
  than its `starts_at`, as for every planned cycle. A worker with a
  `cycleInterval` of zero plans nothing.
- `runMaintenance` runs the pass and so plans; `runPending` does not.
- The listener hears `onCycleMoved` with `Action.PLAN_CYCLE` and the
  actor `recurrence:<type>`, once the insert has committed
  (ADR 0032).

### Changing a recurrence

- **With SQL**: `INSERT`, `UPDATE` and `DELETE` on the table, read by
  the next pass.
- **Through the API**: `setCycleRecurrence(type, recurrence, enabled =
  true)` writes the row of a type, `removeCycleRecurrence(type)`
  deletes it and returns whether there was one, `cycleRecurrences()`
  lists the rows. The first refuses a type that is not registered and
  a type without a cycle source on this queue. The Java facade has
  the same three.
- **Seeded from code**: `Builder.cycleRecurrence(type, recurrence,
  enabled = true)` declares a row that is inserted only where the
  type has none, when the first worker of the queue starts and at the
  first `runPending` or `runMaintenance`, as limits and rates are
  seeded (ADR 0017). After that the table holds what applies.
- **Switched off, or the row deleted**: nothing further is planned. A
  cycle that is already planned stays and starts at its time;
  `cancelCycle` calls it off.
- **A changed rule** leaves the planned cycle as it is and holds for
  the cycle after it. `replanCycle` moves the planned one.
- The core checks no permission (ADR 0052). The three calls record no
  actor and the listener does not hear them, as for limits and rates.
  The application decides who may call them.

### When planning fails

- A `cron` or a `zone` in a row that the parser refuses, a row that
  has both rules or none or an `every` with months or years in a
  table without the check constraint, and an insert of the planned
  cycle that the database refuses: that type gets no cycle in this
  pass. The other rows are planned.
- **One `ERROR` line per pass** with the number of recurrences that
  failed, the type of the first and its failure. The next pass tries
  again, so a row that stays wrong is one line per `cycleInterval`
  until it is corrected, switched off or deleted.
- A database that does not answer fails the read of the rows; the
  pass logs that part and goes on to the next, as today.
- A worker that is stopped while it plans rolls the transaction back.
  The next pass of any worker plans the cycle.
- A row whose type has no source on any queue is read by none of
  them. Nothing is planned and nothing is logged: a queue cannot know
  which types another queue on the table has. A type name that is
  misspelt in an `INSERT` shows in the recipe that lists the enabled
  recurrences without a cycle that is `PLANNED`, `ACTIVE` or
  `PAUSED`.

### The in-memory store

- `InMemoryTaskStore` keeps the recurrences in memory, always
  enabled, like its limits and rates.
- It plans under the one lock of the store, which stands in for the
  lock of the row: two threads that run the pass plan one cycle.
- Nothing of this decision rests on a row lock that is held while
  code of the application runs; the pass asks no source while it
  plans.

### What stays as it is

- **Recurring tasks** (ADR 0033) are declared in code and are not in
  the table. A task needs a payload, which a row would have to hold.
- **One rule per type.** No end date, no calendar of exceptions, no
  second rule. An application that needs them plans its cycles with
  `planCycle`.
- **Cycles by hand can overlap a recurrence.** A cycle that somebody
  starts while a planned cycle of the recurrence waits does not hold
  that cycle back. `starts_after` with `PredecessorEnd.ANY` does
  that for a cycle that is planned by hand (ADR 0057).
- **Retention can remove the cycle the next one is computed from.**
  A planned cycle that was called off is final and has no tasks, so
  it goes with the retention of its type (ADR 0057). With a retention
  shorter than the time to the next pass it can be gone before the
  pass plans. The recurrence then has no last cycle: with `every` the
  next cycle is due at once, with `cron` the fire time that was
  called off is planned again. The same holds for a recurrence that
  is switched on again after retention has removed its last cycle.
  ADR 0033 leaves the same limit for an occurrence that is cancelled.
- **A type needs a cycle source.** A type whose tasks come with the
  call of `startCycle` cannot recur.
- **No index is added to the cycle table.** The lookup of the newest
  cycle takes 10 ms at 200 000 cycle rows (measured above), once per
  recurrence and pass.
- **`started_at` and the progress of a cycle** are unchanged. Whether
  a cycle came from a recurrence is read from its `created_by`.
- The time is the queue's clock, for `starts_at` as for every other
  time the queue writes (ADR 0027, ADR 0058).
- The execution timeout of a task type stays in code (ADR 0039).
  Changing it at runtime is a decision of its own.

### Tests

- Unit: `CycleRecurrence.cron` refuses what `Schedule.cron` refuses;
  `afterEnd` refuses zero and a negative interval.
- Through the public API on the in-memory store, with a `MutableClock`
  and `runMaintenance`:
  - a recurrence `afterEnd(2 h)` without a cycle yet plans one that is
    due at once, with the creator `recurrence:<type>`;
  - while that cycle is `PLANNED`, `ACTIVE` or `PAUSED`, a pass plans
    no second one;
  - after it is `FINISHED` at 12:10, the next has `starts_at` 14:10,
    is not started at 14:09 and is started at 14:10;
  - a planned cycle that is cancelled at 13:00 is followed by one for
    15:00;
  - the first cycle of a recurrence names no predecessor, the second
    names the first with `ANY`;
  - a restart in the finished cycle that makes it `ACTIVE` again
    leaves the planned one `PLANNED` at its `starts_at`, and it
    starts in the pass after the cycle is finished again;
  - a planned cycle whose predecessor `replanCycle` removed starts at
    its time beside a last cycle that was restarted;
  - a `cron` cycle for three that is started the evening before is
    followed by one for three that night;
  - a planned cycle that was called off and that retention removed
    before the pass is followed by one that is due at once (`every`);
  - `cron` at three: a cycle that ran at three is followed by one for
    three the next day; one that is cancelled before three is
    followed by one for three the next day, not the same day; after
    two days without a pass, one cycle is due;
  - a `cron` without a zone fires at three in UTC;
  - a row switched off plans nothing, and its planned cycle still
    starts; a row deleted the same;
  - a changed `every` leaves the planned cycle and holds for the next;
  - a cycle started by hand neither holds the recurrence nor counts
    as its last cycle;
  - a type without a source on this queue is not planned;
  - a row with a `cron` that cannot be parsed plans nothing, and the
    recurrence of another type is still planned;
  - a seeded recurrence is inserted once and does not overwrite a row
    that exists;
  - `setCycleRecurrence` refuses a type without a source.
- In the contract test of the stores, against PostgreSQL and the
  in-memory store: the rows that are enabled for a set of types; the
  lock of a row that returns nothing for a row that is switched off
  or gone; the newest cycle by type and creator among cycles of
  other types and creators; set, remove and list.
- End-to-end on PostgreSQL: two queues on one table run the pass at
  the same time and plan one cycle; a worker with a cycle interval of
  50 ms plans, starts, finishes and plans again; `enabled = false`
  set with SQL stops the series after the planned cycle; a table
  without the check constraint and a row with both rules, and one
  with `every = interval '1 month'`, plan nothing while the
  recurrence of another type is planned; the generated table refuses
  both rows.
- DDL and schema check: the generated table is accepted; a table
  without one of the columns is reported as an error.
- In Java: `setCycleRecurrence`, `removeCycleRecurrence`,
  `cycleRecurrences` and the builder's `cycleRecurrence` through
  `PendenzJava`.
- The `ERROR` line is not tested; the tests prove that the other rows
  are planned.

## Rejected alternatives

- **Leave it to a tick task of the application.** It works today.
  Every application then writes the settings table, the check for an
  open run and the lock against two instances, and the planned run is
  visible only if the application also uses `planCycle`.
- **A schedule table for tasks**, the alternative ADR 0033 left open.
  A row needs a payload outside a task row and a rule for a row whose
  type no instance registers. Cycles avoid both through the source in
  code.
- **Plan the next cycle when the last one starts**, with
  `starts_after` on it. The next run would be visible while the last
  one runs. "So long after its end" then needs a wait in the row,
  which the cycle table does not have, or a second write when the
  predecessor ends.
- **Count every cycle of the type as the last one.** A cycle that
  somebody plans by hand for next month would hold the recurrence
  until then, and a run by hand would move the next automatic one.
  Whether that is wanted differs by application; see the open
  decisions.
- **The rule in code only**, `cycleRecurrence(...)` on the builder
  without a table. Changing an interval or switching a recurrence off
  then needs a deploy.
- **Several named recurrences per type**, as schedules have names.
  Needs a name in the key and in `created_by`, and a rule for two
  recurrences of one type that are due together.
- **The next start time in the recurrence row.** The row would hold
  a setting and a state, and the planned cycle already is that state,
  in the table where an operator moves and cancels runs.
- **Catch up missed fire times.** After a day of downtime an hourly
  recurrence would run twenty-four cycles in a row over the same
  stock.
- **End the series when the planned cycle is cancelled.** One call
  would then mean both "not this run" and "never again"; the switch
  says the second.
- **An index on type, creator and creation time.** Brings the lookup
  from 10 ms to 0.5 ms at 200 000 rows, for a statement that runs
  once a minute per recurrence, and costs every deployment with
  cycles an index to create.

## Consequences

- An application plans recurring runs with a row. An operator sees
  the next run as a `PLANNED` cycle, moves it, calls it off, changes
  the interval or switches the recurrence off, each with one
  statement.
- A new optional table. A deployment that does not call
  `enableRecurringCycles` needs nothing and runs no further
  statement.
- With the table: one read of the enabled rows per pass, and per
  enabled row one transaction with the lock, the lookup measured
  above and, when a cycle is due to be planned, one insert.
- The start of a recurring cycle is late by up to one
  `cycleInterval`. A row that stays wrong is one `ERROR` line per
  `cycleInterval`.
- **Every run is a row in the cycle table**, at most one per
  recurrence and pass. Retention removes them by the rule of the
  type; with `Retention.keep()` they stay, and the lookup measured
  above grows with them: 10 ms at 200 000 rows. The last cycle of a
  recurrence stays until the planned one has started, whatever the
  retention of the type says.
- A restart in the last cycle holds the planned one until that cycle
  has ended again. One after the planned cycle has started lets the
  two run side by side, and so does a plan whose predecessor
  `replanCycle` removed.
- A cycle that was called off and that retention removes before the
  next pass loses the skip; see "What stays as it is".
- `created_by` that starts with `recurrence:` is refused in
  `enqueue`, `startCycle` and `planCycle`; an application that uses
  the prefix today breaks. `recurrence:` and the type name have to
  fit the `created_by` columns of the cycle and the task table; the
  schema check measures that (ADR 0051).
- Public API added: `Builder.enableRecurringCycles`,
  `Builder.cycleRecurrence`, `CycleRecurrence`,
  `CycleRecurrenceTable` with its columns,
  `Pendenz.setCycleRecurrence`, `removeCycleRecurrence` and
  `cycleRecurrences`, `PostgresDdl.createCycleRecurrenceTable`; the
  same calls on `PendenzJava`.
- `TaskStore` gains a half for the recurrences that is null unless
  enabled, and `CycleStore` the lookup of the newest cycle by type
  and creator, with a default that refuses; `SqlDialect` gains the
  statements with a default that refuses, as for rates (ADR 0040). A
  store or a dialect of an application compiles unchanged and cannot
  enable recurring cycles until it implements them.
- The Spring Boot starter's schema check covers the table through
  `Pendenz.tables`. A recurrence as a bean or a property is not part
  of this decision.
- Documents: concepts (cycles), the guide (enabling, the table for a
  deployment that adds it), the SQL recipes (see, change, switch off,
  skip one run, enabled recurrences without an open cycle),
  `docs/java.md`, the changelog; a note in ADR 0033 at
  the alternative it left open and in ADR 0057.

## Decisions taken with the acceptance (2026-12-12)

All as proposed.

1. Cycles of a type with a cycle source recur; single tasks do not.
2. One recurrence per type, keyed by the type.
3. Two rules: an interval after the end, or a cron expression with a
   zone.
4. "The last cycle" is the newest one the recurrence planned.
5. The next cycle is planned when the last one has ended.
6. The first cycle of an `every` recurrence, and the one after it was
   switched off for longer than `every`, is due at once.
7. Cancelling the planned cycle skips one run.
8. Planning runs in the pass for cycles, between finishing and
   starting.
9. A recurrence declared on the builder is inserted only where the
   type has no row.
10. The planned cycle names the last one as its predecessor with
    `ANY`.
11. A `cron` cycle that is started earlier is followed by one at the
    fixed time.
12. The names are the prefix `recurrence:`, the table
    `pendenz_cycle_recurrence`, `CycleRecurrence.afterEnd` and
    `cron`, and `enableRecurringCycles`.

## Noted during implementation

Decided without asking:

- **`removeCycleRecurrence` takes the name of the type**, a `String`,
  where `setCycleRecurrence` takes the `TaskType`. A row of a type
  that this queue no longer registers, or whose name was misspelt in
  an `INSERT`, can so be removed through the API.
- **`cycleRecurrences()` returns `CycleRecurrenceSetting`**, the row
  as it stands: type, `enabled`, `every`, `cron`, `zone`, and
  `everyByCalendar` for an interval with months or years. Its
  `recurrence()` gives the rule or throws for a row that none can be
  read from. A list of rules alone could not show such a row, and it
  is the row an operator needs to see.
- **The rules are `CycleRecurrence.AfterEnd` and
  `CycleRecurrence.Cron`**, the two classes of a sealed interface,
  with internal constructors and value equality. `afterEnd` refuses an
  interval below one millisecond, as the generated table does.
- **Seeding has a step of its own**, `seedCycleRecurrences`, beside
  the seeding of limits and rates: it also runs at the first
  `runMaintenance`, where limits and rates are not seeded today. That
  call was left as it is.
- **`CycleRecurrenceStore.planning(tx, type) { ... }`** wraps the
  planning of one type, as `CycleStore.startOfPlannedCycle` wraps a
  start: the default runs the block, the in-memory store holds its
  lock over it. This is how the in-memory store plans under one lock
  without rebuilding the lock of a row.
- **The planning lives in `RecurrencePlanning`**, a class beside
  `CyclePass`, which calls it between its two existing parts. The
  pass now uses the shared `rethrowWhenStopped` of ADR 0058 and no
  longer a private copy.
- **The transaction that plans runs non-cancellable**, as the start of
  a planned cycle does, with the stop asked for before it: a
  transaction that commits is so always reported to the listener. The
  ADR says that a worker stopped while it plans rolls back; with this
  a stop waits for the two reads and the insert of the type at hand
  and plans no further type.
- **The cron rule reads `starts_at` of the last cycle only when it
  lies after the clock.** That is the "later of the two" of the
  decision.
- **Schema check**: the recurrence table is checked for its existence
  and its columns, and its type column for the longest declared
  recurrence, as errors. `created_by` of the cycle table and the task
  table is checked for `recurrence:<type>` of every type with a cycle
  source, as a warning: the creator is only written when the table has
  a row for the type.
- **`CycleSql` keeps its constructor without `newestCycle`**, so a
  dialect of an application compiles and links unchanged; with a null
  statement `JdbcCycleStore.newestCycle` throws
  `UnsupportedOperationException`.
- **`Binder.long` takes a nullable value** instead of a second method
  for the null interval.
- The starter gets no property: no optional table has one, they are
  turned on through a `PendenzCustomizer`.

Deviations and what was found:

- The decision lists `docs/java.md`, concepts, guide, SQL recipes and
  the changelog; `docs/metrics.md`, `docs/spring.md`, the index
  `docs/README.md` and the roadmap line of the README were followed up
  as well.
- No plan test was added for the lookup of the newest cycle: the
  decision adds no index, and the measurement of the draft stands for
  it.
- The end-to-end case "two queues run the pass at the same time and
  plan one cycle" exists with four queues and 32 passes. Without the
  lock of the row it failed in one of three runs; the lock is proven
  by a second case, in which another transaction holds the row and the
  pass skips it. On the in-memory store the case with 16 passes failed
  in three of three runs without the lock.
- The `ERROR` line and the log are not tested, as decided.

## Noted in the review of the implementation (2026-12-12)

Found and fixed:

- **The rule "the newest cycle by `created_at`" planned cycles twice
  when clocks differ.** `created_at` comes from the clock of the queue
  that plans. A queue whose clock was behind planned a successor with
  an older `created_at` than the cycle it followed; the next pass
  found the ended cycle again and planned another, in every pass until
  the clock had passed that `created_at`. Reproduced on the in-memory
  store with two queues ten seconds apart: after `cancelCycle` of the
  planned cycle, four passes planned four cycles for the same night.
  A clock that is set back does the same on one queue.

  The rule is now: **a cycle of the recurrence that is `PLANNED`,
  `ACTIVE` or `PAUSED` goes before those that have ended**; only among
  the ended ones does `created_at` decide. This changes decision 4.
  `CycleStore.newestCycle` and its statement order so. What stays:
  inside the difference of two clocks the wrong ended cycle can count
  as the last one, and with `every` a `starts_at` is then counted from
  the cycle before. An older cycle of the recurrence that a restart
  made `ACTIVE` again holds the planning until it has ended.
- **One read per pass instead of one transaction per recurrence.**
  The first statement of the planning now returns the types whose row
  is switched on and that have no open cycle of their recurrence
  (`CycleRecurrenceStore.typesToPlanFor`, in place of the enabled
  types). Only those get a transaction, which reads again under the
  lock of the row. `SqlDialect.cycleRecurrenceStatements` takes the
  cycle table as well. Measured on 2026-12-12 against PostgreSQL 17
  through the test helper, 20 recurrences each with a planned cycle,
  medians of 21 runs on one connection (largest run in brackets): the
  read takes 0.52 (26.19), 1.72 (4.62) and 14.38 (21.13) ms at 2 000,
  20 000 and 200 000 ended cycles; the lookup of the cycle to count
  from 0.43, 1.74 and 10.21 ms. Before, each of the 20 recurrences
  cost a transaction with that lookup in every pass.
- The recipe for recurrences without a cycle ahead said that a
  recurrence is listed after every end of a cycle; it is listed after
  `cancelCycle`, since the pass that finishes a cycle plans the next.
- The schema check reports a type column of the recurrence table that
  is too narrow for a type with a cycle source as a warning;
  `setCycleRecurrence` can write a row for each of them.
- Tests added: the two clocks; the order of the lookup and the types
  to plan for, in the contract test of both stores; a row with a
  negative and with a zero `every` in a table without checks; the
  listener's event on PostgreSQL; a pass that is stopped while the
  insert of a cycle waits, whose cycle is planned and reported and
  whose next type is not planned; `setCycleRecurrence` on a queue
  without `enableRecurringCycles()`. Run against the code before the
  fix, 13 of them failed; with the planning made cancellable the test
  of the stop failed.

Documented as a limit:

- **A cycle that a handler starts takes the creator of its task**
  (`ctx.startCycle`, ADR 0047). Started for the same type from a task
  of the recurrence's cycle, it carries `recurrence:<type>` and counts
  as a cycle of the recurrence: it holds the planning while it is
  open, and the next cycle is counted from it. The decision named only
  cycles started by hand. Follow-up tasks take the creator as well,
  which changes nothing.

Left as it is:

- Under `REPEATABLE READ` or `SERIALIZABLE` of an application's
  `ConnectionProvider`, a queue that takes the lock of the row right
  after another has committed could read without that one's cycle and
  plan a second. Not reproduced; with the default isolation level each
  statement sees what is committed.

## Noted in the general review of the diff (2026-12-12)

Two findings, both fixed.

- **`afterEnd` counted from the wrong end after a restart and a
  cancel.** With `afterEnd(2 h)`: cycle N has ended and N+1 is
  planned; an operator restarts a task in N, which makes it `ACTIVE`
  again, and cancels N+1 at 13:00; N ends again at 16:00. The cycle
  created last is N+1, so the next one was counted from 13:00, was due
  at 15:00 and started at 16:00 instead of 18:00. The case is older
  than the fix of the review before; that fix only keeps the next
  cycle from starting beside N.

  `afterEnd` now counts from **the latest `finished_at` among the
  ended cycles of the recurrence**, read with
  `CycleStore.latestCycleEnd` in the transaction that plans, and only
  by that rule and not for the first cycle. The cycle named as
  predecessor stays the one created last. `cron` is unchanged and goes
  on counting from the cycle created last: ordering by the end would
  have planned a cancelled fire time again, which a test now holds.
  `finished_at` comes from the clocks of the queues like `created_at`;
  inside their difference the wrong end can be the latest.
- **A failing insert of the declared recurrences ended
  `runMaintenance`** before the schedules, the retention and the pass
  for cycles, which do not need the recurrence table. The
  implementation had put the seeding first and unguarded, where
  `runMaintenance` threw nothing before. It now runs after the
  retention and before the pass for cycles, logs a failure at `ERROR`
  and is tried again by the next call. `runWorker` and `runPending`
  throw as before, as they do for limits and rates.

Run against the code before the fixes, three of the new tests failed:
the case above and the two of `runMaintenance` with a missing table.
The contract tests of `latestCycleEnd` call what did not exist before.

Note of 2026-12-13: the cycle a recurrence plans names the last one as
its predecessor, so it also waits for handlers of that cycle that have
not returned after a cancel
([ADR 0061](0061-the-handlers-of-a-predecessor-that-has-ended.md)).

Note of 2026-12-14: the entry for the recurrences that could not be
planned for in a pass is written at most once per
`WorkerOptions.failureLogInterval`
([ADR 0065](0065-the-log-of-a-step-that-keeps-failing.md)).

Note of 2026-12-18: [ADR 0068](0068-the-end-of-a-cycle.md) removes the
constructor of `CycleSql` without `newestCycle` and `latestCycleEnd`
that this decision kept; the two statements stay nullable in the one
constructor that is left.

Note of 2026-12-19:
[ADR 0069](0069-recurring-cycles-at-a-fixed-interval.md) adds a third
rule, an interval with an anchor, and the column `anchor` to the
recurrence table. A row with `every` and without an anchor keeps the
rule of this decision.

Note of 2026-12-22: [ADR 0073](0073-the-default-names-of-the-schema.md) renames the
column `every` of the recurrence table to `interval`, and the names in
the code that carry it.

Note of 2026-12-26: the case left as it is above, a second cycle under
`REPEATABLE READ`, is reproduced and fixed. A test holds the lock
statement of one queue between its snapshot and the lock of the row
until another queue has committed its plan. With `REPEATABLE READ` two
cycles were planned, with `READ COMMITTED` and `SERIALIZABLE` one. A
`ConnectionProvider` of the application is not needed for it: the
library sets no isolation level, so a pool or a database whose default
is `REPEATABLE READ` has the same effect.

The statement that locks the row now also writes it, without a change.
PostgreSQL then refuses the lock to a transaction whose snapshot is
older than that write, with a serialization failure. The pass logs it
as a recurrence that could not be planned for, and the next pass finds
the planned cycle. What follows from it:

- every planned cycle writes one row version of the recurrence table,
  and an `UPDATE` trigger of the application on that table fires;
- the privileges are the same, `SELECT` and `UPDATE`;
- a dialect of an application that locks without writing keeps the
  case.

Rejected: that the library sets `READ COMMITTED` itself, because a
transaction it joins has begun already and its level belongs to the
application; and a line in the documentation alone, because a second
cycle comes without an error.

Note of 2026-12-26, later: [ADR 0080](0080-the-isolation-level-of-a-transaction.md)
sets `READ COMMITTED` for the transactions the library opens. What the
note above rejects is the same for a transaction the library joins.
The lock goes on writing the row, for joined transactions and for a
provider of an application.

Note of 2026-12-28: `runWorker` no longer throws when the declared
recurrences cannot be inserted. The worker repeats the insert beside its
polls until it succeeds; `runPending` still throws
([ADR 0086](0086-the-start-of-a-worker.md)).
