# A payload larger than the memory

- Status: accepted
- Date: 2026-12-28

## Context

The claim returns the payload of every task it claims, in the transaction
that counts the attempt:

```sql
UPDATE billing_task AS task
SET status = 'RUNNING', attempts = task.attempts + 1, ...
RETURNING task.id, ..., task.payload
```

When the payloads of one poll do not fit into the memory, the
`OutOfMemoryError` is thrown inside this transaction. It rolls back, so no
attempt is counted and the task is `PENDING` again. The error ends the
worker, and the next one meets the same task. One such row stops the
queue, whoever wrote it: `enqueue`, a cycle from a query, or SQL. The
guide describes this under "How large a payload may be" and advises a
`CHECK` on the column.

ADR 0026 decided what happens to a task that kills its worker: its lock
expires, that counts as a failed attempt, and the retry policy ends the
repeats. It also made an `OutOfMemoryError` of the handler a failed
attempt. Neither applies here, because the claim is not committed.

A second statement reads payloads as well. The poll records expired locks
as failed attempts and reads up to 100 rows for it, with the columns of a
claim. In the library only the call of the handler uses the payload of a
`ClaimedTask`; the retry policy and the listener get a `TaskContext`,
which has none. So these payloads are read for nothing (read from the
code).

### Measured before the decision

On 2026-12-28 against PostgreSQL 17 on the same machine. A worker with the
default parallelism of 4 ran in a JVM of its own with a heap of 96 MB,
twice in a row for 7 s each. "Prototype" leaves out and reads apart as
decided below, for one `jsonb` column; it had neither the column
`payload_left_out` nor the repeats of the read.

| Table | Today | Prototype |
|---|---|---|
| one payload of 60 MB, 3 small tasks | both workers ended by `OutOfMemoryError`; all 4 `PENDING`, 0 attempts | small ones `SUCCEEDED`; the large one `SCHEDULED` after 4 attempts, `last_error` `java.lang.OutOfMemoryError: Java heap space` |
| 4 payloads of 30 MB, 20 small tasks | both workers ended; all 24 `PENDING`, 0 attempts | all `SUCCEEDED`; three large ones in the second attempt, one in the third |
| 100 expired locks with 1 MB each, 3 small tasks | both workers ran on, every poll failed: no lock recorded, no task claimed | all `SUCCEEDED` |
| one payload of 60 MB, heap of 1 GB | `SUCCEEDED` | `SUCCEEDED` |

In the third case the PostgreSQL driver caught the error while it fetched
the rows and threw a `PSQLException`. The poll failed with it at every
interval.

In twelve further runs of the first two cases, six each, the worker ended
every time, 659 to 694 ms after the start of its process.

What it costs to read a payload apart: one task claimed in a transaction
with the time limit of ADR 0084, one connection, the median of 500 runs,
of 150 from 500 KB on. The payload is a JSON document with one text of
random hexadecimal numbers. The second column runs the claim without the
payload and a second transaction that reads it:

| Payload | Read with the claim | Left out and read apart |
|---|---|---|
| 200 B | 558 µs | 1,053 µs |
| 2 KB | 524 µs | 996 µs |
| 10 KB | 527 µs | 988 µs |
| 50 KB | 638 µs | 1,225 µs |
| 100 KB | 782 µs | 1,501 µs |
| 500 KB | 1,885 µs | 3,634 µs |
| 1 MB | 3,371 µs | 6,418 µs |

What it costs to compare the size, for payloads below the bound: the
`UPDATE` with its result and the commit alone, without the search for due
tasks, the median of 300 runs, of 100 for 20 rows of 90 KB. "Once" is the
statement of the decision, "each time" one that repeats the size in the
expression of every column. Three columns are two of `jsonb` and one of
`text`, with a third of the size each:

