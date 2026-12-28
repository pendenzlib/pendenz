# The health of a worker

- Status: accepted
- Date: 2026-12-26

## Context

An application on the Spring Boot starter runs a worker in its own
process ([ADR 0023](0023-spring-boot-starter.md)). The worker can stop
working while everything else in the process goes on: requests are
answered, the data source gives connections, and no task runs. Read from
the code, there are three ways to that state:

- **The worker ends.** `runWorker` writes the limits, rates and
  recurrences declared in code before the first poll; an insert that is
  refused ends it with the exception of the database. After that, the
  poll, the maintenance sweep, the pass for cycles and the comparison of
  the clocks catch every `Exception` and no `Error`, so an `Error` thrown
  in one of them ends the worker as well. It returns once its running
  handlers have ended: those that go on after `shutdownTimeout` are
  cancelled, and one that ignores that is waited for.
- **Every poll fails**, for example because a table was renamed or a
  privilege is missing. The worker goes on and logs an `ERROR` entry at
  most once per `failureLogInterval`
  ([ADR 0065](0065-the-log-of-a-step-that-keeps-failing.md)).
- **A poll does not return**, for example behind a table lock another
  session holds. Nothing fails, so nothing is logged.

Nothing in the public API tells these states from a worker that has
nothing to do. `Pendenz.startWorker` returns the coroutine's `Job`, which
says whether the worker has ended, and `WorkerHandle.isRunning` of the
Java facade says the same. The starter drops that job: its lifecycle bean
is running from `start` to `stop`, whatever became of the worker. The
gauge `pendenz.tasks.backlog.oldest`
([ADR 0022](0022-micrometer-module.md)) shows that tasks wait, not which
instance does not take them; its refresh reads the same database.

Spring Boot has a place for this. An application with the actuator
answers `/actuator/health` with the state of its parts, each supplied by
a `HealthIndicator` bean. Pendenz has none.

### Measured before the decision

2026-12-26, a throwaway test that is not kept: the starter on Spring Boot
4.0.9 and PostgreSQL 17, one task type with a declared resource limit.
A task was enqueued under each fault and read 4 seconds later.

| Fault | Startup | Lifecycle bean | Task | Log of Pendenz |
|---|---|---|---|---|
| the insert of the declared limit is refused by a trigger | succeeds | running | `PENDING` | nothing at `ERROR`; the stack trace of the coroutine's uncaught exception goes to `stderr` |
| the limit table is renamed while the worker runs | succeeded before | running | `PENDING` | one `ERROR`, `could not poll` |
| another session holds `LOCK TABLE` on the limit table | succeeded before | running | `PENDING` | nothing |

A second test on the same day had a claim strategy that throws a
`NoClassDefFoundError` while a handler runs. The worker logged
`stopping` and `stopped` at `INFO`, 4.5 seconds apart, the rest of the
handler's run; the error went to `stderr` alone, the lifecycle bean stayed
running and the next task stayed `PENDING`.

What Boot makes of the status of one part was measured with the
`SimpleStatusAggregator` and `SimpleHttpCodeStatusMapper` of 4.0.9 in
their defaults, each beside a part that is `UP`:

| Status of the part | Status of the whole | HTTP |
|---|---|---|
| `DOWN` | `DOWN` | 503 |
| `OUT_OF_SERVICE` | `OUT_OF_SERVICE` | 503 |
| `UNKNOWN` | `UP` | 200 |
| a status of its own, `DEGRADED` | `UP` | 200 |

Read in the documentation of Spring Boot 4.0, not run: the groups for
Kubernetes, `liveness` and `readiness`, contain no indicator but Boot's
own unless the application adds one; details are not shown by default.

Not measured: an `Error` in the sweep or in the pass for cycles, and an
application behind a load balancer.

## Decision

The core says of each running worker for how long it has been without a
successful poll although it tried. The starter reports the worker as
`DOWN` when that exceeds a tolerance and one poll interval, or when the
worker has ended by itself. Failed tasks and a long backlog are not part
of it.

### What a poll that is open is

A poll is **open** from its start until a poll succeeds. The time counts
from the start of the first poll since the last success, so it covers one
poll that does not return and a series of polls that fail. The start of
the worker counts as the start of its first poll: what `runWorker` writes
and checks before that is covered as well.

A worker is without an open poll while it

- waits for work, however long its `pollInterval`;
- runs as many handlers as its `parallelism` allows. It polls again when
  one of them ends, which can take as long as the execution timeout. "No
  poll for some time" is therefore no sign of a fault, and the decision
  does not use it;
- was stopped and waits for its running handlers (added in the review of
  the implementation).

The duration is elapsed time and not a difference of the queue's `Clock`,
as the interval of ADR 0065 is: a clock that is set must not
change what is reported.

