# Recurring cycles at a fixed interval

- Status: accepted
- Date: 2026-12-19

## Context

A recurrence is one row per task type by which the cycles of that type
come again (ADR 0059). The row holds one of two rules:

- **`every`**, an interval: the next cycle starts so long after the
  latest end of the recurrence's cycles
  (`CycleRecurrence.afterEnd(every)`).
- **`cron`** with a `zone`: cycles start at the fire times of a
  five-field expression (`CycleRecurrence.cron(expression, zone)`).

Neither says "every fourteen days, Mondays at three":

- **`afterEnd` moves with the length of the run.** The next start is
  the end of the last cycle plus `every`. A scan that is planned for
  03:00 and takes three hours is followed by one at 06:00 fourteen
  days later, and that one by one at 09:00. A run that waits three
  hours for a quota moves every run after it by three hours. This is
  the rule as ADR 0059 decided it; it fits "two hours after the last
  import", not "every second Monday".
- **`cron` keeps the time of day and knows no distance.** Its fields
  name minutes, hours, days of the month, months and days of the week.
  Seven days is `0 3 * * 1`. Fourteen days is not expressible: a step
  in the day of the month starts again with every month (measured
  below).

Recurring tasks have the third rule since ADR 0033:
`Schedule.every(interval, anchor)` fires at `anchor + n * interval`.
The recurrence table has no column for it.

An application with such runs has two ways today. It plans every cycle
itself with `cycles.plan` from a handler and computes the time there,
which is the tick task ADR 0059 was written to replace. Or it uses
`afterEnd` and an operator moves the planned cycle back with
`cycles.replan` whenever the drift is noticed.

Read from the code, 2026-12-19:

- `RecurrencePlanning.planned` computes the start of the next cycle
  with `CycleRecurrence.nextStart(last, lastEnd, now)`. For `Cron` it
  is `schedule.next(after)`, where `after` is the `starts_at` of the
  cycle the recurrence created last when that lies after the clock of
  the queue, and the clock otherwise. For `AfterEnd` it is the latest
  `finished_at` plus `every`, and the clock for the first cycle.
- `Schedule.every` is a pure function of its argument, as
  `Schedule.cron` is.
- The generated table has the checks "exactly one of `every` and
  `cron`", "`every` at least a millisecond and without months or
  years" and "a `zone` only beside a `cron`".
- `setRecurrence` is an `INSERT ... ON CONFLICT DO UPDATE` that sets
  `enabled`, `every`, `cron` and `zone`; `seedRecurrence` is the same
  insert with `DO NOTHING`. Two statements return a row with its rule,
  `recurrences` and `lockEnabled`; `typesToPlanFor` returns the type
  alone.
- The declared recurrences are seeded in `Seeds.insertAll`, which
  `runWorker` and `runPending` call without a guard and
  `runMaintenance` with one (ADR 0059, the note on the general
  review).
- The schema check reports a missing column of the recurrence table as
  an error. It reports a time column that is `timestamp without time
  zone` as a warning for the tables that name their time columns; the
  recurrence table has none today.
- `CycleRecurrenceSetting`, `CycleRecurrenceColumns`,
  `CycleRecurrenceSql`, `CycleRecurrenceStore` and the table itself
  are entries under "Unreleased" in the changelog. No release contains
  them.

### Measured before the decision

Checked on 2026-12-19 against PostgreSQL 17.11 through Testcontainers
with two throwaway tests, one for the draft and one in its review.
Nothing here is a timing: the decision adds no statement and no
transaction.

- **A cron step is not a distance.** `Schedule.cron("0 3 */14 * *",
  UTC)` from 2027-01-01 fires on January 1, 15 and 29, February 1 and
  15, March 1, 15 and 29: the distances are 14, 14, 3, 14, 14, 14 and
  14 days.
- **`Schedule.every` fires before its anchor.** With an interval of
  14 days and the anchor 2027-01-04 03:00 UTC, the first fire time
  after 2026-12-19 10:00 is 2026-12-21 03:00.
- **An anchor at the epoch is a Thursday.** `Schedule.every` with 14
  days and with 7 days and the anchor `Instant.EPOCH` fires on
  Thursdays at 00:00 UTC; after 2026-12-19 the first is 2026-12-31
  for 14 days.
- **A fixed length leaves the local time of day twice a year.** An
  interval of 14 days anchored at 2027-03-15 03:00 in Europe/Berlin
  fires at 03:00 on March 15 and at 04:00 on March 29 and April 12.
