# A promotion that fails

- Status: accepted
- Date: 2026-11-26

## Context

A task that is not due yet is `SCHEDULED`, a task that waits for its
next attempt is `RETRY_PENDING`. A worker claims only `PENDING` rows.
The first statement of every poll therefore promotes what has become
due (`TaskStore.promoteDue`):

```sql
UPDATE task SET status = 'PENDING', version = version + 1
WHERE id IN (
    SELECT id FROM task
    WHERE status IN ('SCHEDULED', 'RETRY_PENDING') AND run_at <= ?
    FOR UPDATE SKIP LOCKED
)
```

Three properties of it matter here:

- It runs in the poll's transaction. When it fails, the poll fails, and
  the worker claims nothing.
- It covers the whole table, not the task types of the worker. Every
  worker promotes for all.
- It has no limit. It takes every due row at once.

The schema belongs to the application (principle 2). The promotion
writes only the status and the version, and still the application's
schema can refuse it:

- a partial unique index on the status, such as `UNIQUE (customer_id)
  WHERE status = 'PENDING'` for "at most one waiting task per
  customer", when two scheduled tasks of one customer become due;
- a `CHECK` over the status and another column, which let the row be
  inserted as `SCHEDULED` and does not let it become `PENDING`;
- a trigger on `UPDATE` that raises, by rule or because its own write
  failed, for example an audit trigger whose insert is refused;
- a row-level security policy whose `WITH CHECK` the new status does
  not meet, or a table partitioned by status without a partition for
  `PENDING`.

The first and the third are measured below. The others follow from how
PostgreSQL treats such rows and were not tried.

Without any rule of the application, a statement timeout can end the
statement when many rows are due at once, for example after an outage
of the workers.

ADR 0049 treats the expired locks of the same poll. Its first draft
measured that a trigger which refuses the promotion of one row stops a
worker that does not handle the row's type.

ADR 0049 left one limit behind, because it changed no statement. A row
whose expired lock cannot be recorded is set aside in the worker's
memory, and the statement that reads the expired locks does not know of
it. Such rows stay `RUNNING` with the oldest expired locks, so every
poll reads them first: the whole row with its payload, locked `FOR
UPDATE` until the poll ends, only to be skipped. The worker asks for a
hundred rows plus the number set aside to get past them. With a few
rows that is nothing; with hundreds, the read of every poll of every
worker of the type grows by as many rows. Read from the code, not
measured. This ADR changes the statements of the poll anyway and takes
the limit away with them.

### Measured before the decision

Measured on 2026-11-26 against PostgreSQL 17 with today's code. One
worker that handles only the type `send-reminder`, poll interval 50 ms.
Twenty `send-reminder` tasks are `PENDING`.

- **A trigger that raises on every update of one row**, which is
  `SCHEDULED`, due and of another type: none of the twenty reminders
  had run after 3 s.
- **Partial unique index** `(customer_id) WHERE status = 'PENDING'`,
  two due `SCHEDULED` tasks of another type for the same customer, and
  one more due `SCHEDULED` reminder: none of the twenty-one reminders
  had run after 3 s. 51 polls failed in that time with SQL state
  `23505`, `duplicate key value violates unique constraint`.
- **How long the statement takes.** Run by hand in a transaction that
  was rolled back, on a table with the generated indexes: 0.74 s for
  100 001 due rows, 4.2 s for 500 001.
- **Statement timeout.** With `statement_timeout` at 1 s and 500 001
  due rows, no reminder had run after 8 s and all 500 001 rows were
  still `SCHEDULED`; eight polls had failed with `canceling statement
  due to statement timeout`, SQL state `57014`.

Read from the code, not measured: the partial index `_due_idx` on
`run_at` serves the search for due rows (ADR 0028), and the worker
polls only when it has a free permit, so a busy worker promotes when a
handler ends.

### Measured for the statements of this draft

