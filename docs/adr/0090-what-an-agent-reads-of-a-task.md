# What an agent reads of a task

- Status: accepted
- Date: 2026-12-29

## Context

An MCP server of `pendenz-mcp` shows an agent the tasks whose
`created_by` is its actor (ADR 0021). A follow-up inherits the creator
of its parent (ADR 0019), and so do the tasks of a cycle that a handler
starts (ADR 0047). The agent therefore sees these tasks as well,
whatever their type. Below, "follow-up" stands for both.

Two texts of such a task pass a filter the application can set:
`lastError`, of which nothing is shown by default, and `reason`, which
is shown by default (ADR 0056). Three other values pass none:

| Value | Written by | Shown by |
|---|---|---|
| `result` | the handler, stored also when the validator refuses it (ADR 0020) | `get_task` |
| `provenance` | the handler, with `addProvenance`, for every outcome | `get_task` |
| `preview` | the `preview` function of the type, from the payload | `get_task`, `list_tasks`, the enqueue tool, `preview_<type>` |

Three things follow from this:

- **A type that is not exposed shows its data.** "Nothing is exposed by
  default" (ADR 0021) holds for enqueueing. For reading, a type becomes
  visible when a handler enqueues it as a follow-up of an agent's task.
  An application exposes `reply-to-ticket`; its handler enqueues
  `check-account`, whose result holds an account number and whose
  preview names the customer. No line of the application says that the
  agent may read either, and the payload of the follow-up comes from the
  handler, not from the agent.
- **A refused result is shown like an accepted one.** The validator
  decides that the result does not count; the agent receives it, with
  the validator's reason beside it.
- **Provenance is written for an audit.** ADR 0020 gives it to a person
  who asks what produced a result, such as a model or the version of a
  rule set. A handler may as well record the address of the service it
  asked.

`docs/agents.md` describes the rules for `reason` and `lastError` and
does not mention the three values. The section "Sensitive data" of the
guide says that `get_task` returns them, for follow-ups as well, and that
no filter applies to them.

### Measured before the decision

On 2026-12-29 against `d4684ab6` and PostgreSQL 17, with a throwaway
test: a server that exposes the type `reply` only, whose handler
enqueues a follow-up of the type `check-account`, and an MCP client over
HTTP.

| Call | What the agent received |
|---|---|
| `list_tasks` | the follow-up with its preview, `Check account of Ada Miller` |
| `get_task` of the follow-up | preview, the result with the account number, the provenance with the address of an internal host |
| `get_task` of a task whose result was refused | `FAILED`, the validator's reason and the refused result |
| that task after `restart` | `PENDING` and the refused result of the earlier run |
| that task after the restart, then `hold` and `complete` | `SUCCEEDED` and the refused result, no reason |

A second throwaway test on the same day, against the same commit and
version, with a type exposed as a tool and an `enqueueGate` that refuses
it:

| Call | What the agent received |
|---|---|
| the enqueue tool | the error that the type is not accepted at the moment |
| the enqueue tool, payload that does not decode | the message of the codec, with the path of the field and the type it expects |
| `preview_<type>` | the preview |
| `get_task` of a task whose validator refused with `score 3 for CH93 0076` | that text as `reason`, beside the refused result |
| `get_task` with a `reasonTextFilter` that throws | the general error of the server, without the message of the exception; one entry at ERROR |

Read, not measured: the tasks of a cycle that a handler starts inherit
the creator (ADR 0047), and the answer of an enqueue tool and
`preview_<type>` show only the preview of a type that is exposed.

## Decision

The data of a task is shown to an agent only when the application named
its type on the server: with `tool(...)`, or with `readableType(...)` for
a type the agent reads and does not enqueue. For such a type, the result
and the provenance each pass a filter: by default the agent reads the
result of a task that succeeded, and no provenance.

### A type that is not named

For a task whose type is not named on this server, `get_task` leaves out
`result`, `provenance` and `preview`, and `list_tasks` leaves out
`preview`. The filters below are not asked for such a task. The agent
still sees that the task exists: id, type, status, attempts, times,
correlation and parent.

The type is compared by its name, as stored in the row.

### A type that is only read

