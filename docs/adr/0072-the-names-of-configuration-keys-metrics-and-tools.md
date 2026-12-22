# The names of configuration keys, metrics and tools

- Status: accepted
- Date: 2026-12-22

## Context

ADR 0070 and ADR 0071 set rules for the names in the code and renamed
what broke them. Both left out the names an application meets outside
the code, and said so:

- ADR 0071, "What stays as it is": the property names of
  `PendenzProperties` stay, since they are the keys of the
  configuration; "the key `pendenz.worker.refused-write-retry` keeps
  its name, though the option it sets becomes
  `refusedWriteRetryPeriod`; the names of keys are left to a decision
  about the names outside the code."
- ADR 0070, "What stays as it is": the names of metrics, of Spring
  properties and of the tools of the MCP server stay; "the tag
  `action` of the metric for operator moves keeps its word, though the
  property it is read from becomes `operation`."

These names are read where the code is not: in `application.yml`, on
a dashboard, in an alert rule, in the tool list an agent is given. A
reader there sees the name alone, without a type, a KDoc or the
surrounding call.

This ADR covers the keys of the Spring starter, the names and tags of
`pendenz-micrometer`, the tools of `pendenz-mcp` and the names of the
starter's beans. The default names of the schema (tables, columns,
generated views and functions) are a decision about the versioned
schema (principle 8) and are decided apart, in ADR 0073.

### Read from the code before the decision

Read on 2026-12-22 at `876c52b`, nothing measured. What Spring Boot
does was read in the sources of 4.0.9.

**Keys.** `PendenzProperties` binds 23 keys: four at the top
(`table`, `id-type`, `transaction-manager`, `schema-check`), 15 under
`pendenz.worker`, one under `pendenz.metrics`
(`backlog-interval`) and three per schedule under
`pendenz.schedules.<name>` (`enabled`, `cron`, `zone`). Fifteen of
them were in v0.5.0; new since are the schedule keys and
`worker.cycle-interval`, `clock-tolerance`, `failure-log-interval`,
`refused-write-retry` and `promotion-batch-size`.

The worker keys that set an option of `WorkerOptions` have the
option's name, with two exceptions: `refused-write-retry` sets
`refusedWriteRetryPeriod`, and `notify` decides which
`wakeUpStrategy` the worker gets. Three keys break the rules of ADR 0071 as
they would apply to a property:

- `pendenz.table` names the task table. The queue has eight tables
  (task, cycle, resource limit, block, rate and start, recurrence,
  execution timeout); "table" alone does not say which.
- `pendenz.worker.notify` is a yes or no named by a verb. It reads as
  an instruction; it switches the worker's wake-up to LISTEN/NOTIFY
  (`PostgresNotifyWorkerWakeUpStrategy`, ADR 0014).
- `pendenz.worker.refused-write-retry` is a length of time without
  one of the endings of ADR 0071.

**Meters.** `PendenzMetrics` registers 14 meters with seven tag keys.
Eight of the 14 names were in v0.5.0, beside
`pendenz.tasks.approvals`, which ADR 0054 removed in 0.6. Two names
and one tag key break the rules:

- `pendenz.tasks.operator` counts the operator moves (restart,
  complete, hold, resume, cancel). The name says who acts, not what is
  counted; the counter for the same thing on cycles is
  `pendenz.cycles.operations`.
- The tag `action` of both counters holds the name of a
  `QueueOperation` in lower case. ADR 0070 renamed the property it is
  read from to `OperatorMove.operation`; ADR 0071 gives `operation` a
  fixed meaning.
- `pendenz.schedules.next` is the time until the open occurrence of a
  schedule is due. ADR 0071 renamed the value it is read from to
  `ScheduleState.nextRunTime`; "next" alone does not say next what.