### The state of a worker in the core

```kotlin
public class WorkerState(
    public val workerId: String,
    public val startedAt: Instant,
    public val pollInterval: Duration,
    /** The end of the last successful poll by the queue's clock; null before the first. */
    public val lastPollSucceededAt: Instant?,
    /** For how long a poll has been open; zero when none is. */
    public val openPollDuration: Duration,
)

public fun getWorkerStates(): List<WorkerState>   // on Pendenz and PendenzJava
```

- The list has one entry per worker that runs in this `Pendenz`, from the
  call of `runWorker` until it returns or throws. A worker that has ended
  is not in it, so the list does not grow with the workers that were
  started. An empty list means that no worker runs here.
- Every worker of a `Pendenz` has the same `workerId`; `startedAt` tells
  two of them apart.
- `runPending` starts no worker and is not in the list: its caller hears
  of a failure by the exception.
- The call sends no statement and takes no connection. It answers also
  while the database does not.
- A failed poll is not described: the exception is in the log.

An application without Spring builds its own check from this and from the
`Job` or `WorkerHandle` it holds.

### The indicator in the starter

A bean `pendenzHealthIndicator`, present when `spring-boot-health` is on
the classpath, `pendenz.worker.enabled` is not `false`, and Boot's own
switch `management.health.pendenz.enabled` is not `false`.

| Situation | Status | Detail `reason` |
|---|---|---|
| the worker has not been started yet, or the context stopped it | `UNKNOWN` | `not started`, `stopped` |
| the worker ended without being stopped | `DOWN` | `worker ended` |
| a worker of the queue has a poll open for longer than the tolerance and its `pollInterval` together | `DOWN` | `no successful poll` |
| otherwise | `UP` | none |

- The web server starts before the worker and stops after it
  (`WORKER_PHASE`). `UNKNOWN` keeps a normal start and a normal shutdown
  from being answered with 503.
- The tolerance is `pendenz.health.poll-tolerance`, one minute by default
  and at least 1 ms. It outlasts a short failover, and it is above the
  time a poll takes that repairs a promotion: 2.5 s was the longest
  measured for ADR 0050, beside one run of 34 s whose cause was not found.
- The `pollInterval` is added because a poll that failed is followed by
  the next one only after that interval. Without it, one failure of a
  worker that polls every ten minutes would be `DOWN` for nine of them.
- The details are the worker's id, the time of the last successful poll
  and the duration of the open one, of the worker whose poll has been open
  the longest when the queue has several. The message of an exception is not
  among them: the driver's can quote the values of a row, and the
  endpoint may be readable by more people than the log.
- A context that is stopped and started again starts a new worker, and
  the indicator reports that one: nothing of the worker before counts.
- An application that defines a bean of that name replaces it.

### A worker that ended is logged

The starter and `PendenzJava` log at `ERROR`, once, that a worker they
started has ended, with the exception. Today that exception reaches only
the handler for uncaught exceptions of the thread, which prints it; the
entry takes the place of that output. `Pendenz.startWorker` stays as it
is: the scope is the caller's, and so is the handler for what fails in
it. The worker is not started again.

### What stays as it is

- **Tasks do not change the status.** `FAILED` tasks, a long backlog, a
  blocked resource and rows the worker set aside
  ([ADR 0049](0049-an-expired-lock-that-cannot-be-recorded.md),
  [ADR 0050](0050-a-promotion-that-fails.md)) leave it `UP` as long as its
  polls succeed; metrics and alerts are for them. An instance that reports
  `DOWN` may be taken out of traffic, and a task that fails is no reason
  for that. At the bound of ADR 0050, 1 000 rows set aside for the
  promotion, a poll that fails at a further row is not repaired. The
  worker then claims nothing, and it is `DOWN` when that lasts.
- **The maintenance sweep and the pass for cycles** are not covered. A
  worker whose sweep fails with an `Exception` still runs tasks; the
  failure is in the log.
- **A worker that waits forever** is not recognised: a
  `WorkerWakeUpStrategy` of the application that never returns, or
  handlers that never end and hold every slot. Neither has an open poll.
- **A worker that ended by an `Error` outside a poll while a handler
  ignores its cancellation** is not recognised either: it waits for that
  handler and has no open poll.
- The groups `liveness` and `readiness` are not touched.
- A worker the application starts itself beside the starter's is checked
  for its open poll, since it is in the list; that it ended is not seen.

### Tests

In the core, on PostgreSQL unless noted:

- a worker with nothing to do, poll interval far above the time waited:
  open duration zero;
- all slots taken by a handler that does not end yet: zero;
- polls that fail: the duration grows over several polls; it is zero
  after the first that succeeds;
- a poll behind `LOCK TABLE`: the duration grows, and the call answers
  while the lock is held;