- **The column can be added to a table that exists.** On a table from
  `PostgresDdl.createCycleRecurrenceTable` as it is today, with one
  row, `ALTER TABLE ... ADD COLUMN anchor timestamptz, ADD CHECK
  (anchor IS NULL OR (every IS NOT NULL AND isfinite(anchor)))` was
  accepted and left the row with a null anchor. After it the table
  accepted a row with `every` and `anchor` and an `UPDATE` that sets
  the anchor of the old row, and refused a row with `cron` and
  `anchor`, one with an anchor alone, and one each with the anchor
  `infinity` and `-infinity`.
- **Today's build runs on the table with the column.** `recurrences()`,
  `setRecurrence` and `runMaintenance` ran on it, and a cycle was
  planned. On the table without the column a statement that selects
  `anchor` fails with `column "anchor" does not exist`.
- **Today's statements on a row with an anchor.** `setRecurrence` with
  an `afterEnd` rule leaves the anchor as it is. `setRecurrence` with
  a `cron` rule, and the `UPDATE` of the SQL recipe that changes a row
  to a `cron` (`SET every = NULL, cron = ..., zone = ...`), are
  refused by the new check.
- **An infinite anchor.** pgjdbc returns `infinity` as an instant in
  the year +1000000000 and `-infinity` as one in the year -1000000000.
  A start time computed from the first cannot be bound as the store
  binds `starts_at`: the conversion throws `DateTimeException`. From
  the second, `Schedule.every` with 14 days computes 2026-12-20 06:00,
  which binds; with an interval of a millisecond the division
  overflows with `ArithmeticException`.
- **Anchors outside the range of the column.** An anchor in the year
  300000 is refused at the write with `timestamp out of range`. One in
  the year -5000 is sent by the driver as `-infinity`. `Instant.MAX`
  throws `DateTimeException` at the bind.
- **An instant with nanoseconds comes back rounded to microseconds**:
  `03:00:00.123456789` bound as the store binds an instant is read as
  `03:00:00.123457`.

Tried as arithmetic, on the rule of this decision written as a
function, since the rule does not exist yet: the cases under "The next
start" and "Two clocks" below. Not run: two queues with differing
clocks, and anything on the in-memory store.

Derived, not measured: the drift of `afterEnd` above, which is the
arithmetic of the rule as read from the code.

## Decision

A third rule: **an interval and an anchor**. Cycles start at `anchor +
n * every`, the first of them at the anchor. The table gets a nullable
column `anchor`; a row with `every` and an anchor follows the new
rule, a row with `every` alone stays "so long after the end". The next
start is computed as for `cron`: the first time on the grid after the
later of the queue's clock and the start the last cycle was planned
for. Everything else ADR 0059 decided holds for the rule unchanged.

```kotlin
pendenz.cycles.setRecurrence(
    scanRepositories,
    CycleRecurrence.atInterval(Duration.ofDays(14), anchor = Instant.parse("2027-01-04T03:00:00Z")),
)
```

```sql
INSERT INTO pendenz_cycle_recurrence (task_type, every, anchor)
VALUES ('scan-repositories', interval '14 days', '2027-01-04 03:00+00');

-- From "14 days after the end" to "every 14 days from that Monday", and back:
UPDATE pendenz_cycle_recurrence SET anchor = '2027-01-04 03:00+00' WHERE task_type = 'scan-repositories';
UPDATE pendenz_cycle_recurrence SET anchor = NULL WHERE task_type = 'scan-repositories';
```

### The column

- **`anchor`, nullable `timestamptz`**, in `CycleRecurrenceColumns` as
  `anchor` with that default name, mapped as the other columns
  (principle 2).
- **Which rule a row holds** is told by the columns that are filled,
  as today:

  | `every` | `anchor` | `cron` | Rule |
  |---|---|---|---|
  | set | null | null | so long after the end (`afterEnd`) |
  | set | set | null | at the anchor and every interval after it (`atInterval`) |
  | null | null | set | at the fire times of the expression (`cron`) |

- The generated table gets one more check: **an anchor only beside an
  `every`, and a finite one**. The checks on `every` hold for both
  rules that use it: at least a millisecond, no months or years.
- `PostgresDdl.createCycleRecurrenceTable` generates the column and
  the check.