```kotlin
PendenzMcp.create(pendenz, IdType.BIGINT, actor = "ticket-agent") {
    tool(replyType, "Sends a reply to a ticket.", JsonSchemaGenerator.generate<Reply>())
    readableType(checkAccountType)
}
```

`PendenzMcp.Builder.readableType(type)` adds no tool. `get_task` and
`list_tasks` show the tasks of the type as those of an exposed one, with
the same filters.

- The type has to be registered at the queue as the same instance, as
  for `tool(...)`; otherwise the call throws an
  `IllegalArgumentException`.
- A type is named once. A second `readableType` for it, or one beside a
  `tool` for it in either order, throws an `IllegalArgumentException`,
  as a second `tool` does today.
- It widens no access to rows: the agent reads the tasks its actor
  created, and no others of the type.

### The result

```kotlin
public fun interface AgentResultFilter {
    /** The result the agent sees for [task], as JSON, or null to show none. */
    public fun filter(task: TaskRecord<*>): String?
}
```

- `AgentResultFilter.OF_SUCCEEDED_TASKS`, the default: the stored result
  while the task is `SUCCEEDED`, none in any other status. A refused
  result is not shown, and neither is the result of an earlier run while
  a restarted task waits or runs.
- `AgentResultFilter.EVERYTHING`: the column as it is.
- `AgentResultFilter.NOTHING`: none.

`PendenzMcp.Builder.resultFilter(...)` sets it. The filter returns text,
so it can remove single fields of the document. Text that is not JSON is
shown as a JSON string, as a stored result is today.

A task that an operator completes is `SUCCEEDED` and keeps its result,
the refused one included (ADR 0056). The default shows it: a person has
decided that the task counts.

### The provenance

```kotlin
public fun interface AgentProvenanceFilter {
    /** The pairs the agent sees for [task]; an empty map shows none. */
    public fun filter(task: TaskRecord<*>): Map<String, String>
}
```

with `AgentProvenanceFilter.NOTHING`, the default, and
`AgentProvenanceFilter.EVERYTHING`.
`PendenzMcp.Builder.provenanceFilter(...)` sets it. An application that
shows one pair, such as the version of the rules, returns that pair.

### The preview

The preview of a type that is named is shown as today and has no filter.
For an exposed type `preview_<type>` computes it from arguments the
agent chooses, so a filter on the stored preview would not keep its
wording from the agent. The payload of a follow-up comes from a handler;
its preview is shown too when its type is named.

### The description of `get_task`

The description tells the model when there is a result, so that it does
not ask again for one that will not come: the result of a task is shown
once the task has succeeded, and some types of task show no result at
all. The text is the same whatever filters the application sets. It no
longer names the provenance.

### A filter that fails

A filter is code of the application. What it throws is answered with the
general error of the server and logged at ERROR with its stack trace, as
for the two filters that exist. Nothing of the task is shown in that
answer.

### What stays as it is

- Which tasks an agent sees: those created by its actor. A task of
  another creator is answered as one that does not exist.
- `reason` and `lastError` with their filters and defaults, for every
  type. The reason of a hold or a hand-over of a follow-up whose type is
  not named is shown as today; a filter can decide over `task.type`.
- The reason a validator gives for a refused result. It is shown by
  default, although the result is not: it tells the agent what was
  wrong. A validator that quotes the result in its reason therefore
  shows that part of it.
- The type of every task the agent sees. `get_task` and `list_tasks`
  show it for a follow-up whose type the server does not name as well.
- What is stored. The columns, the generated views, the API of the core
  and the listener do not change; the rules apply to the answers of the
  tools alone.
- What the handler of a named type writes into a result that succeeds.
  The library does not look into the document.

### Tests

In `McpEndToEndTest`, against PostgreSQL and a worker:

- `get_task`, follow-up of a type that is not named, finished with
  result, provenance and preview: status and type, none of the three;
  the same with both filters set to `EVERYTHING`;
- `get_task`, task of a cycle that a handler of the agent's task started,
  type not named: the same;
- `get_task`, follow-up of a type that is not named, on hold: its reason;
- `list_tasks`, own task with a preview and a follow-up of a type that
  is not named: the preview of the first only;
