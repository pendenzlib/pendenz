# The list of cycles

- Status: accepted
- Date: 2026-12-23

## Context

`CycleService` reads one cycle: `find(id)` returns its row and
`readProgress(id)` the number of its tasks per status. Both need the id.
There is no call that returns the cycles of a queue. For tasks there is
one, `Pendenz.readTasks(TaskQuery)`, with filters and pages. ADR 0063
named the gap and left it open.

An application that shows its cycles, or looks for the run of today,
reads the generated view instead:

```sql
SELECT * FROM invoice_cycle_progress ORDER BY id DESC LIMIT 20
```

This works and has three limits:

- **The view counts every task.** It groups the whole task table before
  the `LIMIT` applies. `docs/sql-recipes.md` says so for a related
  query.
- **It needs SQL.** The in-memory store has no view, so code that lists
  cycles cannot run in a test without a database (principle 9). The
  statement repeats table and column names that the mapping already
  holds, and the application maps the rows itself.
- **The API has no counterpart.** `docs/concepts.md` sends a reader who
  wants a list to the view or the table, and says that the API reads one
  cycle by its id.

The need was seen in three applications: a test bench for the library
and two trial applications written from the documentation alone. Each
wanted the newest cycles for an overview, and each ended at the view.

### Measured before the decision

On 2026-12-23 against PostgreSQL 17 on a local machine, in a throwaway
test with the generated tables, `EXPLAIN (ANALYZE, BUFFERS)`, the median
of 15 runs, 50 rows per page. No run was above three times its median.

| Cycles in the table | newest | not ended | one type | page from the middle | only `PLANNED` |
|---|---|---|---|---|---|
| 1 000 | 0.14 ms | 0.07 ms | 0.07 ms | 0.11 ms | 0.02 ms |
| 10 000 | 1.2 ms | 0.5 ms | 0.5 ms | 0.9 ms | 0.02 ms |
| 100 000 | 8.8 ms | 5.3 ms | 5.2 ms | 7.5 ms | 0.02 ms |

Every column but the last scans the cycle table; the last uses the
generated index on planned cycles.

That index is partial, on rows whose status is `PLANNED`, and the
statement binds the statuses as an array. On 2026-12-24, against
PostgreSQL 17.11, a prepared statement with the bound array was run 21
times on one connection for each case, with 100 000 cycles and 50 rows
per page:

| Planned cycles among them | plan chosen by PostgreSQL | generic plan, forced |
|---|---|---|
| 5 | 0.03 ms, index | 5.2 ms, scan |
| 1 000 | 0.17 ms, index | 5.6 ms, scan |
| 50 000 | 6.8 ms, index | 8.1 ms, scan |

PostgreSQL kept the plan with the index for all 21 runs. A connection
with `plan_cache_mode = force_generic_plan` scans the table.

With an additional index on
`(created_at DESC, id DESC)` and 100 000 cycles, the newest page took
0.03 ms and the page of cycles that have not ended still 5.4 ms.

With 200 cycles of 2 000 tasks each, the newest 50 rows of the progress
view took 225 ms. The statement of `readProgress` took 0.17 ms for one
of these cycles, from the index on lane and status.

Derived, not measured: a queue that starts a cycle every hour and
deletes none has 100 000 rows after eleven years.

## Decision

`CycleService` gets `read(query)`. It returns the rows of the cycles that
match the filters of a `CycleQuery`, newest first, one page at a time, in
the way `readTasks` does for tasks. It reads the cycle table only.

```kotlin
val open = pendenz.cycles.read(CycleQuery(statuses = setOf(CycleStatus.ACTIVE, CycleStatus.PAUSED)))
val started = setOf(CycleStatus.ACTIVE, CycleStatus.PAUSED, CycleStatus.FINISHED)
val latestRecurringRun =
    pendenz.cycles
        .read(CycleQuery(setOf("send-invoice"), started, createdBy = "recurrence:send-invoice", limit = 1))
        .firstOrNull()
```

```java
List<CycleRecord<Long>> cycles = pendenz.cycles().read(
        CycleQuery.builder().types("send-invoice").limit(20).build());
```

### The query

`CycleQuery` is in the package `cycle` and has the form of `TaskQuery`:

- `types: Set<String>`, `statuses: Set<CycleStatus>` and
  `createdBy: String?`. An empty set or null does not filter; given
  filters all have to match. A type is a name and need not be registered
  on this queue: another process may start its cycles. `createdBy`
  matches the whole name: `recurrence:send-invoice` gives the cycles of
  that recurrence (ADR 0059), and `successor:` with the type of the
  predecessor those of a rule of `cycleAfter` (ADR 0067). Both also
  match the cycles that a handler starts from such a cycle, because they
  have the creator of its task (ADR 0047); the type tells them apart
  unless it is the same. There is no
  filter for "everything but these".
- `limit`, 50 when not given, from 1 to 1000. Another value throws
  `IllegalArgumentException` when the query is created.