- **The schema check** reports a table without the column as an error,
  because `CycleRecurrenceColumns.all` contains it (ADR 0037), and an
  `anchor` that is `timestamp without time zone` as a warning, as it
  does for the time columns of the other tables.
- **The recurrence table has not been part of a release.** A
  deployment that created it from a build of the main branch adds the
  column with the statement measured above, **before the build with
  this decision is deployed**: the build before it runs on the table
  with the column (measured). No anchor is set while a build from
  before this decision still runs; its `setRecurrence` leaves or is
  refused over an anchor it does not know (measured). The changelog
  entry of the table names the statement and the order.

### The rule

- In code the rule is **`CycleRecurrence.atInterval(interval,
  anchor)`**, the class `CycleRecurrence.AtInterval` with `interval`
  and `anchor`. It refuses an interval below a millisecond, as
  `afterEnd` does.
- **The name is not `every`.** In the table `every` alone is "so long
  after the end", and `AfterEnd` has the property `every`. A rule
  `CycleRecurrence.every(14 days)` would read as the row `every =
  interval '14 days'` and be the other rule.
- **The anchor is required.** `Schedule.every` defaults to the epoch,
  which suits an interval that divides a day: on the hour, at
  midnight UTC. For seven or fourteen days it gives Thursdays at 00:00
  UTC (measured), and the row would show 1970 beside the rule that no
  cycle starts before the anchor.
- **The anchor is cut to whole microseconds** by `atInterval(...)`,
  which is what the column holds; the driver would round (measured).
  Both stores so return what was set, and an anchor that was written
  with SQL is read as the row holds it.
- **An anchor the column cannot hold** fails the write that carries
  it, as any value does that a column refuses: with the database's
  message beyond the year 294276, with the check for a date before
  4713 BC, which the driver sends as `-infinity`, and with a
  `DateTimeException` at the far ends of `Instant` (measured). The
  in-memory store keeps every anchor. The core checks no range: the
  bounds are those of a column type.
- **The length is fixed.** A day counts as 24 hours, as ADR 0059
  decided for `every`. The rule has no zone: a grid anchored at 03:00
  local time starts at 04:00 local time while daylight saving holds
  (measured above). A weekly run at a local time of day is a `cron`.
- **No cycle starts before the anchor.** A row whose anchor lies in
  the future gets one planned cycle for the anchor. This differs from
  `Schedule.every`, whose grid also reaches back from the anchor
  (measured above): there the anchor only sets the phase, here an
  operator writes a date into a row and reads the next run from it.

### The next start

With `after` as the later of the queue's clock and the `starts_at` of
the cycle the recurrence created last, and the clock alone when there
is no such cycle or its `starts_at` is null:

- the anchor, when it lies after `after`;
- otherwise the first `anchor + n * every` that lies after `after`.

This is the computation of `cron` with another schedule, and so the
rules of ADR 0059 for `cron` hold:

- **The first cycle** is planned for the first time on the grid after
  the clock. It is not due at once, as the first cycle of `afterEnd`
  is. A row that is first read by a pass whose clock is the anchor to
  the microsecond, or later, gets its first cycle one interval after
  the anchor: "after" excludes the time itself, as it has to for the
  cycle after one that was called off.
- **The length of a run does not move the next one.** A cycle planned
  for January 4 at 03:00 that ends at 06:00 is followed by one for
  January 18 at 03:00.
- **Calling off the planned cycle skips one run**: the next is planned
  for the time on the grid after the one that was called off, on the
  grid as the row holds it then.
- **Nothing is caught up.** After a downtime one cycle runs, late, and
  the next is planned for the first time on the grid after the pass
  that plans it.
- **A planned cycle that `cycles.replan` moved** keeps what it was
  given. One that was moved to start earlier is followed by a cycle
  for the time on the grid it was first planned for.

### Two clocks

- **No time on the grid is planned twice.** The lock of the row lets
  one queue plan (ADR 0059), and a queue whose clock lies before the
  start of the last cycle counts from that start.
- **A time on the grid that lies between two clocks is run or skipped
  by which queue plans.** Hourly grid, the cycle for 10:00 has ended,
  queue A ten seconds ahead of queue B: A at its 11:00:05 plans 12:00,
  B at its 10:59:55 plans 11:00. With an interval below the difference
  of the clocks the two plan different times throughout, still one
  cycle at a time.

### One cycle at a time