**Tools.** The MCP server offers one tool per exposed task type,
named after the type, a `preview_<type>` tool per type with a
preview, `get_task` and `list_tasks` (ADR 0021); the server's name is
`pendenz`. The fields of arguments and results are written in
camelCase and carry the names of the properties they come from
(`runAt`, `idempotencyKey`, `correlationId`, `lastError`), with one
exception: `reason` carries `TaskRecord.statusReason`. The fields
`note`, `error` and `tasks` belong to the reply itself. The tools were
in v0.5.0; the field `reason` is new in 0.6.

**Beans.** The starter registers ten beans named after their `@Bean`
function: `pendenz`, `pendenzJava`, `pendenzTaskTable`,
`pendenzConnectionProvider`, `pendenzHandlerBeanCheck`,
`pendenzSchemaCheck`, `pendenzWorkerLifecycle`, `pendenzNotify`,
`pendenzMetrics`, `pendenzBacklogWatch`. ADR 0070 lets a `@Bean`
function have the name of its bean, without a verb; it says nothing
about the words of that name.

**Threads and coroutines.** A thread dump or a log pattern shows
`pendenz-worker`, `pendenz-backlog` and `pendenz-notify-<channel>`.
There are no MDC keys.

**Values in rows.** The queue writes fixed text into rows: the
creator prefixes `schedule:`, `recurrence:` and `successor:`, the
lane prefix `cycle:`, the idempotency key `<creator>@<fire time>` of
an occurrence and `mcp:<actor>:<key>` of the MCP server. These are
values that later statements compare, not names.

## Decision

A name outside the code follows the word rules of ADR 0071, written
in the form its medium uses: a key in kebab-case, a meter name in
lower case with dots, a tool in snake_case. Three keys, two meter
names and one tag key change; everything else stays.

### The rules, by medium

The word rules of ADR 0071 hold for all of them: the words answer
"of what", no preposition or question word alone, no abbreviation,
one word for one thing (its table), and the form for the kind of
value.

- **A configuration key** is the path of its property in
  `PendenzProperties`, in kebab-case, as Spring Boot binds it. A key
  that sets an option of the core has the name of that option, also
  where it selects one of several values for it. A key
  for a yes or no names what it switches on, as a noun phrase
  (`schema-check`), or is `enabled` under the key of
  that thing (`pendenz.worker.enabled`); it does not begin with `is`.
  The Kotlin property behind it has the words of the key and does not
  begin with `is` either: `PendenzProperties` is the key list written
  as a class, and ADR 0071 keeps its property names for that reason.
  Spring Boot does not require this. Its binder reads the getter
  `isEnabled()` as the property `enabled`, so a property `isEnabled`
  would bind the same key (read in `JavaBeanBinder`, not run).
- **A meter name** is `pendenz.`, the plural of the thing measured
  (`tasks`, `cycles`, `schedules`, `resources`), and what is
  measured: a participle for a counter of events (`enqueued`,
  `held`, `finished`, `blocked`) or a noun (`wait`, `execution`,
  `backlog`, `operations`). Words below that are separated by dots,
  as Micrometer's own names are; a registry renders them in its own
  form (Prometheus: `pendenz_schedules_next_run_seconds`, read from a
  scrape).
- **A tag key** is a word of the table of ADR 0071 where one fits
  (`type`, `operation`), otherwise a noun (`status`, `outcome`,
  `exception`, `schedule`, `failures`).
- **A tag value** that the module forms from words is lower case in
  snake_case: those of `outcome`, `operation` and `failures`. A value
  that is a name elsewhere is passed on unchanged: `status` is the
  status as the row holds it (`ON_HOLD`), `exception` the simple name
  of a class, or `none`; `type` and `schedule` are names the
  application chose.