Measured on 2026-11-28 against PostgreSQL 17 in a local container, with
the statements written by hand as this draft describes them, over JDBC
and on a table with the generated indexes. The statements are medians
of seven to twenty runs, each case of the pass ran once or twice.

- **A batch in two statements**, the read of the ids and the update by
  ids. With 100 001 due rows: 15 ms for a batch of 1 000, 85 ms for
  10 000 (read 8 ms, update 77 ms), 775 ms for 100 000. With 500 001
  due rows the medians are the same. On that table single runs took
  seconds, one read of 100 000 ids 34 s, after updates of all rows had
  been rolled back before them.
- **The update with the lock in it**, `WHERE id IN (SELECT ... WHERE id
  = ANY (?) ... FOR UPDATE SKIP LOCKED)`, after the same read: 82 ms
  for 10 000 rows where the plain update takes 72 ms, 17 ms for 1 000
  where it takes 10 ms.
- **The read with ids to leave out**, the ids being those of the oldest
  due rows, which the read meets first. For a batch of 10 000: 4 ms
  without ids, 7 ms with 100, 27 ms with 1 000, 362 ms with 10 000.
  For 100 rows: 0.6 ms, 0.6 ms, 1.1 ms, 3.7 ms. The plan walks
  `_due_idx` and does not sort; the ids are a filter on each row.
- **The read of the expired locks**, 1 200 `RUNNING` rows with an
  expired lock and a payload of 2 kB, the 1 000 oldest set aside:
  1.6 ms for a hundred rows with nothing set aside, 6.7 ms for the
  1 100 rows ADR 0049 reads to get past them, 1.5 ms for a hundred
  rows with the 1 000 ids left out.
- **The pass in halves** over a batch of 10 000 with a trigger that
  refuses some rows, every half a transaction on one connection:

  | Refusing rows | Bound on rows set aside | Transactions | Time | Promoted |
  |---|---|---|---|---|
  | 1 | none | 28 | 0.3 s | 9 999 |
  | 10, spread evenly | none | 218 | 0.35 s | 9 990 |
  | 100, spread evenly | none | 1 526 | 1.1 s | 9 900 |
  | 500, spread evenly | none | 5 422 | 2.5 s | 9 500 |
  | 500, spread evenly | 100 | 1 086 | 0.5 s | 1 894 |
  | all 10 000 | 100 | 208 | 0.1 s | 0 |

  A half as one statement and a half as a locking read followed by the
  update took the same time within 0.3 s, in both directions.

- **Polls that fail after the update of a full batch**, a hundred in a
  row, each rolling back 10 000 promoted rows, with no vacuum between
  them. The read of the next batch took 4 to 12 ms throughout, as
  before the first, and its plan read the same number of pages. The
  table with 100 001 rows grew from 12 MB to 132 MB and held 1 000 000
  dead row versions, its indexes grew from 18 MB to 34 MB.
- **The run of 34 s named above was not met again.** After three
  updates of all 500 001 rows, each rolled back, the read of 100 000
  ids took 150 ms the first time, 106 ms of it reading pages, and
  about 40 ms after that. What made the one run slow is not known.

Not measured: a pass against a database that is not local, and with a
connection pool that hands out a connection per transaction.

## Decision

The promotion takes a bounded number of rows per poll. When it fails in
a poll, the worker finds the rows that fail it, sets them aside and
polls again.

### The promotion reads, then writes, a bounded batch

The one statement becomes two, both in the poll's transaction as today:

1. read the ids of due rows, oldest `run_at` first, at most the batch
   size, locked `FOR UPDATE SKIP LOCKED`, leaving out the ids the worker
   has set aside (below);
2. promote the rows with these ids, still guarded by status and
   `run_at`. The update locks the rows itself, `FOR UPDATE SKIP
   LOCKED`, as today's statement does. In the poll that changes
   nothing, since the read holds the locks already. It lets the same
   statement serve the pass below, which has no read before it.

When nothing is due, the poll runs the read and no update: one
statement, as today.