- The planned cycle names the last cycle of the recurrence as its
  predecessor with `PredecessorEnd.ANY`, and nothing is planned while
  a cycle of the recurrence is `PLANNED`, `ACTIVE` or `PAUSED`, both
  as ADR 0059 decided for every rule.
- **A run that is longer than the interval skips the times it runs
  over.** A cycle of an hourly grid that starts at 10:00 and ends at
  11:20 is followed by one for 12:00; there is no cycle for 11:00.
- **A run that ends shortly before a time on the grid is followed at
  that time.** The rule keeps no distance between an end and the next
  start. That includes a cycle that ran late after a downtime: it can
  end minutes before the next time on the grid.
- An interval shorter than `WorkerOptions.cycleInterval` gives one
  cycle per pass at most, each planned for a time that the next pass
  finds in the past.

### Changing the rule

- `cycles.setRecurrence`, `Builder.cycleRecurrence` and
  `cycles.recurrences()` take and return the rule as they do the other
  two. `CycleRecurrenceSetting` gets the property `anchor`, and its
  `recurrence()` returns `AtInterval` for a row with `every` and an
  anchor.
- **`setRecurrence` writes the anchor with every rule**, in the insert
  and in the update of a row that exists: an `afterEnd` or a `cron`
  set over a row with an anchor clears it. `seedRecurrence` inserts
  the anchor.
- With SQL, setting or clearing `anchor` changes the rule of a row
  with `every`; changing `every` beside an anchor changes the distance
  and keeps the anchor. **A row that is changed to a `cron` gets
  `anchor = NULL` in the same statement**; the generated check refuses
  the `UPDATE` otherwise (measured), and the recipe says so.
- A change holds from the next cycle that is planned, as ADR 0059
  decided. The planned cycle stays; `cycles.replan` moves it.
- **Moving the anchor moves the whole series.** An anchor set to a
  later date holds the series until that date, once the planned cycle
  has run or was called off. A cycle that is called off after the
  anchor was moved is followed by one on the new grid, which can lie
  on the same day.

### When planning fails

- A row with a `cron` and an anchor, in a table without the check, is
  a row no rule can be read from: `recurrence()` throws for it, the
  type gets no cycle in the pass, the other rows are planned, and the
  pass logs as ADR 0059 and ADR 0065 decided. Nothing is added to
  that path.
- **An anchor `infinity` in a table without the check plans nothing.**
  The driver returns a date for it, the start computed from it cannot
  be bound (measured), and the type is among those the pass could not
  plan for, with the others planned and the same log.
- **An anchor `-infinity` in such a table is not found.** The grid has
  a phase nobody chose; with an interval of a few milliseconds the
  computation overflows and the type fails as above (measured for one
  millisecond).
- **A table without the column** fails `setRecurrence`,
  `seedRecurrence`, `cycles.recurrences()` and the read of a row under
  its lock. A queue that declares a recurrence on its builder seeds
  when a worker starts and at `runPending`, which then throw: **that
  queue runs no task until the column exists**. `runMaintenance` logs
  the seed and goes on, and its pass plans for no recurrence. A queue
  without a declared recurrence runs its tasks and plans no cycle of a
  recurrence. The schema check reports the column.

### The in-memory store

- `InMemoryCycleRecurrenceStore` keeps the setting with its anchor.
  The rule adds no lock and no transaction, so the store promises for
  it what it promises for `cron`: two threads that run the pass plan
  one cycle, under the one lock of the store.
- The in-memory store has no check constraint and no column type. A
  row that `setRecurrence` writes comes from `CycleRecurrence`, which
  builds no row the checks on the rule would refuse; an anchor outside
  the range of `timestamptz` is kept.

### What stays as it is

- **`afterEnd` and `cron`**, their rows and their computation. A row
  that exists has a null anchor and keeps its rule.
- **One rule per type**, no end date, no calendar of exceptions (ADR
  0059).
- **The pass**: where it plans, the lock of the row, the read of the
  types to plan for, the listener's event, the log. The planning of a
  type runs the same statements as for `cron`; the two that read a row
  return one more column.
- **Cycles by hand and cycles a handler starts** count as ADR 0059
  left them.
- **Retention can remove the skip.** A planned cycle that was called
  off and that retention removes before the next pass is planned again
  for the same time, as for `cron`.
- **Inside the difference of two clocks the wrong ended cycle can
  count as the last one** (ADR 0059, the note on the review of the
  implementation): ended cycles are ordered by `created_at`, which
  comes from the clock of the queue that planned. A time that was
  called off can then be planned again, as for `cron`. Derived from
  that note, not run.
