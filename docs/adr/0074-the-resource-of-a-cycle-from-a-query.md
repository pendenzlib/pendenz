# The resource of a cycle from a query

- Status: accepted
- Date: 2026-12-23

## Context

A task type names the resource of its tasks with a
`TaskResourceAssignment` (ADR 0017): `fixed`, one name for every task,
or `fromPayload`, a function that derives the name from the payload.
Either can carry a limit (ADR 0017) and a rate (ADR 0040) that are
inserted where the table has no row:

```kotlin
val syncCustomerType = TaskType.columns<SyncCustomer>(
    "sync-customer",
    columns = listOf(PayloadColumn("customer_id", SqlType.BIGINT)),
    toColumnValues = { mapOf("customer_id" to it.customerId) },
    toPayload = { SyncCustomer(it.getLong("customer_id")) },
    resource = TaskResourceAssignment.fromPayload({ "customer:${it.customerId}" }, "customer:%", maxRunning = 1),
)
```

`enqueue`, `enqueueAll`, a follow-up and a cycle over a list of payloads
apply both forms. A cycle over a query (ADR 0016) does not. Its rows go
from the query into the task table with `INSERT ... SELECT` and never
reach the JVM, so the function has no payload to be called with.
`CycleStarter.insertTasks` takes the name of a `Fixed` assignment and
null for every other. The application can give the resource as an SQL
expression, `CycleTaskDefinition.query(sql, resource = "'customer:' || q.customer_id")`,
and when it does not, this start succeeds:

```kotlin
pendenz.cycles.start(syncCustomerType, CycleTaskDefinition.query("SELECT c.id FROM customer c WHERE c.active"))
```

Its tasks have no resource. The limit row `customer:%` exists and
matches none of them, a block of a customer's resource does not hold
them, and neither the start nor the claim logs anything. The same type
keeps its limit in every other path. The KDoc of
`CycleResource.Default` states the rule, "for a query, the type's fixed
resource if it has one, else none".

ADR 0017 decided that a cycle takes one resource or an expression per
row. It does not say what a query without either does for a type that
derives its resource.

### Measured before the decision

On 2026-12-23, PostgreSQL 17 in a local container, the core as of
`660b793`. One type with `fromPayload` and `maxRunning = 1`, 24 tasks for
the same customer, a handler of 100 ms, one worker with `parallelism` 8.
Three runs, the same result in each:

| Start | `resource` of the tasks | Most tasks running at once |
|---|---|---|
| `of(payloads)` | `customer:7` | 1 |
| `query(sql)` | null | 8 |
| `query(sql, resource = "'customer:' \|\| q.customer_id")` | `customer:7` | 1 |
| `query(sql, resource = "NULL")` | null | 8 |

Rates were not measured. That they are lost as well is read from the
code: the claim looks the rate up by the same column.

## Decision

A cycle over a query is refused when its task type derives the resource
from the payload and the start names no resource. A start that wants
tasks without a resource says so with `CycleResource.none()`.

### When a start is refused

The start throws an `IllegalArgumentException` when all of this holds:

- the tasks are a `CycleTaskDefinition.Query` without a `resource`
  expression;
- the resource of the cycle is `CycleResource.Default`;
- the type's assignment is a `TaskResourceAssignment.FromPayload`.

The message names the type and the two ways out:

```
task type 'sync-customer' derives its resource from the payload, which a query cycle does not read; give the
query a resource expression, or start the cycle with CycleResource.none()
```

Whether the type carries a limit or a rate, and whether the queue has
`enableResourceLimits()`, makes no difference. A limit row can be
inserted by an operator without the type's knowledge, and the column
also serves blocks (ADR 0035) and the operators' queries.

### Where the check runs

It joins the existing check that a query with an expression is not
combined with a resource for the whole cycle, in `CycleStartRequest`,
through which every start goes. So it runs before the database is asked:

- **`cycles.start`** throws to the caller, and nothing is written. In
  the overload with a `Connection` the caller's transaction is not
  touched and can still commit.
- **`ctx.startCycle`** throws inside the handler, at the call. The
  attempt fails, and the retry policy decides, as for every mistake the
  call can see (ADR 0047).