- **A tool of the MCP server** is a verb and a noun in snake_case, as
  the tools of other MCP servers are named (`get_label`,
  `list_issues` in the server of GitHub). The verbs are those an agent
  knows from such tools, `get` and `list`, not the verbs of ADR 0070:
  `get_task` reads the database. The enqueue tool carries the name of
  its task type, which the developer chose (principle 7, ADR 0021).
  The fields of arguments and results are in camelCase and have the
  name of the property they carry, or a word of the table of ADR 0071:
  `reason`, the text given for a hold or a cancellation.
- **A bean** has the name of its `@Bean` function (ADR 0070) and
  begins with `pendenz`, so that it does not meet a bean of the
  application. The words behind it say what the bean is for.

### The names that change

| Old | New | In v0.5.0 | Rule |
|---|---|---|---|
| `pendenz.table` | `pendenz.task-table` | yes | of what |
| `pendenz.worker.notify`, `true` or `false` | `pendenz.worker.wake-up-strategy`, `notify` or `poll` | yes | the name of the option |
| `pendenz.worker.refused-write-retry` | `pendenz.worker.refused-write-retry-period` | no | the name of the option |
| `pendenz.tasks.operator` | `pendenz.tasks.operations` | yes | what is counted; as `pendenz.cycles.operations` |
| tag `action` | tag `operation` | yes | the word of ADR 0071 |
| `pendenz.schedules.next` | `pendenz.schedules.next.run` | no | of what |

The tag `operation` keeps its values: the name of the
`QueueOperation` in lower case, without the suffix `_cycle` on
`pendenz.cycles.operations` (`restart`, `hold`, `start`,
`resume_held`).

`pendenz.worker.wake-up-strategy` has two values. `poll`, the default,
is the poll interval alone; `notify` is LISTEN/NOTIFY, with what
`notify=true` needs today. A `WorkerWakeUpStrategy` bean of the
application is used beside `poll`; beside `notify` there are two such
beans and the startup fails, as with `notify=true` today.

The code follows the names:

- `PendenzProperties.table` becomes `taskTable`,
  `Worker.refusedWriteRetry` becomes `refusedWriteRetryPeriod`, and
  `Worker.notify` becomes `wakeUpStrategy` of the new enum
  `PendenzProperties.WakeUpStrategyType` with `POLL` and `NOTIFY`,
  beside `PendenzProperties.IdType`. The condition of
  `PendenzNotifyConfiguration`, which names the key as text, takes the
  new key and the value `notify`, as the conditions on
  `pendenz.id-type` do.
- Of the constants of `PendenzMetrics`, which ADR 0071 kept, the
  three whose value changes follow it: `OPERATOR` becomes
  `TASK_OPERATIONS`, `ACTION` becomes `OPERATION`, `SCHEDULE_NEXT` becomes
  `SCHEDULE_NEXT_RUN`. `CYCLES` keeps its name, its value stays.
- The starter's configuration metadata
  (`META-INF/spring-configuration-metadata.json`) lists the new keys.

### The old keys

The metadata keeps one entry for each of the three old keys, with
`"deprecation": {"level": "error", "replacement": ...}`. An IDE that
reads the metadata marks the old key as an error and offers the new
one.

An application may add Spring Boot's
`spring-boot-properties-migrator`. For a deprecated key whose
replacement has the same type it copies the value to the new key and
logs a warning; the level plays no part. That covers `pendenz.table`
and `refused-write-retry`. `notify` changes from a boolean to an enum:
the migrator logs it as an error and copies nothing.

Without the migrator an old key has no effect. The starter does not
bind it, and Spring Boot ignores a key under a bound prefix that
matches no property (`ignoreUnknownFields` is true by default):

| Kept key | What happens |
|---|---|
| `pendenz.table=billing_task` | The queue uses `pendenz_task`. The schema check fails the startup with a message that names the missing table `pendenz_task`, not the key. With `pendenz.schema-check=false` the first statement fails. Where a table `pendenz_task` of the right form exists too, the queue uses it without a message. |
| `pendenz.worker.notify=true` | The worker waits for the poll interval instead of a notification, without a message. |
| `pendenz.worker.refused-write-retry=...` | The default applies, without a message. No release had the key. |