- an insert of a declared limit that does not return: the worker is in
  the list and its duration grows;
- a worker that was stopped, and one that ended with an exception: not in
  the list; `runPending`: never in it;
- the queue's clock set back by an hour: the duration does not change;
- two workers of one queue: two entries with the same id;
- the in-memory store: a running worker is in the list with zero.

In the starter, through Boot's health endpoint:

- `UP` for a running worker; `DOWN` for each of the three faults
  measured above, and `UP` again once the renamed table is back;
- an open poll just below and just above the tolerance and the poll
  interval together; one failed poll of a worker whose interval is above
  the tolerance: `UP`;
- an `Error` in a poll: `DOWN` once the worker has ended;
- 1 000 rows set aside and further rows that refuse their promotion:
  `DOWN`; fewer rows set aside: `UP`;
- two workers, one with an open poll: the details are that one's;
- `UNKNOWN` before the start and after the stop of the context; `UP`
  after it is started again, also when the worker before had ended by
  itself;
- `FAILED` tasks and a backlog: `UP`;
- no component with the worker disabled, with the switch off and without
  `spring-boot-health`;
- a tolerance of zero is refused at startup;
- the exception's message is not in the response with details shown;
- the entry at `ERROR` for the worker that ended.

In Java: `getWorkerStates` on `PendenzJava`, and the entry at `ERROR` for
a worker of the facade that ended.

## Rejected alternatives

- **No indicator, a recipe in the documentation.** An application can
  compare `readBacklog()` with a limit. That sees waiting tasks and not
  the instance that does not work, needs the database it is to judge,
  and reports a queue behind a full resource as a fault.
- **"No successful poll for some time."** Simpler to store, one time. A
  worker whose slots are all taken by handlers of an hour would be
  reported for most of that hour, and one with a long `pollInterval` and
  `LISTEN`/`NOTIFY` between any two tasks.
- **A statement of its own in the indicator.** It shows that the database
  answers, which Boot's `db` indicator shows already. Under the three
  faults measured the database answered; one table or one insert was out
  of reach.
- **Only whether the worker's job is active.** Needs no change of the
  core and recognises the first of the three faults alone.
- **An event of `TaskListener` for failed polls.** A poll that does not
  return sends none, and each listener would have to keep the state that
  the worker has.
- **Counting failed tasks in.** One type with a bad payload would take
  every instance of the application out of traffic.
- **Starting the worker again.** A declared limit that is refused would be
  refused again; whether and how often to retry is a decision of its own.

- **A status of its own instead of `DOWN`.** Boot leaves a status it does
  not know out of the whole (measured above): `/actuator/health` stays
  `UP` with 200, and the fault shows only in the component, which is not
  shown by default. Decision 1 below took `DOWN`.

## Consequences

- An application with the actuator on its classpath gets a new component
  `pendenz` with the update. When its worker is broken,
  `/actuator/health` answers 503 where it answered 200. An application
  whose load balancer asks that address and that wants to serve requests
  without a worker sets `management.health.pendenz.enabled=false` or asks
  a group without the component.
- **A fault of a shared table reports every instance.** A renamed table, a
  missing privilege or a lock on a table meets the workers of all
  instances, so all of them answer 503 within the same minute or so. A
  load balancer that asks `/actuator/health` then has no instance left,
  and the application is unreachable though only its queue stands still.
  Boot's `db` indicator has the same effect when the database is out of
  reach. `docs/spring.md` says so beside the switch.
- A worker that ended stays `DOWN` until the application is started again.
  Kubernetes does not do that on its own, since the component is not in
  the group `liveness`.
- A worker ended by an `Error` is reported once its running handlers have
  ended, up to `shutdownTimeout` later, 20 seconds in the starter, when
  they react to their cancellation.
- A health group that names the component fails the startup of a node with
  `pendenz.worker.enabled=false`, since Boot checks that the members of a
  group exist. `management.endpoint.health.validate-group-membership=false`
  switches that check off.
- The default worker id contains the name of the host. It is among the
  details, which Boot does not show by default.
- An outage of the database shows twice, in `db` at once and in
  `pendenz` after the tolerance.
- A fault is reported after the tolerance and one `pollInterval`: with an
  interval of ten minutes, after eleven.
- Per poll, the worker writes two fields in memory and reads two clocks
  (derived). No statement and no table is added.
- New public API: `WorkerState`, `Pendenz.getWorkerStates`,
  `PendenzJava.getWorkerStates` and the key
  `pendenz.health.poll-tolerance`. No store and no dialect changes.
- The starter gains `spring-boot-health` as a compile-only dependency, as
  it has `pendenz-micrometer`. An application without the actuator gets
  no new library.