The batch size is `WorkerOptions.promotionBatchSize`, 10 000 by default
and at least 1, next to `retentionBatchSize`. The Spring starter binds
it as `pendenz.worker.promotion-batch-size`. A batch of 10 000 was
measured at about 0.1 s for both statements.

A poll that promoted a full batch is followed by the next poll without
waiting, whether it claimed or not, as far as the worker has a free
permit.

### A promotion that fails is repeated in halves

When the second statement throws, the poll's transaction is rolled back
as today, and the worker knows that it failed at the promotion. If the
database answered, that is, an `SQLException` with an SQL state outside
class 08 is among the causes (the rule of ADR 0049), it then

1. promotes the ids of the batch **in halves**: each half in a
   transaction of its own that runs the second statement alone, and a
   half that throws is halved again, the older half first, down to
   single rows. One refusing row among 10 000 costs 28 transactions,
   measured at 0.3 s;
2. **sets aside** each single row whose promotion throws;
3. **polls again** at once, in one transaction as before.

The ids come from the read of the poll that failed. Between that read
and a half's transaction a row can have changed; the guard of the
update leaves such a row alone. A row that another transaction holds
at that moment is skipped: the half neither waits for it nor sets it
aside, and a later poll reads it again. Two workers that run a pass
over the same ids therefore do not wait for each other.

The poll that failed is logged at WARN with its exception. A worker
that is stopping finishes the transaction it is in and does not go on.

The poll after a pass can fail at the promotion again: rows that
refuse are left, or another worker's pass held the row. What follows
depends on the pass before it, whatever number of rows it set aside:

- it **promoted at least one row**: the database writes, so the
  refusals are those of rows. The next pass follows at once, without
  an ERROR entry and without the poll interval, up to ten passes in a
  row;
- it **promoted none**: the failure may be the database's. The poll is
  logged at ERROR as a failed poll is today, and the poll after the
  poll interval starts the next pass.

`runPending` follows the same rule inside one call: it goes on while
its passes promote rows, and it throws the exception of the poll when
a pass promoted none and the poll after it fails.

The promotion comes before the expired locks in a poll, so the poll
after a pass can also fail at an expired lock. The pass of ADR 0049
then runs and the poll is repeated. That pass runs once per poll as
ADR 0049 decided; only the pass for the promotion is repeated by the
rule above.

Without an answer of the database there is no pass, and the poll fails
as today. The same holds inside the pass: a half that throws without
an answer of the database is not halved. It ends the pass, and the
poll that started the pass fails with that exception like any other
poll. Rows the pass has set aside before stay set aside.

### The pass is bounded

An error that does not come from a row answers with an SQL state too:
a database that has become read-only after a failover (`25006`), a
missing privilege (`42501`), a full disk (`53100`). Every half then
throws, down to every single row. Two bounds keep that small:

- **A pass sets aside at most 100 rows.** With the hundredth it ends,
  and the worker polls again as after any pass. If rows that refuse are
  left, that poll fails at the promotion again, and the rule above
  says when the next pass follows.
- **A worker has at most 1 000 rows set aside for the promotion.**
  A pass ends when the worker reaches that number, and a poll that
  fails at the promotion while the worker is at it starts no pass: it
  fails as today, and the ERROR entry says that the bound is reached.

Both are constants, not options. Rows that are set aside stay so for
their time, also when the error was not theirs.

When the poll failed at the promotion with SQL state `57014`, the
statement cancelled, the WARN entry names `promotionBatchSize` as the
option to lower. The pass runs as after any other answer. A timeout
shorter than a batch takes meets every poll, so the entry carries the
stack trace once per lock timeout and the message alone in between.

### A row that is set aside

A row that is set aside keeps its status, `SCHEDULED` or
`RETRY_PENDING`, and its `run_at`. The worker

- logs the exception at ERROR, with the id of the row;
- keeps the id in memory and leaves the row out of its batches until
  one lock timeout has passed. After that the row is part of a batch
  again; if it still refuses, that poll fails and the pass sets it
  aside again;
