# The name of a block a handler reports

- Status: accepted
- Date: 2026-12-25

## Context

A handler that throws `ResourceUnavailableException` blocks a resource
until a given time: the one the exception names, or else the one of its
own task (ADR 0035). The worker writes the name of that resource into
the block table as it is. The poll reads every name in that table as an
exact resource or as a `LIKE` pattern: a name with `%`, `_` or a
backslash is a pattern (`PollResourceState`).

The two do not fit together. A handler means one resource, and its name
is often data: `customer:` and the name of the customer, the key of a
shop. With a character that `LIKE` reads in its own way, the block
covers other resources than the reported one:

- `shop_1` also blocks `shop-1` and `shopX1`;
- `%` blocks every task that has a resource;
- `acme\` is a pattern PostgreSQL does not accept. It fails the poll as
  soon as a due task has a resource that begins with `acme` and goes on,
  a second task of `acme\` included. A failed poll claims nothing, not
  even tasks without a resource. Workers that handle only other task
  types go on.

Each of these lasts as long as the reported block. Whoever chooses the
name of a resource, a customer who names a shop for example, can so hold
up the tasks of others.

ADR 0017 names the wildcards in `mail_server` as a known limitation of
the limit table. There a person writes the row, or a developer names the
resource in code. A block is written by the worker, and the handler sees
neither the row nor the rule.

### Measured before the decision

On 2026-12-25 with `main` at `c15f7da`, PostgreSQL 17 in a container,
and a throwaway test. A task with the first resource throws
`ResourceUnavailableException` for an hour and names no resource; then a
task with the second one is enqueued and `runPending` is called.

| Reported | Resource of the other task | PostgreSQL | In-memory store |
|---|---|---|---|
| `shop_1` | `shop-1` | stays `PENDING` | stays `PENDING` |
| `%` | `printer` | stays `PENDING` | stays `PENDING` |
| `acme\` | `printer` | `SUCCEEDED` | `SUCCEEDED` |
| `acme\` | `acme-2` | `runPending` throws `LIKE pattern must not end with escape character` | `SUCCEEDED` |

In the review of this draft, on the same day and in the same way, with
rows written through `resources.block`:

| Row | Resource of the task | Result |
|---|---|---|
| `shop\_1` | `shop_1` / `shop-1` | `PENDING` / `SUCCEEDED` |
| `acme\\` | `acme\` / `acme-2` | `PENDING` / `SUCCEEDED` |
| `\%` | `%` / `printer` | `PENDING` / `SUCCEEDED` |
| `a\b` | `ab` / `a\b` | `PENDING` / `SUCCEEDED` |
| `%\` | `acme` | `runPending` throws, as for `acme\` |

- With `acme\` blocked and a due task of `acme-2`, a due task without a
  resource stays `PENDING`. A queue on the same tables that handles
  another task type runs its task.
- A limit row `acme\` with a limit of 0 fails the poll in the same way;
  with a limit of 1 the task of `acme-2` runs.
- A handler names a resource of 400 characters. With `varchar(200)` the
  task is `FAILED` after one run, with `varchar(400)` it is `SCHEDULED`.
- `ALTER TABLE ... ALTER COLUMN name TYPE varchar(400)` keeps the files
  of the table and of its index: neither is rewritten.

The read of the due groups with 50,000 due tasks over 2,000 resources in
one lane, by the number of blocked resources, median of 20 reads. "Exact"
passes the names as an array of values, "pattern" the same names as
patterns with an escaped `_`:

| Blocked | Exact | Pattern |
|---|---|---|
| 0 | 5.1 ms | 5.3 ms |
| 100 | 4.9 ms | 5.2 ms |
| 1,000 | 11.4 ms | 19.6 ms |
| 1,900 | 24.2 ms | 58.6 ms |

The differences up to 100 names are within the spread of the runs; the
slowest single reads took up to 10 ms there.

Not measured: versions of PostgreSQL other than 17, and stores of an
application.

## Decision

A block that a handler reports covers exactly the resource it names. The
worker escapes the name when it writes the row. The rule for reading the
table stays: a name in it is an exact resource or a `LIKE` pattern.

### Writing

Before the worker hands the block to the store, it puts a backslash in
front of every `%`, `_` and backslash in the name. `shop_1` becomes the
row `shop\_1`, `acme\` becomes `acme\\`, and `partner-api` stays
`partner-api`.

This holds for the resource of the task and for the one the exception
names. `ResourceUnavailableException` names a resource, not a pattern. A
handler that wants to block a pattern calls `resources.block` with it.

`resources.block` and an `INSERT` by an operator keep writing the name as
given, so `partner-api:%` remains the way to block a group.

### Reading

The poll turns every active name into what it stands for, before it
builds the condition for the claims:

- A name without a wildcard, once its escapes are resolved, is an exact
  resource and is passed with the exact names. The rows of handlers
  therefore cost what exact names cost, not what patterns cost.
- Any other name is passed as a pattern.
- A backslash at the end that escapes nothing stands for itself: `acme\`
  is the exact resource `acme\`, and the pattern `%\` is passed as
  `%\\`. A row written before this decision, or by hand, does not fail
  the poll any more.

This happens in the worker, once per poll and per active row. The
statements and the stores do not change.

### Lifting a block

`resources.unblock(name)` removes the row with the name as given and,
when the name contains one of the three characters, also the row with the
escaped name, in a second transaction. `unblock("shop_1")` therefore lifts a
block that a handler reported for `shop_1`, and so does
`unblock("shop\\_1")` in Kotlin or Java source, with the name
`readBlocks` returns. It returns true when at least one row went. A call
with a pattern, `unblock("partner-api:%")`, also lifts the block of a
resource that has exactly this name, and `unblock("shop\\_1")` the one of
a resource that is literally called `shop\_1`.

An operator with SQL uses the name in the table. The recipe shows it:

```sql
DELETE FROM pendenz_resource_block WHERE name = 'shop\_1';
```

### What a listener hears

`TaskListener.onResourceBlocked` passes the name as it is in the row, the
escaped one for a report of a handler. Its documentation says today that
the value is an exact name or a `LIKE` pattern, and that stays true.

### The width of the column

An escaped name is up to twice as long as the resource. The generated
block table gets `name varchar(400)` instead of `varchar(200)`, so that
every resource the generated task table takes fits.

An existing table keeps its column. When the escaped name does not fit,
PostgreSQL refuses the outcome, and the task is `FAILED` after that one
run (ADR 0048). With `varchar(200)` this meets a resource of 195
characters with six `_`, which fits today and has 201 characters
escaped. Widening the column avoids it.

The schema check, which compares the width of this column with the
resources fixed on task types, compares it with their escaped names, as a
warning as before.

### What stays as it is

- The limit and the rate table: a name there is an exact resource or a
  pattern, and `mail_server` in a limit row matches `mailXserver`
  (ADR 0017). That includes the row a task type seeds for
  `TaskResourceAssignment.fixed("mail_server", 2)`. A limit row that ends
  in a single backslash and has a limit of 0 still fails the poll.
- `resources.block` with a name that comes from data. The application
  escapes it, or avoids the characters in the names of its resources.
- A second report never shortens a block. An operator's row `shop_1` and
  a handler's row `shop\_1` are two rows, and each blocks for its time.
- Rows written before the update keep their meaning, wildcards included,
  until they expire.

### Tests

In the contract tests of the stores, or with both stores through
`runPending`:

- a handler reports `shop_1`: a task of `shop-1` runs, one of `shop_1`
  stays `PENDING`;
- the same for `%` with a task of `printer`, and for `acme\` with a task
  of `acme-2`;
- a handler names `partner_api` in the exception: `partner-api` runs;
- `resources.block("partner-api:%", ...)`: every resource with that
  prefix waits, as today;
- a row `acme\` in the table: a task of `acme-2` runs, and one of `acme\`
  stays `PENDING`;
- a row `%\`: a task of `acme` runs, and one of `acme\` stays `PENDING`;
- a row `a\b`: a task of `ab` stays `PENDING`, and one of `a\b` runs;
- `unblock("shop_1")` after a report for `shop_1`: true, and the task
  runs; `unblock` with the name from `readBlocks`: the same; `unblock`
  without a row: false;
- two reports for `shop_1`, the second one earlier: one row with the
  later time.

On PostgreSQL:

- a resource of 200 underscores in the generated tables: the block is
  written;
- the same resource with a block table of `varchar(200)`: the task is
  `FAILED` and no block is written;
- the schema check for a fixed resource that fits the column and whose
  escaped name does not: a warning; for one whose escaped name has the
  width of the column: none.

## Rejected alternatives

- **Leave it and document it**, as ADR 0017 does for limits. The person
  who reads the documentation is not the one who chooses the name when it
  comes from data, and every handler with such names would have to escape
  them itself.
- **A column that says whether the name is a pattern.** The name in the
  row would be the name of the resource. Every existing block table would
  need the column, an exact row and a pattern of the same name would need
  a wider key, and an `INSERT` by an operator one more value.
- **Escape only the resource of the task**, and take the one the
  exception names as a pattern. A handler could go on reporting
  `partner-api:%`. The named resource can come from data as well, and the
  same exception would read a name in two ways.
- **Compare exactly first and as a pattern only when no resource has that
  name.** A block for `shop_1` would depend on which tasks exist at the
  moment.
- **Refuse a resource with one of the three characters at the enqueue.**
  `_` is common in names, and applications that never block a resource
  would have to rename theirs.
- **Drop patterns from the block table.** No escaping would be needed.
  Blocking a group such as `partner-api:%` is documented and tested since
  ADR 0035.
- **A public function that escapes a name.** It would serve calls of
  `resources.block` with names from data. No application has asked for
  it, and it can be added later without a change of this decision.

## Consequences

- A resource named by a customer blocks only itself when a handler
  reports it, and no name in the block table fails the poll.
- A handler that throws `ResourceUnavailableException` with a pattern as
  its resource blocks nothing but a resource of exactly that name. No
  message says so. `CHANGELOG.md` names it as a break, with
  `resources.block` as the replacement. That call has a transaction of
  its own and is not taken back when the outcome is not recorded.
- A handler that escapes the name itself, as ADR 0017 advises for limit
  rows, and throws with `shop\_1` blocks only a resource literally called
  `shop\_1`. No message says so either. `CHANGELOG.md` names it as a
  second break: such a handler passes the plain name.
- In both cases every further task of the resource is claimed once, runs
  into the unavailable resource and defers itself, as it does without a
  block table.
- `name` in the block table, `readBlocks` and `onResourceBlocked` show
  `shop\_1` for the resource `shop_1`. A dashboard that joins the table
  with `=` on the resource finds no row for such a name; one that uses
  `LIKE` does.
- A `DELETE` by an operator that names `shop_1` finds no row of a
  handler. The recipe says so.
- New tables have a wider column. An existing one can be widened with
  `ALTER TABLE ... ALTER COLUMN name TYPE varchar(400)`, which rewrites
  neither the table nor its index. Without it, a task whose escaped name
  does not fit is `FAILED` instead of deferred. `CHANGELOG.md` says so in
  the notes on the update.
- While workers of both versions run, one of the version before writes
  the unescaped name and the block covers what it covers today. It reads
  an escaped row correctly.
- `unblock` sends a second `DELETE`, in a transaction of its own, for names
  with one of the three characters. When it fails, the row with the name
  as given is gone and the call throws; it can be repeated. The poll sends no additional statement.
- No public signature changes, and none of `ResourceBlockStore`,
  `SqlDialect` or `TaskStore`.
- Documents that change: the section on decisions in `docs/concepts.md`,
  which also says that a name from data is escaped before it is passed to
  `resources.block`, the paragraph on `resources.block` in `docs/guide.md`,
  "Lift or set a block" in `docs/sql-recipes.md`, the KDoc of
  `ResourceUnavailableException`, `ResourceBlock`, `resources.block`,
  `resources.unblock` and `onResourceBlocked`, `CHANGELOG.md`, and a note
  in ADR 0035.

## Decisions taken with the acceptance (2026-12-25)

All seven as proposed.

1. A reported name is kept exact by escaping it in the row. The block
   table gets no column that says whether a name is a pattern.
2. The resource named in the exception is exact, like the task's own.
3. `unblock` removes the row with the name as given and the one with the
   escaped name.
4. A listener hears the name as it is in the row.
5. The generated column has 400 characters.
6. A backslash at the end of a row that escapes nothing stands for
   itself.
7. A public function that escapes a name for `resources.block` is not
   part of this decision.

## Noted during implementation

- **No break against a release.** The block table and
  `ResourceUnavailableException` are not in 0.5.0, the last release.
  `CHANGELOG.md` describes the state against that release, so it has
  neither the two breaks nor the note on the update that the consequences
  name. The entry on ADR 0035 says that a reported block is exact. The
  breaks and the narrow column concern only an application that runs a
  build of `main`; the block table is widened there with the statement
  under "Consequences".
- The three functions on patterns are internal and beside
  `createLikeRegex`: `createExactLikePattern` escapes a name,
  `findExactText` returns the one text a pattern matches, or null when it
  has a wildcard, and `resolveLikePattern` doubles a backslash at the end
  that escapes nothing.
- The escaping happens where the decision of the handler becomes a
  requested block (`HandlerDecisionMapper`), so the row and the listener
  have the same name. The warning of a queue without
  `enableResourceBlocks()` names the resource as the handler gave it.
- The finding of the schema check names both forms when they differ: "the
  resource mail_server, escaped as mail\_server, has 12".
- The cases named for both stores are in the contract test of the block
  store, with a queue on each store. What a listener hears is tested with
  the in-memory store alone, the column widths on PostgreSQL.
- Found and not changed: a block reported for a blank resource, which the
  enqueue accepts, is written, and `resources.readBlocks` refuses that
  row until it is gone.

## Noted in the review of the implementation (2026-12-25)

- **Changed: `unblock` uses two transactions.** The decision had both
  deletes in one. The maintenance sweep deletes expired rows in one
  statement and in the order it finds them. With a row of an operator and
  one of a handler for the same resource, both expired, `unblock` and the
  sweep could each hold the row the other waited for. Reproduced on
  PostgreSQL 17: `deadlock detected`. With a commit between the two
  deletes both sides end. A fixed order would need the sweep to lock its
  rows sorted as well.
- **Left as a limit:** in a transaction of the caller that the connection
  provider joins, both rows stay locked until its end, and the deadlock
  remains possible. PostgreSQL fails one side: the sweep logs it and
  deletes the rows in the next pass, or the caller gets the exception.
  The KDoc of `unblock` says so.
- Checked without a finding: every text of up to four characters out of
  `%`, `_`, the backslash and `a`, 340 in all, against `LIKE` of
  PostgreSQL. The escaped form matches only the text itself, and a row
  without a wildcard matches only the text the poll compares it with.

## Changed afterwards (2026-12-25)

- **A block of a blank resource can be read.** `ResourceBlock` no longer
  refuses a blank name, so `resources.readBlocks` lists the row a handler
  wrote for such a resource, and `unblock` lifts it. `resources.block`
  still refuses a blank name.
- **A limit or rate row that ends in a single backslash no longer fails
  the poll.** "What stays as it is" left the limit row with a limit of 0
  in place. A rate row failed it as well, once a start of a resource that
  begins like the row was counted. Both are now read like a row of the
  block table: the backslash stands for itself, `acme\` as if it were
  written `acme\\`, also where the longest name is chosen. The worker
  passes the limit rows to the claim in that form; the statement that
  counts the starts doubles the backslash itself. With 1 to 100 rates and
  100 to 10,000 starts inside the window it took as long as before on
  PostgreSQL 17, 0.2 to 2.1 ms, medians of 25 runs in turn with the
  statement before.
- Left as a limit: two rows `acme\` and `acme\\` name the same resource
  and have the same length once the backslash is doubled. When one of the
  two limits is 0, PostgreSQL pauses the resource; the in-memory store
  takes the row that was written first. The same tie exists between two
  patterns of one length that both match. Before, the poll failed for
  such a pair.
- Not changed: the recipes for limits and rates in `docs/sql-recipes.md`
  compare with `LIKE name`, and PostgreSQL refuses them for such a row.
