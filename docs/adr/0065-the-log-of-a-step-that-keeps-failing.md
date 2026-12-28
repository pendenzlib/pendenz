# The log of a step that keeps failing

- Status: accepted
- Date: 2026-12-14

## Context

A worker repeats steps for as long as it runs: the poll, the wait for
work, the parts of the maintenance sweep and the parts of the pass for
cycles. Each of them catches what it throws, logs it and goes on at
its interval, so that a worker outlives a fault of the database:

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

Read from the code: the places above, and that the core limits a
repeated entry in three places today, each for its own case:
`Promotion.setAside` logs the first refusal of a row with its stack
trace and later ones without, `Promotion.logFailedPoll` writes the
trace of a statement timeout once per time aside, and `ClockWatch`
warns once when the clocks drift apart and writes one line when they
agree again. A fifth repeated step, the comparison of the clocks, logs
its failure at `DEBUG` and is not a subject here.

### Measured before the decision

2026-12-14, a throwaway test that is not kept: a queue with one task
type on a `DataSource` that throws an `SQLException` with SQL state
`57P03` for every connection, one worker for 12 seconds, the entries
of the loggers of the core counted with a list appender of Logback.

| Options | Entries | `could not poll` | `maintenance failed at` | Others | Lines of stack traces |
|---|---|---|---|---|---|
| defaults | 27 | 24 | 0 | 3 | 300 |
| `maintenanceInterval` 1 s | 49 | 24 | 11 | 14 | 564 |

The others are the start and the stop of the worker and the
comparison of the clocks at `DEBUG`, once in the first row and twelve
times in the second.

The 24 entries are one per poll interval: two a second, 7,200 an hour
(derived). The stack traces here are those of a proxy that throws at
once, about 12 lines each; a test bench against PostgreSQL with the
JDBC driver in the trace counted 537 lines for the same 24 entries on
2026-12-12.

Not measured: a worker with schedules, cycles and several task types,
which adds parts and with them entries per sweep; a database that
answers and refuses writes, see "What stays as it is"; a connection
pool in front of a database that restarts.

## Decision

Each step writes its entry for a failure at most once per
`WorkerOptions.failureLogInterval`, one minute by default. Failures in
between are counted, and the next entry says how many there were.
When the step runs without a failure again and failures were left
out, one line says so. The entries keep their texts, their level and
their stack traces; the pace of the steps does not change.

```text
09:00:00.0 ERROR worker w1 could not poll, retrying after PT0.5S
           org.postgresql.util.PSQLException: the database system is starting up
               at ...
09:01:00.0 ERROR worker w1 could not poll, retrying after PT0.5S; 119 more
           failures since the entry before were not logged
           org.postgresql.util.PSQLException: the database system is starting up
               at ...
09:01:05.5 INFO  worker w1 polls again; 10 failures since the last entry
           were not logged
```

### What a step is

- **The poll** of a worker, and **its wait for work**: one step each.
- **Each part of the maintenance sweep** by the name it is logged
  with today: the check of a schedule by its name, the three
  clean-ups, the retention of a task type by its name; and the entry
  of the sweep as a whole.
- **Each part of the pass for cycles**: finishing cycles, planning
  for the recurrences, reading the planned cycles that are due; and
  the two entries that sum up a pass: the starts that failed, and the
  recurrences that could not be planned for.
- The state of a step is the time of its last entry and the number
  of failures since. It is kept per worker and step, by the object
  that runs the step. The number of steps is fixed by the
  configuration of the queue: its schedules, its task types and
  eleven more.

### The entry of a failure

- **A failure of a step that has no entry within the last
  `failureLogInterval` is logged**: today's text at `ERROR` with the
  exception of this failure and its stack trace. When failures were
  left out since the entry before, the text ends with their number.
- **A failure within the interval is counted and not logged.**
- Nothing is compared: not the class of the exception, not its
  message. A fault that turns into another one within the interval
  shows with the next entry, at most one interval later, with the
  exception of that moment.
- For the starts of due cycles and the planning for recurrences the
  entry is today's: how many failed in this pass, the first of them
  and its exception.
