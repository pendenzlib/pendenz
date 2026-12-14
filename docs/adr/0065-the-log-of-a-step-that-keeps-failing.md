# The log of a step that keeps failing

- Status: proposed
- Date: 2026-12-14

## Context

A worker repeats four kinds of steps for as long as it runs: the poll,
the wait for work, the parts of the maintenance sweep and the parts of
the pass for cycles. Each of them catches what it throws, logs it and
goes on at its interval, so that a worker outlives a fault of the
database:

- `Worker.pollSafely`: `log.error("worker {} could not poll, retrying
  after {}", ..., e)`, then the next poll after `pollInterval`, 500 ms
  by default.
- `Worker.awaitWork`: `could not wait for work`, for a `WakeUp` that
  throws, at the same pace.
- `Maintenance.runRegularly` and `Maintenance.isolated`: `could not
  run maintenance` and `maintenance failed at {}`, once per part and
  sweep. The parts are the check of each schedule, three clean-ups and
  the retention of each task type.
- `CyclePass.isolated`, `CyclePass.startDue` and
  `RecurrencePlanning.run`: `the pass for cycles failed at {}`, `{}
  planned cycle(s) could not be started`, `{} recurrence(s) of cycles
  could not be planned for`, once per pass.

Every one of these entries is at `ERROR` and carries the exception
with its stack trace. A fault that lasts, a database that restarts, a
privilege that is missing, a cycle source that throws, writes the same
entry at every interval for as long as it lasts. The first entry says
what an operator needs; the following ones push it out of the log and
cost storage. A missing privilege on an optional table is such a
state: the guide says of it that the worker "logs every poll at
`ERROR`".

Read from the code: the places above, and that nothing in the core
keeps what was logged before, with two exceptions that concern single
rows or one comparison: `Promotion.setAside` logs the first refusal of
a row with its stack trace and later ones without, and
`ClockComparison` warns once when the clocks drift apart and writes
one line when they agree again.

### Measured before the decision

2026-12-14, a throwaway test that is not kept: a queue with one task
type on a `DataSource` that throws an `SQLException` with SQL state
`57P03` for every connection, one worker for 12 seconds, the entries
of the loggers of the core counted with a list appender of Logback.

| Options | Entries | Of them `could not poll` | `maintenance failed at` | Lines of stack traces |
|---|---|---|---|---|
| defaults | 27 | 24 | 0 | 300 |
| `maintenanceInterval` 1 s | 49 | 24 | 11 | 564 |

The 24 entries are one per poll interval: two a second, 7,200 an hour
(derived). The stack traces here are those of a proxy that throws at
once, about 12 lines each; a test bench against PostgreSQL with the
JDBC driver in the trace counted 537 lines for the same 24 entries on
2026-12-12. With the default maintenance interval of one minute the
sweep adds one entry per part and minute.

Not measured: the log of a worker with schedules, cycles and several
task types, which adds parts and with them entries per sweep.

## Decision

A step that fails is logged in full the first time. While it keeps
failing in the same way, the worker writes one line without a stack
trace at most once per `WorkerOptions.failureLogInterval`, one minute
by default, with the number of failures since the line before. When
the step succeeds again, one line says so. The pace of the steps does
not change.

```text
ERROR worker w1 could not poll, retrying after PT0.5S
      org.postgresql.util.PSQLException: the database system is starting up
          at ...
ERROR worker w1 still cannot poll: 119 more failures in PT1M, 120 since
      2026-12-14T09:00:00Z; the last: PSQLException: the database system is starting up
INFO  worker w1 polls again after 131 failures in PT1M5.5S
```

### What a step is

- **The poll** of a worker, and **its wait for work**: one step each.
- **Each part of the maintenance sweep** by the name it is logged
  with today: the check of a schedule by its name, the three
  clean-ups, the retention of a task type by its name; and the sweep
  as a whole, for what is thrown outside its parts.
- **Each part of the pass for cycles**: finishing cycles, planning
  for the recurrences, reading the planned cycles that are due; and
  two that fail by what they find: the starts of the due cycles of
  one pass, and the planning for the recurrences of one pass.
