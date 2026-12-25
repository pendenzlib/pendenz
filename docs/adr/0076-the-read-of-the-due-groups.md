# The read of the due groups

- Status: accepted
- Date: 2026-12-24

## Context

`FairClaimStrategy`, the default, begins every poll with
`ClaimContext.readDueGroups()`: which `(priority, type, lane)` groups
have due tasks. ADR 0015 decided the statement behind it, and the
PostgreSQL dialect issues it in this form:

```sql
SELECT DISTINCT priority, task_type, lane FROM pendenz_task AS candidate
WHERE status = ? AND run_at <= ? AND task_type = ANY (?)
  -- with a limit or block table: the resource condition of ADR 0029
ORDER BY priority DESC, task_type, lane
```

PostgreSQL 17 answers it by reading every due row and removing the
duplicates. One hundred thousand waiting tasks in one group are read to
return one row, and they are read again by the next poll. ADR 0015
expected this and put it at "milliseconds" for a hundred thousand rows.

Those milliseconds are paid per poll, and a poll takes few tasks: a
worker with a parallelism of 4 and a handler that does nothing claimed
about two tasks per poll in a load test. The cost per task therefore
grows with the number of tasks that wait, and a queue works most slowly
when it has the most to do. With resource limits the statement runs
under the lock that lets only one worker claim at a time (ADR 0017), so
there its duration bounds the polls of all workers together.

ADR 0029 bounded the number of statements per poll and the search for
full resources. It left this read as it was.

### Measured before the decision

On 2026-12-24, against `postgres:17-alpine` in a container, through
throwaway tests, on tables from `PostgresDdlGenerator.createTable` with
the generated indexes, vacuumed and analysed after filling, then with
autovacuum off, each with 50,000 finished rows beside the due ones.
All numbers are measured unless marked as derived. "Today" is the
statement above, "walk" the statement of this decision.

**Workers.** Parallelism 4 each, a handler that does nothing,
`synchronous_commit = off`, 8 open connections per worker. Tasks per
second over 4 seconds, after 1 second of running in. The walk runs as
decided below: two statements, the second only above 250 groups.

| Workers | Limits | Due tasks | Lanes | Today | Walk |
|---|---|---|---|---|---|
| 1 | no | 200,000 | none | 75 | 836 |
| 1 | no | 1,000,000 | none | 33 | 920 |
| 1 | no | 200,000 | 250 | 67 | 501 |
| 1 | no | 200,000 | 251 | 67 | 63 |
| 1 | no | 100,000 | 10,000 | 65 | 60 |
| 4 | yes | 200,000 | none | 31 | 818 |
| 4 | yes | 200,000 | 100 | 28 | 596 |

The values of today are of two rounds that differed by at most one task
per second, except the one with 1,000,000 tasks, which like the values
of the walk is of one round. Four workers without limits did 303 tasks
per second today and 2,519 to 2,538 with both parts of the walk in one
statement. With few tasks waiting the two do not differ: an earlier
series gave 771 to 916 today and 831 to 894 with the walk at 2,000 due
tasks.

Over 28 seconds of work the walk lost 7 percent of its rate with one
worker and 13 percent with four, with autovacuum off; with autovacuum
on, one worker lost 5 percent. The finished tasks leave index entries
that a step passes over until a vacuum removes them.

**The statement alone**, median of 31 runs on one connection, in
milliseconds:

| Due tasks | Lanes | Today | Walk |
|---|---|---|---|
| 100 | 100 | 0.50 | 1.20 |
| 200 | 200 | 0.59 | 1.90 |
| 1,000 | 100 | 0.53 | 1.17 |
| 10,000 | 100 | 1.87 | 1.06 |
| 50,000 | 200 | 7.70 | 1.95 |
| 200,000 | 200 | 29.46 | 1.72 |

**The bound.** The walk costs about 7 microseconds per group (derived
from 0.7 s for 100,000 groups). Without a bound it is slower than
today's read where the groups are many: 74 ms against 32 ms with 10,000
lanes, 680 ms against 173 ms with 100,000. Three bounds, with both
parts in one statement:

