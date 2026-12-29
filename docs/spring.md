# Spring

Two modules, both optional ([ADR 0023](adr/0023-spring-boot-starter.md)):

- `pendenz-spring-boot-starter`: auto-configuration for Spring Boot 4.1
  and later.
- `pendenz-spring`: the transaction-joining connection provider alone, for
  Spring Framework 7 without Boot.

Supported are the lines of both that have open-source support
([ADR 0081](adr/0081-the-supported-framework-lines.md)).
Spring Boot 3 is not supported: it pins Kotlin and kotlinx versions below
the ones Pendenz is built against
([ADR 0024](adr/0024-kotlin-library-versions.md)).

## Spring Boot

The starter builds the queue from your data source and joins your
transaction manager, so an enqueue inside a `@Transactional` method
commits or rolls back with the business change. Handlers are beans;
their dependencies are injected as usual:

```kotlin
@Bean
fun sendInvoiceHandler(mail: MailService): TaskRegistration<Long> =
    TaskRegistration.of(sendInvoiceType) { _, payload -> mail.send(payload.invoiceId) }

@Service
class Billing(private val invoices: InvoiceRepository, private val pendenz: PendenzJava<Long>) {
    @Transactional
    fun bill(invoice: Invoice) {
        invoices.save(invoice)
        pendenz.enqueue(sendInvoiceType, SendInvoice(invoice.id, invoice.customer))
    }
}
```

```properties
pendenz.task-table=billing_task
pendenz.worker.parallelism=8
```

- The service uses the blocking `PendenzJava`: a Kotlin `suspend` function
  cannot be `@Transactional` with JDBC's transaction manager. Its
  blocking methods throw unchecked exceptions only, a failure of the
  database as `PendenzSqlException`, so the method rolls back by
  Spring's default rule ([Java](java.md)).
