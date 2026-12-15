# The exceptions of the Java facade

- Status: accepted
- Date: 2026-12-14

## Context

`pendenz-core-java` gives Java callers blocking methods for the
suspending ones of the core: `PendenzJava`, `CyclesJava`,
`ResourcesJava` and `WorkerHandle` call `runBlocking` and return the
result. Five methods take the caller's `Connection` and call the core
without `runBlocking`: `enqueue` and `enqueueAll` of `PendenzJava`,
`start`, `plan` and `replan` of `CyclesJava`. Kotlin has no checked
exceptions, so none of these methods declares one, and what the core
throws passes through as it is:

- A failure of the database arrives as the `SQLException` of the
  driver. It is a checked exception that the method does not declare.
- Java accepts no `catch (SQLException e)` around such a call alone:
  the compiler reports that the exception is never thrown in the
  `try` block. `catch (RuntimeException e)` does not catch it. What
  is left is `catch (Exception e)` or `catch (Throwable e)`. A `try`
  block that also holds JDBC calls of the caller, as around the
  variants with a `Connection`, compiles with `catch (SQLException
  e)` and catches the exception of the facade today.
- `runBlocking` throws `InterruptedException` when the calling thread
  is interrupted, checked and undeclared in the same way.
- Code around the call that sorts exceptions by "checked or not"
  takes the wrong branch. Spring's `@Transactional` is such code: by
  its documented default it rolls back for a `RuntimeException` and
  an `Error`, and commits for a checked exception.

`docs/java.md` says of the handler decisions that they are "unchecked
like any other exception"; it says nothing about the exceptions of
the facade's own methods.

### Measured before the decision

2026-12-14, a throwaway test in Java that is not kept: a `PendenzJava`
on PostgreSQL 17 whose task table does not exist.

| Call | What the caller gets |
|---|---|
| `enqueue(type, payload)` in `try { } catch (RuntimeException e)` | not caught; `org.postgresql.util.PSQLException` |
| `find(id)` | `PSQLException` |
| `enqueue(connection, type, payload)` | `PSQLException` |
| `runPending()` | `PSQLException` |
| `enqueueAsync(...).get()` | `ExecutionException`, cause `PSQLException` |
| `enqueueAsync(...).join()` | `CompletionException`, cause `PSQLException` |
| `find(id)` on a thread that is interrupted | `InterruptedException`; the interrupt flag is cleared afterwards |
| `cycles().find(id)` without cycles enabled | `IllegalStateException` |
| `close()` on a thread that is interrupted, one worker started | `InterruptedException`; the worker has stopped 500 ms later |

A Spring transaction, the same day, in the Spring Boot test of the
starter: a `@Transactional` method inserts an invoice row and then
calls `enqueue(connection, ...)` with a connection that is closed, so
that the driver throws without a statement reaching the database.

| The method ends with | Invoice rows afterwards |
|---|---|
| the `PSQLException` of the facade | 1, the transaction was committed |
| an `IllegalStateException` | 0 |

A statement PostgreSQL refuses inside the joined transaction aborts
that transaction by itself, and a commit after it rolls back; the
commit above happens for a failure that is not a refused statement of
that transaction: a connection that is lost or closed, a timeout of
the driver, a failure on another connection. The variant with a
`Connection` was the means to get such a failure on demand; that
Spring treats every checked exception alike is read from its
documentation, not measured for the other methods.

## Decision

No undeclared checked exception leaves a method of the Java facade.
From the methods that block, an `SQLException` is thrown as
`PendenzSqlException`, an unchecked exception of the facade with the
original as its cause. The five methods that take the caller's
`Connection` declare `throws SQLException` and throw it as it is. Any
other checked exception is thrown as
`java.lang.reflect.UndeclaredThrowableException` with the original as
its cause; for an `InterruptedException` the interrupt flag of the
thread is set again first. Unchecked exceptions pass unchanged.

```java
try {
    pendenz.enqueue(SEND_INVOICE, new Invoice(4711));
} catch (PendenzSqlException e) {
    if ("23505".equals(e.getSQLState())) { ... }
    SQLException original = e.getCause();
}
```

