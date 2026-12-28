# Pendenz

[![CI](https://github.com/pendenzlib/pendenz/actions/workflows/ci.yml/badge.svg)](https://github.com/pendenzlib/pendenz/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.pendenzlib/pendenz-core)](https://central.sonatype.com/namespace/io.github.pendenzlib)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)

A task queue for the JVM that stores its tasks as rows in your own tables.

> *Pendenz* (Swiss German): an open item, something still to be done.

Pendenz is a Kotlin library, usable from Java, for background work in systems
that already have a PostgreSQL database and their own user interface. Tasks
are ordinary rows in your schema. You can see them, restart them and complete
them with plain SQL, join them to your business tables, and build your own
screens on top. There is no server to run, no built-in dashboard, and no
binary blob between you and your data.

> [!NOTE]
> This README describes the code on `main`, 0.6 before its release. The
> latest release is 0.5.0, everything on the roadmap through 0.5; its
> README is at the tag
> [`v0.5.0`](https://github.com/pendenzlib/pendenz/tree/v0.5.0). Before
> 1.0 a minor version may change the API; the [changelog](CHANGELOG.md)
> names every break.

## At a glance

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/overview-dark.svg">
  <img src="docs/images/overview-light.svg" width="900"
       alt="Your code enqueues tasks through Pendenz in your own transaction; an AI agent does the same through MCP tools. Pendenz runs your handlers and keeps the tasks as rows in your PostgreSQL tables, which your UI, scripts and operators read and change with plain SQL.">
</picture>

## Try it

The billing demo needs nothing but a JDK 17 or 21; it starts an
embedded PostgreSQL:

```bash
git clone https://github.com/pendenzlib/pendenz.git
cd pendenz
./gradlew :examples:demo:run
```

In your own code, a task type, its table, a queue and a worker:

```kotlin
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.TaskTable
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable

// From the application: dataSource (a javax.sql.DataSource), connection (a java.sql.Connection
// in the transaction of the business change), mail and invoices (its own services)

@Serializable
data class SendInvoice(val invoiceId: Long, val customer: String)

val sendInvoiceType = TaskType.withJsonPayload<SendInvoice>("send-invoice")
val taskTable = TaskTable(name = "billing_task")
println(PostgresDdlGenerator.createTable(taskTable, sendInvoiceType)) // into your migration

val pendenz = Pendenz.create(taskTable) {
    dataSource(dataSource)
    register(sendInvoiceType) { _, invoice -> mail.send(invoice) }
}
val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
val worker = pendenz.startWorker(applicationScope)        // worker.cancel() stops it

connection.autoCommit = false                             // the task commits with the business change
invoices.markBilled(connection, 42)
pendenz.enqueue(connection, sendInvoiceType, SendInvoice(42, "Globex"))
connection.commit()
```

The [guide](docs/guide.md) takes it from there; Java and Spring have
pages of their own.

## Installation

The core is one dependency, and every module in the
[table below](#modules) is another next to it, in the same version.
Until 0.6 is on Maven Central, it comes from a checkout of this
repository. A Gradle build that names the checkout with
`includeBuild("../pendenz")` in its `settings.gradle.kts` gets the
modules of the checkout in place of the dependency, without a
substitution rule:

<!-- example: not compiled, a Gradle build file -->
```kotlin
dependencies {
    implementation("io.github.pendenzlib:pendenz-core:0.6.0-SNAPSHOT")
    // implementation("io.github.pendenzlib:pendenz-spring-boot-starter:0.6.0-SNAPSHOT")
}
```

A Maven build takes the modules from the local repository, after
`./gradlew publishToMavenLocal` in the checkout:

```xml
<dependency>
    <groupId>io.github.pendenzlib</groupId>
    <artifactId>pendenz-core</artifactId>
    <version>0.6.0-SNAPSHOT</version>
</dependency>
```

The release 0.5.0 is on Maven Central under the same coordinates; its
names differ in places, see the [changelog](CHANGELOG.md).

### Requirements

| | Supported | Tested on |
|---|---|---|
| Java | 17 or later | 17, 21, 25 |
| PostgreSQL | the majors the [PostgreSQL project supports](https://www.postgresql.org/support/versioning/), today 15 to 19 | 15, 16, 17, 18, 19 |
| Kotlin, for Kotlin applications | 2.3 or later, with kotlinx-coroutines 1.10.2 and kotlinx-serialization 1.11.0 or later | the oldest and the newest of the two libraries |
| Spring, optional | Spring Boot 4.1 or later, or Spring Framework 7 without Boot, in the lines with open-source support | Boot 4.1 and 4.2, Framework 7.0 and 7.1 |

Every build runs the tests on PostgreSQL 17, a nightly one on the other
majors. A major whose support ends at the PostgreSQL project is no longer
supported here either, and the same holds for a line of Spring
([ADR 0081](docs/adr/0081-the-supported-framework-lines.md)). Spring Boot 4.1
and later bring the Kotlin versions above.

## Why

Some background work is part of the business itself: an invoice to
send, a contract to check, a catalogue to classify. The people who run
such a system want to see that work beside the business data: which
invoices still wait, which failed and why, and restart them from their
own screen or with one SQL statement.

The JVM schedulers with a database store keep their tasks in a schema
of their own. Quartz uses eleven tables and stores job data in a binary
column. JobRunr stores each job as one JSON document in its own tables,
beside a built-in dashboard. db-scheduler, closest to Pendenz with one
table and no process of its own, has fixed columns and a binary
payload. In each, the columns are the library's; JobRunr's
documentation calls them an implementation detail that may change
between releases. An application that adds a foreign key to its
invoices or a column of its own changes a table the library maintains,
and the payload is one serialized value, not columns SQL can join.

Pendenz reverses that. The table belongs to the application, and
Pendenz maps its concepts onto it: status, attempts, run time. The
payload may be typed columns, tasks join to business tables, and the
status transitions are documented, so the application's UI and plain
SQL act on the same rows the workers do.

## Principles

1. **Flexible, with good defaults.** Every behaviour is replaceable: claim
   strategy, retry policy, serialization, clock, interceptors around the
   handler, the stored error text, hooks. Every one has a sane
   default, so the common case needs no decisions.
2. **The schema is yours.** Pendenz knows concepts (status, attempts, run
   time), not table or column names. You map them onto your table and add
   whatever columns, foreign keys and indexes you like.
3. **SQL is a supported interface.** Status transitions are documented and
   enforced. DDL, views and SQL functions are generated from your mapping.
4. **Integration, not takeover.** No process of its own, no framework in the
   core, no migrations of its own. Enqueue inside your transaction.
5. **Small core, modules on demand.** The core needs coroutines,
   kotlinx-serialization and SLF4J; Spring, MCP, Micrometer and Jackson come
   as modules you add when you need them.
6. **Leaving costs nothing.** Tasks are rows, handlers are functions. Remove
   the library and everything stays readable;
   [the guide](docs/guide.md#leaving-pendenz) lists the steps.
7. **Outside callers only use registered task types.** A UI, another system
   or an AI agent picks a task type the developer registered and supplies a
   payload that is validated. What happens next is decided by your handler.
8. **The schema is a versioned public API.** Status names, minimum columns
   and generated views are stable from 1.0 on.
9. **Testable without infrastructure.** A synchronous in-memory mode runs
   handlers directly.

## What it does

A task is a row, and its `status` column holds one of seven states. The
library enforces the legal transitions, and so do the generated SQL
functions:

| Status | Who acts next | Meaning |
|---|---|---|
| `PENDING` | Pendenz | Due, waiting to be claimed, also while its resource is blocked, limited or at its rate |
| `SCHEDULED` | Pendenz | Run time in the future: planned for later, waiting for its next attempt after a failure, or deferred by its handler |
| `RUNNING` | Pendenz | Claimed, heartbeat running |
| `ON_HOLD` | an operator | Held with a reason, by the rule of its type, an operator, its handler or the pause of its cycle; runs when it is resumed |
| `SUCCEEDED` | nobody | Finished: done |
| `FAILED` | nobody | Finished: attempts exhausted, or the result refused by validation |
| `CANCELLED` | nobody | Finished: stopped before it ran, or while it ran |

A finished task has ended: retention may remove it, a cycle is finished
with it, and as long as the row exists an operator can restart it
([ADR 0053](docs/adr/0053-a-finished-task-can-run-again.md)). A task
that is `ON_HOLD` has not finished; its `status_reason` column says why
it is held, and it is resumed, completed or cancelled
([ADR 0054](docs/adr/0054-one-status-for-a-task-that-is-held.md)). The
error of the last failed attempt has a column of its own, `last_error`
([ADR 0056](docs/adr/0056-the-reason-for-the-status-of-a-task.md)).

Around that:

- **Your schema.** Payload in one JSON column or in typed columns SQL can
  join, versioned, with upgrades for rows an older class wrote; `bigint`
  or `uuid` ids; generated DDL for your migration tool; a check that
  finds tables and columns that are missing and columns too narrow for
  what the queue writes.
  [Guide](docs/guide.md), [Payload versions](docs/guide.md#payload-versions),
  [Schema check](docs/guide.md#check-the-schema-against-the-queue)
- **Your transaction.** Enqueue with your connection, or inside a Spring
  `@Transactional` method; the task commits or rolls back with the
  business change; a list of tasks goes in as one batch.
  [Guide](docs/guide.md#enqueue-in-your-transaction),
  [Spring](docs/spring.md),
  [Many at once](docs/guide.md#enqueue-many-tasks-at-once)
- **Idempotency and retention.** A repeat enqueue with the same key keeps
  the existing task, or replaces it while it still waits; finished rows
  are deleted or moved into an archive table, with a rule per finished
  status. [Idempotency](docs/guide.md#idempotency),
  [Retention](docs/guide.md#retention)
- **Reliable workers.** Claim with `SKIP LOCKED`, heartbeats, lock
  timeouts, retry with backoff, execution timeouts, graceful shutdown,
  optimistic versions so an operator's SQL always wins. A handler defers
  its task, blocks a resource until a given time or hands the task over
  to an operator by throwing. [Concepts](docs/concepts.md#workers-and-claiming)
- **Several instances.** Workers in several JVMs share one table without a
  leader; when one dies, another takes its tasks over once their locks
  have expired. A process can also enqueue only and leave the work to
  others. [Concepts](docs/concepts.md#workers-and-claiming),
  [Enqueue only](docs/guide.md#enqueue-in-one-process-work-in-another)
- **Operating with SQL or from code.** Generated views for failures, stuck
  tasks and everything on hold; functions to restart, complete, hold,
  resume and cancel. The API has the same actions, and lists tasks and
  cycles with filters and pages for a screen of your own. Limits, rates,
  execution timeouts and the rules of recurring cycles can live in tables
  and change without a deploy. [SQL recipes](docs/sql-recipes.md),
  [From code](docs/guide.md#read-and-steer-from-code)
- **Whole datasets.** Cycles from a SQL query, started by the
  application or by a task's handler, or planned for a time or behind
  another cycle, by a call or by a rule for every cycle of a type,
  paused, resumed and cancelled as one; fair turns across lanes, priorities, batch claims,
  concurrency and rate limits per resource. [Concepts](docs/concepts.md#cycles)
- **Control.** Chained follow-ups in the outcome's transaction, validated
  results with provenance, previews, tasks held until an operator
  resumes them.
  [Concepts](docs/concepts.md#held-tasks-and-permissions)
- **Recurring tasks.** Schedules with intervals, daily times or cron, one
  occurrence ahead as an ordinary row, without a leader among instances.
  Whole cycles recur too, by cron, at a fixed interval or a set time after
  the last one ended. [Concepts](docs/concepts.md#recurring-tasks),
  [Recurring cycles](docs/concepts.md#recurring-cycles)
- **Agents.** Registered task types as MCP tools; what an agent creates
  can wait on hold for an operator. [Agents](docs/agents.md)
- **Observable and testable.** A listener for metrics and logs, a
  Micrometer module, the state of each running worker for a health check,
  interceptors around every handler run for logging context and spans, an
  in-memory mode that runs handlers in the test.
  [Metrics](docs/metrics.md), [Health](docs/guide.md#whether-a-worker-works),
  [Interceptors](docs/guide.md#around-every-handler),
  [Guide](docs/guide.md#test-without-a-database)

## Modules

| Module | Artifact | Contents |
|---|---|---|
| `core` | `pendenz-core` | Schema mapping, status model, JDBC store, worker, builder. Depends on coroutines, kotlinx-serialization and SLF4J only. |
| `core-java` | `pendenz-core-java` | Java facade: blocking methods, `CompletableFuture`, handlers as plain methods. Its tests are written in Java. |
| `serialization-jackson` | `pendenz-serialization-jackson` | `PayloadCodec` and payload upgrades over Jackson 3, for teams without kotlinx-serialization. |
| `postgres-notify` | `pendenz-postgres-notify` | Wakes workers through `LISTEN`/`NOTIFY` instead of waiting for the poll interval. |
| `mcp` | `pendenz-mcp` | An MCP server over the task types you expose, so AI agents enqueue and follow tasks as tools. On the Java MCP SDK; opens no port of its own. |
| `micrometer` | `pendenz-micrometer` | Micrometer meters from the listener events, and gauges for the backlog per type and status with the age of the oldest due task. |
| `spring` | `pendenz-spring` | A connection provider that joins Spring transactions, checked against the transaction manager at construction. Spring Framework 7. |
| `spring-boot` | `pendenz-spring-boot-starter` | Spring Boot 4 auto-configuration: queue beans for Kotlin and Java, handlers as `TaskRegistration` beans, a worker in the lifecycle, startup checks, metrics, health and `LISTEN`/`NOTIFY` when their modules are present. |

## Examples

| Example | Shows | Run |
|---|---|---|
| [Billing demo](docs/examples.md#billing-demo) | Flyway, a flaky handler, an SQL restart, retention into an archive | `./gradlew :examples:demo:run` |
| [Spring shop](docs/examples.md#spring-shop) | Spring Boot starter, `@Transactional` enqueue, a handler bean, a retry | `./gradlew :examples:spring:bootRun` |
| [Helpdesk](docs/examples.md#helpdesk) | An AI agent acting through MCP tools, held escalations and refused results | `./gradlew :examples:helpdesk:run` |
| [Catalogue cycle](docs/examples.md#catalogue-cycle) | A cycle against a local model, a resource limit, operator SQL | `./gradlew :examples:catalog:run` |

The helpdesk and the catalogue need a model behind an OpenAI-compatible
API, a local Ollama by default, see [`docs/examples.md`](docs/examples.md).

## Documentation

Everything else is in [`docs/`](docs); [its index](docs/README.md)
says which page answers what, from the guide and the concepts to the
examples, the build and the architecture decision records.

## When not to use Pendenz

- You need replay of arbitrary program flow with branching: look at
  [DBOS](https://dbos.dev) or [Temporal](https://temporal.io).
- Your tasks need not be part of your data model: nothing joins them to
  business tables and no screen of your own shows them. A table the
  library owns then serves as well.
  [JobRunr](https://www.jobrunr.io) comes with a dashboard;
  [db-scheduler](https://github.com/kagkarlsson/db-scheduler) keeps one
  table, and its dashboard is a separate project,
  [db-scheduler-ui](https://github.com/bekk/db-scheduler-ui).
- Your database is not PostgreSQL. Other databases fit behind the dialect
  seam, but none is shipped yet. JobRunr and db-scheduler both support
  several, among them MySQL, MariaDB, Oracle and SQL Server.

## Roadmap

The milestones 0.1 to 0.5 were built without separate releases; 0.5.0
contains them all. 0.6 is not released yet; [Installation](#installation)
says how to build against it. What changes from release to release is in
the [changelog](CHANGELOG.md).

| Milestone | Scope |
|---|---|
| 0.1 | Queue: schema mapping, status model, enqueue in your transaction, claim with `SKIP LOCKED`, retry with backoff, deferred tasks, idempotency keys, execution timeouts, retention, in-memory test mode, Java facade |
| 0.2 | Datasets: cycles from a SQL query, fair claiming, batch claim, per-resource concurrency, generated views and SQL functions |
| 0.3 | Control: human approval, permissions, chaining, result validation, provenance metadata, preview |
| 0.4 | Agents: MCP server exposing registered task types as tools |
| 0.5 | Examples and evidence: a demo service, an example agent, a catalogue cycle against a local model, Micrometer metrics, Spring Boot starter, recurring tasks |
| 0.6 (unreleased) | Extension points: decisions a handler reports by throwing (defer, block a resource, hand over), rate limits per resource, interceptors and caller defaults, retry policies that see the task, execution timeout and repeat-enqueue replacement per task type, retention per finished status, the stored error text, an outcome that cannot be written recorded with its cause, a promotion or an expired lock that the table refuses set aside without stopping the workers, a check of the schema against what the queue writes, many tasks enqueued in one call (`enqueueAll`), a cycle started by a handler (`startCycle`), cycles planned for a time or behind another cycle (`cycles.plan`), cycles that recur by a rule in a table, a cycle of one type planned behind every cycle of another (`cycleAfter`), the execution timeout of a task type in a table that the poll reads, a warning when the clock of a worker and the time of the database differ, schedules in Spring and Micrometer, a planned cycle that waits paused (`paused = true`), the end of a cycle as a listener event (`onCycleFinished`), the list of cycles (`cycles.read`), the cycle of a task in its handler (`context.cycleId`), hold rules with `hold` and `resume` and their generated functions, a restart of every finished task, `SUCCEEDED` included |

Next, when there is a need for them: adapters for Quarkus and Ktor,
further databases through the dialect seam.

## Development

```bash
./gradlew build
```

Gradle runs on a JDK 17 or 21, because detekt 1.23, which is part of
`build`, does not run on JDK 25; tests run against a real PostgreSQL,
through Testcontainers when Docker is available and an embedded one
otherwise.
[`docs/development.md`](docs/development.md) has the details,
[`CLAUDE.md`](CLAUDE.md) the working rules and
[`CONTRIBUTING.md`](CONTRIBUTING.md) how to contribute.

## License

[Apache License 2.0](LICENSE)
