# Agents

An AI agent uses the queue through MCP, with `pendenz-mcp`. The
application exposes the task types an agent may enqueue; each becomes a
tool that enqueues, beside `preview_<type>`, `get_task` and `list_tasks`.

```kotlin
val mcp = PendenzMcp.create(pendenz, IdType.BIGINT, actor = "ticket-agent") {
    tool(escalateTicketType, "Escalates a ticket to second level.", JsonSchemaGenerator.generate<Escalation>())
}
mcp.serveStdio()                         // an agent host starts this application
servletContext.addServlet("mcp", mcp.createServlet()).addMapping("/mcp")         // or Streamable HTTP
```

- Every call acts as one actor. A hold rule on the task type can hold
  what the agent creates, and the agent cannot resume it: the server
  has no tool that resumes. The answer of an enqueue that was held
  carries the status `ON_HOLD` and the reason of the hold as `reason`,
  as far as `reasonTextFilter` shows it, which the default does
  ([ADR 0054](adr/0054-one-status-for-a-task-that-is-held.md)).
- The agent sees only the tasks whose creator is its actor: those it
  created, the follow-ups of their handlers and the tasks of the cycles
  these start, which inherit the creator. A task the application enqueues
  with the same `createdBy` is one of them. The agent's idempotency keys
  are stored as `mcp:<actor>:<key>`, so they never meet the keys of the
  application or of another agent. A `:` in the name of the actor is written there as
  `%3A` and a `%` as `%25`.