- `cursor: CycleCursor?`, a creation time and an id.
  `continueAfter(lastCycle)` returns the query for the next page. The
  cursor holds values, not a reference: the next page is complete also
  when retention has deleted that cycle in between. The id has to be of
  the id type of the queue, as in `TaskCursor`. PostgreSQL refuses
  another one; the in-memory store compares ids only between cycles of
  one creation time and fails only then.
- `builder()` and `toBuilder()`, for callers without named arguments.

`read()` without a query returns the newest 50 cycles.

### The order

By `created_at` and then by id, both descending. A planned cycle is
sorted by the time it was planned, not by its start time.

The newest cycle of a type is therefore not always its latest run. A
recurrence keeps one planned cycle ahead (ADR 0059), and that one is
newer than the cycle that runs. A caller that looks for the latest run of
a recurrence leaves `PLANNED` out of the statuses, as the example above
does, and `CANCELLED` too, because a planned cycle can be cancelled
before it started; `CycleRecord.startedAt` tells the two kinds of
cancelled cycle apart. The example also asks for the creator of the
recurrence, as `findNewestCycle` does beside the type. A recurrence
plans one cycle at a time. Without the creator, a cycle planned on
Monday for Friday stands behind one started by hand on Wednesday, also
after it has started; `startedAt` tells which started last. The KDoc of
`read` and `docs/concepts.md` say so.

The order of a row never changes, so pages do not repeat a cycle, also
when new cycles arrive or a status changes between two pages. A cycle
whose status changes between two pages is matched against the filter as it stands when
its page is read.

`created_at` comes from the clock of the queue that inserted the row, or
from the SQL that did. A row that is committed late, or written by a
machine whose clock is behind, can appear at a place that a caller has
already paged past. `readTasks` has the same limit.

### The store

`CycleStore` gets `searchCycles(transaction, query)`, and `CycleSql` the
statement for it, a function of the query, as `TaskSql.search` is. The
values are bound; only the mapped names are in the text. Both are
required: the method has no default and the parameter of `CycleSql` is
not nullable. `CycleStore` has gained other methods without a default
since 0.5.0, among them `lockCycle`, `readDueCycles` and
`callOffSuccessors` (ADR 0053, ADR 0057, ADR 0067), and `CycleSql` other
required statements. A store or dialect written for 0.5.0 has to be
changed for this version in any case, and a method that is missing is
then reported by the compiler and not by the first call.

The read runs in a read transaction as `find` does, takes no row lock
and logs nothing. That transaction is one of its own, and a cycle
started on the caller's connection is in the list after the commit. A
`ConnectionProvider` that joins the caller's transaction, as
`SpringConnectionProvider` does, reads in that one, and the list then has
the cycle before the commit. An error of the database reaches the caller.

A row that cannot be mapped fails the page it is on: a status that is no
`CycleStatus`, or a creation time that is null. The generated table
allows neither. `readTasks` does the same.

The in-memory store gives the same filters and pages. It reads under its
one lock, so a page is one state of the store. The order differs from
PostgreSQL in one case: among cycles of the same creation time with UUID
ids, the JVM compares the halves of a UUID as signed numbers and
PostgreSQL its bytes as unsigned ones. Each store uses one order for
sorting and for the cursor, so its pages are complete. `readTasks` has
the same difference.

### No generated index

The measured times are those of a read for a screen, and the cycle table
grows with runs, not with tasks. `docs/concepts.md` names the index on
`(created_at DESC, id DESC)` for a table that has many more rows. ADR
0028 decided the same for a list of tasks without a filter.

### What stays as it is

- The list has no task counts. An application calls `readProgress` for
  the cycles it shows, one short statement each.
- The progress view stays, for SQL and for tools that read the database.
- `pendenz-mcp` gets no tool for cycles. An agent sees the tasks it
  created (ADR 0021), and a cycle is not among them.
- The core checks no permission (ADR 0052). The application decides who
  may see the list.
- No other table is read: a recurrence is found with `readRecurrences`,
  a predecessor through `CycleRecord.predecessorId`.

### Tests

Both stores, in the contract test of the store:

- cycles of two types, of several statuses and creators: each filter
  alone, and all together, returns those that match; no filter returns
  all; no match returns an empty list;
- cycles created at different times and two of the same time: newest
  first, the larger id first within one time;
- more cycles than the limit: pages with `continueAfter` return each once,
  also with two cycles of one creation time on both sides of the page
  break, with a cycle started between two pages, and with the last cycle
  of a page deleted before the next one is read;
- a type with a running cycle and a newer planned one: a query with the
  statuses of a started cycle and a limit of 1 returns the running one;
- a planned cycle with a later start time: sorted by its creation;
- a cycle whose type is not registered on the queue: is returned.

PostgreSQL:

- a table with renamed columns and a UUID id: list and second page;
- a cycle started on the caller's connection: missing before the commit,
  there after it;
- a query for `PLANNED` alone: the plan uses the index on planned cycles.