- `get_task`, follow-up of a type named with `readableType`: its result
  and its preview; `list_tasks`: its preview;
- the tools of a server with a `readableType`: none for that type;
- `get_task`, task of a readable type that another actor created: the
  error for an unknown id;
- `readableType` for a type that is not registered, named twice, or
  exposed with `tool` before or after: an `IllegalArgumentException`;
- `get_task`, exposed type, `SUCCEEDED`: the result, no provenance;
- `get_task`, result refused: `FAILED`, the reason, no result; with
  `AgentResultFilter.EVERYTHING` also the result;
- `get_task`, refused result after a restart: `PENDING`, no result; after
  a completion by an operator: `SUCCEEDED` with the result;
- `get_task`, `AgentResultFilter.NOTHING`, `SUCCEEDED`: no result;
- `get_task`, a filter that removes one field: the document without it;
- `get_task`, `AgentProvenanceFilter.EVERYTHING`: all pairs; a filter
  that keeps one pair: that pair;
- `get_task`, a filter that throws: the general error without the
  message of the exception.

In `PendenzMcpFromJavaTest`: both filters set from a lambda, and
`readableType`.

The test `get_task - task the worker finished - SUCCEEDED with result
and provenance` states the default of today and changes with it.

## Rejected alternatives

- **Leave it and document it.** An application would then have to check
  the result, the preview and the provenance of every type that can
  follow an agent's task, and check again when a handler gets a new
  follow-up. The only means against a finding would be to store less.
- **Hide follow-ups of types that are not named altogether.** The agent
  could no longer see that work it started still runs. To put work into
  the queue and follow it is what ADR 0021 built the module for.
- **Show no result by default, as for `lastError`.** An exception text
  is written without a reader in mind; a result is what the handler of
  an exposed type was asked for. An agent that enqueues a task to get an
  answer would need a setting for the ordinary case.
- **Filters alone, asked for every type.** A filter written for the
  exposed types, such as one that removes a field, would let the result
  of any other type through unless it checks the type. The rule by the
  named types needs no knowledge of the follow-ups.
- **One filter for the whole answer**, from `TaskRecord` to a JSON
  object. It would replace four rules by one, but an application that
  changes one value would write the others again, and the shape of the
  answer would become public API.
- **A setting per type on `tool(...)`.** The function has four
  parameters and overloads for Java. A filter receives the task and can
  decide over `task.type`.
- **No `readableType`; the application exposes the type and refuses it
  with `enqueueGate`.** The agent would get a tool that always fails,
  the schema of a payload it never sends and, as measured, a
  `preview_<type>` that answers although the gate is closed.
- **A sign in the answer that a value was left out.** It would tell the
  agent that the data exists. The description of the tool says when a
  result is shown.

## Consequences

- An agent that reads the result, the preview or the provenance of a
  follow-up whose type is not named no longer gets them, until the
  application names the type with `readableType`.
- An application that removes a `tool(...)` also takes the results and
  previews of the finished tasks of that type from the agent.
  `readableType` in its place keeps them, as long as the type is
  registered at the queue. `enqueueGate` stops the enqueueing and leaves
  the type exposed.
- Two servers with the same actor may name different types; each shows
  the data of its own.
- An agent that reads provenance, or a refused result to correct it,
  needs `provenanceFilter` or `resultFilter`. The validator's reason
  stays visible by default, with whatever it quotes.
- The answer gives no sign that a value was left out: a task without a
  result and one whose result is not shown look the same. The status
  tells whether the task succeeded.
- `pendenz-mcp` gains `AgentResultFilter`, `AgentProvenanceFilter` and
  three functions on `PendenzMcp.Builder`; no signature changes. The
  change of the defaults is a break in behaviour and is listed as one in
  the changelog.
- No additional statement: the filters work on the row `get_task` has
  read.
- `docs/agents.md` describes what `get_task` and `list_tasks` show and
  says that a validator's reason reaches the agent, so it should not
  quote what the agent may not read. The section "Sensitive data" of the
  guide names the types and the filters that decide. ADR 0021 gets a note that refers here.

## Decisions taken with the acceptance (2026-12-29)

All nine as proposed.

