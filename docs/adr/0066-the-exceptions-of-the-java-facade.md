# The exceptions of the Java facade

- Status: proposed
- Date: 2026-12-14

## Context

`pendenz-core-java` gives Java callers blocking methods for the
suspending ones of the core: `PendenzJava`, `CyclesJava`,
`ResourcesJava` and `WorkerHandle` call `runBlocking` and return the
result. Kotlin has no checked exceptions, so none of these methods
declares one, and what the core throws passes through as it is:

- A failure of the database arrives as the `SQLException` of the
  driver. It is a checked exception that the method does not declare.
- Java accepts no `catch (SQLException e)` around such a call: the
  compiler reports that the exception is never thrown in the `try`
  block. `catch (RuntimeException e)` does not catch it. What is left
  is `catch (Exception e)` or `catch (Throwable e)`.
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
| `enqueueAsync(...).get()` | `ExecutionException`, cause `PSQLException` |
| `enqueueAsync(...).join()` | `CompletionException`, cause `PSQLException` |
| `find(id)` on a thread that is interrupted | `InterruptedException`; the interrupt flag is cleared afterwards |
| `cycles().find(id)` without cycles enabled | `IllegalStateException` |

Not measured: what a Spring transaction does with the undeclared
`SQLException`. The rule above is read from Spring's documentation.
A statement PostgreSQL refuses aborts the transaction by itself, so
that a commit after it rolls back; the rule matters for a failure
that is not a refused statement.

## Decision

No checked exception leaves a blocking method of the Java facade. An
`SQLException` is thrown as `PendenzSqlException`, an unchecked
exception of the facade with the original as its cause. Any other
checked exception is thrown as
`java.lang.reflect.UndeclaredThrowableException` with the original as
its cause; for an `InterruptedException` the interrupt flag of the
thread is set again first. Unchecked exceptions pass unchanged.

```java
try {
    pendenz.enqueue(SEND_INVOICE, new Invoice(4711));
} catch (PendenzSqlException e) {
    if ("23505".equals(e.getSqlState())) { ... }
    SQLException original = e.getCause();
}
```

### The exception for a failure of the database

- **`io.github.pendenzlib.javaapi.PendenzSqlException`**, a
  `RuntimeException`. Its message is that of the `SQLException`, its
  cause is the `SQLException` itself, and `getCause()` returns it
  with that type.
- **`getSqlState()`** returns the SQL state of the cause, null when
  it has none.
- Only an `SQLException` that is thrown itself is translated. One
  that an application's store or `ConnectionProvider` has wrapped in
  an unchecked exception passes as it is, like every unchecked
  exception.
- The class is public and not final; its constructor is internal to
  the library.

### Every other checked exception

- **`UndeclaredThrowableException`**, the exception the JDK has for a
  checked exception that a method does not declare, with the original
  as its cause. A store of an application that throws an
  `IOException` is such a case.
- **`InterruptedException`**: the interrupt flag is set again, then
  the `UndeclaredThrowableException` is thrown. The call has not
  waited for its result; whether the write reached the database is
  not known to the caller, as with any call that was cut off.

### Which methods

- Every method of `PendenzJava`, `CyclesJava` and `ResourcesJava`
  that blocks, also `close`, and `WorkerHandle.stop` and `close`.
- **The variants that take the caller's `Connection`** as well:
  `enqueue(connection, ...)`, `enqueueAll(connection, ...)` and those
  of `cycles()`. A caller there writes JDBC and could expect an
  `SQLException`; the same rule for every method of the facade is
  the simpler one to know, and the original is one `getCause()`
  away.
- **The `*Async` variants are unchanged.** `get()` declares
  `ExecutionException` and `join()` throws the unchecked
  `CompletionException`; the cause stays the `SQLException`.
- The builder throws no checked exception today.

### What stays as it is

- **The Kotlin API.** `Pendenz` throws what it throws today, also
  through `PendenzJava.asKotlin()`.
- **Code of the application the queue calls**: `JavaTaskHandler`,
  `BlockingTaskInterceptor`, `JavaResultHandler`,
  `BlockingConnectionProvider` declare `throws Exception`, and what
  they throw is handled by the core.