| Rows, columns, payload | Today | Each time | Once |
|---|---|---|---|
| 1 row, 1 column, 300 B | 289 µs | 297 µs | 315 µs |
| 1 row, 1 column, 10 KB | 327 µs | 411 µs | 364 µs |
| 1 row, 1 column, 90 KB | 563 µs | 1,037 µs | 656 µs |
| 20 rows, 1 column, 300 B | 309 µs | 333 µs | 333 µs |
| 20 rows, 1 column, 10 KB | 1,280 µs | 2,762 µs | 1,146 µs |
| 20 rows, 1 column, 90 KB | 5,385 µs | 14,658 µs | 6,806 µs |
| 1 row, 3 columns, 300 B | 235 µs | 264 µs | 264 µs |
| 1 row, 3 columns, 10 KB | 305 µs | 484 µs | 352 µs |
| 1 row, 3 columns, 90 KB | 563 µs | 1,294 µs | 645 µs |
| 20 rows, 3 columns, 300 B | 272 µs | 335 µs | 316 µs |
| 20 rows, 3 columns, 10 KB | 1,492 µs | 4,569 µs | 2,361 µs |
| 20 rows, 3 columns, 90 KB | 5,343 µs | 19,394 µs | 8,363 µs |

"Once" is below "today" for 20 rows of 10 KB in one column; the cause was
not looked for.

What a fault during the read does when the read is part of the run like
the handler, as the first draft had it. One task with 200 KB in
`runPending`, with a retry policy that gives up at once. In none of the
cases did the handler run:

| Case | Outcome |
|---|---|
| the read goes to a replica that has not seen the claim | `FAILED` after 1 attempt |
| the pool gives no connection once | `FAILED` after 1 attempt |
| 500 ms until there is a connection, execution timeout 300 ms | `FAILED` after 1 attempt |
| an operator cancels between the claim and the read | outcome dropped, the retry policy was asked |

The replica was simulated by an empty table under the same name, and the
other faults by a `ConnectionProvider`. A simulated `OutOfMemoryError` at
every read, with a policy of five attempts, ended `FAILED` after five.

Not measured: the throughput of a whole worker and a database across a
network.

## Decision

A claim leaves out a payload of more than 100,000 bytes. The worker reads
it after the claim is committed, before it calls the handler. A payload
that does not fit into the memory is then a failed attempt. The read of
expired locks returns no payload.

There is no limit on the size of a payload: one that fits into the memory
runs as today.

### The claim leaves out a large payload

The three claim statements compare the size of the payload with a bound of
100,000 bytes and return null for it above the bound. The size is the
number of bytes of the text the driver would receive: `octet_length` of a
`text` column and of the text of a `jsonb` column, added up over the
payload columns of the table. Columns of other types do not count. Above
the bound all payload columns are left out. A further column of the
result, `payload_left_out`, says so. `ClaimedTask` gets
`isPayloadLeftOut`.

The text of each column is made once, for the size and for the result.
The review of the implementation replaced the first form of the statement,
see the last section; it is now:

```sql
WITH candidates AS (...),
claimed AS (UPDATE billing_task AS task SET ... RETURNING task.id, ..., task.payload)
SELECT claimed.id, ...,
       CASE WHEN coalesce(octet_length(texts.payload), 0) <= 100000
            THEN texts.payload END AS payload,
       coalesce(octet_length(texts.payload), 0) > 100000 AS payload_left_out
FROM claimed,
     LATERAL (SELECT claimed.payload::text AS payload OFFSET 0) AS texts
```

One poll then returns at most `parallelism` times 100,000 bytes of
payload, 400 KB with the default. That is the size of the text in the
result; the memory it takes in the JVM is a multiple of it, for the
buffers of the driver and for strings with two bytes per character.

A payload column of the application named `payload_left_out` would appear
twice in the result. The store refuses it when it is created, as it
refuses the name of a column of the queue.

### The worker reads what was left out

After the claim is committed the worker starts the heartbeat, reads the
payload and then runs the task as today. The statement selects the payload
columns by id, version and the status `RUNNING`.

- **Where it reads.** In a transaction that may write, the path of the
  claim, with the limit of ADR 0084. A `ConnectionProvider` may send read
  transactions to a replica, and one that lags has not seen the claim.