The changelog names the first two, whose keys were in v0.5.0.

The renamed meters have no such path: a dashboard or an alert on an
old name or on the tag `action` shows no data. The changelog lists the
old and the new names.

### What stays as it is

- The other 20 keys. Their forms fit the rules: `schema-check` and
  `enabled` for a yes or no; `poll-interval`, `lock-timeout`,
  `clock-tolerance` and the others end in a word of ADR 0071;
  `parallelism` and `id-type` are known words; `cron` and `zone` are
  the words of the recurrence table (ADR 0059) and of
  `Schedule.cron(expression, zone)`.
- The other meter names: `pendenz.tasks.enqueued`, `wait`,
  `execution`, `held`, `retention`, `unrecorded`, `backlog`,
  `backlog.oldest`, `pendenz.cycles.operations`, `cycles.finished`,
  `pendenz.schedules.last.success`, `pendenz.resources.blocked`.
  Two of them are near to `pendenz.schedules.next` and stay.
  `backlog.oldest` stands below the thing it is the oldest of, and was
  in v0.5.0. `last.success` has its noun; it is the time since that
  success.
  `pendenz.tasks.unrecorded` says less than its description (an
  expired lock whose failed attempt the table did not take); it has
  the participle form of `enqueued` and `held`, and a longer name
  would carry the whole description.
- The other tag keys and all tag values, among them the outcome
  `retry` beside participles such as `failed`: it was in v0.5.0, and
  it says that a run ended with an attempt ahead.
- The names of the MCP tools, the server's name and the fields of
  arguments and results.
- The names of the beans, the threads and the coroutines.
- The values the queue writes into rows. A changed creator prefix or
  occurrence key would no longer match the rows written before it: the
  open occurrence of a schedule, found by its key, would be inserted a
  second time.
- The texts of log entries. They are sentences, not names.
- The default names of the schema; ADR 0073 decides them.
- Behaviour. No row, statement or event changes.

### How the rules are kept

The section "Names" of CLAUDE.md gets one line: the names outside
the code follow the rules of ADR 0071 in the form of their medium
(ADR 0072). The skill `name-review` lists keys, meters, tag keys and
tools beside the names of the code; the criterion "Names" of the
skill `implementation-review` names them. No test checks the words;
`PendenzPropertiesMetadataTest` already checks that every bound key is
in the metadata.

### Tests

- spring-boot: `pendenz.task-table` sets the table of the `Pendenz`
  bean; `pendenz.worker.wake-up-strategy=notify` gives the worker the
  notify strategy, `poll` and no value do not; a strategy bean of the
  application is used with `poll`, and with `notify` the startup fails;
  `pendenz.worker.refused-write-retry-period` sets the option, and a
  value the lock timeout does not allow still fails the startup and
  names the value (an existing test, with the new key).
- spring-boot, the old key: `pendenz.table=billing_task` in a database
  that has only `billing_task` fails the startup in the schema check.
- spring-boot, metadata: every bound key is listed with a
  description; each of the three old keys is listed with the
  deprecation level `error` and its replacement; nothing else is
  listed. `PendenzPropertiesMetadataTest` refuses every entry without
  a property today and has to allow these three.
- micrometer: an operator's hold is counted in
  `pendenz.tasks.operations` with `operation=hold`, and the registry
  holds no meter `pendenz.tasks.operator`; a cycle start is counted in
  `pendenz.cycles.operations` with `operation=start`; `watchBacklog`
  with a schedule registers `pendenz.schedules.next.run` and no
  `pendenz.schedules.next`.

## Rejected alternatives

- **Leave the names and document them.** Costs nothing now. The key
  `refused-write-retry` keeps differing from its option, and the tag
  `action` from the word the code and the listener use; a reader who
  goes from the dashboard to the code looks for a property that does
  not exist.