- **`TaskContext`**, which a Java handler calls inside its handler:
  its methods are the core's and throw the `SQLException` itself. A
  handler declares `throws Exception`.
- The unchecked exceptions of the core and of the facade:
  `IllegalArgumentException`, `IllegalStateException`,
  `OutcomeNotRecordedException` and the others.
- No translation into a hierarchy by cause, such as "duplicate key"
  or "connection lost". The SQL state is passed on; sorting by it is
  the application's, or that of a framework it uses.

### Tests

Written in Java, against PostgreSQL:

- `enqueue` on a table that does not exist: `PendenzSqlException`,
  caught by `catch (RuntimeException e)`, its cause the exception of
  the driver, `getSqlState()` is `42P01`, its message that of the
  cause;
- the same for `enqueue(connection, ...)`, `find`, `runPending`, one
  method of `cycles()` and one of `resources()`;
- a store whose transaction throws an `IOException`: `enqueue` throws
  `UndeclaredThrowableException` with it as the cause;
- `find` on an interrupted thread: `UndeclaredThrowableException`
  with an `InterruptedException` as the cause, and the thread is
  still interrupted;
- an unchecked exception, `cycles().find` without cycles enabled:
  the `IllegalStateException` itself;
- a store that wraps an `SQLException` in an unchecked exception:
  that exception itself;
- `enqueueAsync(...).join()`: `CompletionException` whose cause is
  the `SQLException`, as today.

## Rejected alternatives

- **`@Throws(SQLException::class)` on every method.** Java could
  catch the exception by its type. Not taken: every call of the
  facade would need a `try` or a `throws` clause, also in an
  application whose store is not JDBC, and a lambda that calls
  `enqueue` could not be a `Runnable`.
- **`@Throws(SQLException::class)` on the variants with a
  `Connection` only.** Not taken: two rules for one facade, see
  "Which methods".
- **Wrap in `IllegalStateException` or `RuntimeException`.** No new
  type. Not taken: a caller could not tell a failure of the database
  from a wrong call without looking at the cause.
- **`UncheckedIOException`.** Not taken: its cause must be an
  `IOException`.
- **A type of its own for an interrupt.** Not taken: one more public
  class for a case the JDK's own type covers.
- **Translate in the core.** Kotlin callers would get the same type.
  Not taken: Kotlin code catches `SQLException` without trouble, and
  the handling of refused writes in the core reads the causes as they
  are (ADR 0048).
- **Document it and leave it.** A sentence in `docs/java.md` saying
  that `catch (Exception e)` is needed. Not taken: the transaction of
  a framework that sorts by checked and unchecked would still take
  the other branch.

## Consequences

- **Java code that catches `Exception` around a call of the facade
  and tests for `SQLException` no longer finds one**: the exception
  is a `PendenzSqlException` and the `SQLException` its cause. The
  changelog names it.
- `catch (RuntimeException e)` and a handler for uncaught runtime
  exceptions see failures of the database.
- A transaction of a framework that rolls back for unchecked
  exceptions rolls back for a failure of the facade (derived from
  the rule of Spring named in the context, not tested).
- An interrupted thread stays interrupted after a call of the
  facade.
- The stack trace of a failure has one more "Caused by".
- Public API: `PendenzSqlException`. No signature of the facade
  changes.
- Documents: `docs/java.md`, the changelog.

## Open decisions

Each with the proposal this draft follows.

1. **How a checked exception leaves the facade.** Wrapped in an
   unchecked one (proposed); declared with `@Throws`; as today, with
   a sentence in the documentation.
2. **The type for an `SQLException`.** `PendenzSqlException` with
   `getSqlState()` (proposed); `IllegalStateException`;
   `UndeclaredThrowableException` like the others.
3. **Other checked exceptions.** `UndeclaredThrowableException`
   (proposed); a second type of the facade; passed on as today.
4. **An interrupt.** The flag set again and the exception wrapped
   (proposed); a type of its own; as today.
5. **The variants with a `Connection`.** Translated like the others
   (proposed); `@Throws(SQLException::class)`.
6. **The `*Async` variants.** Unchanged (proposed); the future fails
   with the translated exception.
7. **Where.** In the facade (proposed); in the core.