- **A recurrence does not wait for the successors of its last cycle**
  (ADR 0067). With a short interval the next cycle of the first type
  can start while the chain behind the last one still runs.
- **Recurring tasks** and `Schedule.every`, including its default
  anchor and its grid that reaches back from the anchor.
- The time is the queue's clock (ADR 0027, ADR 0058).

### Tests

- Unit: `CycleRecurrence.atInterval` refuses a zero and a negative
  interval and one below a millisecond; it cuts an anchor with
  nanoseconds to microseconds; two rules with the same interval and
  anchor are equal. `CycleRecurrenceSetting.recurrence()` returns
  `AtInterval` for `every` with an anchor, `AfterEnd` for `every`
  alone, and throws for a `cron` with an anchor.
- Through the public API on the in-memory store, with a `MutableClock`
  and `runMaintenance`, the rule `atInterval(14 days, anchor = January
  4, 03:00)`:
  - set on December 19: one cycle is planned for January 4, 03:00, and
    it is not started on January 4 at 02:59;
  - first read by a pass a microsecond before the anchor: the cycle is
    planned for the anchor; by a pass at the anchor: for January 18;
  - set on January 10, without a cycle yet: the cycle is planned for
    January 18, 03:00, not due at once;
  - a cycle that starts at 03:00 and ends at 06:00 is followed by one
    for January 18, 03:00, where `afterEnd(14 days)` in the same
    situation plans 06:00;
  - the second cycle names the first as its predecessor with `ANY`;
  - a planned cycle that is called off is followed by one for the
    time on the grid after it, not for the same time; the cycle for
    the anchor called off before the anchor is followed by one for
    January 18;
  - after 30 days without a pass one cycle is due, and the cycle
    after it is planned for the first time on the grid after that
    pass;
  - a cycle that runs over two times on the grid is followed by one
    for the third (interval one hour: start 10:00, end 12:20, next
    13:00);
  - a cycle that ends at 02:59 is followed by one that starts at
    03:00;
  - a planned cycle that `cycles.replan` moved to an earlier time is
    followed by one for the time on the grid it was planned for;
  - two queues whose clocks are ten seconds apart plan no time on the
    grid twice over four passes;
  - an anchor changed to a later date leaves the planned cycle, and
    the cycle after it is planned for the new anchor;
  - an anchor moved by an hour and the planned cycle called off: the
    next is planned for the same day, an hour later;
  - a row changed from `atInterval` to `afterEnd` plans the next cycle
    from the end of the last one; a row changed from `afterEnd` to
    `atInterval` after a cycle has ended plans the next for the first
    time on the grid;
  - the recurrence switched off plans nothing, and a paused planned
    cycle holds the series, as for the other rules.
- In the contract test of the stores, against PostgreSQL and the
  in-memory store: set and list return the anchor; a seed inserts the
  anchor and does not overwrite that of a row that exists; the locked
  row carries the anchor; a row set with `afterEnd` has a null anchor;
  `afterEnd` and `cron` set over a row with an anchor leave a null
  anchor.
- End-to-end on PostgreSQL: a worker with a cycle interval of 50 ms
  and a grid of 300 ms plans, starts, finishes and plans again, and
  every `starts_at` is the anchor plus a multiple of 300 ms; the
  anchor set with SQL changes the rule from the next planned cycle; a
  table without the check with a row that has `cron` and an anchor,
  and with one whose anchor is `infinity`, plans for neither while the
  recurrence of another type is planned; on a table without the column
  a queue with a declared recurrence throws at `runPending`, and one
  without runs its task.
- DDL and schema check: the generated table refuses an anchor beside a
  `cron`, an anchor alone and an infinite anchor; it refuses the
  `UPDATE` to a `cron` that leaves the anchor and accepts the one that
  clears it; the generated table is accepted; a table without the
  column is reported as an error and one whose `anchor` is `timestamp
  without time zone` as a warning; the `ALTER TABLE` of the changelog
  on a table of the form before this decision is accepted.
- In Java: `CycleRecurrence.atInterval(Duration, Instant)` through
  `PendenzJava`, set and read back.
- Not tested: an anchor `-infinity` in a table without the check, and
  an anchor outside the range of the column.

## Rejected alternatives