- The state is kept per worker and step. The number of steps is
  fixed by the configuration of the queue: its schedules and task
  types and eleven more.

### The first failure and the same failure

- A failure of a step that did not fail the time before is logged as
  today: `ERROR`, today's text, the exception with its stack trace.
- **Two failures of a step are the same** when the outermost
  exception has the same class and what the database reported has
  the same SQL state: the innermost `SQLException` among the causes,
  as `RefusedWrite.reported` finds it; no state when there is none.
  The message is not compared: it can carry a time, an address or a
  row.
- **A failure that is not the same as the one before** is logged in
  full like a first one, and the count starts again. A fault that
  changes its face, from "connection refused" to "the database system
  is starting up" to "permission denied", so leaves one full entry
  per face.
- For the starts of due cycles and the planning for recurrences the
  failure compared is the first of the pass, the one today's entry
  carries.

### While it lasts

- A failure that is the same as the one before is counted and not
  logged, until `failureLogInterval` has passed since the last entry
  of that step. The failure that comes then writes one line at
  `ERROR` without a stack trace: the text of the step with "still",
  the number of failures since the line before, the number and the
  time since the first, and class and message of what the database
  reported for the last one.
- The time is the queue's `Clock`.
- **A step whose own interval is not shorter than
  `failureLogInterval`** writes that line at every failure: with the
  defaults the maintenance sweep and the pass for cycles, once a
  minute per part. What changes for them is the stack trace, which
  only the first entry has.
- **The stack trace is not repeated.** An operator who finds a "still"
  line finds the time of the first failure in it and the full entry
  at that time.
- `failureLogInterval` zero logs every failure in full, as today.

### When the step succeeds again

- The first success of a step after a failure writes one line at
  `INFO`: the step, the number of failures and the time since the
  first.
- For the starts of due cycles a success is a pass in which no start
  failed, also one that found nothing due.
- The state of the step is dropped with that line.
- A worker that stops while a step fails writes nothing more for it.

### The option

- **`WorkerOptions.failureLogInterval: Duration`**, one minute by
  default, zero or more, with its setter on the builder.
- `pendenz-spring-boot-starter`: the property
  `pendenz.worker.failure-log-interval` with its metadata.

### What stays as it is

- **The pace of the steps.** A worker polls at `pollInterval` while
  the poll fails. Slowing the poll down is a decision of its own, see
  the rejected alternatives.
- **`runPending` and `runMaintenance`.** A poll that fails is thrown
  to the caller of `runPending`. Each call builds its worker and
  keeps no state, so a part of a sweep that fails is logged in full
  at every call, as today.
- **Several workers** log each for itself: a fault of the database
  leaves one full entry and one line a minute per worker and step.
- **Entries about one task or one row**: the outcome that cannot be
  written (ADR 0048), the lock that cannot be refreshed, the row
  that cannot be promoted (ADR 0050), the expired lock that cannot be
  recorded (ADR 0049), a listener that throws. They are bounded by
  the task or have their own rule.
- The levels of today's entries, and their texts for a first
  failure.
- The listener hears nothing of a failed step, as today.
- Nothing is stored: the state is memory of the worker and is gone
  with it.

### Tests

Of the class that decides what is logged, with a clock of the test:

- a first failure: in full;
- the same failure again within the interval: nothing; at the
  interval and one millisecond before it: a line, nothing;
- the line carries the count since the line before and since the
  first;
- another class, and the same class with another SQL state: in full,
  the count starts again; the same class and state with another
  message: counted;
- an exception of a store that wraps the `SQLException`: the state
  is found among the causes;
- a success after failures: the line of the recovery with the count,
  once; a success without a failure before: nothing;
- two steps that fail: each has its own state;
- the interval zero: every failure in full.

Of a worker, with the entries of the core's loggers read through a
list appender, since the log is what this decision changes:

- a worker on a data source that refuses every connection, after
  twenty polls: one entry `could not poll` with an exception and no
  other entry of the poll;
- the clock of the queue moved by the interval: one line `still
  cannot poll` without an exception that carries the count;
