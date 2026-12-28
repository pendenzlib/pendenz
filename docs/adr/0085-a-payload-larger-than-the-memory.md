# A payload larger than the memory

- Status: proposed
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
claim. Only the call of the handler uses the payload of a `ClaimedTask`;
the retry policy and the listener get a `TaskContext`, which has none. So
these payloads are read for nothing (read from the code).

### Measured before the decision

On 2026-12-28 against PostgreSQL 17 on the same machine. A worker with the
default parallelism of 4 ran in a JVM of its own with a heap of 96 MB,
twice in a row for 7 s each. "Prototype" is the decision below for one
`jsonb` column.

| Table | Today | Prototype |
|---|---|---|
| one payload of 60 MB, 3 small tasks | both workers ended by `OutOfMemoryError`; all 4 `PENDING`, 0 attempts | small ones `SUCCEEDED`; the large one `SCHEDULED` after 4 attempts, `last_error` `java.lang.OutOfMemoryError: Java heap space` |
| 4 payloads of 30 MB, 20 small tasks | both workers ended; all 24 `PENDING`, 0 attempts | all `SUCCEEDED`; three large ones in the second attempt, one in the third |
| 100 expired locks with 1 MB each, 3 small tasks | both workers ran on, every poll failed: no lock recorded, no task claimed | all `SUCCEEDED` |
| one payload of 60 MB, heap of 1 GB | `SUCCEEDED` | `SUCCEEDED` |

In the third case the PostgreSQL driver caught the error while it fetched
the rows and threw a `PSQLException`. The poll failed with it at every
interval.

The time of a claim of one task, in its transaction and with the time
limit of ADR 0084, one connection, the median of 500 runs, of 150 from
500 KB on. The payload is a JSON document with one text of random
hexadecimal numbers:

| Payload | Today | Size compared in the claim | Left out and read apart |
|---|---|---|---|
| 200 B | 558 µs | 572 µs | 1,053 µs |
| 2 KB | 524 µs | 550 µs | 996 µs |
| 10 KB | 527 µs | 554 µs | 988 µs |
| 50 KB | 638 µs | 723 µs | 1,225 µs |
| 100 KB | 782 µs | 916 µs | 1,501 µs |
| 500 KB | 1,885 µs | 2,427 µs | 3,634 µs |
| 1 MB | 3,371 µs | 4,562 µs | 6,418 µs |

The second column makes the text of the document once, in a subquery. With
the expression written twice, in the condition and in the result, 1 MB
took 5,878 µs.

Not measured: a payload in several typed columns, a claim of several
tasks, the throughput of a whole worker, a database across a network, and
the end of the 60 MB task as `FAILED` after its fifth attempt, which
follows from the retry policy.

## Decision

A claim leaves out a payload of more than 100,000 bytes. The worker reads
it after the claim is committed, inside the run of the task, where a
failure is a failed attempt. The read of expired locks returns no payload.

There is no limit on the size of a payload: one that fits into the memory
runs as today.

### The claim leaves out a large payload

The three claim statements compare the size of the payload with a bound of
100,000 bytes and return null for it above the bound. The size is the
number of bytes of the text the driver would receive: `octet_length` of a
`text` column and of the text of a `jsonb` column, added up over the
payload columns of the table. Above the bound all payload columns are left
out. A further column of the result, `payload_left_out`, says so.
`ClaimedTask` gets `isPayloadLeftOut`.

One poll then holds at most `parallelism` times 100,000 bytes of payload,
400 KB with the default.

### The run reads what was left out

The worker reads the payload where it calls the handler: with the
heartbeat running, and within the execution timeout. The statement selects
the payload columns by id, version and the status `RUNNING`, in a read
transaction of the worker with the limit of ADR 0084.

- **It does not fit.** The error, or the exception into which the driver
  turned it, is a failed attempt like one of the handler (ADR 0026). The
  retry policy decides, and the task ends `FAILED`.
- **The row has moved on**, by the cancel of an operator for example. The
  read finds nothing, the handler is not called, and the write of the
  outcome finds the same and drops it, as today.
- **It waited for a lock up to the limit.** The read is repeated until the
  lock is released, as an outcome is (ADR 0084). The execution timeout
  bounds it.
- **It fails otherwise**, because the connection was lost for example.
  That is a failed attempt.

`runPending` runs its tasks the same way.

