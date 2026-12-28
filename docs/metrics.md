# Metrics and logs

## Listener

Metrics and logs hook in through a `TaskListener` with empty defaults;
implement what you need and register it with `listener(...)` on the
builder. Exceptions thrown by a listener are logged and swallowed.

<!-- example: file -->
```kotlin
object InvoiceMetrics : TaskListener<Long> {
    override fun onSucceeded(task: TaskContext<Long>, runDuration: Duration) = timer.record(runDuration)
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
([ADR 0032](adr/0032-listener-events-after-the-commit.md)), and the end
of a cycle as `onCycleFinished` with the number of its failed tasks
([ADR 0068](adr/0068-the-end-of-a-cycle.md)).

## Micrometer

With Micrometer, `pendenz-micrometer` does this for you: timers for the wait
before a claim and for every run by outcome, counters for enqueues, for
tasks held at the enqueue (`pendenz.tasks.held`), operator moves, cycle operations and resource blocks, and, if
you ask for them, gauges for what waits in the table, read in your scope
so a scrape never queries the database:

```kotlin
val metrics = PendenzMetrics<Long>(meterRegistry, Tags.of("queue", "billing"))
// on the builder: listener(metrics)
metrics.watchBacklog(pendenz, applicationScope, interval = Duration.ofSeconds(30))  // the worker's scope
```

A connection that goes silent during such a read holds the refresh, and a
scope that is cancelled waits for it. A `TransactionTimeLimit` in the scope
ends the read, as it does for the transactions of a worker
([ADR 0084](adr/0084-the-time-limit-of-a-workers-transaction.md)):
`applicationScope + TransactionTimeLimit(Duration.ofSeconds(20))`. The
Spring Boot starter sets the limit of its worker. The variant with an
executor, for Java, takes none; there `socketTimeout` of the driver is the
limit.

The gauge `pendenz.tasks.backlog` has one series per task type and
status that is not finished: `FAILED`, `SUCCEEDED` and `CANCELLED` tasks
are not part of the backlog
([ADR 0053](adr/0053-a-finished-task-can-run-again.md)). Failures are
counted as they happen, by the execution timer with `outcome=failed`
and, for a result the validator refused, `outcome=rejected`.

The backlog shows that tasks wait, not whether the worker of an instance
works: `getWorkerStates()` and the health component of the Spring Boot
starter say that ([guide](guide.md#whether-a-worker-works)).

A task that waits for its next attempt is in the series
`status=SCHEDULED`, beside the tasks planned for later; the backlog has
no count of tasks in a backoff. Retries are counted as they happen, by
the execution timer with `outcome=retry`
([ADR 0055](adr/0055-the-status-of-a-task-between-two-attempts.md)).

Held tasks are part of the backlog, in the series `status=ON_HOLD`: what
is held right now. The counter `pendenz.tasks.held`, tagged with the
task type, counts the tasks the rule of their type put on hold, at an
enqueue, a replacement or the start of a cycle. Holds, resumes and
cancels by an operator are in `pendenz.tasks.operations` with
`operation=hold`, `resume` and `cancel`, and `cycles.resumeHeldTasks` of a cycle in
`pendenz.cycles.operations` with `operation=resume_held`
([ADR 0054](adr/0054-one-status-for-a-task-that-is-held.md)). The
reason of a hold is no tag: a rule may compute it from the payload.

`pendenz.cycles.operations` also counts `cycles.plan` and `cycles.replan`,
with `operation=plan` and `replan`, and a planned cycle that the pass for
cycles starts with `operation=start`, as it counts `cycles.start`
([ADR 0057](adr/0057-planned-cycles.md)). A start that fails is not
counted; it is in the log of the worker. A cycle that a recurrence
plans is counted with `operation=plan` like one of `cycles.plan`
([ADR 0059](adr/0059-recurring-cycles.md)). So is the successor a rule
of `cycleAfter` plans with the start of its predecessor, and a
successor the pass calls off behind a cancelled cycle is counted with
`operation=cancel` like one of `cycles.cancel`
([ADR 0067](adr/0067-successor-cycles.md)). A pause and a resume of a
planned cycle are counted with `operation=pause` and `resume`, together
with those of a cycle that runs
([ADR 0064](adr/0064-pausing-a-planned-cycle.md)).

`pendenz.cycles.finished` counts the cycles the pass marks `FINISHED`,
tagged with the task type and with `failures`: `none` when no task of
the cycle was `FAILED` at that moment, `some` otherwise. It counts
ends: a cycle that a restart reopened and that finished again is
counted twice. A cancelled cycle is not in it but in
`pendenz.cycles.operations` with `operation=cancel`
([ADR 0068](adr/0068-the-end-of-a-cycle.md)).

The same refresh reads the state of every schedule ([ADR 0033](adr/0033-recurring-tasks.md)) and keeps
two time gauges per schedule, tagged with `schedule` and `type`:

| Name | Value |
|---|---|
| `pendenz.schedules.next.run` | time until the open occurrence is due; negative when it is overdue, NaN when none is open |
| `pendenz.schedules.last.success` | time since an occurrence last succeeded; NaN when none did or retention removed it |

Both are computed from the queue's clock at every scrape, so an overdue
occurrence keeps growing between refreshes. Typical alerts are
`pendenz_schedules_next_run_seconds < -600`, an occurrence ten minutes
overdue, and `pendenz_schedules_last_success_seconds > 90000`, no success
in 25 hours for a nightly job. A queue without schedules issues no query
for them.

An occurrence whose resource is blocked counts as overdue while it
waits, from its run time or, when its own handler reported the resource,
from that report
([ADR 0078](adr/0078-a-task-behind-the-block-it-reported.md)). The first
alert therefore fires during a block longer than its threshold;
[the active blocks](sql-recipes.md#which-resources-are-blocked) tell
whether that is the reason. For a schedule whose resource is blocked
regularly, a threshold above the usual length of a block avoids it.

A handler's decisions ([ADR 0035](adr/0035-decisions-a-handler-reports.md)) are outcomes of the execution timer:
`outcome=deferred` for `RetryLaterException` and
`ResourceUnavailableException`, `outcome=handed_over` for
`HandOverException`. A task that waits behind the block it reported is
`PENDING`: the backlog gauges count it there, and its next
`pendenz.tasks.wait` runs from the report to the claim, as it does from
the run time for the other tasks of the resource. Every resource block, whether a handler reported it
or an operator set it with `resources.block`, adds one to the counter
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