- **The execution timeout begins after the read.** So do the deadline in
  the `TaskContext` and the duration the listener gets. Today the payload
  is read before both as well.
- **The interceptors run after the read.** One that holds a transaction of
  its own then does not hold a second connection during the read. It does
  not see a read that fails.

What can happen:

- **It does not fit.** An `Error`, or an exception with an
  `OutOfMemoryError` among its causes, as the driver throws it, is a
  failed attempt at once, like one of the handler (ADR 0026). The retry
  policy decides, and the task ends `FAILED`. The read is not repeated,
  because each try fills the memory again.
- **It fails otherwise**, because the pool gives no connection for
  example. The read is repeated with the pauses of ADR 0048 for up to half
  the lock timeout, 30 s with the default, like the write of an outcome.
  After that it is a failed attempt.
- **It waited for a lock up to the limit.** The read is repeated until the
  lock is released, as an outcome is (ADR 0084).
- **The row has moved on**, by the cancel of an operator for example. The
  read finds nothing. The run ends there: the lock a cancelled task keeps
  is released, the listener gets `onOutcomeDropped`, and neither the
  handler nor the retry policy is called.
- **The worker stops.** The task is released for another worker, as one
  whose handler is cancelled. The attempt stays counted, as it does there.

`runPending` runs its tasks the same way.

### An expired lock is read without its payload

The statement for expired locks returns the payload columns as null and
`payload_left_out` as true. Nothing reads them afterwards.

### The stores

`TaskStore` gets the abstract function
`readPayload(transaction, id, expectedVersion)`, which returns the column
values, or null when the row has moved on. `TaskSql` gets the statement
`readPayload`.

The in-memory store never leaves a payload out. Its payloads are in the
memory already, and the claim copies a reference. It answers `readPayload`
all the same.

### What stays as it is

- **No limit at the enqueue.** An application that takes content from
  outside checks its size, and a `CHECK` on the column covers SQL.
- **Several large payloads at once.** Up to `parallelism` runs read theirs
  at the same time. Together they can exceed the memory where one alone
  does not; the retries spread them, as in the second case measured.
- **An `OutOfMemoryError` can hit any thread.** One that is thrown in the
  poll or a heartbeat while a run reads a large payload can still end the
  worker. The attempt is counted by then, and the expired lock ends the
  repeats (ADR 0026).
- **Reads of the application**, `find` and `readTasks`, return payloads of
  any size.
- **A document whose text exceeds what PostgreSQL builds**, 1 GB, fails
  inside the claim, where its size is computed. As today, it is claimed
  again at every poll and stops the queue; the `CHECK` in the guide
  refuses it.
- **A provider that applies no limit** (ADR 0084) can wait for the read
  without end, as it can for a claim today.
- **The result of a handler** is not concerned; a claim does not read it.

### Tests

Contract test, both stores:

- a claim of a payload below the bound returns it;
- `readPayload` returns what was enqueued, and null after a cancel and for
  another version.

PostgreSQL store:

- a payload of exactly 100,000 bytes comes with the claim, one of 100,001
  is left out, for `claim` and for both claims of a group;
- text and `jsonb` columns whose sizes exceed the bound only together are
  left out;
- characters of several bytes count with their bytes;
- a payload column that is null counts as empty;
- expired locks are returned without a payload;
- a payload larger than the `temp_file_limit` of the server is claimed and
  left out;
- a column named `payload_left_out`, of the payload or of the queue, is
  refused.

End to end:

- a task with a large payload reaches its handler with the payload it was
  enqueued with, by a worker and by `runPending`;
- a store whose `readPayload` throws an `OutOfMemoryError`, and one that
  throws an exception with it as the cause: the task is `SCHEDULED` with
  one attempt and the error, `readPayload` was called once, and a small
  task enqueued after it is `SUCCEEDED`;
- a read that fails once with another exception: `SUCCEEDED` in the first
  attempt;
- a read that fails for longer than half the lock timeout: one failed
  attempt;