- logs a row that it sets aside again at ERROR with the id and the
  message of the database, without the stack trace. For that it
  remembers the id for one more lock timeout after the time aside has
  passed. The WARN entry of the poll that failed carries the stack
  trace of that refusal.

The read leaves these ids out by itself: the worker binds them as an
array, and the statement carries `AND id <> ALL (?)`. Rows set aside
are neither read nor locked and take no place in a batch. The ids are
a filter on every row the read meets: with the 1 000 ids a worker can
hold, a read of 10 000 rows was measured at 27 ms instead of 4 ms, a
read of 100 rows at 1.1 ms instead of 0.6 ms.

The ids are kept per worker and are lost with it. Every worker on the
table finds such a row for itself, whatever types it handles.

No listener event. The row is overdue and shows as such: in the
backlog of `Pendenz.backlog()` and in the gauge
`pendenz.tasks.backlog.oldest` of `pendenz-micrometer`.

### The read of the expired locks leaves out rows set aside

The read of the expired locks (ADR 0049) gets the same parameter: the
ids of the rows whose expired lock the worker has set aside, bound as
an array and excluded by `AND id <> ALL (?)`. The worker then asks for
the hundred rows of a poll and no longer for the rows set aside on top,
and it filters nothing after the read. With no row set aside the array
is empty and the statement returns what it returns today.

When the time aside of a row has passed, the worker drops its id from
the array, and the next poll reads and writes the row again, as ADR
0049 decided.

What ADR 0049 logs is not changed here: a row that still refuses is
logged at ERROR with its stack trace once per worker and lock timeout.

### What stays as it is

- The promotion in the poll's transaction, and a poll without a fault
  with one transaction.
- Every worker promotes for the whole table.
- The claim. A row that refuses its claim stops the workers of its
  type (ADR 0049).
- The schema and its indexes.
- A rule that the database checks at the commit: a deferred constraint
  trigger, or an exclusion constraint that is `DEFERRABLE INITIALLY
  DEFERRED`. The update passes and the commit of the poll throws. The
  worker cannot tell that failure from one of the claim, starts no
  pass, and the poll fails as today. The guide names this limit.
- How ADR 0049 logs a row and how long it sets it aside.

### Tests

Contract tests for both stores: the read returns due rows of both
statuses, oldest first, up to the limit, without the ids it is told to
leave out; the update promotes the given ids and leaves a row alone
that is not due or has another status; the read of the expired locks
leaves out the ids it is given and returns the rows after them.

End-to-end on PostgreSQL, with a short lock timeout and poll interval:

- a trigger that refuses the promotion of one row, beside due tasks of
  another type: the others run, the row keeps its status; after the
  trigger is dropped it runs;
- the partial unique index with two due tasks of one customer: one
  runs, then the other;
- more due rows than the batch size, with a small batch size: all run;
- a store of the test whose promotion throws without an SQL state: no
  row is set aside, and the rows are promoted once it stops throwing;
- `runPending` with a row that refuses its promotion: returns, having
  run the other tasks;
- a row of the batch that another transaction holds during the pass:
  it is neither promoted nor set aside, and it is promoted after that
  transaction ends;
- the partial unique index with more than 100 customers that have two
  due tasks each, beside due tasks of another type, with a poll
  interval longer than the test waits: all first tasks and the others
  run;
- more than 100 rows that a trigger refuses, older than the due tasks
  of another type: a pass sets aside 100, the pass of a later poll the
  rest, then the others run;
- two workers of different task types on one table and one row that
  refuses its promotion, beside due tasks of both types: the tasks of
  both types run, and the row keeps its status;
- a row that refuses its promotion and a row whose expired lock cannot
  be recorded, in one poll, with a poll interval longer than the test
  waits: both are set aside and the due tasks run;
- `runPending` with the unique index and more than 100 such customers:
  returns, having run the first tasks; with more than 100 rows a
  trigger refuses, older than everything else: throws;
- a plan test: the read walks `_due_idx` in order and does not sort,
  with and without ids to leave out;