`spring`: a cycle started in a transaction of the application is in the
list that is read in the same transaction.

Without a database:

- a limit of 0 and of 1001 throws, 1 and 1000 do not;
- a queue without `enableCycles()`: fails like the other operations of
  `cycles`.

`core-java`, written in Java: a query from the builder, `read()` without
one, and the next page.

## Rejected alternatives

- **Leave it and document the view.** Costs nothing. The view counts all
  tasks for a page of cycles, 225 ms for 400 000 tasks in the
  measurement, and does not exist in the in-memory store.
- **Task counts in every row of the list.** All three applications show
  counts beside the cycles. A `CycleRecord` has none, so the call would
  need a type of its own, and a caller that wants only the ids or the
  status would pay for the count of up to 1000 cycles. A call for the
  progress of several cycles can be added later without changing this
  one.
- **Offset pages.** A cycle that starts between two pages moves every row
  by one, and the next page repeats one.
- **Order by id.** Uses the primary key and needs no scan. With a UUID id
  the order says nothing about time.
- **`TaskQuery` for both.** Correlation id, lane and parent mean nothing
  for a cycle, and the statuses are of another type.
- **A `Flow` or `Stream` over all cycles.** Holds a connection for as long
  as the caller reads.

## Consequences

- Public API added: `CycleService.read`, `CycleQuery` with its builder,
  `CycleCursor`, the method of the Java facade, `CycleStore.searchCycles`
  and one parameter of `CycleSql`.
- A custom `CycleStore` has to implement `searchCycles`, and a custom
  dialect has to pass one statement more to `CycleSql`. Both already have
  to be changed for this version. A store that was compiled against an
  earlier build fails with an `AbstractMethodError` when the list is
  read, and only then.
- The newest cycle of a recurring type is its planned one as a rule. A
  caller that asks for one cycle without a filter on the status gets
  that one.
- Listing scans the cycle table unless it asks for `PLANNED` alone. An
  application that polls the list on a table of 100 000 cycles spends
  about 9 ms per call. With half of these cycles planned, a query for
  `PLANNED` takes 7 ms, because all of them are sorted.
- An overview with counts takes one call more per cycle shown, each with
  a transaction of its own; the counts are therefore not of one moment.
- No change of the schema and no migration. Worker, claim and the pass
  for cycles run no statement more.
- Documents: `docs/concepts.md`, `docs/guide.md`, `docs/java.md`, `docs/sql-recipes.md` (a
  pointer from the view to the call), `CHANGELOG.md`, and a note in
  ADR 0063.

## Decisions taken with the acceptance (2026-12-24)

The maintainer took the eight proposals of the draft.

1. The list has no task counts; `readProgress` gives them per cycle. A
   call for several cycles can be added later.
2. The call is `cycles.read(query)`, as `cycles.find(id)` (ADR 0063), and
   not `cycles.readCycles`.
3. The query is `CycleQuery`, parallel to `TaskQuery`. The KDoc of
   `CycleQuery` and of `CycleTaskDefinition.Query` names the other.
4. The creator is a filter: it selects the cycles of a recurrence.
5. The index on `(created_at DESC, id DESC)` is documented and not
   generated.
6. `CycleStore.searchCycles` has no default and the statement of
   `CycleSql` is required, because custom stores have to be changed for
   this version anyway. This rests on the list being released with
   0.6.0; in a later version a default that refuses is the better
   choice.
7. The order is by creation, with planned cycles among the others: it
   never changes for a row, which the pages rest on.
8. There is no filter for `paused`, the predecessor or a span of time.
   Each can be added later as one more optional attribute.

## Noted during implementation

- The attributes of `CycleQuery` stand in the order types, statuses,
  creator, limit, cursor, where `TaskQuery` begins with the creator. A
  caller by position is told by the types of the arguments.
- `CycleSql.searchCycles` is the parameter after `findCycle`, not the last
  one: a dialect has to be changed in any case, and the reads stand
  together.
- The test of the rule that `PLANNED` is left out for the latest run is in
  the contract of the store; the recurrence itself is not part of it.
- The tests that a queue without `enableCycles()` fails and that the
  Spring provider joins the transaction hold by the code that was there
  before. They pass whatever the statement of the list returns, except
  for the presence of the cycle.

## Noted in the review of the implementation (2026-12-24)

- The decision gave a query by type, status and a limit of 1 as the way
  to the latest run. A cycle that was planned early and starts after one
  created later is not found by it, on either store. The order stays by
  creation; the example now asks for the creator of a recurrence, and the
  documents name `startedAt` for the other cases. A test holds the order.
- A cursor with an id of another type fails in the in-memory store only
  when it meets a cycle of the same creation time. The text said that it
  always fails. Only the text was changed; `readTasks` does the same.
- Tests with more than one act were split.
- The first version of the changed example asked for the creator without
  the type and could return a cycle of another type that a handler had
  started. The general review found it; the example asks for both.