- **The interval is measured in elapsed time**, as the pauses between
  the steps are, and not with the queue's `Clock`: a queue whose
  clock stands still, in a test of an application, would otherwise
  log the first failure and no other.

### When the step runs without a failure again

- The first run of a step without a failure, when failures were left
  out since its last entry, writes one line at `INFO`: the step and
  that number. The number is then zero; the time of the last entry
  stays.
- A run without a failure after an entry that left nothing out
  writes nothing.
- **The line says that this run did not fail**, not that the fault
  is over. For the starts of due cycles that is a pass in which no
  start failed, also one in which nothing was due or another worker
  held the row. A part that did not run, because the part before it
  in the pass threw, changes nothing in its state. A wait for work
  that ends because a handler ended is neither a failure nor a run
  without one.
- **A step that fails and runs in turn** writes at most one entry
  with a stack trace per interval, and one `INFO` line per turn.
  That is fewer lines than the entry with a stack trace per failure
  it writes today, and not fewer entries.

### The option

- **`WorkerOptions.failureLogInterval: Duration`**, one minute by
  default, from zero to one day, with its setter on the builder.
- **Zero logs every failure, as today**: no state, no count, no
  `INFO` line.
- `pendenz-spring-boot-starter`: the property
  `pendenz.worker.failure-log-interval` with its metadata.

### What stays as it is

- **The pace of the steps.** A worker polls at `pollInterval` while
  the poll fails. Slowing the poll down is a decision of its own, see
  the rejected alternatives.
- **Entries a poll writes before it gives up or repairs itself.** A
  poll that fails at the promotion logs `could not promote due tasks
  in its poll` at `WARN` with the exception and repairs itself by a
  pass of its own (ADR 0050); one that cannot record expired locks
  logs `could not record expired locks in its poll` the same way
  (ADR 0049). On a database that answers and refuses writes, with
  rows that are due, these are written at every poll, and this
  decision does not limit them. Whether it should is left open; the
  rule would fit, and it would change what the two ADRs decided.
- **Entries about one task or one row**: the outcome that cannot be
  written (ADR 0048), the lock that cannot be refreshed, the row
  that is set aside, a listener that throws. They are bounded by the
  task or have their own rule.
- **`runPending` and `runMaintenance`.** A poll that fails is thrown
  to the caller of `runPending`. Each call builds the objects that
  run its steps and keeps no state, so a part that fails is logged at
  every call, as is `the declared recurrences of cycles could not be
  inserted` of `runMaintenance`.
- **Several workers** log each for itself. Two workers started on one
  queue object carry the same worker id, as today, and their entries
  cannot be told apart.
- With the default intervals maintenance and the pass for cycles run
  once a minute and write what they write today. ADR 0057 and
  ADR 0059 decided one entry per pass for starts and recurrences that
  fail; with a `cycleInterval` below `failureLogInterval` it is now
  at most one per `failureLogInterval`.
- The listener hears nothing of a failed step, and no meter counts
  it, as today.
- Nothing is stored: the state is memory of the worker and is gone
  with it. A worker that stops while a step fails writes nothing
  more for it.

### Tests

Of the class that decides what is logged, with a time source of the
test:

- a first failure: logged, nothing left out;
- a failure one millisecond before the interval has passed: not
  logged; at the interval: logged, with the number left out;
- a run without a failure after failures were left out: the line
  with their number, once; a second such run: nothing;
- a run without a failure after an entry that left nothing out:
  nothing;
- failure, run, failure within the interval: the second failure is
  not logged, and the line after it carries one;
- two steps: each has its own state;
- the interval zero: every failure logged, no line for a run
  without one.

Of `WorkerOptions`: a negative interval and one above a day are
refused; zero and a day are taken.

Of a worker, with the entries of the core's loggers read through a
list appender, since the log is what this decision changes; the
interval is an option of the test:

- a worker on a data source that refuses every connection, with an
  interval longer than the test, after twenty polls: one entry
  `could not poll` with an exception;
- the same with an interval of 200 ms: a second entry with an
  exception whose text names the failures left out;
- the data source answers again: one line `polls again` with the
  number left out;