### The exception for a failure of the database

- **`io.github.pendenzlib.javaapi.PendenzSqlException`**, a
  `RuntimeException`, final. Its message is that of the
  `SQLException`, its cause is the `SQLException` itself, and
  `getCause()` returns it with that type; a subclass such as
  `SQLTransientException` or `BatchUpdateException` stays what it is.
- **`getSQLState()`**, named as in JDBC, returns the SQL state of
  that cause, null when it has none. It reads the direct cause only;
  the vendor code and a chain of next exceptions are read from the
  cause.
- Only an `SQLException` that is thrown itself is translated. One
  that the core, an application's store or a `ConnectionProvider` has
  wrapped in an unchecked exception passes as it is, like every
  unchecked exception.
- Its constructor is internal to the library.

### Every other checked exception

- **`UndeclaredThrowableException`**, the exception the JDK has for a
  checked exception that a method does not declare, with the original
  as its cause and the cause's description as its message. A store of
  an application that throws an `IOException` is such a case.
- **`InterruptedException`**: the interrupt flag is set again, then
  the `UndeclaredThrowableException` is thrown. The call has not
  waited for its result. Whether the write reached the database is
  not known to the caller, as with any call that was cut off.
- A thread whose flag is set gets the same exception from its next
  call of the facade, as from any blocking call of the JDK, until the
  application clears the flag.
- The flag is also set when the `InterruptedException` comes from
  code of the application that ran on another thread inside the
  call, a store for one. The two cannot be told apart by type.

### Which methods

- **Unchecked only**: every method of `PendenzJava`, `CyclesJava` and
  `ResourcesJava` that blocks, also `close`, and `WorkerHandle.stop`
  and `close`.
- **`throws SQLException`**: the five methods that take the caller's
  `Connection`. Their caller writes JDBC and stands between
  `getConnection()` and `commit()`, which declare the same exception;
  a `catch (SQLException e)` there that rolls back goes on catching
  the failure of the queue. Another checked exception from them
  becomes an `UndeclaredThrowableException`. They do not block, so
  they throw no `InterruptedException` of their own.
- **The `*Async` variants are unchanged.** `get()` declares
  `ExecutionException` and `join()` throws the unchecked
  `CompletionException`; the cause stays the `SQLException`. What
  they throw at the call itself, for a queue that is closed or from
  the caller defaults, is unchecked today.
- The builder touches no database and throws no checked exception
  today.

### Closing on an interrupted thread

`PendenzJava.close`, `WorkerHandle.stop` and `WorkerHandle.close`
cancel first, without blocking, and wait afterwards. On a thread that
is interrupted, the workers are told to stop, the wait is cut off as
described above, and the call throws: the workers end on their own
within their shutdown timeout. The measurement shows the same outcome
today; the order makes it independent of how `runBlocking` treats a
thread that is already interrupted.

### What stays as it is

- **The Kotlin API.** `Pendenz` throws what it throws today, also
  through `PendenzJava.asKotlin()`. Kotlin code that calls the
  blocking facade, as ADR 0023 suggests for joining a transaction,
  gets the facade's exceptions like Java code.
- **Code of the application the queue calls on a worker**:
  `JavaTaskHandler`, `BlockingTaskInterceptor` and
  `JavaResultHandler` declare `throws Exception`, and what they throw
  is handled by the core. A handler that calls the facade and lets a
  `PendenzSqlException` pass fails its attempt like with any
  exception; where the core looks for an answer of the database, it
  searches the causes (ADR 0048).
- **Code of the application that runs inside a call of the facade**,
  a `BlockingConnectionProvider` for one, is under the rule: its
  checked exception reaches the caller as
  `UndeclaredThrowableException`, its `SQLException` as
  `PendenzSqlException`.
- **`PostgresSchemaCheck.check`**, which Java code calls with a
  `DataSource`: it is part of the core, not of the facade, and throws
  the `SQLException` undeclared as today. Declaring it there is a
  change of its own.
- The unchecked exceptions of the core and of the facade:
  `IllegalArgumentException`, `IllegalStateException`,
  `OutcomeNotRecordedException` and the others.