| Due tasks | Lanes | Today | 100 | 250 | 1,000 |
|---|---|---|---|---|---|
| 1,000 | 1,000 | 1.51 | 2.29 | 3.18 | 7.39 |
| 10,000 | 1,000 | 2.68 | 3.48 | 5.04 | 7.69 |
| 200,000 | 200 | 29.46 | 32.64 | 1.72 | 1.87 |
| 200,000 | 1,000 | 29.75 | 32.84 | 34.11 | 8.18 |

As a statement of its own, the walk that ends at the 251st group took
2.4 to 2.6 ms.

**One statement or two.** With both parts in one statement PostgreSQL
starts two parallel processes for the second part as soon as it expects
that part to be expensive, also when it is then not executed. This
began between 400,000 and 700,000 due tasks:

| Due tasks, one group | Today | One statement | Walk alone |
|---|---|---|---|
| 400,000 | 30.2 | 1.0 | 0.8 |
| 700,000 | 47.8 | 5.3 | 0.8 |
| 2,000,000 | 128.5 | 5.4 | 0.8 |
| 4,000,000 | 219.1 | 15.1 | not measured |

A form of the single statement that PostgreSQL does not run in parallel
stayed at 1.0 ms there, and took 165 ms instead of 71 ms with 1,000,000
tasks in 1,000 lanes.

**The resource condition**, 100,000 due tasks, median of 15 runs, with
the claim index as it is and with `resource` added to it:

| Case | Today | Walk | Walk, index with `resource` |
|---|---|---|---|
| one group, every resource full | 12.4 | 16.1 | 12.1 |
| 100 lanes, every resource full | 14.7 | 30.2 | 11.8 |
| 100 lanes, 99 of them full | 14.9 | 31.9 | 14.3 |

The claim index does not contain the resource. A step that passes over
a task on a full resource therefore reads its row from the table, in
the order of the index; today's read goes through the table in the
order of its pages.

**What `resource` in the claim index costs**, 100,000 tasks inserted,
median of 7: the index has 5.9 MB either way when no task has a
resource, and 7.7 instead of 5.9 MB with resource names of 12
characters. Inserting them in one statement took 317 instead of 338 ms,
and one by one 0.150 instead of 0.151 ms per task: no difference beyond
the scatter.

**Without the claim index**, 100,000 due tasks, median of 5 runs. The
walk then reads the table once per group:

| Lanes | Today | Walk |
|---|---|---|
| 1 | 19 | 521 |
| 100 | 20 | 1,833 |
| 1,000 | 21 | 4,721 |

A query of the catalog for the index took 0.2 ms.

**Other cases.** With 100 registered types of which one has 100,000 due
tasks, the walk took 0.54 ms, today's read 12.6 ms. On a table that was
never analysed, with 500 lanes, 4.7 ms against 40.8 ms. Without
prepared statements on the server (`prepareThreshold = 0`) the walk
took 1.3 ms, today's read 0.3 ms with no due task and 0.7 ms with
2,000. Columns of type `varchar(n)` and `smallint` and columns with a
collation of their own work with the walk.

The groups of both statements were compared on tables with 1 to 100,000
lanes, with several priorities and tasks without a lane, and with the
resource condition: the same groups in the same order each time.

Not measured: PostgreSQL versions other than 17, and workers on a table
whose claim index contains the resource.

## Decision

The PostgreSQL store finds the due groups by walking the claim index
from one group to the next. It falls back to the read of today when
there are more than 250 groups, and uses only that read when the table
has no index the walk can use.

### The walk

The claim index begins with `(status, task_type, lane, priority,
run_at)`. For every type the worker handles, the statement reads the
first due entry, then the first due entry whose `(lane, priority)` is
greater than the last one found, until there is none: a recursive query
with a `LIMIT 1` per step. Tasks without a lane get a walk of their own
over the priorities, because a comparison with `NULL` finds no next
row. The number of steps follows the number of groups and types, not
the number of tasks.

