# What an agent reads of a task

- Status: proposed
- Date: 2026-12-29

## Context

An MCP server of `pendenz-mcp` shows an agent the tasks whose
`created_by` is its actor (ADR 0021). A follow-up inherits the creator
of its parent (ADR 0019), so the agent sees the follow-ups of its tasks
as well, whatever their type.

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
  who asks what produced a result: a model, the version of a rule set,
  the address of a source.

`docs/agents.md` describes the rules for `reason` and `lastError` and
does not mention the three values.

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
| the same after `restart` | `PENDING` and the refused result of the earlier run |
| the same after `hold` and `complete` | `SUCCEEDED` and the refused result, no reason |

Read from the code: the answer of an enqueue tool and `preview_<type>`
show only the preview of a type that is exposed.

## Decision

The data of a task is shown to an agent only when its type is exposed
with `tool(...)`. For an exposed type, the result and the provenance
each pass a filter: by default the agent reads the result of a task that
succeeded, and no provenance.

### A type that is not exposed

For a task whose type has no tool on this server, `get_task` leaves out
`result`, `provenance` and `preview`, and `list_tasks` leaves out
`preview`. The filters below are not asked for such a task. The agent
still sees that the task exists: id, type, status, attempts, times,
correlation and parent.

The type is compared by its name, as stored in the row.

An application that wants the agent to read the result of a follow-up
exposes its type. If the agent is not meant to enqueue it, the
`enqueueGate` refuses that type (ADR 0052). The tool is then listed and
answers every call with an error.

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

The preview of an exposed type is shown as today and has no filter. For
such a type `preview_<type>` computes it from arguments the agent
chooses, so a filter on the stored preview would not keep its wording
from the agent. A follow-up of an exposed type is the exception: its
payload comes from a handler, and its preview is shown. See the open
decisions.

### A filter that fails

A filter is code of the application. What it throws is answered with the
general error of the server and logged at ERROR with its stack trace, as
for the two filters that exist. Nothing of the task is shown in that
answer.

### What stays as it is

- Which tasks an agent sees: those created by its actor. A task of
  another creator is answered as one that does not exist.
- `reason` and `lastError` with their filters and defaults, for exposed
  types and others. The reason of a hold or a hand-over of a follow-up
  that is not exposed is shown as today; a filter can decide over
  `task.type`.
- The names of types that are not exposed. `get_task` and `list_tasks`
  show the type of a follow-up.
- What is stored. The columns, the generated views, the API of the core
  and the listener do not change; the rules apply to the answers of the
  tools alone.
- What an exposed handler writes into a result that succeeds. The
  library does not look into the document.

### Tests

In `McpEndToEndTest`, against PostgreSQL and a worker:

- `get_task`, follow-up of a type that is not exposed, finished with
  result, provenance and preview: status and type, none of the three;
  the same with both filters set to `EVERYTHING`;
- `list_tasks`, own task with a preview and a follow-up of a type that
  is not exposed: the preview of the first only;
- `get_task`, follow-up of an exposed type: its result;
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

In `PendenzMcpFromJavaTest`: both filters set from a lambda.

## Rejected alternatives

- **Leave it and document it.** An application would then have to check
  the result, the preview and the provenance of every type that can
  follow an agent's task, and check again when a handler gets a new
  follow-up. The only means against a finding would be to store less.
- **Hide follow-ups of types that are not exposed altogether.** The
  agent could no longer see that work it started still runs, which
  ADR 0021 names as a purpose of `list_tasks`.
- **Show no result by default, as for `lastError`.** An exception text
  is written without a reader in mind; a result is what the handler of
  an exposed type was asked for. An agent that enqueues a task to get an
  answer would need a setting for the ordinary case.
- **Filters alone, asked for every type.** A filter written for the
  exposed types, such as one that removes a field, would let the result
  of any other type through unless it names the types. The rule by
  exposure needs no knowledge of the follow-ups.
- **One filter for the whole answer**, from `TaskRecord` to a JSON
  object. It would replace four rules by one, but an application that
  changes one value would write the others again, and the shape of the
  answer would become public API.
- **A setting per type on `tool(...)`.** The function has four
  parameters and overloads for Java. A filter receives the task and can
  decide over `task.type`.
- **A second way to name a type, readable but not enqueueable**, such
  as `readableType(type)`. It would avoid the tool that always refuses.
  No application has asked for it, and it can be added without a break.

## Consequences

- An agent that reads the result, the preview or the provenance of a
  follow-up of a type that is not exposed no longer gets them. The
  application exposes the type, or the agent does without.
- An agent that reads provenance, or a refused result to correct it,
  needs `provenanceFilter` or `resultFilter`. The validator's reason
  stays visible by default.
- The answer gives no sign that a value was left out: a task without a
  result and one whose result is not shown look the same. The status
  tells whether the task succeeded.
- A tool exposed only to make its type readable is in the list of tools
  the model sees, and a call of it is refused.
- `pendenz-mcp` gains `AgentResultFilter`, `AgentProvenanceFilter` and
  two setters on `PendenzMcp.Builder`; no signature changes. The change
  of the defaults is a break in behaviour and is listed as one in the
  changelog.
- No additional statement: the filters work on the row `get_task` has
  read.
- `docs/agents.md` describes what `get_task` and `list_tasks` show, the
  section "Sensitive data" of the guide names agents as readers, and the
  description of the tool `get_task` no longer promises the provenance.
  ADR 0021 gets a note that refers here.

## Open decisions

Each with the proposal this draft follows.

1. A type that is not exposed: its result, provenance and preview are
   not shown, whatever the filters say (proposed); or the filters are
   asked for it too; or only the documentation changes.
2. The default for the result: shown while the task is `SUCCEEDED`
   (proposed); everything, as today; or nothing.
3. The default for the provenance: nothing (proposed); or everything, as
   today.
4. A refused result that an operator completed is shown (proposed); or
   it stays hidden, which would need a mark in the row, since `complete`
   removes the reason.
5. The preview has no filter (proposed); or an `AgentPreviewFilter`,
   which would matter for a follow-up of an exposed type, whose payload
   the handler wrote.
6. The reason of a type that is not exposed is shown as ADR 0056 decided
   (proposed); or it is left out with the other three. A validator or a
   handler can quote data in it, but the agent would no longer learn why
   its follow-up is on hold.
7. The names `AgentResultFilter`, `AgentProvenanceFilter`, `resultFilter`,
   `provenanceFilter` and `OF_SUCCEEDED_TASKS` (proposed).