- No translation into a hierarchy by cause, such as "duplicate key"
  or "connection lost", and none into Spring's
  `DataAccessException`. The SQL state is passed on; sorting by it is
  the application's, or that of a framework it uses.

### Tests

Written in Java, against PostgreSQL:

- `enqueue` on a table that does not exist: `PendenzSqlException`,
  caught by `catch (RuntimeException e)`, its cause the exception of
  the driver, `getSQLState()` is `42P01`, its message that of the
  cause;
- the same type from `find`, `runPending`, one method of `cycles()`
  and one of `resources()`;
- `enqueue(connection, ...)`, `enqueueAll(connection, ...)` and
  `cycles().plan(connection, ...)` on a connection that is closed:
  the `SQLException` itself, caught by `catch (SQLException e)`,
  which compiles only because the method declares it;
- a store whose transaction throws an `IOException`: `enqueue` throws
  `UndeclaredThrowableException` with it as the cause;
- a store that throws an `SQLTransientException` without a state:
  the cause keeps its type and `getSQLState()` is null;
- a store that wraps an `SQLException` in an unchecked exception:
  that exception itself;
- a `BlockingConnectionProvider` that throws a checked exception:
  `UndeclaredThrowableException` with it as the cause;
- `find` on an interrupted thread: `UndeclaredThrowableException`
  with an `InterruptedException` as the cause, and the thread is
  still interrupted;
- `close` on an interrupted thread with a worker started: the same
  exception, and the worker stops;
- an unchecked exception, `cycles().find` without cycles enabled:
  the `IllegalStateException` itself;
- `enqueueAsync(...)`: `join()` throws `CompletionException` and
  `get()` `ExecutionException`, each with the `SQLException` as its
  cause, as today.

## Rejected alternatives

- **`@Throws(SQLException::class)` on every method.** Java could
  catch the exception by its type. Not taken: every call of the
  facade would need a `try` or a `throws` clause, also in an
  application whose store is not JDBC, and a lambda that calls
  `enqueue` could not be a `Runnable`.
- **Translate in the variants with a `Connection` too.** One rule
  for every method, and the first form of this draft. Not taken: a
  `catch (SQLException e)` around such a call and the caller's own
  JDBC compiles today and would go on compiling, and would no longer
  catch the failure of the queue; the rollback in it would be skipped
  without a word from the compiler.
- **`CompletionException`**, which `join()` of the `*Async` variants
  throws. Not taken: its name says that a stage of a future failed,
  and a caller could not catch the failure of the database by type.
- **Wrap in `IllegalStateException` or `RuntimeException`.** No new
  type. Not taken: a caller could not tell a failure of the database
  from a wrong call without looking at the cause.
- **`UncheckedIOException`.** Not taken: its cause must be an
  `IOException`.
- **A type of its own for an interrupt.** Not taken: one more public
  class for a case the JDK's own type covers.
- **Translate in the core.** Kotlin callers would get the same type.
  Not taken: Kotlin code catches `SQLException` by its type, and
  every Kotlin caller and every custom store would have to change
  what it catches.
- **Document it and leave it.** A sentence in `docs/java.md` saying
  that `catch (Exception e)` is needed. Not taken: the transaction of
  a framework that sorts by checked and unchecked would still take
  the other branch.

## Consequences

- **Code that catches `Exception` around a blocking call of the
  facade and tests for `SQLException` no longer finds one**: the
  exception is a `PendenzSqlException` and the `SQLException` its
  cause. The same holds for a `try` block that holds such a call next
  to JDBC calls of its own and catches `SQLException`, for Kotlin
  code that calls the facade and catches `SQLException`, and for a
  retry or rollback rule keyed on the type, such as
  `rollbackFor = SQLException.class`. The compiler reports none of
  them. The changelog names it.
- **Java code that calls one of the five methods with a `Connection`
  outside a `try` or a method that declares `SQLException` no longer
  compiles.**
- `catch (RuntimeException e)` and a handler for uncaught runtime
  exceptions see failures of the database.
- A `@Transactional` method of Spring that ends with a failure of a
  blocking method rolls back, where the measurement above shows a
  commit for a checked exception. For the five methods with a
  `Connection` Spring's rule for checked exceptions applies as
  before, now with the exception in the signature.