- the interval zero, after twenty polls: twenty entries;
- a worker whose retention fails at every sweep, sweeps every 20 ms,
  an interval longer than the test: one entry for that part, and the
  entry of another part that fails is written as well;
- a worker whose cycle source throws at every pass, the same way:
  one entry; the source answers: the `INFO` line;
- a `WakeUp` that throws at every wait: one entry;
- `runMaintenance` called twice against a failing part: two entries.

In `spring-boot`: the property reaches `WorkerOptions`. From Java:
the setter of the builder.

## Rejected alternatives

- **Compare failures**, and log a new kind in full at once: the same
  class of exception and the same SQL state count as the same
  failure, a stack trace once per kind, a short line in between. It
  was the first form of this draft. Not taken: a review found cases
  on both sides. A fault that alternates between two kinds, two hosts
  behind one address or a store that wraps one fault in two classes,
  is logged in full at every change; a timeout inside a store, an
  application's store that wraps everything in one class, and a pool
  that reports its exhaustion with the state of the last connection
  failure hide a new fault as a repeat. Each case needed a rule of
  its own, and the stack trace would be in the log once, which a
  rotation removes.
- **Slow the failing step down**, a growing wait between failed
  polls. Fewer entries and fewer connection attempts. Not taken here:
  it changes when a worker claims again after a fault has ended, and
  with it how long tasks wait, which is another decision than what
  the log says. It can be taken later.
- **An entry every N failures.** No time is needed. Not taken: the
  distance between entries would follow the pace of the step, two
  minutes for a poll and four hours for a sweep at N of 240.
- **A growing distance between the entries.** Not taken: a fixed
  distance lets an operator tell from the log whether the worker
  still runs.
- **A listener event or a meter for a failed step**, as the thing to
  alert on. Not taken here: it does not shorten the log, and it is
  public API of its own. It fits beside this decision.
- **One entry per sweep for a fault that hits every part.** Not
  taken: the parts fail alone by decision (ADR 0029), and which of
  them failed is what the entry is for.
- **A fixed interval without an option, or zero as the default.**
  Not taken: an application whose alerting counts entries needs the
  old behaviour, and zero gives it; a default of zero would leave
  every other application with today's log.
- **Leave it to the configuration of the logging framework**, a
  filter that drops repeated entries. Not taken: such a filter
  cannot say how many it dropped per step, nor write the line when
  the step runs again.
- **No line when the step runs again.** Not taken: the number of the
  failures after the last entry would be lost, and the end of a
  fault would show only as silence.

## Consequences

- A poll that fails for an hour leaves 60 entries with a stack trace
  where it leaves 7,200 today (derived from the intervals), and the
  count of the others.
- **An alert that counts `ERROR` entries per time sees fewer**: at
  most one per `failureLogInterval` and step, where a failing poll
  gives 120 a minute today. An alert on "more than ten a minute"
  falls silent with the upgrade. Zero restores the count; the
  changelog says so.
- An alert that matches the text of an entry still matches: the
  texts are today's, with the number added at the end.
- A fault that turns into another one shows in the log up to one
  interval late.
- An outage shorter than the interval leaves one entry and the line
  of the recovery.
- The line of the recovery is at `INFO`. With the loggers of the core
  at `WARN`, the end of a fault shows as the end of the entries.
- Entries per worker during an outage: one per step and interval.
  The steps grow with the schedules and the task types, each of
  which is a part of the sweep.
- A poll on a database that refuses writes still writes two `WARN`
  entries with stack traces per poll while rows are due.
- Memory: a time and a number per step that has failed once.
- The path without a fault costs one lookup per step and run.
- Tests of the core read the log, which no test does today, and
  Logback becomes a compile dependency of the core's tests.
- Public API: `WorkerOptions.failureLogInterval`, a parameter of its
  constructor and a setter of its builder; the property of the
  starter.
- Documents: the guide (the table of the worker options, and the
  sentences that say a worker logs every poll or once per interval),
  `docs/spring.md`, the changelog, and notes in ADR 0037, ADR 0049,
  ADR 0050, ADR 0057 and ADR 0059, which describe an entry per poll
  or per pass.