- **Bind the old keys as aliases until 1.0.** An application keeps
  working without a change. It costs three deprecated properties in the starter
  that write into the new ones, a rule for which wins when both are
  set, and a removal later; for one of the three keys there is no
  release that had it.
- **Fail the startup when an old key is set.** Loud where a kept key
  has no effect, and the message could name the new key. It would
  also stop an application whose old key the properties migrator has
  just copied, since the old key is still set; the check would need an
  exception for that. The case it is worth most for, `pendenz.table`,
  fails in the schema check already unless a second task table exists
  or the check is off. It stays the alternative of decision 4.
- **The verbs of ADR 0070 for the tools (`read_task`).** Agents are
  given tools named with `get` and `list` by other servers; an agent's
  prompt that names `get_task` would break, and the rule `read` for
  the database is about the code, where `get` means something else.
- **`enqueue_<type>` for the enqueue tool.** ADR 0021 names the tool
  after the type, and the name is the developer's choice; a prefix
  would put the library's word before every tool of the application.
- **The form of one registry, such as `pendenz_tasks_total`.**
  Micrometer writes names with dots and renders them per registry; a
  name in Prometheus form would be rendered twice.
- **`is` for a yes or no key (`pendenz.worker.is-enabled`).**
  Spring Boot's own keys do not have it (`spring.flyway.enabled`,
  `spring.jpa.show-sql`), and a key has no Java getter, which was the
  reason for `is` in ADR 0071.
- **`pendenz.worker.notify-wake-up`, a yes or no.** The migrator would
  copy the old value, and no enum is needed. The key would still not
  have the name of the option it decides, and a third strategy would
  need a second key.

## Consequences

- An application changes three keys in its configuration, and its
  dashboards and alerts on two meter names and on the tag `action`.
  Four of these were in v0.5.0 (`pendenz.table`,
  `pendenz.worker.notify`, `pendenz.tasks.operator`, `action`); the
  others are new in 0.6.
- An application that keeps `pendenz.worker.notify=true` falls back to
  polling: with the properties migrator after an error in the log,
  without it without a message.
- An application that keeps `pendenz.table` without the migrator fails
  at startup with a message about the table `pendenz_task`, or uses
  that table where it exists.
- An operator sees no change in the database. A custom store or
  dialect is not touched.
- Public API: three properties of `PendenzProperties` are renamed, one
  of them with a new enum as its type (`apiCheck` of `spring-boot`),
  and three constants of `PendenzMetrics` (`apiCheck` of
  `micrometer`).
- Documents and examples: `docs/spring.md`; `docs/metrics.md`, with
  the alert on `pendenz_schedules_next_seconds`; `examples/spring`
  (its `application.properties` and `Billing.kt`); CLAUDE.md and two
  skills. In the changelog the entries under "Unreleased" that name
  `pendenz.schedules.next` and `refused-write-retry` are rewritten.
- ADR 0022, ADR 0023, ADR 0034 and ADR 0048, which introduced the
  renamed names, get a note that names this ADR. Older ADRs keep the
  names of their time.

## Decisions taken with the acceptance (2026-12-22)

The maintainer took the proposal of each; the alternatives named
were not taken.

1. The key of the task table becomes `pendenz.task-table`
   (taken). Alternative: `pendenz.table` stays.
2. The key for LISTEN/NOTIFY becomes
   `pendenz.worker.wake-up-strategy` with the values `poll` and
   `notify` (taken). Alternatives: the shorter
   `pendenz.worker.wake-up`, which is not the name of the option;
   `pendenz.worker.notify-wake-up`, a yes or no; `notify` stays.
3. `refused-write-retry` becomes `refused-write-retry-period`, the name
   of its option (taken). Alternative: the key stays and differs
   from the option.
4. The old keys stay in the metadata with the deprecation level
   `error` and are not bound (taken). Alternatives: the starter
   binds them as aliases until 1.0; the starter fails its startup
   when one is set.