### An expired lock is read without its payload

The statement for expired locks returns the payload columns as null and
`payload_left_out` as true. Nothing reads them afterwards.

### The stores

`TaskStore` gets `readPayload(transaction, id, expectedVersion)`, which
returns the column values, or null when the row has moved on. Its default
throws `UnsupportedOperationException`: a store that returns every payload
with the claim is never asked. `TaskSql` gets the statement `readPayload`.

The in-memory store never leaves a payload out. Its payloads are in the
memory already, and the claim copies a reference.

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
  inside the claim, where its size is computed, as it does today.
- **The result of a handler** is not concerned; a claim does not read it.

### Tests

Contract test, both stores:

- a claim of a payload below the bound returns it.

PostgreSQL store:

- a payload of exactly 100,000 bytes comes with the claim, one of 100,001
  is left out, for `claim` and for both claims of a group;
- text and `jsonb` columns whose sizes exceed the bound only together are
  left out;
- characters of several bytes count with their bytes;
- `readPayload` returns what was enqueued; null after a cancel and for
  another version;
- expired locks are returned without a payload.

End to end:

- a task with a large payload reaches its handler with the payload it was
  enqueued with, by a worker and by `runPending`;
- a store whose `readPayload` throws an `OutOfMemoryError`: the task is
  `SCHEDULED` with one attempt and the error, and a small task enqueued
  after it is `SUCCEEDED`;
- a cancel between the claim and the read: the handler is not called, and
  the task stays `CANCELLED`;
- the table locked during the read for several limits: `SUCCEEDED` in the
  first attempt after the release;
- a read that outlasts the execution timeout is a failed attempt.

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
- **Smaller claims after an error.** The worker would catch the error in
  the poll and claim half as many. A single payload that does not fit
  would still fail at a claim of one, and no attempt would be counted.
- **`pg_column_size` as the size.** It needs no text, but it returns the
  stored size, after compression. A document that repeats itself is small
  there and large in the memory.

## Consequences

- One row with a payload that does not fit no longer stops the queue. It
  ends `FAILED` with the error in `last_error`, where operators look.
- A task whose payload exceeds the bound costs one more transaction, and
  one more connection for its duration: 1,501 µs instead of 782 µs at
  100 KB, 6,418 µs instead of 3,371 µs at 1 MB. Any other claim takes 14
  to 27 µs longer up to 10 KB, 85 µs at 50 KB.
- Each attempt at a payload that does not fit fills the memory of the
  process once. Other parts of the application in the same JVM can meet
  an `OutOfMemoryError` at that moment.
- A failure of the database between the claim and the read costs an
  attempt. With `NoRetryPolicy` the task is then `FAILED` although its
  handler did not run. Today the claim would have been rolled back.
- Public API added: `ClaimedTask.isPayloadLeftOut`, `TaskStore.readPayload`
  and `TaskSql.readPayload` with its builder setter.
- Breaks: the constructors of `ClaimedTask` and `TaskSql` get a parameter.
  The claim statements and the statement for expired locks of a custom
  dialect have to return the column `payload_left_out`; `false` is right
  for one that returns every payload.
- No change to the schema.
- Documents: "How large a payload may be" and "How many connections a
  worker needs" in `docs/guide.md`, the stores in `docs/concepts.md`, the
  changelog, a note in ADR 0026.

## Open decisions

Each with the proposal this draft follows.

1. Leave out and read apart, without a limit on the size (proposed); or a
   limit that refuses at the enqueue and fails at the claim; or both.
2. The bound is 100,000 bytes (proposed). At 10,000 a poll holds less, and
   more tasks pay for the second read; at 1,000,000 a worker with a
   parallelism of 50 holds 50 MB per poll.
3. The bound is a constant (proposed); or an option of the worker.
4. A read that fails otherwise than by a lock is a failed attempt
   (proposed); or it is repeated for half the lock timeout, as an outcome
   is, so that `NoRetryPolicy` does not lose a task to a lost connection.
5. Expired locks never return a payload (proposed); or they follow the
   bound, which leaves up to 10 MB per poll.
6. `readPayload` has a default that throws (proposed); or it is abstract,
   so that every custom store decides at compile time.
7. A custom dialect has to return `payload_left_out` (proposed); or a
   missing column counts as `false`, which hides a statement that was not
   adapted.