## Decisions taken with the acceptance (2026-12-14)

The maintainer took the proposals; each is the first choice named.

1. **The rule.** At most one entry per step and interval, with the
   number left out; a full entry per kind of failure and
   short lines in between; the stack trace once and a line per
   failure.
2. **Which steps.** The poll, the wait for work, the parts of
   maintenance and of the pass for cycles; the poll
   alone; also the two `WARN` entries of a poll that repairs itself.
3. **The time.** Elapsed time; the queue's `Clock`.
4. **The default.** One minute; zero, so that the rule is
   switched on by the application.
5. **The line when a step runs again.** At `INFO`, when failures were
   left out; always after a failure; none.
6. **The option.** `WorkerOptions.failureLogInterval` from zero to a
   day; a constant.
7. **The pace of a failing poll.** Unchanged; slowed
   down, as its own ADR.
8. **`runPending` and `runMaintenance`.** No state, every failure
   logged; state on the queue object.
9. **Tests that read the log.** A list appender of Logback in the
   tests of the core, for this decision; only the class
   that decides is tested, as ADR 0059 left its `ERROR` line
   untested.

## Noted during implementation (2026-12-14)

Deviations from the text:

- **The texts of the lines.** The entry of a failure ends with `; N
  more failure(s) since the entry before were not logged`, and the
  line of a run without a failure with `N failure(s) since the last
  entry were not logged`, after `worker w1 polls again`, `worker w1
  waits for work again`, `maintenance runs again at <part>`, `the
  pass for cycles runs again at <part>`, `no start of a planned cycle
  failed in this pass` and `no recurrence of cycles failed in this
  pass`. The example in the decision shows the first two without
  "(s)".
- **The tests of a worker use a store, not a data source**: the
  in-memory store behind one whose transactions throw an
  `SQLException` while a switch is set. The switch lets the same
  store answer again, which a data source that refuses cannot.

Decided without asking:

- The class is `RepeatedFailures`, internal, in the root package,
  since the worker and the pass for cycles both use it. One object
  each for the claim loop, the maintenance and the pass for cycles of
  a worker; its two methods are synchronized.
- The bound of a day is a private constant of `WorkerOptions`;
  `DEFAULT_FAILURE_LOG_INTERVAL` is public like the other defaults.
- The state of a step is kept after it has run again: the time of
  its last entry bounds the next one.
- Logback moved from `testRuntimeOnly` to `testImplementation` in
  the core.

Counter-check, the tests of a worker with the interval fixed at zero
in the three places that build the class: six of eight failed. The
two that passed state today's behaviour: the interval zero, and
`runMaintenance` called twice.

Not written: a test of two workers, each with its own state, and one
of a wait for work that a handler's end cancels. Not measured: a
database that refuses writes while rows are due, and a connection
pool in front of a database that restarts.

## Noted in the review of the implementation (2026-12-14)

By the author of the implementation, against the criteria of the
project's review. A general review of the diff by readers who know
neither the decision nor the code has not run.

Nothing was found that differs from the decision. Checked and left:

- **Who reads and writes the state.** The claim loop and its wait
  share one object and run one after the other; the maintenance and
  the pass for cycles have one each. `runPending` and
  `runMaintenance` build their own.
- **The path without a fault**: one lookup under a lock per run of a
  step, in a map that is empty until a step has failed.
- **A part of a pass that sums up failures**, the starts and the
  plans for recurrences, reports them without throwing, so the part
  around it counts as run. Its own failures have their own step.
- **A commit in the middle** builds alone: the option has a default,
  and the starter passes it from the commit that adds the property.
- During the documentation commit a script emptied five older ADRs
  before appending their notes. They were restored from the commit
  before and the notes appended again; their diff is additions only.

## Noted in the general review (2026-12-15)

The general review of the diff, by a reader who knows neither the
decision nor the code, found nothing in this change.

Note of 2026-12-28: a worker repeats two further steps, the insert of the
limits and rates and that of the recurrences declared in code. They follow
the same rule until they have succeeded
([ADR 0086](0086-the-start-of-a-worker.md)).