- a provider whose read transactions see no claim: `SUCCEEDED`;
- a read that takes longer than the execution timeout: `SUCCEEDED`, and
  the deadline in the context lies the whole timeout after the read;
- a cancel between the claim and the read: neither the handler nor the
  retry policy is called, the listener gets `onOutcomeDropped`, and the
  task stays `CANCELLED` without a lock;
- the table locked during the read for several limits: `SUCCEEDED` in the
  first attempt after the release;
- a worker stopped during the read: the task is `PENDING` with one
  attempt, as after the stop of a handler.

The test build has no JVM with a small heap. The cases measured above are
run once more by hand with the implementation.

## Rejected alternatives

- **A limit on the size.** `enqueue` would refuse a larger payload, and the
  claim would fail a larger row. The number has to be right for each
  application: 60 MB ended a worker with 96 MB of heap and ran with 1 GB.
  A default low enough for a small heap refuses payloads that run today,
  and one high enough for all does not protect a small heap. The reads for
  expired locks would still add up, 100 payloads of an allowed 1 MB in the
  case measured. A limit can be added later, for applications that want
  one, and this decision does not depend on it.
- **Leave it to the `CHECK` in the guide.** It protects who has read about
  it. It does not help with expired locks either, unless the bound is a
  hundredth of the memory.
- **Every payload read apart.** One rule less, and no comparison of sizes.
  A claim of a small task takes 1,053 µs instead of 558 µs.
- **The read as a part of the run, like the handler.** The first draft had
  it: any failure a failed attempt, within the execution timeout. The
  faults in the last table above then cost an attempt, where today the
  claim is rolled back and repeated.
- **The size repeated in the expression of each column.** The statement
  keeps its form with `RETURNING`. 20 rows of 90 KB in three columns take
  19,394 µs instead of 8,363 µs.
- **The text made in the `RETURNING` list of the claim.** It needs no
  subquery and costs 18 µs less for a small task. PostgreSQL keeps the
  returned rows until the statement ends, then with the text, in a
  temporary file where they exceed `work_mem`. With a `temp_file_limit`
  below the text of one poll the claim fails, and the queue stops.
- **Smaller claims after an error.** The worker would catch the error in
  the poll and claim half as many. A single payload that does not fit
  would still fail at a claim of one, and no attempt would be counted.
- **`pg_column_size` as the size.** It needs no text, but it returns the
  stored size, after compression. A document that repeats itself is small
  there and large in the memory.

## Consequences

- One row with a payload that does not fit no longer stops the queue. It
  ends `FAILED` with the error in `last_error`, where operators look. The
  exception is a text above 1 GB, see "What stays as it is".
- A task whose payload exceeds the bound costs one more transaction, and
  one more connection for its duration: 1,501 µs instead of 782 µs at
  100 KB, 6,418 µs instead of 3,371 µs at 1 MB.
- Any other claim compares the size: about 60 µs more for a task of
  200 B, 70 µs for one of 10 KB, 110 µs for one of 90 KB, measured with
  the search for due tasks in the review of the implementation. A worker
  with an empty handler ran 7 to 8 % fewer tasks per second.
- Each attempt at a payload that does not fit fills the memory of the
  process once. Other parts of the application in the same JVM can meet
  an `OutOfMemoryError` at that moment.
- While the read is repeated, the task holds its place in the worker, up
  to half the lock timeout. A fault that lasts longer costs an attempt.
  With a retry policy that gives up at once the task is then `FAILED`
  although its handler did not run; today the claim would have been rolled
  back.
- A `ClaimStrategy` of an application gets `ClaimedTask`s. One that reads
  their payload finds it empty above the bound and `isPayloadLeftOut`
  true.
- Public API added: `ClaimedTask.isPayloadLeftOut`, `TaskStore.readPayload`
  and `TaskSql.readPayload` with its builder setter.
- Breaks: a custom store has to implement `readPayload`, also one that
  wraps another store and forwards its calls by hand.
  The constructors of `ClaimedTask` and `TaskSql` get a parameter.
  The claim statements and the statement for expired locks of a custom
  dialect have to return the column `payload_left_out`; `false` is right
  for one that returns every payload. An application whose payload column
  is named `payload_left_out` has to rename it.