- **Leave it and document the two ways.** Seven days is a `cron`
  today. Fourteen days, or any distance that is not a divisor of an
  hour, a day or a week, stays a handler that computes a time and
  calls `cycles.plan`, or an `afterEnd` that an operator corrects.
- **A cron syntax for distances**, such as a step that counts weeks.
  `Schedule.cron` reads the five fields of Vixie cron and no
  extension (ADR 0033); a field of its own would be a syntax no other
  tool reads, and it would still need a date to count from.
- **Count from the `starts_at` of the last cycle, without an anchor**:
  the next start is the last planned start plus `every`, stepped
  forward past the clock. No column is needed. The phase then lives in
  the cycle rows: `cycles.replan` of one cycle moves every cycle after
  it, and a recurrence whose last cycle retention has removed, or that
  was switched off for a while, starts on a new phase.
- **A column that names the rule**, `rule` with three values. The row
  would say twice which rule it holds, and a further check would have
  to tie the name to the columns that are filled. Today `every` and
  `cron` are told apart by which of them is set.
- **A second interval column for the grid**, beside `every`. Two
  columns of the same type with the checks "exactly one of three" and
  "an anchor only beside the second"; changing a row from one rule to
  the other moves a value between columns.
- **A null anchor that means the epoch**, with the rule named
  elsewhere. See the two before.
- **A zone beside the anchor**, so that an interval of whole days
  keeps the local time of day. It needs a second way of counting,
  dates in a zone for whole days and a duration otherwise, and a rule
  for an interval of 36 hours. The check refuses a zone beside
  `every` today, so allowing it later breaks no row.
- **Start on the grid while the last cycle still runs.** Cycles of one
  recurrence would overlap over the same stock. ADR 0059 decided one
  planned cycle ahead and the last cycle as predecessor; a rule that
  plans beside an open cycle needs a second planned cycle and a bound
  on how many may be open.
- **Catch up the times a long run or a downtime passed.** Rejected in
  ADR 0033 and ADR 0059 for the same reason: the runs would follow
  each other over the same stock.
- **Take the time on the grid by the clock of the database**, so that
  two queues agree on a time between their clocks. ADR 0027 and ADR
  0058 decided that the queue's clock is the time source.
- **A range check on the anchor in `atInterval`.** It would write the
  bounds of PostgreSQL's `timestamptz` into the core, where another
  dialect has others.
- **A grid that reaches back from the anchor**, as `Schedule.every`
  has it. See the open decisions.

## Consequences

- An application says "every fourteen days from this Monday at three"
  with one row, and the length of a run no longer moves the next one.
  An operator moves the series with one `UPDATE` of the anchor.
- **A deployment with the recurrence table adds a column and a check,
  before it deploys the build.** Without the column a queue with a
  declared recurrence runs no task, any other queue plans for no
  recurrence, and the schema check reports an error. While builds
  from before and after this decision run side by side, no anchor is
  set. The table is in no release, so this concerns builds of the main
  branch.
- **An `UPDATE` that changes a row with an anchor to a `cron` has to
  clear the anchor.** The recipe that does this today is refused on
  such a row until it is changed.
- A table created by an application's own DDL without the check
  accepts an anchor beside a `cron` and an anchor `infinity`, which
  plan nothing and are logged, and an anchor `-infinity`, which is
  not found.
- The rule skips the times a run takes longer than, and keeps no
  distance between a late end and the next start. An interval below
  the `cycleInterval` of the workers gives one cycle per pass at most.
- A time on the grid between the clocks of two queues is run or
  skipped by which of them plans; no time is planned twice.
- A row first read at its anchor or later starts one interval after
  the anchor at the earliest.
- The local time of day moves by an hour with daylight saving. Days
  are 24 hours.
- An anchor is kept to the microsecond. One that the column cannot
  hold fails the write; the in-memory store keeps it.
- No cycle before the anchor: `CycleRecurrence.atInterval` and
  `Schedule.every` differ there and in the name, and the documents say
  so at both.
- The path without a fault costs one more column in the two statements
  that read a recurrence row. No statement, transaction, lock or log
  line is added.
- Public API added: `CycleRecurrence.atInterval` and
  `CycleRecurrence.AtInterval`, `CycleRecurrenceColumns.anchor`,
  `CycleRecurrenceSetting.anchor`.