- the test of ADR 0049 with 101 rows that cannot be recorded before a
  newer expired lock stays as it is and passes on the changed read.

Behind a store of the test that throws: a half that throws without an
SQL state ends the pass, the poll throws that exception, and the rows
set aside before stay set aside; a promotion that every row refuses is
given up after 100 rows; a worker with 1 000 rows set aside starts no
pass and its poll throws; passes that each promote a row and leave the
poll failing end after ten in a row.

Unit tests: `WorkerOptions` refuses a batch size below 1; the halving
over a batch with one, several and only refusing rows. In the starter:
the property is bound, and its metadata. In Java: the builder sets the
option.

## Rejected alternatives

- **Leave it and document it.** A rule as plain as the unique index
  above stops every worker on the table.
- **A limit alone.** It ends the timeout. A refusing row is among the
  oldest due rows and would be in every batch.
- **Row by row instead of halves.** Simpler. One refusing row in a
  batch of 10 000 would cost 10 000 transactions before the worker
  claims again.
- **The promotion in a transaction of its own before every poll.** Its
  failure would never touch the claim. Every poll would take a second
  connection and commit, also the polls that find nothing due.
- **Promote in the maintenance sweep.** The poll would not meet the
  promotion at all. The sweep runs once a minute by default, so a due
  task would wait up to a minute longer, and the sweep can be switched
  off.
- **Promote only the worker's task types.** A refusing row would stop
  only the workers of its type, as a refused claim does. Rows of a type
  no running worker handles would stay `SCHEDULED` after they are due,
  which changes what the views and the backlog show, and `_due_idx`
  does not lead with the type.
- **Keep `promoteDue` and add the two statements as optional ones.** A
  dialect or store of an application would keep working without
  change, as with `TaskSql.replaceWaiting` (ADR 0044). It would then
  have no limit and no pass, and the worker two paths.
- **Set the row aside in the database**, with a status or a column. A
  status would be a new one in the model (ADR 0002), and the row
  refuses the very write that would set it.
- **Leave the read of the expired locks as ADR 0049 left it.** No
  change beyond the promotion. The read would keep growing with the
  rows set aside, and a second ADR would break the same statement set
  of a dialect again.
- **The promotion behind a savepoint of the poll's transaction.** A
  promotion that throws would be rolled back alone, and the same poll
  could still claim. `StoreTransaction` (ADR 0006) has no savepoint;
  every store and every `ConnectionProvider` of an application would
  have to provide one, also where the transaction belongs to Spring.
  The poll after the pass claims what that poll would have claimed.
- **No bound on the rows a pass sets aside.** One pass would get past
  any number of refusing rows; 500 among 10 000 were measured at 5 422
  transactions and 2.5 s. A database that refuses every write would
  cost about 20 000 transactions per batch and leave 10 000 rows set
  aside, with an ERROR entry each.
- **Tell an error of the database from one of a row by its SQL state.**
  No bound would be needed. The classes do not separate the two: `42`
  holds the missing privilege and the error inside a trigger of one
  row, and a trigger can raise any state.
- **A smaller batch after a pass that set no row aside**, on the
  reading that the batch was too large for a statement timeout. A pass
  also sets nothing aside when the error has passed meanwhile or when
  another transaction held the refusing row, and the batch would
  shrink without anyone having set it.
- **Try a row alone before the poll once its time aside has passed,
  and double the time with each refusal.** No poll would fail for a
  row that refuses for good. With the unique index above, where a
  refusal ends by itself, the second task would wait longer each time.
  ADR 0049 brings its rows back through the poll, and the worker would
  have two ways for the same thing.
- **The next pass at once after every pass**, whether it promoted a
  row or not. More than 100 refusing rows at the
  head of a batch would not cost a poll interval per hundred. A
  database that refuses every write would then set aside 1 000 rows
  in ten passes within about a second, where the poll interval
  between the passes gives it time to write again.