- `docs/spring.md` gets a section on it, `docs/metrics.md` a pointer from
  the backlog gauges, `docs/guide.md` the check without Spring, and the
  sentence there on a declared limit that cannot be inserted names the
  indicator.

## Decisions taken with the acceptance (2026-12-26)

All seven as proposed.

1. A worker that does not work is `DOWN`, answered with 503, also by all
   instances at once when the fault is in a shared table.
2. The indicator is on with the actuator and switched off with Boot's
   key.
3. The tolerance is one minute, to which the `pollInterval` is added.
4. A disabled worker has no component.
5. The state is public API of the core.
6. The entry at `ERROR` for a worker that ended is part of this decision,
   in the starter and in `PendenzJava`.
7. The names are `WorkerState`, `openPollDuration` and `poll-tolerance`.

## Noted during implementation

- **Who is reported when a queue has several workers.** The details are
  those of the overdue worker whose poll has been open the longest, and
  of the longest open one when none is overdue. Workers can have different
  poll intervals, so the longest open poll need not be the overdue one.
- **A worker that ended has the detail `reason` alone.** It is no longer
  in the list the other details come from.
- **The details are text**, an instant and a duration in ISO 8601, so they
  do not depend on how the application's JSON is configured.
- **The tolerance is checked when the indicator is created.** A zero in
  the configuration of an application without the actuator is not refused.
- **A worker that a cancellation of another scope ends** is logged too,
  for example one whose connection provider throws a timeout's exception
  at the start. A handler for uncaught exceptions does not hear of it, so
  the entry is written when the job completes. `WorkerHandle` and the
  lifecycle bean remember that a stop was asked for; an exception other
  than a cancellation is logged after a stop as well.
- **`runWorker` checks its options before it inserts declared limits,
  rates and recurrences**, where it checked them after. The worker has to
  exist to be in the list. `startWorker` made the check first already.
- **Boot's switch is a condition on a nested configuration.** Spring
  creates all conditions of a class before it evaluates one, and with
  Boot's condition beside the check of the classpath the starter failed
  to start in the test without `spring-boot-health`. The starter's tests
  also passed once with the module taken off the classpath for real.
- **`management.health.pendenz.enabled` is in the configuration
  metadata** of the starter, so an editor knows the key.
- **The rows set aside at the bound of ADR 0050** are tested in the core,
  on the duration of the open poll, and not again through the endpoint.
- Names not in the decision: `PollTracker` in the core;
  `WorkerHealthIndicator`, `PendenzHealthConfiguration` and
  `WorkerLifecycleStatus` in the starter. `Indicator` joins the last words
  of ADR 0070.
- `pendenz-core-java` names SLF4J as a dependency; the core brought it at
  run time before.

## Noted in the review of the implementation (2026-12-26)

Found by the review against this decision and by the general review of the
diff after it. All were fixed or recorded as a limit.

Faults of the code:

- **An application could fail to start.** The indicator took the queue as
  a constructor argument. A listener or handler of the queue that needs
  Boot's `HealthEndpoint` closed a circle of beans. The indicator looks the
  queue and the lifecycle up when the health is read.
- **An exception could vanish.** The handler that keeps the end of a worker
  from `stderr` was inherited by coroutines that code of the application
  starts inside the worker, a wake-up strategy for one, and did nothing with
  their exceptions. It logs them at `ERROR` now and leaves only the
  worker's own end to the entry on completion.
- **A read during a restart of the context could answer `DOWN`.** The
  status came from two fields, so it could see the job of the old worker
  with the scope of the new one. One object holds both now. No test
  covers this moment, since it cannot be met reliably.

Gaps of the decision:

- **A stopped worker kept its open poll** while it waited for its handlers.
  A second worker the application had stopped after a failed poll was
  reported as `DOWN`. A stop closes the open poll of a series that failed.
  A poll that does not return stays open, since the worker is still in it,
  and so does one that an `Error` ended.
- **A health group and a disabled worker** do not start together; it is
  among the consequences, and `docs/spring.md` names Boot's switch.
- **An `Error` outside a poll with a handler that ignores its
  cancellation** is a limit now named under "What stays as it is".

A second general review, of the fixes, found one fault, older than this
decision:

- **A wake-up strategy that throws late doubled the pause between two
  polls.** The worker waited a whole `pollInterval` after the exception,
  so up to two intervals passed after a failed poll, and one failure could
  be reported as `DOWN`. It waits for the rest of the interval now, which
  is the upper bound `WorkerWakeUpStrategy` promises.

Note of 2026-12-28: a limit, rate or recurrence that cannot be inserted no
longer ends the worker, which repeats the insert. Until the limits and
rates are in their tables the worker has an open poll and is reported
after the tolerance. An `Error` still ends it
([ADR 0086](0086-the-start-of-a-worker.md)).