- Public API changed, all of it unreleased: the constructors of
  `CycleRecurrenceColumns` and `CycleRecurrenceSetting` take the
  anchor; `CycleRecurrenceSql.setRecurrence` and `seedRecurrence` bind
  the anchor as a sixth value, `setRecurrence` also updates it, and
  the statements that return rows return the column.
- A dialect of an application that has the five-value statements fails
  at the first write of a recurrence, with the driver's message about
  the number of parameters. **A `CycleRecurrenceStore` of an
  application that does not keep the anchor turns the rule into
  `afterEnd` without a message**; the interface cannot tell. Both were
  written against a build of the main branch.
- `sealed interface CycleRecurrence` gains a class: a `when` of an
  application over its two classes no longer compiles as exhaustive.
- Documents: concepts (the three rules, the difference to
  `Schedule.every`), the guide (the table with the column), the SQL
  recipes (set, move and clear an anchor; `anchor = NULL` in the
  recipe that changes a row to a `cron`; the anchor among the columns
  of "Which recurrences have no cycle ahead?"), `docs/java.md`, the
  changelog (the rule, and the `ALTER TABLE` with its order at the
  entry of the table), a note in ADR 0059.

## Decisions taken with the acceptance (2026-12-19)

All as proposed.

1. A row holds the rule as an `anchor` beside `every`.
2. No cycle starts before the anchor; the first cycle is the anchor's.
3. The next start is counted as for `cron`, from the later of the
   clock and the planned start of the last cycle: a cancel skips one
   run and nothing is caught up.
4. Cycles of the recurrence do not overlap: the last cycle is the
   predecessor, and a long run skips times.
5. The first cycle is planned for the first time on the grid after the
   clock, so a row first read at its anchor starts an interval later.
6. A day is 24 hours; the rule has no zone.
7. The anchor is required in code.
8. The names are `CycleRecurrence.atInterval(interval, anchor)`, the
   class `AtInterval` and the column `anchor`.
9. The check of the generated table refuses an infinite anchor; a
   table without the check is not guarded in code.
10. `CycleRecurrence.atInterval` cuts the anchor to microseconds.

## Noted during implementation

Decided without asking:

- **The anchor is the last constructor parameter, with a default**, of
  `CycleRecurrenceSetting` (null) and of `CycleRecurrenceColumns`
  (`"anchor"`). The constructors without it stay as overloads, so the
  consequence "the constructors take the anchor" is an addition and no
  break. In `CycleRecurrenceSetting` the anchor so stands behind
  `everyByCalendar`, not beside `every`.
- **`CycleRecurrence.AtInterval` cuts the anchor itself**, not only
  the function `atInterval`: a rule read from a row and one built in
  code are equal. It holds a `Schedule.every` for the grid and answers
  the anchor while that lies ahead.
- **`nextStart` computes "the later of the clock and the last planned
  start" once**, for `cron` and `atInterval`; `cron` is unchanged by
  it.
- **`CycleRecurrenceSetting.recurrence()` names the anchor** when a
  row has one beside a cron expression.
- **The tests of the rule have a class of their own**,
  `RecurringCycleAtIntervalTest`, beside `RecurringCycleTest`, which
  has 859 lines; on PostgreSQL they are the group `AtAFixedInterval`
  of `RecurringCycleEndToEndTest`.
- **The guide carries the `ALTER TABLE` and the order of the
  rollout**, in addition to the changelog the decision names.
- No module but the core changed: the Java facade, the starter, the
  metrics and the MCP server pass a `CycleRecurrence` through or do
  not see it. `pendenz-core-java` got two tests.

Deviations from the list of tests:

- "`afterEnd(14 days)` in the same situation plans 06:00" is the test
  of a rule changed to `afterEnd` before the cycle ends at 06:00.
- "Two queues whose clocks are ten seconds apart plan no time twice
  over four passes" runs over four hours with both queues passing in
  each. Two further tests show a time on the grid between the clocks,
  planned by the queue behind and skipped by the one ahead, each with
  one queue.
- The table "of the form before this decision" is the generated table
  with the column dropped, which drops its check with it.
- Not tested, as decided: an anchor `-infinity` in a table without
  the check, and an anchor outside the range of the column.

The counter-check, run twice on 2026-12-19 against the changed code:

- With the anchor not guarded and not cut, `setRecurrence` not
  updating it and the schema check not reading its type, 14 of the 340
  tests around recurrences and the schema check failed.
- With the rule counting like `afterEnd`, 21 of the 82 tests of the
  two classes above failed.
