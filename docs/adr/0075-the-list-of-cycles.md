# The list of cycles

- Status: proposed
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
- **The documentation describes it for the progress of a cycle** and does
  not name it as the way to list cycles.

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
generated index on planned cycles. With an additional index on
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
val latest = pendenz.cycles.read(CycleQuery(types = setOf("send-invoice"), limit = 1)).firstOrNull()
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
  on this queue: another process may start its cycles.
- `limit`, 50 when not given, from 1 to 1000. Another value throws
  `IllegalArgumentException` when the query is created.
- `cursor: CycleCursor?`, a creation time and an id.
  `continueAfter(lastCycle)` returns the query for the next page.
- `builder()` and `toBuilder()`, for callers without named arguments.

`read()` without a query returns the newest 50 cycles.

### The order

By `created_at` and then by id, both descending. A planned cycle is
sorted by the time it was planned, not by its start time. The order of a
row never changes, so pages do not repeat a cycle, also when new cycles
arrive or a status changes between two pages. A cycle whose status
changes between two pages is matched against the filter as it stands when
its page is read.

`created_at` comes from the clock of the queue that inserted the row, or
from the SQL that did. A row that is committed late, or written by a
machine whose clock is behind, can appear at a place that a caller has
already paged past. `readTasks` has the same limit.

### The store

`CycleStore` gets `searchCycles(transaction, query)`, and `CycleSql` the
statement for it, a function of the query, as `TaskSql.search` is. The
values are bound; only the mapped names are in the text. The default of
the store method throws `UnsupportedOperationException`, as
`findNewestCycle` does (ADR 0059), and the parameter of `CycleSql` is the
last and null when not given. An existing store or dialect goes on
working for everything but the list.

The read runs in a read transaction of its own, takes no lock and logs
nothing. A cycle that was started on the caller's connection is in the
list after the commit. An error of the database reaches the caller.

The in-memory store gives the same filters, order and pages. It reads
under its one lock, so a page is one state of the store.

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
  break, and with a cycle started between two pages;
- a planned cycle with a later start time: sorted by its creation;
- a cycle whose type is not registered on the queue: is returned.

PostgreSQL:

- a table with renamed columns and a UUID id: list and second page;
- a cycle started on the caller's connection: missing before the commit,
  there after it.

Without a database:

- a limit of 0 and of 1001 throws, 1 and 1000 do not;
- a store that does not implement the search:
  `UnsupportedOperationException`;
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
- A custom `CycleStore` keeps compiling and refuses the list. A custom
  dialect that calls the constructor of `CycleSql` compiles unchanged and
  has to be compiled again.
- Listing scans the cycle table unless it asks for `PLANNED` alone. An
  application that polls the list on a table of 100 000 cycles spends
  about 9 ms per call.
- An overview with counts takes one call more per cycle shown, each with
  a transaction of its own; the counts are therefore not of one moment.
- No change of the schema and no migration. Worker, claim and the pass
  for cycles run no statement more.
- Documents: `docs/concepts.md`, `docs/java.md`, `docs/sql-recipes.md` (a
  pointer from the view to the call), `CHANGELOG.md`, and a note in
  ADR 0063.

## Open decisions

Each with the proposal this draft follows.

1. **Task counts.** Left out; `readProgress` per cycle (proposed). Or a
   second call for the progress of several ids, in this decision; or
   counts in every row.
2. **Name of the call.** `cycles.read(query)`, without a repeated word,
   as `cycles.find(id)` (ADR 0063) (proposed). Or `cycles.readCycles`,
   parallel to `readTasks`.
3. **Name of the query.** `CycleQuery`, parallel to `TaskQuery`
   (proposed). It stands beside `CycleTaskDefinition.Query`, the SQL that
   selects the tasks of a cycle; the KDoc of both names the other. Or
   `CycleSearchQuery`.
4. **Filter by creator.** Included: it tells the cycles of a recurrence
   from those started by hand (proposed). Or types and statuses only.
5. **Index.** Documented, not generated (proposed). Or part of
   `createCycleTable`, which existing tables would need as a migration.
6. **Custom stores.** A default that refuses (proposed). Or an abstract
   method, which breaks them at compile time.