- the data source answers again: one line `polls again`, and a later
  failure is logged in full;
- a maintenance sweep whose retention fails twice, the clock moved
  between them: the second entry has no exception;
- a pass for cycles whose source throws twice within the interval:
  one entry; the source answers: the line of the recovery;
- `runMaintenance` called twice against a failing part: two entries
  in full.

In `spring-boot`: the property reaches `WorkerOptions`. From Java:
the setter of the builder.

## Rejected alternatives

- **Slow the failing step down**, a growing wait between failed
  polls. Fewer entries and fewer connection attempts. Not taken here:
  it changes when a worker claims again after a fault has ended, and
  with it how long tasks wait, which is another decision than what
  the log says. It can be taken later; the rule of this ADR then
  counts fewer failures.
- **Every failure at `ERROR`, the stack trace only once.** No count
  and no interval. Not taken: 7,200 lines an hour for a poll that
  fails.
- **A growing distance between the lines**, doubled up to a bound.
  Fewer lines for a long fault. Not taken: a line a minute is 60 an
  hour, and a fixed distance lets an operator tell from the log alone
  whether the worker still runs.
- **Compare the message as well.** Not taken: the messages of the
  driver carry addresses and times, and those of the database values
  of rows; a fault would then seldom count as the same.
- **Any failure of a step counts as the same.** One state less. Not
  taken: a fault that turns into another, a restart of the database
  into a missing privilege, would leave no full entry of the second.
- **A fixed interval without an option.** Not taken: an application
  whose alerting counts entries, or that wants every stack trace,
  needs the old behaviour, and zero gives it.
- **Leave it to the configuration of the logging framework**, a
  filter that drops repeated entries. Not taken: such a filter
  compares the text, which is the same for every kind of failure of a
  step, and it cannot write the line of the recovery.
- **The lower level `WARN` for the lines in between.** Not taken: the
  step still fails, and an alert on `ERROR` entries should not fall
  silent while it does.

## Consequences

- A poll that fails for an hour leaves one full entry and 59 lines,
  where it leaves 7,200 full entries today (derived from the
  interval).
- **An alert that counts `ERROR` entries per time sees fewer**: at
  most one per `failureLogInterval` and step. Zero restores the
  count.
- The stack trace of a lasting fault is in the log once per worker
  and step. When the log is rotated before the fault ends, the lines
  that follow name the class and the message and not the trace.
- Maintenance and the pass for cycles write as many entries as
  today with the default intervals, without the stack trace after
  the first.
- A recovery is visible in the log, which it is not today.
- A fault that alternates between two kinds of failure is logged in
  full at every change.
- Memory: one entry per failing step, dropped when it succeeds.
- The path without a fault costs one lookup in an empty map per
  step.
- Public API: `WorkerOptions.failureLogInterval`, a parameter of its
  constructor and a setter of its builder; the property of the
  starter.
- Documents: the guide (the table of the worker options, "When a
  handler fails", the paragraphs that say a worker logs every poll at
  `ERROR`), `docs/spring.md`, the changelog, notes in ADR 0037 and
  ADR 0049, which describe the entry of every poll.

## Open decisions

Each with the proposal this draft follows.

1. **Which steps.** The poll, the wait for work, the parts of
   maintenance and of the pass for cycles (proposed); the poll
   alone.
2. **What the same failure is.** Class of the outermost exception
   and SQL state of what the database reported (proposed); any
   failure of the step; class, state and message.
3. **How often while it lasts.** One line per interval, one minute
   by default (proposed); a growing distance; nothing until the
   recovery.
4. **The stack trace.** Once per kind of failure (proposed); again
   every hour.
5. **The level of the lines in between.** `ERROR` (proposed);
   `WARN`.
6. **The recovery.** One line at `INFO` (proposed); none.
7. **The option.** `WorkerOptions.failureLogInterval`, zero for
   today's behaviour (proposed); a constant.
8. **The pace of a failing poll.** Unchanged (proposed); slowed
   down, as its own ADR.
9. **`runPending` and `runMaintenance`.** No state, every failure in
   full (proposed); state on the queue object.