- **Wait for a row that another transaction holds in a half** instead
  of skipping it. A worker's pass would not end before it has tried
  every row. Two passes over the same ids could wait for each other's
  rows in different order, which the database ends as a deadlock.
- **A commit that throws starts a pass too.** The halves commit one by
  one and would find a row whose rule is checked at the commit. The
  worker cannot tell that commit from one that failed for the claim,
  and would run a pass after each of those.
- **A fixed batch size.** One option less. The right size depends on
  the statement timeout and on how many rows the application lets
  become due at once.

## Consequences

- A row that refuses its promotion no longer stops any worker. It
  stays overdue until someone repairs it, and each worker logs it once
  per lock timeout, with the stack trace the first time.
- That holds up to the bounds. With more than 100 refusing rows in a
  batch the worker claims nothing until it is past all of them. Where
  the passes promote rows between the refusing ones, they follow each
  other; a pass of 100 took up to 1.3 s in the measurement. Where the
  hundred oldest rows of a batch all refuse, the pass promotes none
  and the worker gets past 100 per poll interval, with an ERROR entry
  for each poll in between. With 1 000 rows set aside a further
  refusing row stops the worker as today, until the time aside of the
  first ones has passed.
- With several workers on the table, a pass can end without having
  met the refusing row, because another worker's pass held it and the
  half skipped it. The poll after that pass fails again; when the
  pass promoted nothing, that costs the worker a poll interval and an
  ERROR entry before its next pass finds the row.
- A poll that fails after its update leaves the rows of its batch as
  dead row versions until a vacuum, up to the batch size per poll; a
  hundred such polls were measured at 120 MB on the table. Today a
  failed promotion leaves a dead version of every due row. The reads
  of the poll were not slower for it.
- An error of the database that answers with an SQL state costs a
  worker at most ten passes of about 200 transactions and 1 000 ERROR
  entries, where the poll alone fails today. The up to 1 000 rows set
  aside by it are promoted one lock timeout later, also when the
  database writes again before that.
- A rule checked at the commit still stops every worker on the table.
- A statement timeout no longer meets a promotion of unbounded size.
  With a timeout shorter than one batch takes, every poll fails at the
  promotion and is repeated in halves; the batch size is then too
  large for that timeout and is lowered by the option, which the WARN
  entry of each such poll names. The worker does not lower it itself.
- With more due rows than the batch size, tasks become `PENDING` in the
  order of `run_at`, a batch per poll. A due task of high priority can
  wait behind older due rows until its batch comes; today all become
  `PENDING` at once and the claim orders them by priority. A backlog of
  500 000 rows takes 50 polls at the default.
- The unique index for "one waiting task per customer" works as a
  queue per customer: the second task is set aside and promoted up to
  one lock timeout after the first was claimed, with an ERROR entry
  each time it is refused, and a poll that fails and is repeated each
  time. More than 1 000 such rows at once stop the worker. A limit of
  1 on a resource per customer (ADR 0017) states the same rule without
  a refused write; the guide points to it.
- When rows are due, the poll runs two statements for the promotion
  where it runs one today.
- The worker has state between polls: the rows it has set aside.
  `runPending` builds a worker per call, so each call meets such a row
  once. More than 100 refusing rows of which a pass promotes none make
  every call throw, since the next call starts at the same rows.
- A poll no longer reads or locks rows the worker has set aside,
  neither for the promotion nor for the expired locks. The array of
  ids a poll binds grows with the rows set aside, one id each, up to
  1 000 for the promotion. For the expired locks ADR 0049 sets no
  bound.
- Public API: `TaskStore.promoteDue` is replaced by a read of due ids
  and a promotion by ids, and `TaskSql.promoteDue` by the two
  statements; `TaskStore.expiredLocks` gains the ids to leave out, and
  `TaskSql.expiredLocks` binds them. That breaks a store or a dialect
  of an application; the changelog names it under Changed. `WorkerOptions.promotionBatchSize`
  with its builder method, and the property of the starter with its
  metadata. All visible in the `*.api` files.