- No change to the schema.
- Documents: "How large a payload may be" and "How many connections a
  worker needs" in `docs/guide.md`, the stores in `docs/concepts.md`, the
  KDoc of `TaskInterceptor`, the changelog, a note in ADR 0026.

## Decisions taken with the acceptance (2026-12-28)

All as proposed.

1. A large payload is left out and read apart, without a limit on the
   size. Not taken: a limit that refuses at the enqueue and fails at the
   claim, alone or beside it.
2. The bound is 100,000 bytes. Not taken: 10,000, with which more tasks
   pay for the second read; 1,000,000, with which a worker with a
   parallelism of 50 holds 50 MB per poll.
3. The bound is a constant. Not taken: an option of the worker.
4. A read that fails otherwise than by the memory is repeated for up to
   half the lock timeout. Not taken: a failed attempt at once, which costs
   an attempt for each short fault.
5. The execution timeout begins after the read. Not taken: before it,
   which bounds the read and fails tasks with a short timeout that ran
   before.
6. The interceptors run after the read. Not taken: around it, so that they
   see a read that fails.
7. Expired locks never return a payload. Not taken: the bound for them as
   well, which leaves up to 10 MB per poll.
8. `readPayload` is abstract. Not taken: a default that throws, which a
   store that wraps another by hand meets only at its first large payload.
9. A custom dialect has to return `payload_left_out`. Not taken: a missing
   column counts as `false`, which hides a statement that was not adapted.

## Noted during implementation (2026-12-28)

Different from the text above:

- **A store does not read the payload columns of a row whose payload was
  left out.** The driver refuses to convert a null without a type into a
  number, which a payload column of type `integer` met in the read of
  expired locks. `ClaimedTask.payload` is empty then.
- **A provider that ends a read with a `CancellationException` of its own**,
  a timeout for example, has its read repeated like after any other
  failure. The write of an outcome does not do that.

Decided without asking:

- Every `text` and `jsonb` column is cast to `text` for the size, so that a
  column of the application that is an enum or `json` is measured as well.
  A table without a column of these two types gets no comparison of sizes,
  and the claim never leaves its payload out.
- The name `payload_left_out` is refused whatever its case, because the
  driver finds a column of a result that way. It is public as
  `TaskSql.PAYLOAD_LEFT_OUT_ALIAS`, beside the other aliases.
- `isPayloadLeftOut` has no default, so that the compiler reports a custom
  store that does not set it.
- `LeftOutPayloadReader`, internal, reads and repeats. `HandlerRun`,
  internal, holds the payload, the begin, the context and the result of one
  run; it was split from `TaskRunner`, which had grown past the limits of
  detekt.
- A read that finds the row moved on is logged at `WARN`, as a handler that
  is cancelled for the same reason.

The cases with a small heap, run again with the implementation, each with
two workers in a row for 12 s; no worker ended:

| Table | Result |
|---|---|
| one payload of 60 MB, 3 small tasks | small ones `SUCCEEDED`; the large one `FAILED` after 5 attempts with `java.lang.OutOfMemoryError: Java heap space` |
| 4 payloads of 30 MB, 20 small tasks | all `SUCCEEDED`; two large ones in the second attempt, two in the third |
| 100 expired locks with 1 MB each, 3 small tasks | all `SUCCEEDED` |
| one payload of 60 MB, heap of 1 GB | `SUCCEEDED` |

Counter-check: with the bound raised so that nothing is left out, every
end-to-end test fails and five of the cases of the store above the bound.
Three end-to-end tests passed at first, because they did not check that a
read took place; they do now. With the read of the first draft, in a read
transaction, without repeats and within the execution timeout, the tests of
the replica, the timeout, the repeats and the cancel fail, and the test of
the locked table does not end.

## Noted in the review of the implementation (2026-12-28)

No difference between the behaviour and the decision was found.

Changed:

- **The claim statement.** The first form made the text and the size in two
  `LATERAL` subqueries with `OFFSET 0`. The costs given for it, 26 µs for a
  small task, were measured without the search for due tasks; with it they
  were 85 µs. Two other forms were compared: one subquery for the text, and
  the text made in the `RETURNING` list. One claimed task with the commit,
  median in µs of 1,215 runs, of 340 for 90 KB:

  | Payload | Before this ADR | Two subqueries | One subquery | In `RETURNING` |
  |---|---|---|---|---|
  | 200 B | 593 | 678 | 653 | 635 |
  | 10 KB | 592 | 685 | 663 | 649 |
  | 90 KB | 785 | 918 | 895 | 922 |

  A worker with a parallelism of 8, an empty handler and a pool of
  connections, in tasks per second, each the median of 3 runs, measured
  twice. The two series ran apart, each with its own runs of the state
  before:

  | Payload | Before this ADR | Two subqueries | In `RETURNING` |
  |---|---|---|---|
  | 200 B | 1,179 and 1,184 | 1,090 and 1,104 | 1,152 and 1,166 |
  | 10 KB | 1,121 and 1,125 | 993 and 1,001 | 1,030 and 1,032 |

  | Payload | Before this ADR | One subquery | In `RETURNING` |
  |---|---|---|---|
  | 200 B | 1,146 and 1,166 | 1,055 and 1,074 | 1,137 and 1,173 |
  | 10 KB | 1,081 and 1,095 | 996 and 1,017 | 1,035 and 1,038 |

- **One subquery was chosen.** The text in `RETURNING` was committed first
  and taken back. It costs the least up to 10 KB, but PostgreSQL keeps the
  rows of `claimed` until the statement ends, then with the text. A claim of 4
  payloads of 30 MB took 367 ms on the server instead of 230 ms with one
  subquery, and with `temp_file_limit` at 50 MB it failed with `temporary
  file size exceeds temp_file_limit`, where both forms with a subquery
  succeeded. The limit is off in PostgreSQL unless it is set. A test claims
  under such a limit; it fails with the text in `RETURNING`.
- A test covers a read that a provider cancels by itself. It fails when
  every `CancellationException` ends the read.
- The KDoc of `claim`, `claimFromGroup` and `lockTasksWithExpiredLock` says
  that a payload may be left out, that of `onOutcomeDropped`,
  `onRetryScheduled` and `onFailed` that the handler may not have run.
- ADR 0036, ADR 0049 and ADR 0084 have a note.

The cases with a small heap were run again with the new statement: no
worker ended, the payload of 60 MB was `FAILED` after 5 attempts, and all
other tasks were `SUCCEEDED`.

Left as it is:

- A read that keeps failing logs one `WARN` with its stack trace per try,
  for up to half the lock timeout, as the write of an outcome does.
- `LeftOutPayloadReader` and `OutcomeWriter` repeat in a similar way and
  give up by different rules; they stay apart.
- Suspected, not tried: `runPending` inside a transaction of the
  application repeats a read that the database refused, although that
  transaction can no longer succeed, for up to half the lock timeout. The
  write of an outcome has the same limit.

## Noted in the general review (2026-12-28)

Two faults were found and fixed:

- **A handler could begin after a cancellation.** A task cancelled, or a
  worker stopped, while the payload was read could still run its handler,
  because nothing looked at the cancellation between the read and the
  handler. It took a `ConnectionProvider` that works on the calling thread
  and a `transactionTimeout` of zero; otherwise a change of the coroutine
  context on the way noticed it. The run checks it after the read now.
- **A column of the queue named `payload_left_out`** was accepted, although
  only the name of a payload column was refused. With `lane` mapped to it,
  every poll failed for a task with a lane, and a large payload did not
  reach its handler for one without. The store refuses the name for the
  columns of the queue as well.

Without the two fixes the tests for them fail.

Not said above: while a worker stops, the read counts as a part of the
running task. A read that ends within the `shutdownTimeout` is followed by
the handler, which has the rest of that time.