- An interrupted thread stays interrupted after a call of the
  facade, and its next call of the facade fails the same way until
  the flag is cleared.
- `close` on an interrupted thread throws after telling the workers
  to stop; it has not waited for them.
- The stack trace of a failure has one more "Caused by", and the same
  failure has two types, one for Kotlin callers of `Pendenz` and one
  for callers of the facade.
- `PendenzSqlException` is not a `DataAccessException` of Spring.
- Public API: `PendenzSqlException`; `throws SQLException` on five
  methods. No other signature of the facade changes.
- Documents: `docs/java.md`, `docs/spring.md`, the changelog.

## Decisions taken with the acceptance (2026-12-14)

The maintainer took the proposals; each is marked `(proposed)`.

1. **How a checked exception leaves a blocking method.** Wrapped in
   an unchecked one (proposed); declared with `@Throws`; as today,
   with a sentence in the documentation.
2. **The type for an `SQLException`.** `PendenzSqlException`, final,
   with `getSQLState()` (proposed); with `getErrorCode()` as well;
   `IllegalStateException`; `UndeclaredThrowableException` like the
   others.
3. **Other checked exceptions.** `UndeclaredThrowableException`
   (proposed); a second type of the facade; passed on as today.
4. **An interrupt.** The flag set again and the exception wrapped
   (proposed); wrapped without the flag, as the flag is today; a type
   of its own.
5. **The variants with a `Connection`.** `throws SQLException`
   (proposed); translated like the others.
6. **The `*Async` variants.** Unchanged (proposed); the future fails
   with the translated exception.
7. **Where.** In the facade (proposed); in the core.
8. **`close` on an interrupted thread.** Cancels, then throws without
   waiting (proposed); waits for the workers and sets the flag
   afterwards; returns without waiting and without an exception.
9. **`PostgresSchemaCheck.check`.** Left as it is, a change of its
   own (proposed); `@Throws(SQLException::class)` with this ADR.

## Noted during implementation (2026-12-14)

Deviations from the text:

- **A thread whose flag is set fails at its next call only when that
  call has to wait.** The decision says "from its next call". A call
  on the in-memory store returns its result on an interrupted thread,
  since nothing in it waits; `find` on PostgreSQL throws. The test of
  the interrupt therefore runs on PostgreSQL.
- **The tests use a `BlockingConnectionProvider` where the text names
  a store**: for the `IOException`, the `SQLTransientException`
  without a state and the `SQLException` wrapped in an unchecked
  exception. A store cannot be written in Java, its methods suspend,
  and the provider is code of the application inside the same call.
- **`cycles().start(connection, ...)` stands for the methods of
  `cycles()`** in the test of a closed connection, where the text
  names `plan`: `plan` asks for a cycle source before it reaches the
  connection. All three carry the declaration.
- `WorkerHandle.stop` on an interrupted thread has a test of its own.

Decided without asking:

- The translation is in `Blocking.kt`: `blocking { }` in place of
  `runBlocking { }` for every method that blocks, `jdbc { }` for the
  five with a connection, and `unchecked(e)` for the rule itself.
- `getSQLState()` is the Kotlin property `sqlState` with a getter
  named for Java.
- The `throws` clause does not show in the API file; the test that
  catches `SQLException` around a single call is what fails to
  compile when it is lost.

Counter-check, the new tests with `blocking` reduced to
`runBlocking`: 7 of 13 failed. Of the six that passed, three state
what is unchanged by design (an unchecked exception passes, twice,
and the `*Async` variants), and the three of the caller's connection
prove the declaration by compiling. Cancelling before the wait in
`close` and `stop` has no test that fails without it: the measurement
before the decision shows the workers stopping today as well.

Found and not changed: `PostgresSchemaCheck.check` throws its
`SQLException` undeclared, as decided. Not written: a test of a Java
handler that calls the facade and lets the `PendenzSqlException`
pass, and one through a `@Transactional` method of Spring; the
measurement of the commit is in the context, and no test of the
starter states the rollback.

