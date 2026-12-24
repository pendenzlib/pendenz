# The read of the due groups

- Status: proposed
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
about two tasks per poll in a load test. The cost per task therefore grows with the number of tasks
that wait, and a queue works most slowly when it has the most to do.
With resource limits the statement runs under the lock that lets only
one worker claim at a time (ADR 0017), so there its duration bounds the
polls of all workers together.

ADR 0029 bounded the number of statements per poll and the search for
full resources. It left this read as it was.

### Measured before the decision

On 2026-12-24, against `postgres:17-alpine` in a container, through a
throwaway test, on tables from `PostgresDdlGenerator.createTable` with
the generated indexes, vacuumed and analysed unless stated otherwise,
each with 50,000 finished rows beside the due ones. All numbers are
measured; what is not says so.

**A worker.** One worker, parallelism 4, a handler that does nothing,
`synchronous_commit = off`, 12 open connections. Tasks per second
between the 200th and the 1,900th task, two rounds each. "Walk" is the
statement of this decision with a bound of 1,000 groups instead of 250.

| Due tasks | Lanes | Today | Walk |
|---|---|---|---|
| 2,000 | none | 771 / 916 | 831 / 894 |
| 10,000 | none | 584 / 619 | 873 / 888 |
| 50,000 | none | 242 / 241 | 877 / 916 |
| 200,000 | none | 74 / 74 | 883 / 887 |
| 200,000 | 100 | 63 / 63 | 666 / 682 |
| 100,000 | 10,000 | 70 / 71 | 55 (one round) |

The last row is above the bound of 1,000 as well as above 250, so it
takes the walk and then today's read.

**The statement alone**, median of 31 runs on one connection, in
milliseconds, with the bound of this decision:

| Due tasks | Lanes | Today | Walk, bound 250 |
|---|---|---|---|
| 100 | 100 | 0.50 | 1.20 |
| 200 | 200 | 0.59 | 1.90 |
| 1,000 | 100 | 0.53 | 1.17 |
| 1,000 | 1,000 | 1.51 | 3.18 |
| 10,000 | 100 | 1.87 | 1.06 |
| 10,000 | 1,000 | 2.68 | 5.04 |
| 50,000 | 200 | 7.70 | 1.95 |
| 200,000 | 200 | 29.46 | 1.72 |
| 200,000 | 1,000 | 29.75 | 34.11 |

**The bound.** The walk costs about 7 microseconds per group (derived:
0.7 s for 100,000 groups), the read of today between 0.1 and 0.2
microseconds per row (derived). Without a bound the walk is slower than
today's read where the groups are many: 74 ms against 32 ms with 10,000
lanes, 680 ms against 173 ms with 100,000. Three bounds were compared:

| Due tasks | Lanes | Today | 100 | 250 | 1,000 |
|---|---|---|---|---|---|
| 1,000 | 1,000 | 1.51 | 2.29 | 3.18 | 7.39 |
| 10,000 | 1,000 | 2.68 | 3.48 | 5.04 | 7.69 |
| 200,000 | 200 | 29.46 | 32.64 | 1.72 | 1.87 |
| 200,000 | 1,000 | 29.75 | 32.84 | 34.11 | 8.18 |

**The resource condition**, 100,000 due tasks, median of 15 runs. The
rows marked with a star were measured with a bound of 1,000, which the
case does not reach.

| Case | Today | Walk |
|---|---|---|
| one group, no resource full * | 30.3 | 1.5 |
| one group, every task on a full resource * | 11.9 | 16.1 |
| 100 lanes, every task on a full resource | 14.9 | 30.3 |
| 2,000 lanes, every task on a full resource | 12.5 | 25.6 |

**Without the claim index**, 100,000 due tasks, median of 5 runs. The
walk then reads the table once per group:

| Lanes | Today | Walk, bound 250 |
|---|---|---|
| 1 | 19 | 521 |
| 100 | 20 | 1,833 |
| 1,000 | 21 | 4,721 |

An index on `(status, run_at)` in its place changes neither column by
more than a fifth.

**Other cases**, each with a bound the case does not reach. With 30 and
100 registered types of which one has 100,000 due tasks, the walk takes
0.39 and 0.54 ms, today's read 12.6 ms. On a table that was never
analysed, with 500 lanes, 4.7 ms against 40.8 ms. After 99,990 of
100,000 tasks finished with neither vacuum nor new statistics, 5.5 ms
against 6.6 ms: both step over the index entries of the finished rows.

The groups of both statements were compared with the walk bound at
1,000, on tables with 1 to 100,000 lanes, with several priorities and
tasks without a lane, and with the resource condition: the same groups
in the same order each time.