- Documentation: the guide's table of worker options and its section
  "Create the table" (what the worker writes without a handler), the
  Spring documentation, `concepts.md` where it describes the stores, a
  note in ADR 0028 on the statement `_due_idx` serves.

## Decisions taken with the acceptance (2026-11-28)

All as proposed.

1. The promotion takes a batch per poll, oldest first.
2. The batch size is an option of the worker, `promotionBatchSize`,
   with a default of 10 000.
3. The rows that refuse are found in halves.
4. The promotion stays in the poll, with a pass after a failure.
5. The two statements replace `promoteDue` in the store and in the
   dialect.
6. A row is set aside for one lock timeout.
7. No listener event; the backlog shows the row.
8. The read of the expired locks leaves out the rows set aside by a
   bound array of ids.
9. A pass sets aside at most 100 rows and a worker at most 1 000, both
   constants.
10. The update locks its rows itself and serves the poll and the
    halves.
11. After a pass whose poll fails at the promotion again, the next
    pass follows at once when the pass promoted a row, otherwise after
    the poll interval.

## Noted during implementation

Deviations from the text above:

- **The time aside counts from the end of the pass**, not from the
  moment a row is set aside. A test on PostgreSQL with a lock timeout
  of 1 s showed why: a pass over 222 rows, each transaction on a
  connection of its own, took longer than that second, the first rows
  it had set aside were back in the batch of the poll that followed,
  and the next pass set the same hundred aside again without promoting
  a row. The pass of ADR 0049 counts from its start and was not
  changed; it writes at most a hundred rows.
- **`runPending` goes on after a poll that promoted a full batch and
  claimed nothing**, as the worker does. Without that a call returned
  while tasks of its own types were still due behind a batch of other
  types.
- **A row that another transaction holds during the pass** is tested
  in two parts: `promote` of the JDBC store skips a locked row, and a
  due row held through a whole test is never set aside and runs after
  the release. The moment between the read of a poll and a half of its
  pass is not produced by a test.
- **`runPending` with more than 100 rows that a trigger refuses** is
  tested behind the store of the test only, where the number of rows
  tried alone shows the pass. On PostgreSQL the call throws with and
  without the pass, so that test said nothing and was dropped.
- **The halving** is tested through `runPending` on the in-memory
  store with a store of the test that records every promotion, not as
  a unit of its class.

Decided without asking:

- The names: `TaskStore.dueIds` and `promote`, `TaskSql.dueIds` and
  `promote`, `WorkerOptions.DEFAULT_PROMOTION_BATCH_SIZE`; internally
  `Promotion`, `PromotionPass` and the bounds as constants of
  `Promotion`.
- `promotionBatchSize` is the last parameter of the constructor of
  `WorkerOptions`, after `refusedWriteRetry`.
- A poll at the bound of 1 000 rows throws an exception of the library
  that names the bound, with what the store threw as its cause. The
  worker logs it as the failed poll; `runPending` throws it.
- Only a promotion that throws starts a pass. A read of the due ids
  that throws fails the poll as before.
- The entry for a cancelled statement carries its stack trace once per
  lock timeout, counted per worker.
- The rows of the in-memory store are classes in a file of their own,
  with what the promotion and the read of the expired locks ask of
  them, because the store had reached the size limit of detekt.
- In the tests the customer of the unique index is the correlation id,
  and the test with 101 customers runs with a lock timeout of a
  minute, so that the second invoice of a customer stays set aside
  while the test counts.

Counter-checks: with the pass switched off, 28 of the 36 tests of the
promotion fail; the eight that pass describe the batches and a
database that does not answer, where the pass does nothing. With the
ids left out of the read of the expired locks switched off, 9 of the
22 tests of the expired locks fail. The tests of the batches were not
run against the single statement they replace, which no longer
compiles against the changed store.

Not verified: what the two log rules write, since no test reads the
log; a pass through a connection pool; more than two workers on one
refusing row.

## Noted in the review of the implementation (2026-11-28)

