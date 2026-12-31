# Architecture Decision Records

Format: [MADR](https://adr.github.io/madr/). One file per decision, numbered
consecutively, never deleted. A superseded decision gets the status
"superseded by ADR nnnn".

| No. | Title | Status |
|---|---|---|
| [0001](0001-record-architecture-decisions.md) | Record architecture decisions | accepted |
| [0002](0002-status-model.md) | Status model | superseded by ADR 0053, ADR 0054 and ADR 0055 |
| [0003](0003-tech-stack-and-jvm-baseline.md) | Tech stack and JVM baseline | accepted |
| [0004](0004-test-database.md) | Test database: Testcontainers with embedded PostgreSQL as fallback | accepted |
| [0005](0005-graceful-shutdown.md) | Graceful shutdown of a worker | accepted |
| [0006](0006-store-seam-and-in-memory-mode.md) | Store seam and in-memory mode | accepted |
| [0007](0007-task-id-type.md) | Task id type | accepted |
| [0008](0008-sql-dialect.md) | SQL dialect behind the JDBC store | accepted |
| [0009](0009-idempotency-key.md) | Idempotency key | accepted |
| [0010](0010-payload-versioning.md) | Payload versioning | accepted |
| [0011](0011-retention.md) | Retention of finished tasks | accepted |
| [0012](0012-jackson-module.md) | Jackson codec as a module | accepted |
| [0013](0013-payload-columns.md) | Payload columns instead of one JSON column | accepted |
| [0014](0014-wait-instead-of-poll.md) | Wait instead of poll: LISTEN/NOTIFY as an option | accepted |
| [0015](0015-claim-strategy.md) | Claim strategy: fairness across lanes, priority as tiers | accepted |
| [0016](0016-cycles.md) | Cycles: tasks for a whole dataset | accepted |
| [0017](0017-resource-limits.md) | Concurrency limits per resource | accepted |
| [0018](0018-approval-and-permissions.md) | Approval and permissions | accepted |
| [0019](0019-chaining.md) | Chaining: follow-up tasks in the outcome's transaction | accepted |
| [0020](0020-results-validation-provenance-preview.md) | Results: validation, provenance and preview | accepted |
| [0021](0021-mcp-module.md) | MCP module: registered task types as tools for agents | accepted |
| [0022](0022-micrometer-module.md) | Micrometer module: metrics from the listener and the backlog | accepted |
| [0023](0023-spring-boot-starter.md) | Spring integration: a transaction-joining provider and a Boot starter | accepted |
| [0024](0024-kotlin-library-versions.md) | Kotlin library versions: compile against what the frameworks pin | accepted |
| [0025](0025-handler-beans-without-cycles.md) | Handler beans that may depend on what enqueues | accepted |
| [0026](0026-failures-the-handler-cannot-report.md) | Failures the handler cannot report: errors and expired locks | accepted |
| [0027](0027-lock-deadline-in-the-row.md) | The lock carries its own deadline | accepted |
| [0028](0028-indexes-on-the-task-table.md) | Indexes on the task table, and queries that can use them | accepted |
| [0029](0029-bounded-work-per-poll.md) | Bounded work per poll: full resources, empty visits, maintenance | accepted |
| [0030](0030-read-model-in-the-root-package.md) | The read model in the root package | accepted |
| [0031](0031-status-transitions-of-operator-actions.md) | Status transitions of operator actions | accepted |
| [0032](0032-listener-events-after-the-commit.md) | Listener events after the commit, for every operation | accepted |
| [0033](0033-recurring-tasks.md) | Recurring tasks: one row ahead per schedule | accepted |
| [0034](0034-schedules-in-spring-and-micrometer.md) | Schedules in the Spring starter and the Micrometer module | accepted |
| [0035](0035-decisions-a-handler-reports.md) | Decisions a handler reports: deferral, resource blocks, hand-over | accepted |
| [0036](0036-interceptors-and-caller-defaults.md) | Interceptors around the handler and defaults from the caller | accepted |
| [0037](0037-schema-check-of-the-optional-tables.md) | Schema check of the optional tables | accepted |
| [0038](0038-retry-policy-with-context.md) | The retry policy sees the task | accepted |
| [0039](0039-execution-timeout-per-task-type.md) | Execution timeout per task type | accepted |
| [0040](0040-rate-limits-per-resource.md) | Rate limits per resource | accepted |
| [0041](0041-task-type-builder.md) | A builder for task types | accepted |
| [0042](0042-creation-time-and-deadline-in-the-task-context.md) | Creation time and deadline in the task context | accepted |
| [0043](0043-error-text-of-a-failed-attempt.md) | The error text of a failed attempt | accepted |
| [0044](0044-repeat-enqueue-replaces-a-waiting-task.md) | A repeat enqueue may replace a waiting task | accepted |
| [0045](0045-retention-per-final-status.md) | Retention per final status | accepted |
| [0046](0046-enqueue-many-tasks-at-once.md) | Enqueue many tasks at once | accepted |
| [0047](0047-start-a-cycle-from-a-handler.md) | Start a cycle from a handler | accepted |
| [0048](0048-an-outcome-that-cannot-be-written.md) | An outcome that cannot be written is a failed attempt | accepted |
| [0049](0049-an-expired-lock-that-cannot-be-recorded.md) | An expired lock that cannot be recorded | accepted |
| [0050](0050-a-promotion-that-fails.md) | A promotion that fails | accepted |
| [0051](0051-column-widths-checked-at-startup.md) | Column widths checked at startup | accepted |
| [0052](0052-permissions-belong-to-the-application.md) | Permissions belong to the application | accepted |
| [0053](0053-a-finished-task-can-run-again.md) | A finished task can run again | accepted |
| [0054](0054-one-status-for-a-task-that-is-held.md) | One status for a task that is held | accepted |
| [0055](0055-the-status-of-a-task-between-two-attempts.md) | The status of a task between two attempts | accepted |
| [0056](0056-the-reason-for-the-status-of-a-task.md) | The reason for the status of a task | accepted |
| [0057](0057-planned-cycles.md) | Planned cycles | accepted |
| [0058](0058-the-clocks-of-a-worker-and-its-database.md) | The clocks of a worker and its database | accepted |
| [0059](0059-recurring-cycles.md) | Recurring cycles | accepted |
| [0060](0060-the-execution-timeout-of-a-task-type-at-runtime.md) | The execution timeout of a task type at runtime | accepted |
| [0061](0061-the-handlers-of-a-predecessor-that-has-ended.md) | The handlers of a predecessor that has ended | accepted |
| [0062](0062-the-packages-of-the-core.md) | The packages of the core | accepted |
| [0063](0063-the-operations-of-a-queue.md) | The operations of a queue | accepted |
| [0064](0064-pausing-a-planned-cycle.md) | Pausing a planned cycle | accepted |
| [0065](0065-the-log-of-a-step-that-keeps-failing.md) | The log of a step that keeps failing | accepted |
| [0066](0066-the-exceptions-of-the-java-facade.md) | The exceptions of the Java facade | accepted |
| [0067](0067-successor-cycles.md) | Successor cycles | accepted |
| [0068](0068-the-end-of-a-cycle.md) | The end of a cycle | accepted |
| [0069](0069-recurring-cycles-at-a-fixed-interval.md) | Recurring cycles at a fixed interval | accepted |
| [0070](0070-the-names-of-types-and-functions.md) | The names of types and functions | accepted |
| [0071](0071-the-names-of-properties-parameters-and-constants.md) | The names of properties, parameters and constants | accepted |
| [0072](0072-the-names-of-configuration-keys-metrics-and-tools.md) | The names of configuration keys, metrics and tools | accepted |
| [0073](0073-the-default-names-of-the-schema.md) | The default names of the schema | accepted |
| [0074](0074-the-resource-of-a-cycle-from-a-query.md) | The resource of a cycle from a query | accepted |
| [0075](0075-the-list-of-cycles.md) | The list of cycles | accepted |
| [0076](0076-the-read-of-the-due-groups.md) | The read of the due groups | accepted |
| [0077](0077-the-name-of-a-block-a-handler-reports.md) | The name of a block a handler reports | accepted |
| [0078](0078-a-task-behind-the-block-it-reported.md) | A task behind the block it reported | accepted |
| [0079](0079-the-health-of-a-worker.md) | The health of a worker | accepted |
| [0080](0080-the-isolation-level-of-a-transaction.md) | The isolation level of a transaction | accepted |
| [0081](0081-the-supported-framework-lines.md) | The supported framework lines | accepted |
| [0082](0082-the-names-the-checks-do-not-reach.md) | The names the checks do not reach | accepted |
| [0083](0083-builders-for-long-constructors.md) | Builders for long constructors | accepted |
| [0084](0084-the-time-limit-of-a-workers-transaction.md) | The time limit of a worker's transaction | accepted |
| [0085](0085-a-payload-larger-than-the-memory.md) | A payload larger than the memory | accepted |
| [0086](0086-the-start-of-a-worker.md) | The start of a worker | accepted |
| [0087](0087-the-pause-of-a-queue.md) | The pause of a queue | accepted |
| [0088](0088-the-names-of-fields-and-local-values.md) | The names of fields and local values | accepted |
| [0089](0089-the-documentation-of-parameters.md) | The documentation of parameters | accepted |
| [0090](0090-what-an-agent-reads-of-a-task.md) | What an agent reads of a task | accepted |
| [0091](0091-a-running-task-without-a-deadline.md) | A running task without a deadline | accepted |
| [0092](0092-the-last-operation-on-a-task.md) | The last operation on a task | rejected |
| [0093](0093-the-preview-of-a-task.md) | The preview of a task | rejected |