Not measured: several workers at once, PostgreSQL versions other than
17, and the worker with the bound of 250.

## Decision

The PostgreSQL dialect finds the due groups by walking the claim index
from one group to the next. When there are more than 250 groups, the
same statement answers with the read of today.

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

The walk ends when it has found 251 groups. Its result is then
discarded and the `SELECT DISTINCT` of today runs, in the same
statement and thus on the same snapshot. With 250 groups or fewer that
part is not executed. No group is left out in either case.

The number is a constant of the dialect. It is not an option: it
separates two ways to the same answer and changes nothing an
application could observe but time.

### What stays as it is

- `TaskStore.readDueGroups`, `ClaimContext.readDueGroups` and
  `ClaimStrategy` keep their signatures and their contract.
- `TaskSql.readDueGroups` stays one statement with the same parameters
  in the same order and the same columns. A dialect of an application
  keeps working with the statement it has.
- One statement per poll, and no new index.
- `FifoClaimStrategy` does not read groups and is not affected.
- With more than 250 groups the read still grows with the backlog, as
  does the search through a group whose tasks all wait for a full
  resource.
- The in-memory store finds the groups by going through its map. It
  has no index to walk, and its result is the one the contract test
  asks for.
- A failure of the statement is a failure of the poll, as today. It
  writes nothing and takes no row locks. `runPending` uses the same
  poll and the same statement.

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

Against PostgreSQL, in `IndexUseEndToEndTest`: with one group of many
tasks, the plan uses the claim index with status, type and lane as
index conditions, and the part with the `DISTINCT` is not executed;
with 251 groups it is.

## Rejected alternatives

- **Leave it and document it.** The statement is correct, and with a
  few thousand waiting tasks its cost does not show in the throughput.
  But a cycle of 200,000 tasks is a use this library is made for, and
  there the default strategy does a twelfth of the work the same worker
  can do.
- **Recommend a larger `claimBatchSize` or parallelism.** More tasks
  per poll divide the cost and leave it growing with the backlog. With
  resource limits the lock is still held for the whole read.
- **The walk without a bound.** One path less, and four times the
  duration of today's read with a lane per task at 100,000 tasks.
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
- **Two statements, the second only above the bound.** Easier to read
  in the dialect, but a second statement in `TaskSql`, a second round
  trip, and two snapshots.

## Consequences

- With up to 250 groups the time a poll needs no longer follows the
  length of the backlog. For one worker with an empty handler and
  200,000 due tasks: 880 tasks per second instead of 74.
- A short backlog spread over many lanes is read more slowly: 1.9 ms
  instead of 0.6 ms with 200 tasks in 200 lanes. A poll without due
  tasks costs about half a millisecond more.
- With more than 250 groups the read costs what it costs today plus the
  walk that was in vain: between 1.7 and 4.4 ms in the measurements
  without the resource condition. A worker with 10,000 lanes did 55
  tasks per second instead of 70, with a bound of 1,000; with 250 the
  loss should be smaller, which is not measured.
- When every waiting task is on a full or blocked resource, the read
  takes up to about twice as long as today, under the claim lock where
  limits are enabled.
- **The claim index becomes a requirement for a usable poll.** A table
  without it works as before, but the read goes through the table once
  per group: seconds instead of 20 ms in the measurements. This meets
  applications that wrote their table themselves and left the index
  out. The generated `CREATE TABLE` has it, the guide lists it, and the
  schema check does not look at indexes.
- The statement is longer and harder to read in a log of slow
  statements than the one it replaces.
- No public signature changes. Documents that change: the section
  "Indexes the queries expect" of the guide says what a missing claim
  index costs, `CHANGELOG.md` names it under "Changed", and ADR 0015
  gets a note.

## Open decisions

Each with the proposal this draft follows.

1. **Whether the read changes at all**: yes, by the walk (proposed);
   or it stays and the guide names the cost of a long backlog.
2. **Above the bound**: today's read (proposed); or the walk without a
   bound, or an index with the priority first and a changed
   `ClaimContext`.
3. **The bound**: 250 groups (proposed), up to about 4 ms in vain;
   100 with less in vain and an earlier return to today's read; 1,000
   with up to 10 ms in vain and a fast read up to 1,000 lanes.
4. **Constant or option**: a constant of the dialect (proposed); or an
   option of the dialect.
5. **A table without the claim index**: the guide and the changelog
   say what it costs (proposed); or the worker looks for the index at
   its start and logs a warning, which needs a rule for indexes of an
   application that serve the same purpose under another shape.
