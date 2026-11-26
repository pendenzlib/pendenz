# A promotion that fails

- Status: proposed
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
   `run_at`.

When nothing is due, the poll runs the read and no update: one
statement, as today.

The batch size is `WorkerOptions.promotionBatchSize`, 10 000 by default
and at least 1, next to `retentionBatchSize`. The Spring starter binds
it as `pendenz.worker.promotion-batch-size`. By the measurement above,
a batch of 10 000 takes less than 0.1 s.

A poll that promoted a full batch is followed by the next poll without
waiting, whether it claimed or not, as far as the worker has a free
permit.

### A promotion that fails is repeated in halves

When the second statement throws, the poll's transaction is rolled back
as today, and the worker knows that it failed at the promotion. If the
database answered, that is, an `SQLException` with an SQL state outside
class 08 is among the causes (the rule of ADR 0049), it then

1. promotes the ids of the batch **in halves**: each half in a
   transaction of its own, and a half that throws is halved again,
   down to single rows. One refusing row among 10 000 costs about 28
   transactions;
2. **sets aside** each single row whose promotion throws;
3. **polls again** at once, in one transaction as before.

The ids come from the read of the poll that failed. Between that read
and a half's transaction a row can have changed; the guard of the
update leaves such a row alone.

The poll that failed is logged at WARN with its exception. One such
pass per poll: when the second poll fails too, it is logged at ERROR
and the worker polls again after the poll interval, as today. A worker
that is stopping finishes the transaction it is in and does not go on.

Without an answer of the database there is no pass, and the poll fails
as today.

### A row that is set aside

A row that is set aside keeps its status, `SCHEDULED` or
`RETRY_PENDING`, and its `run_at`. The worker

- logs the exception at ERROR, with the id of the row;
- keeps the id in memory and leaves the row out of its batches until
  one lock timeout has passed. After that the row is part of a batch
  again; if it still refuses, that poll fails and the pass sets it
  aside again.

The read leaves these ids out by itself: the worker binds them as an
array, and the statement carries `AND id <> ALL (?)`. Rows set aside
are neither read nor locked and take no place in a batch.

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
- a plan test: the read walks `_due_idx` in order and does not sort,
  with and without ids to leave out;
- the test of ADR 0049 with 101 rows that cannot be recorded before a
  newer expired lock stays as it is and passes on the changed read.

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
- **A fixed batch size.** One option less. The right size depends on
  the statement timeout and on how many rows the application lets
  become due at once.

## Consequences

- A row that refuses its promotion no longer stops any worker. It
  stays overdue until someone repairs it, and each worker logs it once
  per lock timeout.
- A statement timeout no longer meets a promotion of unbounded size.
  With a timeout shorter than one batch takes, every poll fails at the
  promotion and is repeated in halves; the batch size is then too
  large for that timeout and is lowered by the option.
- With more due rows than the batch size, tasks become `PENDING` in the
  order of `run_at`, a batch per poll. A due task of high priority can
  wait behind older due rows until its batch comes; today all become
  `PENDING` at once and the claim orders them by priority. A backlog of
  500 000 rows takes 50 polls at the default.
- The unique index for "one waiting task per customer" works as a
  queue per customer: the second task is set aside and promoted up to
  one lock timeout after the first was claimed, with an ERROR entry
  each time it is refused. A limit of 1 on a resource per customer
  (ADR 0017) states the same rule without a refused write; the guide
  points to it.
- When rows are due, the poll runs two statements for the promotion
  where it runs one today.
- The worker has state between polls: the rows it has set aside.
  `runPending` builds a worker per call, so each call meets such a row
  once.
- A poll no longer reads or locks rows the worker has set aside,
  neither for the promotion nor for the expired locks. The array of
  ids a poll binds grows with the rows set aside, one id each.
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

## Open decisions

Each with the proposal this draft follows.

1. **A limit.** A batch per poll, oldest first (proposed), or the
   promotion of everything due as today, with only the pass for a
   failure.
2. **The batch size.** An option of the worker with a default of
   10 000 (proposed), a fixed value, or another default.
3. **Finding the refusing rows.** In halves (proposed), or row by row.
4. **Where the promotion runs.** In the poll, with a pass after a
   failure (proposed), or in a transaction of its own before every
   poll.
5. **The store and the dialect.** The two statements replace
   `promoteDue` (proposed), or they are optional beside it.
6. **How long a row is set aside.** One lock timeout, as in ADR 0049
   (proposed), a fixed time, or an option.
7. **A signal beyond the log.** None, the backlog shows the row
   (proposed), or a listener event as for an expired lock.
8. **The read of the expired locks.** It leaves out the rows set aside
   by a bound array of ids, in this ADR (proposed); or it stays as
   ADR 0049 left it.