1. The result, the provenance and the preview of a task whose type is not
   named are not shown, whatever the filters say.
2. The result is shown by default while the task is `SUCCEEDED`.
3. No provenance is shown by default.
4. A refused result that an operator completed is shown.
5. The preview has no filter.
6. The reason of a type that is not named is shown as ADR 0056 decided.
7. The validator's reason for a refused result is shown by default,
   although the result is not.
8. `readableType(type)` names a type that is read and not enqueued.
9. The names are `AgentResultFilter`, `AgentProvenanceFilter`,
   `resultFilter`, `provenanceFilter`, `readableType` and
   `OF_SUCCEEDED_TASKS`.

Noted during implementation (2026-12-29):

- `AgentTextFilterPair`, the internal class of the two filters, is
  replaced by `TaskDisclosureConfig`, which holds the four filters and the
  names of the disclosed types. The constructor of `PendenzMcp` is at the
  limit detekt sets, so the filters travel as one value.
- A type named twice is refused with one message for every combination of
  `tool` and `readableType`; it says to name the type once. The message for
  a second `tool` was "is exposed twice" before.
- `readableType` takes a `TaskType<*>`; it needs neither schema nor codec.
- The description of `get_task` says that some tasks show no result or
  preview, and that a result is normally shown only while the task is
  `SUCCEEDED`, since a filter can change both. It says "a task you created or a follow-up of it" where it
  said "a task you created".
- Text a filter returns is checked before it is shown as JSON. The parser
  of kotlinx-serialization takes a word without quotes, such as
  `withheld`, for a value and writes it back without quotes, so the
  answer would not have been JSON. In PostgreSQL a stored result cannot be
  such a text, since the column is `jsonb`; the in-memory store can hold
  one. It is shown as a JSON string now.
- A restarted task that is held and completed before it runs again shows
  the result of its earlier run, an accepted one as well: `complete` keeps
  the result column.
- `get_task` names `list_tasks` as a source of ids beside the enqueue
  tools, since no enqueue tool returns the id of a follow-up.
- The tests stand in `TaskDisclosureEndToEndTest`, apart from
  `McpEndToEndTest`, and run the tasks with `runPending`. The refusals of
  `readableType` are in `PendenzMcpTest`.
- The answer of an enqueue tool did not change: the type of its task is
  always exposed.
- Not tested: a restarted task while it is `RUNNING`. The default filter
  compares the status with `SUCCEEDED` and treats every other alike.
- `PendenzMcp.Builder` has 13 functions, more than detekt allows, and
  carries a suppression with its reason, as other builders do: one setter
  per value.
- The blind reading marked `disclosureConfig` and `disclosedTypeNames`,
  since they do not say what is disclosed, and `provenance` in three
  names. The first two are internal, and their KDoc lists the values; a
  name with all of them would repeat the list. `provenance` is the name of
  the column and of the property (ADR 0020).

## Noted in the review of the implementation (2026-12-29)

- **The message of an `Error` reached the agent.** The tools caught
  `Exception` alone. A filter or a preview that threw an `Error`, such as
  the `NotImplementedError` of a forgotten `TODO()`, was answered by the
  MCP SDK with the message of the `Error` and logged at WARN. That
  contradicted "A filter that fails" above, and held for the preview and
  the two older filters before this ADR. Every `Throwable` is now answered
  with the general error and logged at ERROR.
- A test shows that a number, `true`, `false`, `null`, a string and an
  array returned by a filter stay the values they are.
- About 135 statements of the KDoc, the documentation and this ADR were
  compared with the code. Eleven were imprecise and are corrected, among
  them which of the two tools shows which value and what an operator's
  `complete` makes visible.
- Left as it is: a filter written in Java that returns null for the
  provenance is answered with the general error. An empty map shows none.
- The general review of the diff found no fault in the code and two in the
  documentation. A filter of the application replaces the default and its
  condition on the status, so one that only removes a field showed the
  rest of a refused result; the KDoc and `docs/agents.md` say so now and
  show a filter that starts from the default. The example for
  `readableType` set `AgentResultFilter.EVERYTHING` without need and no
  longer does. Not chosen: asking a filter only while the task is
  `SUCCEEDED`, since none could show a refused result then.