- **A planned cycle**, which includes successors (ADR 0067) and
  recurrences (ADR 0059), is checked when the pass has asked its source.
  The source is a function that the queue calls at the start, so the
  builder cannot check it earlier. The start is rolled back, the cycle
  stays `PLANNED`, the pass goes on with the other cycles, and one line
  at `ERROR` with the exception is logged at the first failure and then
  once per `failureLogInterval` (ADR 0065). The next pass after a
  corrected deployment starts the cycle.

### `CycleResource.none()`

A third case beside `Default` and `fixed(name)`: no task of the cycle has
a resource, whatever the type says. It is valid

- for a query without an expression, also when the type has a fixed
  resource;
- for a list of payloads, where it replaces the type's choice as
  `fixed(name)` does.

Beside a query with an expression it is refused by the existing check.
It is available where `CycleResource` is taken today: `CycleOptions`,
the builder of `ctx.startCycle` and `CyclePlan`.

### What stays as it is

- An expression may be null for a row; that task has no resource. The
  expression is the application's, and the check does not look into it.
- A type with a fixed resource applies it to a query, as today.
- The expression is not compared with the function of the type. Two
  spellings that disagree, such as `customer:7` and `cust:7`, are not
  found.
- `enqueue(..., resource = null)` keeps its meaning, the type's choice.
- The hold rule of a type gets no payload in a query cycle, which its
  documentation says, and may hold the tasks for that reason. It is not
  part of this decision.
- Rows that are in the table already keep their empty `resource`.

### Tests

Core, in-memory store and database:

- a cycle over a query, a type with `fromPayload`, no resource: throws
  `IllegalArgumentException`, no cycle exists. In the in-memory store,
  which cannot run a query, this exception comes before the
  `UnsupportedOperationException`;
- a cycle over a list with `none()`, a type with a fixed resource and one
  with `fromPayload`: the tasks have no resource.

Core, database:

- the same start with an expression: the limit of the type holds;
- the same start with `none()`: the tasks have no resource and are run;
- a query for a type with a fixed resource: the tasks have it; with
  `none()`: they do not;
- an expression that is null for one row: the cycle starts, that task has
  no resource;
- `cycles.start` with the caller's connection, refused: a row the caller
  wrote before in the same transaction commits;
- a handler that starts such a cycle: its attempt fails with the message,
  no cycle exists;
- a planned cycle whose source omits the resource: stays `PLANNED`, a
  second cycle due in the same pass starts; a queue whose source gives
  the resource then starts it.

`core-java`, written in Java: `CycleResource.none()` in `CycleOptions` and
in a `CyclePlan`.

## Rejected alternatives

- **Leave it and document it.** Costs nothing and breaks nothing. The
  limit of a type is lost without a sign in the log or in the return
  value; the person who finds out is the operator of the system the
  limit protects.
- **Log a warning and start.** Breaks no application. The tasks run
  without the limit meanwhile, and a cycle can insert thousands of them
  in one statement. For a run that wants no resource the warning would
  need the same explicit value to be silenced.
- **Read the rows of the query into the JVM** and call the function for
  each. Applies the type's choice without a second spelling. It gives up
  what ADR 0016 chose the query for, that the rows do not leave the
  database, and turns one statement into one per task.
- **An SQL expression on the type** beside the function,
  `fromPayload(..., resourceSql = "'customer:' || q.customer_id")`, used
  by every query cycle of the type. The payload columns of a type are
  known, so one expression would serve all its queries. It adds an SQL
  text to the declaration of every type that wants it and does not
  answer what happens without it, so the check would be needed as well.
  It can be added later without a break.
- **Refuse only when the type declares a limit or a rate.** Lets a type
  that derives a resource without a default pass. Such a type is limited
  by rows an operator inserts, and it would lose them in the same way.
- **No `none()`, with `resource = "NULL"` as the way to say it.** Works
  today, as measured, and needs no new API. It is SQL for something that
  is not a query's matter, and it is not available for a list of
  payloads.

## Consequences

- A start that succeeds today throws: `cycles.start` and `ctx.startCycle`
  for a type with `fromPayload` and a query without an expression. The
  compiler does not report it. The changelog names it among the breaking
  changes with both ways out.