- From Java, `TaskRegistration.ofBlocking(sendInvoiceType, (ctx, payload) -> ...)`
  registers a blocking handler. A Kotlin handler that blocks its
  thread, in JDBC, in `Mono.block()` or in a blocking HTTP client, is
  registered the same way, as a `JavaTaskHandler`: the execution
  timeout interrupts the thread of such a handler, and it does not
  reach a suspending handler while that blocks
  ([guide](guide.md#when-a-handler-fails)).
- `PendenzCustomizer` beans receive the builder for anything else: a
  clock, cycles, resource limits, resource blocks, resource rates. No
  property turns an optional table on; a customizer does, with the
  table's mapping:

  ```kotlin
  @Bean
  fun resourceBlocks(): PendenzCustomizer<Long> =
      PendenzCustomizer { it.enableResourceBlocks(ResourceBlockTable("billing_resource_block")) }
  ```

  Recurring cycles are turned on the same way, with
  `it.enableRecurringCycles()` and `it.cycleRecurrence(type, recurrence)`
  ([concepts](concepts.md#recurring-cycles)); the starter has no
  property for them. The same holds for the timeout table, with
  `it.enableExecutionTimeouts()`
  ([ADR 0060](adr/0060-the-execution-timeout-of-a-task-type-at-runtime.md)),
  and for the pause table, with `it.enablePauses()`
  ([ADR 0087](adr/0087-the-pause-of-a-queue.md)).

  The source of a planned cycle is registered the same way; no bean
  type is picked up for it, and `cycles.plan` refuses a type without a
  source ([concepts](concepts.md#planned-cycles)):

  ```kotlin
  @Bean
  fun invoiceCycles(): PendenzCustomizer<Long> =
      PendenzCustomizer { builder ->
          builder.cycleSource(sendInvoiceType) {
              CycleTaskDefinition.query("SELECT id, customer FROM invoice WHERE sent_at IS NULL")
          }
      }
  ```

  A rule for successor cycles is registered the same way, with
  `builder.cycleAfter(scanRepositoriesType, computeTrendsType)`
  ([concepts](concepts.md#successor-cycles)); the starter has no
  property for it, and every instance needs the rule: the queue that
  starts a cycle plans its successor.

  `TaskListener` beans are picked up. Listener events of an enqueue or an
  operator action inside a Spring transaction arrive after its commit,
  and not at all on rollback ([ADR 0032](adr/0032-listener-events-after-the-commit.md)).
- `TaskInterceptor` beans enclose every handler, in `@Order` order with
  the lowest outermost; `BlockingTaskInterceptor` beans enclose the
  handlers of `TaskRegistration.ofBlocking` on their thread. One
  `CallerContextProvider` bean supplies actor and correlation id where a call
  leaves them out; two fail the start. The starter ships none of its
  own; with Spring Security it is a few lines:

  ```kotlin
  @Bean
  fun callerContextProvider(): CallerContextProvider =
      object : CallerContextProvider {
          override fun resolveActor(): String? = SecurityContextHolder.getContext().authentication?.name
      }
  ```

  See [`guide.md`](guide.md#around-every-handler) and [ADR 0036](adr/0036-interceptors-and-caller-defaults.md).
- One `LastErrorFormatter` bean decides what a failed attempt stores in
  `last_error`; two fail the start. See
  [`guide.md`](guide.md#what-last_error-says) and [ADR 0043](adr/0043-error-text-of-a-failed-attempt.md).
- The starter ships metadata for the `pendenz.*` properties, so the IDE
  completes them with their descriptions and defaults.
- `pendenz.id-type=uuid` gives the queue `uuid` ids; the default is
  `bigint`. Beans you declare for the queue, such as a `TaskTable`, must
  use the same id type, or startup fails naming the property.
- With more than one transaction manager, `pendenz.transaction-manager`
  names the bean the queue joins.
- With JPA, flush before you enqueue when the task's handler or a
  database constraint must see the entity: `repository.saveAndFlush(...)`
  or `entityManager.flush()`. The enqueue writes through the same
  connection, but JPA writes its entities only when it flushes.

### Spring Boot from Java

The starter brings `pendenz-core-java` with it, so one dependency beside
the JDBC driver is enough:

<!-- example: not compiled, a Gradle build file -->
```kotlin
implementation("io.github.pendenzlib:pendenz-spring-boot-starter:0.6.0-SNAPSHOT")
```

Until 0.6 is on Maven Central, this version comes from a checkout of the
repository, see [Installation](../README.md#installation).

The payload is a record. Its task type spreads it over typed columns
here; `TaskType.builder` with a codec keeps it in one JSON column
([Java](java.md)):

```java
package com.example.billing;

import io.github.pendenzlib.ExponentialBackoffRetryPolicy;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.payload.PayloadColumn;
import io.github.pendenzlib.payload.SqlType;
import java.time.Duration;
import java.util.List;
import java.util.Map;

public record SendInvoice(long invoiceId, String customer) {

    public static final TaskType<SendInvoice> TYPE = TaskType.withColumnPayload(
                    "send-invoice",
                    List.of(new PayloadColumn("invoice_id", SqlType.BIGINT), new PayloadColumn("customer", SqlType.TEXT)),
                    (SendInvoice invoice) -> Map.of("invoice_id", invoice.invoiceId(), "customer", invoice.customer()),
                    row -> new SendInvoice(row.getLong("invoice_id"), row.getString("customer")))
            .toBuilder()
            .retryPolicy(new ExponentialBackoffRetryPolicy(4, Duration.ofSeconds(30)))
            .build();
}
```

The table comes from a migration of the application. A `main` prints its
DDL, which goes into the migration file:

```java
package com.example.billing;

import io.github.pendenzlib.schema.IdType;
import io.github.pendenzlib.schema.PostgresDdlGenerator;
import io.github.pendenzlib.schema.TaskTable;

public class PrintDdl {
    public static void main(String[] args) {
        System.out.println(PostgresDdlGenerator.createTable(new TaskTable<>(IdType.BIGINT, "billing_task"), SendInvoice.TYPE));
    }
}
```

The handler is registered as a bean, and `PendenzCustomizer` turns on
what is optional, here a nightly cycle over the unsent invoices. Its
tables are printed the same way, with `createCycleTable` and
`createCycleRecurrenceTable`:

```java
package com.example.billing;

import io.github.pendenzlib.cycle.CyclePlan;
import io.github.pendenzlib.cycle.CycleRecurrence;
import io.github.pendenzlib.cycle.CycleTaskDefinition;
import io.github.pendenzlib.schema.CycleRecurrenceTable;
import io.github.pendenzlib.schema.CycleTable;
import io.github.pendenzlib.schema.IdType;
import io.github.pendenzlib.spring.boot.PendenzCustomizer;
import io.github.pendenzlib.spring.boot.TaskRegistration;
import java.time.ZoneId;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class BillingQueue {

    @Bean
    TaskRegistration<Long> sendInvoice(MailService mail) {
        return TaskRegistration.ofBlocking(SendInvoice.TYPE, (context, invoice) -> mail.send(invoice.invoiceId()));
    }

    @Bean
    PendenzCustomizer<Long> nightlyInvoices() {
        return builder -> {
            builder.enableCycles(new CycleTable<>(IdType.BIGINT, "billing_cycle"));
            builder.enableRecurringCycles(new CycleRecurrenceTable("billing_cycle_recurrence"));
            builder.cycleSource(SendInvoice.TYPE, cycle ->
                    CyclePlan.of(CycleTaskDefinition.query("SELECT id, customer FROM invoice WHERE sent_at IS NULL")));
            builder.cycleRecurrence(SendInvoice.TYPE, CycleRecurrence.cron("0 2 * * *", ZoneId.of("Europe/Berlin")));
        };
    }
}
```

`cycleRecurrence` inserts the rule where the type has no row yet. A cron
expression that is changed in the code later has no effect on a row that
exists; `pendenz.cycles().setRecurrence(...)` or
[SQL](sql-recipes.md#switch-a-recurrence-off-change-it-add-one) changes
it.

The service enqueues in its transaction:

```java
package com.example.billing;

import io.github.pendenzlib.javaapi.PendenzJava;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Billing {
    private final JdbcClient jdbc;
    private final PendenzJava<Long> pendenz;

    public Billing(JdbcClient jdbc, PendenzJava<Long> pendenz) {
        this.jdbc = jdbc;
        this.pendenz = pendenz;
    }

    @Transactional
    public void bill(long invoiceId, String customer) {
        jdbc.sql("INSERT INTO invoice (id, customer) VALUES (?, ?)").params(invoiceId, customer).update();
        pendenz.enqueue(SendInvoice.TYPE, new SendInvoice(invoiceId, customer));
    }
}
```

`application.properties` names the table and, where the defaults do not
fit, the options of the [worker](#the-worker):

```properties
pendenz.task-table=billing_task
pendenz.worker.parallelism=8
```

## The worker

The starter runs one worker in the application's lifecycle and stops it
before the web server's graceful shutdown, in the phase
`PendenzAutoConfiguration.WORKER_PHASE`. `pendenz.worker.*` maps onto
the worker's options; `pendenz.worker.shutdown-timeout` defaults to 20
seconds and must stay below `spring.lifecycle.timeout-per-shutdown-phase`.
`pendenz.worker.promotion-batch-size` is the number of due tasks one
poll moves to `PENDING`, 10 000 by default; it is lowered where the
database's statement timeout is shorter than such a batch takes
([guide](guide.md#when-the-promotion-of-a-due-task-is-refused)).
`pendenz.worker.cycle-interval` is how often the worker finishes cycles
and starts planned ones; unset, it is the maintenance interval, and
zero leaves cycles to other workers. A cycle waits for the pass twice,
for its start and for its end
([concepts](concepts.md#planned-cycles)).
`pendenz.worker.clock-tolerance` is how far the clock of the queue may
differ from the time of the database before the worker logs a warning;
unset, it is a tenth of the lock timeout
([guide](guide.md#the-clocks-of-several-instances)).
`pendenz.worker.failure-log-interval` is how often a step that keeps
failing, the poll for one, writes its log entry, one minute by default;
zero logs every failure
([guide](guide.md#when-a-step-of-the-worker-keeps-failing)).
`pendenz.worker.transaction-timeout` is how long the worker waits in its
own transactions for the database before it gives up and tries again;
unset, it is a third of the lock timeout, and zero turns the limit off
([guide](guide.md#when-the-database-does-not-answer)).
`pendenz.worker.enabled=false` runs a node that only enqueues. A
`ClaimStrategy` bean replaces the default `FairClaimStrategy`, as a `WorkerWakeUpStrategy` bean
replaces polling; beside it `pendenz.worker.wake-up-strategy` stays `poll`,
since `notify` adds a second such bean and the startup fails.

### A second queue that only enqueues

A node that runs some task types and only enqueues others needs
[two queues on one table](guide.md#enqueue-in-one-process-work-in-another).
The starter configures the first, from the `TaskRegistration` beans. The
application declares the second as a bean that is no default candidate:

```kotlin
@Configuration
class EnqueueOnlyConfiguration {
    @Bean(defaultCandidate = false)
    @Qualifier("enqueueOnly")
    fun enqueueOnly(table: TaskTable<Long>, connections: ConnectionProvider): PendenzJava<Long> =
        PendenzJava.wrap(
            Pendenz.create(table) {
                connectionProvider(connections)
                register(sendInvoiceType) { _, _ -> error("this queue runs no worker") }
            },
        )
}

@Service
class InvoiceSender(@Qualifier("enqueueOnly") private val enqueueOnly: PendenzJava<Long>) {
    @Transactional
    fun send(invoice: Invoice) {
        enqueueOnly.enqueue(sendInvoiceType, SendInvoice(invoice.id, invoice.customer))
    }
}
```

`TaskTable` and `ConnectionProvider` are the starter's beans; with the
connection provider the second queue joins the same Spring transactions.
The starter applies its other beans, such as listeners, a
`CallerContextProvider` and customizers, to its own queue only.

Without `defaultCandidate = false` the starter leaves its own bean out,
and the application starts without an error:

| The second queue as an ordinary bean of type | What happens |
|---|---|
| `Pendenz` | it is the only queue: the starter's worker claims the tasks that were only to be enqueued and fails them, and the types of the `TaskRegistration` beans are not registered |
| `PendenzJava` | the worker runs the starter's queue, but an injected `PendenzJava` is the second one and refuses the types of the `TaskRegistration` beans |

## Health

With the actuator on the classpath, `/actuator/health` has a component
`pendenz` for the worker of this node
([ADR 0079](adr/0079-the-health-of-a-worker.md)):

| Situation | Status |
|---|---|
| the polls succeed, or the worker waits or has every slot taken | `UP` |
| the worker ended by itself, by an `Error` in one of its steps | `DOWN` |
| no poll has succeeded for `pendenz.health.poll-tolerance`, one minute by default, and one poll interval, also because a limit declared in code [cannot be inserted](guide.md#what-a-worker-inserts-at-its-start) | `DOWN` |
| only the recurrences declared on the builder cannot be inserted | `UP`; the failure is in the log |
| the context has not started the worker yet or has stopped it | `UNKNOWN` |

Tasks that failed and a long backlog do not change the status; the
[metrics](metrics.md) are for them. With details shown, the component has
the worker's id, the time of the last successful poll, the duration of
the open one and a reason, and no exception: that is in the log. The
default worker id contains the name of the host. A node with
`pendenz.worker.enabled=false` has no component.

Spring Boot answers `DOWN` with 503. A renamed table, a missing privilege
or a lock on a table meets the workers of all instances at once, so all
of them answer 503. A load balancer that asks `/actuator/health` then has
no instance left, though the application could still serve requests. Where
that is not wanted, the load balancer asks a
[health group](https://docs.spring.io/spring-boot/reference/actuator/endpoints.html#actuator.endpoints.health.groups)
without the component, or the component is switched off:

```properties
management.health.pendenz.enabled=false
```

Boot's groups `liveness` and `readiness` do not contain the component
unless the application adds it. A group that names a component which does
not exist fails the startup, so a node or a test with
`pendenz.worker.enabled=false` that shares such a group also sets
`management.endpoint.health.validate-group-membership=false`.

A worker that ended is not started again and stays `DOWN` until the
application is.

## Startup checks

Startup fails, with a message saying why, when a table the queue uses is
missing or lacks columns, a column is too narrow for a value the queue
will write, the transaction manager does not manage the
data source, beans are declared for another id type, or a handler named
by its bean type has no bean or more than one. The tables checked are
the task table and the cycle, cycle recurrence, execution timeout,
resource limit, resource block, resource rate and resource start tables
a customizer turned on; the message
names the `PostgresDdlGenerator` function that creates a missing one
([ADR 0037](adr/0037-schema-check-of-the-optional-tables.md),
[ADR 0040](adr/0040-rate-limits-per-resource.md)).
The check of the tables is the core's `PostgresSchemaCheck`
([guide](guide.md#check-the-schema-against-the-queue),
[ADR 0051](adr/0051-column-widths-checked-at-startup.md)): every
finding of severity error is named in the one message that fails the
startup, and warnings, such as a time column of `timestamp` without
time zone, are logged at WARN. With more than one queue in the context
no queue is checked. `pendenz.schema-check=false` turns the check
off.

## Handlers that need what enqueues

The queue is built from its registrations, so a registration that needs
a bean which injects the queue, such as the service that enqueues, closes
a circle; startup stops and says so
([ADR 0025](adr/0025-handler-beans-without-cycles.md)). Three ways out, in
this order: name the handler's bean type, and the handler is looked up
when it first runs; take the dependency as an `ObjectProvider`; or mark it
`@Lazy`.

<!-- example: file -->
```kotlin
@Bean
fun sendInvoiceHandler(): TaskRegistration<Long> = TaskRegistration.of(sendInvoiceType, SendInvoiceHandler::class.java)

@Component
class SendInvoiceHandler(private val billing: Billing) : TaskHandler<Long, SendInvoice> {
    override suspend fun handle(context: TaskContext<Long>, payload: SendInvoice) = billing.send(payload.invoiceId)
}
```

From Java, `TaskRegistration.ofBlocking(sendInvoiceType, SendInvoiceHandler.class)`
names a handler that implements `JavaTaskHandler`.

## Schedules

A recurring task ([ADR 0033](adr/0033-recurring-tasks.md)) is a `ScheduleRegistration` bean. It carries
no id type; the starter registers every such bean after the
`TaskRegistration`s and before the `PendenzCustomizer`s
([ADR 0034](adr/0034-schedules-in-spring-and-micrometer.md)):

```kotlin
@Bean
fun nightlyReport(): ScheduleRegistration =
    ScheduleRegistration.of("nightly-report", nightlyReportType, ReportRequest("all"), Schedule.daily(LocalTime.of(3, 0), berlin))
```

Per environment, properties switch a schedule off or move it:

```properties
pendenz.schedules.nightly-report.enabled=false
pendenz.schedules.cleanup.cron=*/5 * * * *
pendenz.schedules.cleanup.zone=UTC
```

- `enabled=false` leaves the schedule off the queue. Its open occurrence
  stays and runs once more where a worker has the type, as for a
  schedule removed from the code.
- `cron` replaces the bean's schedule with `Schedule.cron`; `zone` is
  required with it, because a zone taken from the JVM could differ
  between instances, and the fire time is what keeps them from inserting
  an occurrence twice.
- Startup fails when a property names no `ScheduleRegistration` bean,
  when `cron` and `zone` do not come together, when the parser refuses
  the expression, or when the schedule's type is not registered; the
  message names the property or the bean. A name with characters other
  than lower-case letters, digits and `-` goes in brackets, as Spring
  binds map keys: `pendenz.schedules[reports.nightly].enabled`.
- Schedules that a `PendenzCustomizer` registers keep working, but the
  properties do not reach them.

`Schedule` is a one-method interface, so Spring's `CronExpression`, with
a seconds field and `L`, `W` and `#`, fits in two lines:

```kotlin
val lastDayOfMonth = CronExpression.parse("0 0 18 L * *")
val schedule = Schedule { referenceTime -> lastDayOfMonth.next(referenceTime.atZone(berlin))?.toInstant() }
```

## Tests

In your tests, set `pendenz.worker.enabled=false` and call
`pendenz.runPending()` where a task should run. A test then decides when
work happens, and Spring's cached test contexts leave no worker behind.

`runPending()` runs tasks and nothing else. Cycles are started and
finished by the pass for cycles, which `pendenz.runMaintenance()` runs:
a test of a planned cycle calls `runMaintenance()` to start it,
`runPending()` to run its tasks and `runMaintenance()` again to finish
it and to start a cycle that waits for it. A test that empties the
tables between its cases also removes the row of a
[recurrence](concepts.md#recurring-cycles) declared on the builder,
which a queue inserts once; `cycles.setRecurrence` writes it again.

The starter builds the queue only when the context has a `DataSource`.
A test without a database needs no Spring context:
it builds a queue with `inMemory()`, as the guide shows under
[test without a database](guide.md#test-without-a-database), and creates
the services and the handler through their constructors. With a handler
[that needs what enqueues](#handlers-that-need-what-enqueues), the queue
comes first and its registration reads the handler when a task runs:

```kotlin
class Billing(private val pendenz: PendenzJava<Long>, private val mail: MailService) {
    fun bill(invoiceId: Long) = pendenz.enqueue(sendInvoiceType, SendInvoice(invoiceId, "Globex"))

    fun send(invoiceId: Long) = mail.sendInvoice(invoiceId)
}

class SendInvoiceHandler(private val billing: Billing) : TaskHandler<Long, SendInvoice> {
    override suspend fun handle(context: TaskContext<Long>, payload: SendInvoice) = billing.send(payload.invoiceId)
}

lateinit var handler: SendInvoiceHandler
val pendenz = Pendenz.create {
    inMemory()
    register(sendInvoiceType) { ctx, payload -> handler.handle(ctx, payload) }
}
val billing = Billing(PendenzJava.wrap(pendenz), mail)
handler = SendInvoiceHandler(billing)

val id = billing.bill(42)
pendenz.runPending()
assertThat(pendenz.find(id)?.status).isEqualTo(TaskStatus.SUCCEEDED)
```

## Metrics and LISTEN/NOTIFY

- With `pendenz-micrometer` on the classpath and a `MeterRegistry`, the
  metrics listener is registered; `pendenz.metrics.backlog-interval`
  turns on the backlog gauges and the gauges per schedule. See [`metrics.md`](metrics.md).
  A read for them takes at most `pendenz.worker.transaction-timeout`; one
  that takes longer is logged, and the gauges keep their last values.
- With `pendenz-postgres-notify` on the classpath,
  `pendenz.worker.wake-up-strategy=notify` wakes the worker through
  `LISTEN`/`NOTIFY`; the default is `poll`.
  The trigger comes from `PostgresDdlGenerator.createNotifyTrigger` in your
  migration.
  The listener holds one connection of the data source's pool for as
  long as the application runs; a node with the worker switched off
  starts no listener.

## Without Boot

With Spring but without Boot, `pendenz-spring` gives you the
transaction-joining provider alone:

```kotlin
Pendenz.create(table) {
    connectionProvider(SpringConnectionProvider(dataSource, transactionManager))
    // ...
}
```

It joins a running transaction on the calling thread without deciding its
outcome, refuses to write in a read-only transaction but reads in one,
refuses transactions over another data source, and runs transactions of
its own otherwise. Those run at `READ COMMITTED`; a transaction it joins
keeps its level ([guide](guide.md#the-isolation-level-of-the-transactions))
and its timeouts.
It checks at
construction that the transaction manager manages the data source; JTA is
not supported.

[`examples/spring`](../examples/spring) is a shop built this way, see
[`examples.md`](examples.md#spring-shop).