The conditions of today, `run_at` and, where a limit or block table is
enabled, the resource condition of ADR 0029, apply within each step. A
step passes over entries that do not meet them, so a group is listed
exactly when it has a task the worker may take, as today.

The result is sorted as today: priority descending, type, lane, with
the tasks without a lane last. A strategy sees no difference.

### The bound

The walk ends when it has found 251 groups. The store then discards its
result and runs the `SELECT DISTINCT` of today as a second statement,
whose answer counts alone. With 250 groups or fewer there is no second
statement. No group is left out in either case. That the second
statement may see tasks committed after the first has no effect,
because nothing of the first is used.

The number is a constant of the store. It is not an option: it
separates two ways to the same answer and changes nothing an
application could observe but time.

### The index the walk needs

Before its first read of due groups a store asks the catalog whether
the task table has an index the walk can use, and keeps the answer for
its lifetime. Such an index

- is a valid B-tree index without a predicate;
- has status and type as its first two columns, in either order,
  followed by lane and priority;
- has these columns in ascending order, with nulls last and the
  collation of the column.

Without one the store uses the read of today for every poll and logs
once, at INFO, which index is missing and that long backlogs slow the
polls. An index the rule does not recognise leaves the application
where it is now.

The query runs in the transaction of the poll. When it fails, the poll
fails as with any other statement, nothing is kept, and the next poll
asks again. A store that never reads groups, because it only enqueues
or because its workers use `FifoClaimStrategy`, does not ask.

### `resource` in the claim index

The generated claim index becomes

```sql
CREATE INDEX pendenz_task_claim_idx ON pendenz_task
    (status, task_type, lane, priority, run_at, id) INCLUDE (resource);
```

so that a step can pass over tasks on full resources without reading
their rows. The walk is used without this column as well; an existing
index keeps working and keeps the slower search.

### What a dialect provides

`TaskSql` gets two optional statements at its end, null by default like
`replaceWaiting`:

- `readFirstDueGroups` binds the same as `readDueGroups`, then the
  limit, and returns the same columns in the same order;
- `findClaimIndex` binds the table name and returns the name of an
  index the walk can use, or no row.

When either is null, the store uses `readDueGroups` for every poll. A
dialect of an application keeps working unchanged.

### What stays as it is

- `TaskStore.readDueGroups`, `ClaimContext.readDueGroups`,
  `ClaimStrategy` and `TaskSql.readDueGroups` keep their signatures and
  their contract.
- With more than 250 groups the read still grows with the backlog, as
  does the search through groups whose tasks all wait for a full
  resource, with and without the new index column.
- The in-memory store finds the groups by going through its map. It
  has no index to walk, and its result is the one the contract test
  asks for.
- The statements write nothing and take no row locks. `runPending`
  uses the same poll; the answer about the index is kept in the store
  and not in the worker, so it is not asked for in every call.
- The schema check does not look at indexes.

### Tests

In the contract test, against both stores:

- several types, lanes, tasks without a lane and priorities, the same
  lane at two priorities: each group once, in the documented order;
- a group whose tasks are pending with a run time in the future is not
  listed, and the group behind it is;
- a lane whose first tasks wait for a full or blocked resource and
  whose last task is free is listed; a lane without a free task is not,
  and the lane behind it is;
- 250 groups and 251 groups: all are listed, in order;
- a type the worker does not handle is not listed.

Against PostgreSQL:

- in `IndexUseEndToEndTest`, the walk uses the claim index with status,
  type and lane as index conditions and no sort within a step, for a
  lane and for tasks without one; with the resource condition on a
  vacuumed table it reads the index only;
- the index is found on a generated table, with a quoted and with a
  shortened name, and with status and type exchanged; it is not found
  when it is missing, partial, invalid, descending or has another
  column before the lane;
- without the index all groups are listed, also 251;
- a dialect without the two statements lists all groups;
- a first poll whose query of the catalog fails is followed by one that
  claims the task.