- What the agent reads of the data of a task depends on whether the
  server names its type
  ([ADR 0090](adr/0090-what-an-agent-reads-of-a-task.md)), see
  [What the agent reads of a task](#what-the-agent-reads-of-a-task).
- `get_task` shows two texts of a task, whatever its type, each through a
  rule of its own
  ([ADR 0056](adr/0056-the-reason-for-the-status-of-a-task.md)):
  - `reason` is the status reason, the reason given for the status:
    why it is held, why it was cancelled when a reason was given, why
    its handler deferred it or reported its resource as unavailable,
    and the validator's reason for a `FAILED` task whose result it
    refused. The default,
    `AgentReasonTextFilter.EVERYTHING`, shows it;
    `reasonTextFilter(AgentReasonTextFilter.NOTHING)` on the builder shows
    none. `AgentReasonTextFilter` is a one-method interface, for a rule
    between the two, such as one that keeps the reason of a hand-over from the
    agent and decides over `task.status`. A validator's reason that quotes
    the result it refuses shows the agent that part of the result.
  - `lastError` is what a failed attempt left, by default the handler's
    exception text, which may name hosts or data. The default,
    `AgentErrorTextFilter.NOTHING`, shows none: the text stays in the log
    and the table. `errorTextFilter(AgentErrorTextFilter.EVERYTHING)` lets
    it through. What it lets through is the stored `last_error`, so a `LastErrorFormatter`
    on the queue that removes such data before it is written applies
    to the agent as well ([guide](guide.md#what-last_error-says)).
    `AgentErrorTextFilter` is a one-method interface too.
- A call that fails on the server, because the table refuses the row or
  the database is not reachable for example, is answered with `the call
  failed on the server; the error is in its log`. The exception is logged
  at ERROR with its stack trace. The message of the driver can quote the
  values of the row, so they can be in that log. An
  `IllegalArgumentException` of the type's preview or hold rule refuses
  the input instead, and its message goes to the agent. It is logged at
  WARN on one line, at most its first 500 characters; it can quote what
  the agent sent.
- What a tool may do is what the task type allows; the handler, written
  by the developer, decides what happens. Pendenz has no model client and
  no agent framework (principle 7, [ADR 0021](adr/0021-mcp-module.md)).
- The server opens no port of its own: stdio for an agent host that
  starts the application, a servlet for Streamable HTTP in the
  application's own server.
- The servlet has no authentication of its own: every caller that
  reaches it acts as the server's actor. Put it behind the application's
  security. It refuses requests from web pages, whose `Origin` header it
  does not know, with 403; list the origins of browser-based clients
  that should reach it, as in
  `mcp.createServlet("/mcp", listOf("https://ops.example.com"))`.

- The server limits neither how often an agent calls a tool nor the size
  of a payload. `enqueueGate` is asked before every enqueue, so a gate
  that counts can refuse an agent that enqueues too much. The size of a
  request is limited in front of the servlet, and that of a payload by a
  codec given as `arguments` or by the table
  ([guide](guide.md#how-large-a-payload-may-be)).

[`examples/helpdesk`](../examples/helpdesk) is a ticket agent that works
for a helpdesk this way, see [`examples.md`](examples.md#helpdesk).

## What the agent reads of a task

A handler of an agent's task can enqueue follow-ups of any type, and the
agent sees them. For a type the server does not name, `list_tasks` shows
the id, the type, the status and the creation time, and `get_task` also
the other times, the attempts, the parent and the correlation, and the
two texts above as far as their filters let them through. Its result, provenance and preview are left out, and the answer
does not say so.

`tool(...)` names a type, and so does `readableType(...)`, for a type the
agent reads and does not enqueue; it adds no tool:

```kotlin
val mcp = PendenzMcp.create(pendenz, IdType.BIGINT, actor = "ticket-agent") {
    tool(escalateTicketType, "Escalates a ticket to second level.", JsonSchemaGenerator.generate<Escalation>())
    readableType(sendInvoiceType)
    resultFilter { task ->
        AgentResultFilter.OF_SUCCEEDED_TASKS.filter(task)?.let { result ->
            JsonObject(Json.parseToJsonElement(result).jsonObject - "iban").toString()
        }
    }
    provenanceFilter { task -> task.provenance.filterKeys { it == "rules" } }
}
```

A `resultFilter` replaces the default and its condition on the status.
The one above removes a field and starts from what the default returns,
so a result the validator refused stays hidden. One that reads
`task.result` shows its part of a refused result as well, and
`AgentResultFilter.EVERYTHING` shows refused results whole.

For a type that is named:

| Value | Shown by default | Set with |
|---|---|---|
| `result` | while the task is `SUCCEEDED`: no result a validator refused and none of an earlier run after a restart, unless an operator completed the task while that result was still stored | `resultFilter`: `AgentResultFilter.OF_SUCCEEDED_TASKS`, `EVERYTHING`, `NOTHING` or a rule of the application, which can remove single fields |
| `provenance` | not at all | `provenanceFilter`: `AgentProvenanceFilter.NOTHING`, `EVERYTHING` or a rule of the application |
| `preview` | always, also by `list_tasks` | no filter |

A type is named once, and it has to be registered at the queue. When a
`tool(...)` is removed, the agent no longer reads the results and
previews of the tasks that finished before; `readableType(...)` in its
place keeps them.

## Switching the server off

The module has no switch of its own, because nothing in it starts by
itself. The application decides at four points:

- **Not on the classpath.** Without the `pendenz-mcp` dependency there
  is no server; the core does not know the module.
- **Not started.** A server exists only once the application calls
  `PendenzMcp.create` and then `serveStdio()` or mounts `createServlet()`. A
  configuration flag is a condition around those calls, in Spring for
  example `@ConditionalOnProperty` on the application's own bean. The
  Spring Boot starter configures no MCP server.
- **Closed while the application runs.** `mcp.close()` stops every
  server the instance started and ends their sessions. A servlet that
  stays mounted in the container answers every further request with
  503, a tool call on an open session included, and writes nothing.
- **Enqueueing refused.** `enqueueGate` on the builder takes a gate
  that is asked with the type's name before every call of an enqueue
  tool. While it answers false, the tool is a tool error that writes
  nothing, without a restart, for one type or for all. `get_task` and
  `list_tasks` keep answering, so the agent can still follow the tasks
  it created
  ([ADR 0052](adr/0052-permissions-belong-to-the-application.md)).

  ```kotlin
  val mcp = PendenzMcp.create(pendenz, IdType.BIGINT, actor = "ticket-agent") {
      tool(escalateTicketType, description = "...", inputSchema = schema)
      enqueueGate { type -> agentSwitch.isOn(type) }
  }
  ```