- A planned cycle, a successor or a recurrence whose source is written
  that way stops starting after the update, until its source is changed.
  The queue logs it and starts by itself; the startup does not fail. A
  recurrence plans nothing further while its cycle is `PLANNED`.
  Successors and cycles that are planned at regular times pile up, see
  "Noted in the general review".
- An application that ran such cycles without a limit gets the limit
  when it adds the expression, and its cycles take longer.
- Public API: `CycleResource.None` and `CycleResource.none()` are added.
  `CycleResource` is a sealed class, so a `when` over it in an
  application needs a branch for the new case.
- A custom `CycleStore` or `SqlDialect` sees no change: both get a
  resource or null as before.
- A start costs one comparison more; no statement changes.
- Documents: `docs/concepts.md` (cycles, resource limits, resource
  rates), the KDoc of `CycleResource`, `CycleTaskDefinition.query` and
  `TaskResourceAssignment.fromPayload`, `CHANGELOG.md`, and a note in
  ADR 0017.

## Decisions taken with the acceptance (2026-12-23)

The maintainer took the four proposals of the draft.

1. A start is refused, rather than logged as a warning or left as
   documented.
2. Every type with `fromPayload` is concerned, whether or not it declares
   a limit or a rate and whatever the queue has enabled.
3. `CycleResource.none()` asks for no resource; the expression `NULL`
   goes on working.
4. `none()` is valid for lists and for types with a fixed resource as
   well.

## Noted during implementation

- The check is a function of `CycleStartRequest` beside
  `CycleTaskDefinition.requireOneResource`, not a part of it: `CyclePlan`
  calls the latter as well and does not know the task type.
- For a list, the row is made by the function every enqueue uses, where a
  resource of null means the type's choice. The internal
  `NewTaskDefinition` got the property `isWithoutResource` to say none;
  `enqueue` and follow-ups do not set it.
- `none()` beside a query with an expression is refused with the message
  the check had, "a resource for the whole cycle cannot apply as well".
- A queue whose type declares a limit or a rate is not built without
  `enableResourceLimits()` or `enableResourceRates()`. That a refusal does
  not depend on what the queue has enabled therefore shows for types that
  declare neither; the tests use such a type.
- Six of the listed cases hold without this change as well and guard what
  stays: the expression with its limit, the expression that is null for
  one row, the type with a fixed resource and a query, a query with
  `none()` for a type that derives its resource, a list for such a type,
  and `none()` beside an expression.

## Noted in the review of the implementation (2026-12-23)

No behaviour differed from the decision. Four documents were not
followed up and are now:

- the changelog says that tasks inserted before the update keep their
  empty resource, with a statement that gives the waiting ones theirs;
- `docs/concepts.md` and `docs/java.md` show the `CyclePlan` with which a
  cycle source asks for `none()`; the lambda that answers with the tasks
  alone cannot;
- the KDoc of `CycleService.start`, `TaskContext.startCycle`, `CycleSource`
  and `cycleSource` names the refusal;
- ADR 0047 and ADR 0057 have a note.

Left as it is: a successor and a recurrence have no test of their own for
the refusal, since both start through the path the planned cycle is
tested on.

## Noted in the general review (2026-12-23)

The general review found a consequence the decision did not name. Every
start of a predecessor plans one more successor, also while the earlier
ones are refused. When the source is corrected, the next pass starts all
of them, and sources that select the same rows insert a task per cycle
for each row. A throwaway test on PostgreSQL showed five tasks for one
invoice after five refused successors. The same backlog forms behind
every source that keeps failing (ADR 0057, ADR 0067); this decision adds
a cause that can appear with an update.

It is documented and not changed. A source gets the record of its cycle
and may select by the predecessor, so the queue cannot tell a surplus
successor from one with work of its own. An option on `cycleAfter` that
starts only the newest of several due successors was considered: it needs
rules for paused, replanned and running successors, and no application
has asked for it. `docs/concepts.md` describes the backlog, how surplus
cycles are cancelled, and a source that leaves out rows with an open
task. Measured with that source: five planned cycles started by one pass
gave one task per row; two starts in overlapping transactions gave two.