## Rejected alternatives

- **Leave it and document it.** The statement is correct, and with a
  few thousand waiting tasks its cost does not show in the throughput.
  But a cycle of 200,000 tasks is a use this library is made for, and
  there the default strategy does a tenth of the work the same worker
  can do, and less than that with resource limits.
- **Recommend a larger `claimBatchSize` or parallelism.** More tasks
  per poll divide the cost and leave it growing with the backlog. With
  resource limits the lock is still held for the whole read.
- **The walk without a bound.** One path less, and four times the
  duration of today's read with a lane per task at 100,000 tasks.
- **Walk and today's read in one statement.** It needs no second
  statement in `TaskSql` and no second round trip above the bound. It
  starts parallel processes for the part that is not executed, in every
  poll, from somewhere above 400,000 due tasks; the form that avoids
  this takes more than twice as long above the bound.
- **List at most N groups.** The claim index has the lane before the
  priority, so the first N groups are not those with the highest
  priority. A strict tier (ADR 0015) could be missed, and lanes past
  the N-th would wait for the others to run dry.
- **An index with the priority before the lane**, so that a poll reads
  only the highest priority and only as many lanes as it visits. A
  lookup of that kind took 0.2 ms with 100,000 lanes. It needs a changed
  or a tenth index on every table and a claim strategy that asks for
  lanes after its cursor instead of for all groups, which changes
  `ClaimContext`. It remains possible for queues with many thousand
  lanes, as a decision of its own.
- **Keep the groups between polls.** Another worker's or another
  application's new task with a high priority would be seen only after
  the kept list expires, and `runPending` keeps nothing between calls.
- **The walk without the resource condition.** Its duration would not
  depend on full resources. The strategy would then visit groups that
  have nothing to take, and a poll ends after as many empty visits as
  it has free permits: one free lane among 100 would wait for up to 25
  polls of a worker with four permits (derived). ADR 0029 removed this.
- **The walk on every table, with the index documented as required.**
  No query of the catalog and no second case. A table written without
  the index would go from 20 ms per read to seconds.

## Consequences

- With up to 250 groups the time a poll needs no longer follows the
  length of the backlog. For one worker with an empty handler and
  200,000 due tasks: about 840 tasks per second instead of 75; for four
  workers with resource limits: about 820 instead of 31.
- **The rate falls at the bound.** With 200,000 due tasks one worker
  did 501 tasks per second with 250 lanes and 63 with 251, a little
  less than the 67 of today. Every lane with due tasks counts, and so
  does each priority within a lane; cycles and tenants are lanes. The
  guide names the number.
- A short backlog spread over many lanes is read more slowly: 1.9 ms
  instead of 0.6 ms with 200 tasks in 200 lanes. A poll without due
  tasks costs about half a millisecond more, and about 1 ms where the
  connection does not keep prepared statements on the server.
- With more than 250 groups a poll has one statement and 2.4 to 2.6 ms
  more than today. Where many tasks wait for a full resource, the walk
  passes over them before the bound ends it, and the second statement
  reads them again: 14.9 ms and 12.7 ms with 100,000 such tasks and 300
  lanes with a free one, against 12.7 ms today (measured on 2026-12-25).
- When every waiting task is on a full or blocked resource, the read
  takes about as long as today with the new index, and up to about
  twice as long on a table that keeps the old one or is not vacuumed,
  under the claim lock where limits are enabled.
- An existing table gets the new index only when the application
  replaces it. `CHANGELOG.md` gives the statements, with `CREATE INDEX
  CONCURRENTLY` under a new name and a rename after it. The claim index
  grew by 30 percent with resource names of 12 characters.
- The answer about the index lasts as long as the store. An index
  created or dropped under a running application counts after its next
  start. After a drop every read takes seconds until then. A
  `ConnectionProvider` that leads one store to several schemas gets the
  answer of the schema it asked first.
- One query of the catalog per store, and one log entry per store on a
  table without the index.