## Noted in the review of the implementation (2026-12-14)

By the author of the implementation, against the criteria of the
project's review. A general review of the diff by readers who know
neither the decision nor the code has not run.

Found and fixed:

- **A handler that is interrupted inside a call of the facade.** The
  decision wraps the interrupt, and the adapter that runs blocking
  handlers knew the cancellation of a handler by its
  `InterruptedException`. Measured with a handler that calls `find`
  in a loop under an execution timeout of 300 ms: the task recorded
  `UndeclaredThrowableException: java.lang.InterruptedException`
  where it recorded `Timed out waiting for 300 ms` before. The
  adapter now throws the wrapped `InterruptedException` itself; a
  test states the recorded timeout. This is a rule the decision did
  not have: the facade wraps an interrupt for its caller, and the
  worker reads it as the interrupt when that caller is a handler.

Checked and left:

- **The review of the draft said that `runBlocking` refuses a thread
  that is already interrupted before it runs anything.** With the
  coroutines version of the project it does not: a call that never
  waits returns its result, see "Noted during implementation".
- **Two helpers named `blocking`** in the module, one for a method of
  the facade and one for a handler on a dispatcher. They differ in
  their parameters and were not renamed.
- **Commits in the middle** build alone: the exception and the
  translation arrive in one commit with their tests.
- Performance, resources, security: one `try` around each call; the
  message of `PendenzSqlException` is that of the driver and can
  quote values of a row, which its KDoc says.

Nothing found under concurrency beyond the interrupt, and nothing
under the Spring adapters: neither module catches an `SQLException`
of the facade.

## Noted in the second review (2026-12-15)

Two findings, both about the interrupt, both fixed with a test that
fails without the fix.

- **`close` and `stop` on an interrupted thread threw only when the
  wait had to park.** The decision says: cancels, then throws without
  waiting. `runBlocking` reads the interrupt flag only when it parks,
  and a worker that had stopped between the cancellation and the wait
  let the call return. Found by a run of the build in which
  `stop_threadIsInterrupted_throwsAndTheWorkerStops` failed: the test
  was right and the code depended on the timing. `stopAndJoin` in
  `Blocking.kt` now cancels, reads the flag itself and throws before
  the wait. Two tests stop a worker first and then call `stop` and
  `close` on an interrupted thread; without the check both return.
  The call throws now also when nothing is left to wait for, which
  is the sentence of the decision; that a `close` with no work left
  throws on an interrupted thread was not weighed there.
- **A thread of the handlers could go back to its pool interrupted**
  (general review of the diff). The facade sets the flag again when
  it wraps an interrupt, and the adapter of a handler threw the
  `InterruptedException` from that wrapper with the flag still set.
  `runInterruptible` clears the flag for an interrupt of its own
  cancellation only. After an interrupt from elsewhere, a watchdog of
  the application for example, the next handler on that thread found
  the flag set. A `ThreadPoolExecutor` clears it before every task;
  the scheduler of `Dispatchers.IO`, the default, was read to clear
  it only when a thread parks, and was not tried. The adapter now
  clears the flag where it unwraps the interrupt, as every place that
  throws an `InterruptedException` does. The test runs two handlers
  on an executor of one thread that keeps the flag between tasks.

The rule the first review added, that the adapter unwraps the
interrupt, stays; the second finding is that rule followed on the
path of an interrupt that is not the handler's cancellation.

## Changed afterwards (2026-12-15)

`PostgresSchemaCheck.check` declares its `SQLException` with
`@Throws`, the change of its own that decision 9 left open. A Java
caller catches the exception or declares it, as with the methods of
the facade that take a `Connection`; a test written in Java catches it
by its type. Nothing changes for a Kotlin caller.

The test through a `@Transactional` method of Spring, noted as not
written, exists in the starter: the service inserts an invoice row and
calls `enqueue`, and the queue's connection provider throws the
`SQLException` of a lost connection before a statement reaches the
database, so the transaction could still commit. The call throws
`PendenzSqlException` and the invoice row is gone. With the exception
passed on unwrapped the row is there, and the proxy of Spring throws
an `UndeclaredThrowableException`.
