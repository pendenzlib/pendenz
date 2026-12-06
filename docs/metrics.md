# Metrics and logs

## Listener

Metrics and logs hook in through a `TaskListener` with empty defaults;
implement what you need and register it with `listener(...)` on the
builder. Exceptions thrown by a listener are logged and swallowed.

```kotlin
object InvoiceMetrics : TaskListener<Long> {
    override fun onSucceeded(task: TaskContext<Long>, duration: Duration) = timer.record(duration)
    override fun onFailed(task: TaskContext<Long>, error: Throwable) = failures.increment()
}
```

An event means a row changed, and it arrives after the commit; a
rolled-back enqueue is not reported, and neither is a repeat under an
idempotency key. Inside a Spring transaction the events wait for its
commit. Only the overloads that take a `Connection` report on return,
before the caller commits, since the queue cannot see that commit.
Operator moves arrive as `onOperatorMove`, cycle operations as one event
per operation with the number of tasks
([ADR 0032](adr/0032-listener-events-after-the-commit.md)).

## Micrometer

With Micrometer, `pendenz-micrometer` does this for you: timers for the wait
before a claim and for every run by outcome, counters for enqueues and
approvals, operator moves, cycle operations and resource blocks, and, if
you ask for them, gauges for what waits in the table, read in your scope
so a scrape never queries the database:

```kotlin
val metrics = PendenzMetrics<Long>(meterRegistry, Tags.of("queue", "billing"))
// on the builder: listener(metrics)
metrics.watchBacklog(pendenz, applicationScope, every = Duration.ofSeconds(30))  // the worker's scope
```

The gauge `pendenz.tasks.backlog` has one series per task type and
status that is not finished: `FAILED`, `SUCCEEDED` and `CANCELLED` tasks
are not part of the backlog
([ADR 0053](adr/0053-a-finished-task-can-run-again.md)). Failures are
counted as they happen, by the execution timer with `outcome=failed`
and, for a result the validator refused, `outcome=rejected`.

The same refresh reads the state of every schedule ([ADR 0033](adr/0033-recurring-tasks.md)) and keeps
two time gauges per schedule, tagged with `schedule` and `type`:

| Name | Value |
|---|---|
| `pendenz.schedules.next` | time until the open occurrence is due; negative when it is overdue, NaN when none is open |
| `pendenz.schedules.last.success` | time since an occurrence last succeeded; NaN when none did or retention removed it |

Both are computed from the queue's clock at every scrape, so an overdue
occurrence keeps growing between refreshes. Typical alerts are
`pendenz_schedules_next_seconds < -600`, an occurrence ten minutes
overdue, and `pendenz_schedules_last_success_seconds > 90000`, no success
in 25 hours for a nightly job. A queue without schedules issues no query
for them.

A handler's decisions ([ADR 0035](adr/0035-decisions-a-handler-reports.md)) are outcomes of the execution timer:
`outcome=deferred` for `RetryLaterException` and
`ResourceUnavailableException`, `outcome=handed_over` for
`HandOverException`. Every resource block, whether a handler reported it
or an operator set it with `blockResource`, adds one to the counter
`pendenz.resources.blocked`. It has no `resource` tag, since resource
names grow with the data; the block table names the resource.

An expired lock whose failed attempt the table does not take adds one to
the counter `pendenz.tasks.unrecorded`, tagged with the task type, each
time a worker gives up on it: once per worker and lock timeout while it
lasts. The task stays `RUNNING` meanwhile, so an alert on any increase
fits ([ADR 0049](adr/0049-an-expired-lock-that-cannot-be-recorded.md)).

The meters, their tags and why some tags are left out are listed in
[ADR 0022](adr/0022-micrometer-module.md) and, for the schedule gauges,
[ADR 0034](adr/0034-schedules-in-spring-and-micrometer.md). With the Spring Boot starter
and a `MeterRegistry`, the listener is registered for you;
`pendenz.metrics.backlog-interval` turns on the gauges, see
[`spring.md`](spring.md).