- `TaskSql` gets two optional parameters. No other public signature
  changes.
- Documents that change: "Indexes the queries expect" in the guide,
  `CHANGELOG.md`, and notes in ADR 0015 and ADR 0028.

## Decisions taken with the acceptance (2026-12-25)

All eight as proposed.

1. The read changes, by the walk.
2. Above the bound the store runs the read of today. An index with the
   priority first and a changed `ClaimContext` remain possible as a
   decision of their own.
3. The bound is 250 groups, with the fall of the rate at the 251st.
4. The bound is a constant of the store and not an option.
5. The walk and the read of today are two statements, with an addition
   to `TaskSql`.
6. The store asks the catalog for the index and keeps the read of today
   on a table without it.
7. The log entry about a missing index has the level INFO: a table
   without the index is the application's choice and works as before.
8. The generated claim index includes `resource`.

## Noted during implementation

- `findClaimIndex` binds nothing. The statement has to name the columns
  as literals, so it names the table in the same way, and the store does
  not need to know how a dialect quotes a name.
- The index must also have the default operator class of its columns. An
  index with `text_pattern_ops` orders the lanes in another way than the
  walk compares them.
- An index without `run_at` is accepted, as the decision says. The walk
  then reads the rows to see which are due.
- **The resource condition of a step stands in a `CASE`.** Without it the
  planner estimates from the statistics that almost no task has a free
  resource, takes every step for a read of the whole index, and
  multiplies that by its estimate of about a thousand steps. A plan of
  that cost is compiled on every run (`jit_above_cost`, on by default):
  266 ms with 100,000 due tasks on a full resource, of which 244 ms were
  the compilation. With the `CASE` the same read takes 13 ms, today's 16.
  A test holds that the plan is not compiled.
- Measured with the final statements on 2026-12-25, median of 21 runs, in
  milliseconds, today against walk: 200 tasks in 200 lanes 0.64 and 1.76;
  200,000 tasks without a lane 15.98 and 0.49; 200,000 in 200 lanes 17.88
  and 1.94; 100,000 in 100 lanes, all full, 15.92 and 13.29, and with one
  lane free 16.18 and 14.39. Workers were measured without a pool and with
  synchronous commit, so the rates are lower than in the context: one
  worker 17 and 178 tasks per second, four with limits 10 and 291.
- The read is a class of its own, `JdbcDueGroupReader`, and the two
  statements are built in `PostgresDueGroupSql`; both are internal. The
  resource condition is shared with the claims.
- Two workers of one store that poll for the first time at once may both
  ask the catalog. The entry in the log is written once.
- The groups of both statements are the same, so the contract test does
  not show which one ran. `JdbcDueGroupReaderTest` does, with a dialect in
  which the other statement fails.
- The failed query of the catalog is tested on the read of the groups and
  not on a poll that claims: the poll adds nothing to the rule.

## Noted in the review of the implementation (2026-12-25)

Found by the general review and reproduced on PostgreSQL 17:

- A task table called `args`, `handled`, `lanes` or `singles`, mapped
  without a schema, made every read of the groups fail: the statement had
  parts of these names, and PostgreSQL read the table's name as the part.
  The parts now begin with `pendenz_walk_`.
- An index on a status or type column that is not `text` or `varchar` was
  accepted. The walk compares both as text, which fails for an enum and
  leaves the index of a `citext` column partly unused. Such a table keeps
  the read of today. A domain over `text` or `varchar` does as well.
- The cost above 250 groups was given without the case of many tasks on
  full resources; the consequences name it now. The store does not
  remember that the bound was exceeded: that would be state between polls
  and a decision of its own.

Found by the review against this decision:

- A table that did not exist at the first read was remembered as one
  without an index. A worker does not get that far, because its poll fails
  before; a direct call of the store did. The query now fails, and the
  next read asks again.
- The contract test has the case of a free task behind blocked ones, beside
  the one behind full ones.
- The guide and the changelog did not say that tasks on full resources
  still add to the time of the walk.