5. `pendenz.tasks.operator` becomes `pendenz.tasks.operations`
   (taken). Alternatives: `pendenz.tasks.moved`, the participle of
   ADR 0070's word "move"; the name stays.
6. The tag `action` becomes `operation` on both counters (taken).
   Alternative: `action` stays.
7. `pendenz.schedules.next` becomes `pendenz.schedules.next.run`, and
   `pendenz.tasks.backlog.oldest` and `pendenz.schedules.last.success`
   stay (taken). Alternatives: all three stay; the other two change
   as well, for example to `pendenz.tasks.backlog.oldest.wait`.
8. The MCP tools keep `get_task` and `list_tasks`, and the enqueue
   tool the name of its type (taken). Alternatives: the verbs of
   ADR 0070 (`read_task`); a prefix `enqueue_`.
9. A yes or no key names what it switches on, or is `enabled`, and
   does not begin with `is`; its Kotlin property has the same words
   (taken). Alternatives: the properties take the `is` of ADR 0071
   and the keys stay (`isEnabled`, `isSchemaCheck`); every yes or no
   key ends in `enabled` (`schema-check-enabled`).
10. The three constants of `PendenzMetrics` whose value changes take
    the new word: `TASK_OPERATIONS`, `OPERATION`, `SCHEDULE_NEXT_RUN`
    (taken). Alternatives: `OPERATIONS`, which beside `CYCLES` does
    not say of what; all 23 constants keep their names, as ADR 0071
    decided.
11. The values of the tag `status` stay in upper case, as the row has
    them, beside the lower case of `operation` (taken).
    Alternative: `on_hold`, one form for all values the queue knows,
    which breaks every dashboard on the backlog gauge of v0.5.0.

## Noted during implementation (2026-12-22)

- The decision said that a strategy bean of the application is used
  whatever the key says. With `notify` that is not so, and was not
  with `notify=true`: the starter adds its own bean of the same type,
  and Spring refuses to choose. The text above is corrected and both
  cases have a test. The starter was not changed.
- The enum is `PendenzProperties.WakeUpStrategyType`, beside `IdType`
  and not inside `Worker`.
- The rule for keys and columns stands in CLAUDE.md in one entry
  for this ADR and ADR 0073; the skill `adr-draft` names both too.
- Of the three cases of a kept key, two have a test: `pendenz.table`
  and `pendenz.worker.notify`. What the properties migrator does was
  read in its source, and run in the review below.
- The new tests were run against the old names: both of `micrometer`
  failed; in `spring-boot` the test of the kept `pendenz.table` failed,
  and with it every test that sets the table by the new key.

## Noted in the review of the implementation (2026-12-22)

No difference in behaviour from the decision was found. Fixed:

- The text said that the changelog names all three kept keys. It names
  the two that a release had; the text is corrected.
- A test of `wake-up-strategy=notify` was named after the channel of
  the table and checks that there is one bean of the notify strategy;
  its name says that now. No test of the starter shows that a
  notification wakes the worker.
- The skill `adr-implement` names this ADR and ADR 0073.

Run in the review, in throwaway tests:

- Spring Boot's properties migrator 4.0.9 copies `pendenz.table` and
  `pendenz.worker.refused-write-retry` to the new keys, and reports
  `pendenz.worker.notify` as a key with an incompatible target type.
- A Prometheus registry renders `pendenz_schedules_next_run_seconds`
  and `pendenz_tasks_operations_total`.
- A value of `wake-up-strategy` that is none, such as `true`, fails
  the startup.
- With the old condition and the old metadata seven cases of
  `spring-boot` fail.

Left as it is, by the maintainer's decision: `notify` without
`pendenz-postgres-notify` on the classpath starts and polls, without a
message. The code before had the same condition on the class, and
this ADR changes no behaviour.