- New tests that passed in both runs show what the rule shares with
  the others or what its class holds: the predecessor with `ANY`, a
  paused planned cycle, a recurrence switched off, the start at the
  anchor of a cycle that is planned, the listed anchor, the refused
  intervals, equality, the rows the generated table refuses and
  accepts, the queue on a table without the column, and "no time on
  the grid twice" for two clocks, which the lock of the row and the
  open cycle keep also for a rule that counts otherwise.

## Noted in the review of the implementation (2026-12-19)

The review was run by a reader who had not written the code. It found
no place where the main code differs from the decision.

Found and fixed:

- **The end-to-end test of the grid could fail without a fault.** It
  counted the cycles and their distinct start times in two statements
  while the worker went on planning. It is one statement now. Read,
  not reproduced.
- **No test carried the rule "a queue whose clock lies before the
  start of the last cycle counts from that start".** In the test with
  two queues the one behind always planned. With the rule changed to
  count from the clock alone, that test stayed green and a time on the
  grid was planned twice. A test now lets the queue ahead start the
  cycle for 11:00 and the queue behind finish it and plan: the next is
  for 12:00.
- **The interval was not cut to what a row holds.** A rule with 1.5 ms
  came back as 1 ms from PostgreSQL and as 1.5 ms from the in-memory
  store. `AtInterval` and `AfterEnd` now cut the interval to whole
  milliseconds, as `AtInterval` cuts the anchor to microseconds. This
  changes `afterEnd` of ADR 0059, which is unreleased as well.
- **"The documents say so at both" held at one side.** The KDoc of
  `Schedule.every` and the section on recurring tasks in the concepts
  now name the difference to `atInterval`.
- KDoc: `CycleRecurrenceStore.setRecurrence` says that every value of
  the setting is written and a null anchor clears the anchor of the
  row, which is what a store of an application has to keep;
  `PostgresDdl.createCycleRecurrenceTable` and four places that named
  ADR 0059 alone follow.
- The concepts said what retention does to a called-off cycle for
  `afterEnd` only; `cron` and `atInterval` are named now.
- Tests: the act of three tests sat in a helper; five end-to-end tests
  carried one label; a bound was read through a getter. Tests added
  for a worker and `runMaintenance` on a table without the column, an
  anchor with microseconds in the contract test of both stores,
  retention that removes a called-off cycle, and an interval below the
  distance of two passes.

Run against the code with the two changes taken back, five tests
failed: the one for the queue behind, the two for the cut interval,
and the two for a cycle that was called off.

Documented as a limit:

- **After a cancel, a changed rule counts from the time that was
  called off, also when the old rule set that time.** A `cron` cycle
  for 03:00 the next morning that is called off at noon and followed
  by a change to `atInterval` with an hour gives the next cycle at
  03:30 the next morning, with no run for fifteen hours. A cycle of a
  fourteen-day grid that `cycles.replan` moved from January 4 to
  February 20 and that is then called off is followed by one for
  March 1; January 18, February 1 and February 15 are not planned.
  "Skips one run" in this decision holds for a rule that did not
  change and a cycle that was not moved. The code follows the wording
  "after the one that was called off, on the grid as the row holds it
  then", and ADR 0059 has the same for a `cron` changed to another.
  Both cases were run on the in-memory store in the review. The
  concepts say it, and that `cycles.plan` starts a cycle sooner.

Left as it is:

- The synthetic constructors of `CycleRecurrenceSetting` and
  `CycleRecurrenceColumns` that carry the defaults changed their
  signature. Kotlin code that was compiled against a build of the main
  branch from before this decision and uses a default is compiled
  again. Java code and source are not affected, and version 0.5.0 has
  neither class.
- An interval beyond what `Duration.toMillis` holds throws
  `ArithmeticException` and not `IllegalArgumentException`, in
  `afterEnd` as in `atInterval`.
- Not checked: that each commit builds alone, two queues with
  differing system clocks on PostgreSQL, and `REPEATABLE READ` of an
  application's `ConnectionProvider`, which ADR 0059 left open.

Note of 2026-12-22: [ADR 0073](0073-the-default-names-of-the-schema.md) renames the
column `every` of the recurrence table to `interval`, and the names in
the code that carry it.

Note of 2026-12-26: `REPEATABLE READ` is checked now, see the note of
that day in [ADR 0059](0059-recurring-cycles.md).
