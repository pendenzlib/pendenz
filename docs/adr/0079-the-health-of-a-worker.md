# The health of a worker

- Status: proposed
- Date: 2026-12-26

## Context

An application on the Spring Boot starter runs a worker in its own
process ([ADR 0023](0023-spring-boot-starter.md)). The worker can stop
working while everything else in the process goes on: requests are
answered, the data source gives connections, and no task runs. Read from
the code, there are three ways to that state:

- **The worker ends.** `runWorker` writes the limits, rates and
  recurrences declared in code before the first poll; an insert that is
  refused ends it with the exception of the database. After that,
  `Worker.pollSafely` catches every `Exception` and no `Error`, so an
  `Error` thrown in a poll ends the worker as well.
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

Read in the documentation of Spring Boot 4.0, not run: `DOWN` and
`OUT_OF_SERVICE` are answered with HTTP 503, `UP` and `UNKNOWN` with 200;
the status of the whole is that of its worst part; the groups for
Kubernetes, `liveness` and `readiness`, contain no indicator but Boot's
own unless the application adds one; details are not shown by default.

Not measured: an `Error` in a poll, and an application behind a load
balancer.

## Decision

The core says of each running worker for how long it has been without a
successful poll although it tried. The starter reports the worker as
`DOWN` when that exceeds a tolerance or when the worker has ended by
itself. Failed tasks and a long backlog are not part of it.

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
  does not use it.

The duration is elapsed time and not a difference of the queue's `Clock`,
as the interval of ADR 0065 is: a clock that is set must not
change what is reported.

### The state of a worker in the core

```kotlin
public class WorkerState(
    public val workerId: String,
    public val startedAt: Instant,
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
| a worker of the queue has a poll open for longer than the tolerance | `DOWN` | `no successful poll` |
| otherwise | `UP` | none |

- The web server starts before the worker and stops after it
  (`WORKER_PHASE`). `UNKNOWN` keeps a normal start and a normal shutdown
  from being answered with 503.
- The tolerance is `pendenz.health.poll-tolerance`, one minute by default
  and at least 1 ms. It outlasts a short failover, and it is far above
  the 500 ms between two polls.
- The details are the worker's id, the time of the last successful poll
  and the duration of the open one. The message of an exception is not
  among them: the driver's can quote the values of a row, and the
  endpoint may be readable by more people than the log.
- An application that defines a bean of that name replaces it.

### A worker that ended is logged

The starter logs at `ERROR`, once, that its worker has ended, with the
exception. Today that exception reaches only the handler for uncaught
exceptions of the thread. The worker is not started again.

### What stays as it is

- **Tasks do not change the status.** `FAILED` tasks, a long backlog, a
  blocked resource and a row the worker set aside
  ([ADR 0049](0049-an-expired-lock-that-cannot-be-recorded.md),
  [ADR 0050](0050-a-promotion-that-fails.md)) leave it `UP`; metrics and
  alerts are for them. An instance that reports `DOWN` may be taken out
  of traffic, and a task that fails is no reason for that.
- **The maintenance sweep and the pass for cycles** are not covered. A
  worker whose sweep fails still runs tasks; the failure is in the log.
- **A worker that waits forever** is not recognised: a
  `WorkerWakeUpStrategy` of the application that never returns, or
  handlers that never end and hold every slot. Neither has an open poll.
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
- the in-memory store: a running worker is in the list with zero.

In the starter, through Boot's health endpoint:

- `UP` for a running worker; `DOWN` for each of the three faults
  measured above, and `UP` again once the renamed table is back;
- an open poll just below and just above the tolerance;
- `UNKNOWN` before the start and after the stop of the context;
- `FAILED` tasks and a backlog: `UP`;
- no component with the worker disabled, with the switch off and without
  `spring-boot-health`;
- a tolerance of zero is refused at startup;
- the exception's message is not in the response with details shown;
- the entry at `ERROR` for the worker that ended.

In Java: `getWorkerStates` on `PendenzJava`.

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

## Consequences

- An application with the actuator on its classpath gets a new component
  `pendenz` with the update. When its worker is broken,
  `/actuator/health` answers 503 where it answered 200. An application
  whose load balancer asks that address and that wants to serve requests
  without a worker sets `management.health.pendenz.enabled=false` or asks
  a group without the component.
- An outage of the database shows twice, in `db` at once and in
  `pendenz` after the tolerance.
- With a `pollInterval` above the tolerance, one failed poll is reported
  as `DOWN` until the next one succeeds.
- Per poll, the worker writes two fields in memory and reads two clocks.
  No statement and no table is added.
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

## Open decisions

Each with the proposal this draft follows.

1. The status of a worker that does not work: `DOWN`, answered with 503
   (proposed); or a status of its own that is answered with 200, which
   monitoring has to read from the body.
2. On by default with the actuator, switched off with Boot's key
   (proposed); or off until it is switched on.
3. The default of the tolerance: one minute (proposed); or the worker's
   `lockTimeout`, after which other instances take its tasks over.
4. A disabled worker has no component (proposed); or one that is `UP`
   and says so.
5. The state is public API of the core (proposed), so that applications
   without Spring can use it; or internal to the starter, which needs a
   way across modules that is not public.
6. The entry at `ERROR` for a worker that ended is part of this decision
   (proposed); or a fix of its own beforehand.
7. The names `WorkerState`, `openPollDuration` and `poll-tolerance`
   (proposed).