No behaviour was found that differs from the decision. Found and
changed:

- The rule that the time aside counts from the end of the pass had no
  test: with the rule switched off, every test passed. It has one now,
  behind the store of the test, whose promotions move the clock so that
  the pass outlasts the lock timeout.
- No test ran the new statements with `uuid` ids, which they bind as
  arrays of the id type. A test on a table with `uuid` ids promotes a
  due task beside one whose promotion is refused.
- The bound of 100 rows per pass is tested at its value now: 100
  refusing rows before others are one pass, 101 leave the poll failing.
- The update has a plan test: it finds its rows by the primary key.
- Whether a poll moved a full batch is read from the number of rows
  the store changed, not from the number of ids it read. A store of an
  application that reads a batch and moves nothing no longer makes the
  worker poll without waiting.
- The ids of a batch whose write threw are handed to the pass once and
  not kept after it.
- The guide says that the logged exception can quote the values of the
  row.

With each of these rules switched off in turn, the test written for it
fails; with the bound at 99 or at 101, the tests at the bound fail.

Left as it is:

- Every row is logged with its stack trace the first time it is set
  aside, so a database that refuses every write leaves up to 1 000
  entries with the same trace. Logging the trace once per pass would
  change what the decision says about the log.
- The store of the test that throws for a promotion is the fourth of
  its kind in the repository, after those for the expired lock in the
  core, the Java facade and the Micrometer module.

## Noted in the code review (2026-11-28)

A review of the diff by readers who did not know the decision, after
the review above. Found and changed:

- **The time aside did not hold across the passes of one poll.** It
  began anew at the end of a pass for the rows of that pass only. With
  several passes in a row that together outlast the lock timeout, the
  rows of the first came back into the batch, and the ten passes were
  used up on the same rows. Every pass now restarts the time aside of
  all rows the passes of its poll have set aside. A test with two
  passes, each longer than the lock timeout, failed before the change.
- The ids of a failed batch were still kept when no pass followed the
  poll. They are taken before the worker decides about a pass.
- `InMemoryTaskStore.promote` counted an id given twice as two rows.
  Both stores promote and count it once now, by a contract test.
- Three tests did not follow the conventions: block labels in two
  end-to-end tests, two behaviours in one test, a suppression without
  its reason.
- The commit that carried a fix and four unrelated tests was split.

The first point is the deviation noted during the implementation, one
level up. The review of the implementation had checked the rule as it
was worded there and not that the wording covered every case.

Not verified by a test: that the ids of a failed batch are released,
which no test can observe through the public API.

## Noted after the first build on GitHub (2026-11-28)

The end-to-end test for passes that follow each other, a worker with a
poll interval of a minute on 101 customers with two due invoices each,
failed on all three JDKs: its passes are about 800 transactions, each
on a connection of its own, which took 6.8 s on the developer's
machine and more than the ten seconds a test waits on the runners. The
rule is tested by a worker on the store of the test now, where every
other one of 300 rows refuses; with the rule switched off that test
fails. On PostgreSQL the unique index with 101 customers is still run
through `runPending`, which waits for nothing.

Note of 2026-12-14: the entry of a poll that gives up is written at
most once per `WorkerOptions.failureLogInterval`
([ADR 0065](0065-the-log-of-a-step-that-keeps-failing.md)). The
entries of this ADR, `could not promote due tasks in its poll` and
those of a row that is set aside, are not limited by that decision.

## Amended by ADR 0084 (2026-12-28)

A promotion that ended with `55P03`, a wait for a lock, or `25P03`, an
idle transaction, is not halved, and no task is set aside for it. A row
whose promotion always waits for a lock, behind a trigger for example,
makes the poll fail until the lock is released
([ADR 0084](0084-the-time-limit-of-a-workers-transaction.md)).

Narrowed on 2026-12-28: this holds for a wait that lasted as long as its
`lock_timeout`. A `55P03` that comes at once, from `NOWAIT` in a trigger
for example, is treated as before.
