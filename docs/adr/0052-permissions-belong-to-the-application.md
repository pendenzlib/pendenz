# Permissions belong to the application

- Status: accepted
- Date: 2026-12-02

## Context

ADR 0018 put two controls into the core: approval, a property of the
task, and permissions, a property of the actor. This ADR is about the
second, and about one rule of the first.

What the core does today, read from the code:

- `Permissions.allows(actor, action, taskType)` is asked in `Pendenz`
  before every write an application triggers: `enqueue` and
  `enqueueAll` (`ENQUEUE`), `approve`, `decline`, `restart`,
  `complete`, `quarantine`, `cancel`, `startCycle` and the four cycle
  operations. A refusal is a `NotPermittedException`. The default,
  `Permissions.ALLOW_ALL`, allows everything; `PermissionTable` is a
  static list of grants.
- `approve` compares the actor with `created_by` of the task and
  refuses when they are equal; `approveCycle` does the same with the
  creator of the cycle; the generated function `_approve` has the
  condition `created_by IS DISTINCT FROM approver`. ADR 0018 calls
  this "a rule of the library, not a permission the application may
  lift".
- Not asked: follow-ups and cycles a handler starts, occurrences of a
  schedule, and everything done in SQL, the generated functions
  included.
- The actor is a string the library never interprets.

Three things do not fit:

- **Who may do what is a rule of the business**, and the creator rule
  is one such rule. It is the only behaviour of the core an
  application can neither replace nor switch off, which principle 1
  asks of every behaviour.
- **The creator rule compares two strings the core cannot judge.** An
  application whose services enqueue under one technical name and
  whose users approve under their own never meets it. An application
  whose user interface acts under one name for everybody cannot
  approve anything a call through that interface created. The
  interface `Permissions` does not receive the task or its creator, so
  an application can also not express the rule itself there.
- **The check stands where the application's own code stands.**
  `Pendenz` is a library: whoever calls `pendenz.restart(id, actor)`
  is code of the application, which knows the user, the session and
  the roles, and can decide before the call. The check in the core
  repeats that decision with less information. The one caller that
  does not pass through code of the application is the MCP module
  (ADR 0021), which enqueues on behalf of an agent.

What an application uses the check for today, as far as the documents
show: the guide and the concepts page describe it as the place to put
the application's permission system, and `docs/agents.md` describes
`Permissions` that withdraw `ENQUEUE` from the actor of an MCP server
as a way to refuse an agent's enqueues at run time while its read
tools keep answering.

## Decision

The core no longer decides who may do what. `Permissions`,
`PermissionTable` and `NotPermittedException` are removed, and so is
the rule that the creator of a task or a cycle may not approve it. The
actor stays a parameter of every operation and stays recorded where it
is recorded today. The MCP module gets a gate of its own for the
enqueues of an agent.

### What is removed

- The interface `Permissions` with `ALLOW_ALL`, `table` and
  `tableBuilder`, the class `PermissionTable`, and
  `NotPermittedException`.
- `Builder.permissions(...)` on `Pendenz` and on `PendenzJava`.
- The pickup of a `Permissions` bean in the Spring Boot starter.
- The comparison of actor and creator in `Pendenz.approve` and
  `Pendenz.approveCycle`.
- The condition `created_by IS DISTINCT FROM approver` in the
  generated function `_approve`. It still refuses a NULL approver and
  still checks the version.
- The values `ENQUEUE`, `APPROVE` and `DECLINE` of `Action`. No event
  carries them: `OperatorMove.action` and `CycleEvent.action` use the
  other nine, which stay.

### What an application does instead

The check moves in front of the call, into the code that already knows
the caller:

```kotlin
suspend fun approve(taskId: Long, user: User) {
    val task = pendenz.find(taskId) ?: throw NotFound(taskId)
    if (!user.may("approve", task.type)) throw Forbidden()
    if (task.createdBy == user.name) throw Forbidden("the creator may not approve")
    pendenz.approve(taskId, actor = user.name)
}
```

The guide gets this as a section, with the rule of the creator as one
of its examples, for a task and for a cycle: `findCycle` returns the
creator of a cycle. Type and creator of a task do not change after the
insert, also not when a repeat enqueue replaces the task (ADR 0044),
so reading them before the call is enough for both checks above. The
call itself still refuses a task that is not in the status it expects,
as today.

### The gate of the MCP module

`PendenzMcp.Builder` gains `enqueueAllowed`:

```kotlin
val mcp = PendenzMcp.create(pendenz, actor = "ticket-agent") {
    tool(escalateTicket, description = "...", inputSchema = schema)
    enqueueAllowed { type -> agentSwitch.isOn(type) }
}
```

- It is asked with the name of the type before every call of an
  enqueue tool, after the arguments were decoded and before anything
  is written. `false` is a tool error that says the type is not
  accepted at the moment, the form a refused permission has today.
- The default allows every call. Which types an agent can enqueue at
  all is, as today, the list of tools the application registers.
- `preview_<type>`, `get_task` and `list_tasks` do not ask it.
- A gate that throws is handled like any other failure of a tool
  call: the agent gets the general error, the exception is logged at
  ERROR, nothing is written. That holds for every exception, an
  `IllegalArgumentException` included: the gate is not asked where the
  module runs the type's preview and approval rule, whose
  `IllegalArgumentException` reaches the agent with its message.
- Java: the parameter is a functional interface with one method that
  takes a `String` and returns a `boolean`.

### What stays as it is

- **The actor.** `createdBy` of `enqueue` and `startCycle`, the actor
  of `approve`, `decline` and `approveCycle`, the optional actor of
  the operator and cycle moves, `CallerDefaults` (ADR 0036),
  the columns `created_by`, `approved_by` and `approved_at`, and the
  actor in `OperatorMove`, `CycleEvent`, `onApproved` and
  `onDeclined`.
- **The required actor of `approve`, `decline` and `approveCycle`.**
  ADR 0036 kept it required and the guide gives the creator rule as
  the reason. The reason is now the record: `approved_by` of an
  approved task always names someone, and `onDeclined` always carries
  an actor. `CallerDefaults` do not fill it.
- **Approval.** The rule of the type, the status `AWAITING_APPROVAL`,
  `approve`, `decline` and `approveCycle`, and that `restart`,
  `complete` and `quarantine` do not take a task that awaits approval.
  The status of a task that waits is the subject of ADR 0054.
- **The two guards from the review of 2026-10-25 that protect the
  approval rule and not a permission:** `enqueue` takes only the
  registered instance of a type, and lanes that start with `cycle:`
  are reserved for `startCycle`.
- **What an agent sees and may do through MCP:** the tasks it created,
  and no operator tools.
- **SQL.** The generated functions and the recipes are governed by the
  grants of the database, as ADR 0018 decided.
- **The stores and the dialect.** No statement of the core changes;
  the check never reached the store.

### Tests

Core, in-memory store:

- `approve` with the creator as the actor: the task is released and
  `approved_by` holds the actor;
- `approveCycle` with the creator of the cycle as the actor: the
  awaiting tasks are released.

PostgreSQL:

- the generated `_approve` with the creator as the approver returns
  true and releases the task; with a NULL approver it returns false
  and the row is unchanged.

MCP:

- an enqueue tool with a gate that answers false: a tool error,
  no row;
- the same server: `get_task` and `list_tasks` still answer;
- a gate that answers true for one type and false for another: the
  first tool enqueues, the second is an error;
- a gate that throws, an `IllegalArgumentException` among the cases:
  the general error, no row.

Java: a server built with `enqueueAllowed` from Java, in the module's
Java test.

Removed with the code: the tests of `PermissionTable`, of refused
operations and of the creator rule in `core`, `core-java`, `mcp`,
`spring` and `spring-boot`.

Three tests use a refused permission to show something else, and what
they show stays. They get another trigger:

- `enqueueAll` stores nothing of a list when one request is refused:
  shown with a type that is not registered;
- an enqueue that fails before the first statement and whose exception
  the caller catches lets the caller's transaction commit
  (`pendenz-spring`): shown the same way;
- the actor from `CallerDefaults` is the one the call uses: read from
  `created_by`.

## Rejected alternatives

- **Leave it as it is.** The check costs an application without a
  permission system nothing, and the creator rule protects an
  application whose actors are its users. It keeps a business rule in
  the core that cannot be replaced, and a second place for a decision
  the calling code makes anyway.
- **Keep `Permissions`, hand it the task, and make the creator rule
  its default.** A smaller change: `allows` would receive the task or
  its creator, and "the creator may not approve" would be the default
  implementation an application replaces. The core would still own a
  permission interface, its exception, its table and the question of
  which operations are guarded; each new operation would need a new
  action.
- **Keep the interface and remove only the creator rule.** Fixes the
  rule that cannot be replaced and leaves the duplicated check.
- **A general hook around every operation of `Pendenz`.** It would
  serve permissions, audit and more. It wraps calls that the
  application's own code can wrap, and it would be a second
  interception point beside the listener and the handler interceptors
  of ADR 0036.
- **Keep the creator rule in the generated `_approve` only**, for user
  interfaces that talk SQL. The API and the function would then
  differ, which ADR 0031 set out to end, and the function would
  compare the same two strings.
- **Move `Permissions` and `PermissionTable` into a module.** The
  module would have to wrap `Pendenz` to be asked, a second facade
  with every operation in it, for a check the application writes in a
  few lines.
- **No gate in the MCP module; `mcp.close()` is the switch.** Closing
  ends the read tools too, so an agent can no longer follow the tasks
  it created, and it cannot refuse one type and accept another.

## Consequences

- **An application that relies on the creator rule and sets no
  `Permissions` gets no compile error.** After this change `approve`
  called with the creator's name releases the task. The changelog
  names this first, and the guide shows the check to add.
- An application that calls `permissions(...)`, implements
  `Permissions`, catches `NotPermittedException` or defines a
  `Permissions` bean stops compiling.
- A protection that held for every caller with one line of
  configuration has to be placed at each entry point of the
  application: its controllers, its jobs, its own MCP tools.
- A user interface that calls the generated `_approve` regenerates
  the function with its next migration and then has no creator check
  in SQL. One that needs it wraps the call in a function of its own.
- An MCP server whose enqueues were refused through `Permissions`
  moves that decision into `enqueueAllowed`.
- Removed public API: `Permissions`, `PermissionTable`,
  `NotPermittedException`, `Pendenz.Builder.permissions`,
  `PendenzJava.Builder.permissions`, `Action.ENQUEUE`,
  `Action.APPROVE`, `Action.DECLINE`. Added:
  `PendenzMcp.Builder.enqueueAllowed` and its functional interface.
  The API files of `core`, `core-java` and `mcp` change.
- The core loses one concept; principle 5.
- ADR 0018 gets a note that its part on permissions and the creator
  rule is superseded by this ADR; ADR 0021 and ADR 0036 get a note
  where they name the permission check.
- Documents: the concepts page ("Approval and permissions",
  "Replacing parts", "A cycle started by a task"), the README (the
  list of features), the guide ("Read and steer from code", "Who
  calls", the paragraph on a refused `enqueueAll`), `agents.md`
  ("Switching the server off"), `spring.md`, the recipe "Approve or
  decline a task",
  the helpdesk example where it describes who may approve, and the
  changelog.

## Decisions taken with the acceptance (2026-12-06)

All as proposed.

1. The whole permission check goes: `Permissions`, `PermissionTable`
   and the creator rule.
2. The generated `_approve` loses the condition on the creator.
3. `Action.ENQUEUE`, `APPROVE` and `DECLINE` are removed.
4. `NotPermittedException` is removed.
5. The MCP module gets the gate `enqueueAllowed(type)` on its builder.
6. A refused gate tells the agent a fixed sentence.
7. The actor of `approve`, `decline` and `approveCycle` stays required.

## Noted during implementation

- The gate is an interface of its own, `EnqueueGate`, with the method
  `allows(taskType)` and the constant `EnqueueGate.OPEN` for the
  default. A Kotlin lambda and a Java lambda both convert to it.
- The sentence a refused gate gives the agent is `task type '<name>'
  is not accepted at the moment`.
- `Action` moved to a file of its own and is documented as the
  vocabulary of `OperatorMove` and `CycleEvent`.
- Two of the three tests that used a refused permission to show
  something else were removed and not rewritten, because a test beside
  them showed the same already: `enqueueAll` with a type that is not
  registered stores nothing, and the actor from `CallerDefaults` is
  read from `created_by`. The third, in `pendenz-spring`, now uses a
  type that is not registered.
- The starter's test of a circle through the queue used a
  `Permissions` bean and now uses a `CallerDefaults` bean. Its test of
  two `Permissions` beans went; the same rule is tested for
  `CallerDefaults` and `ErrorDescription`.
- The Java test of the facade has no test of the creator as the
  approver; the two tests in `core` and the one of the generated
  function cover it.
- The heading "Approval and permissions" of the concepts page stays,
  since links point to it; the section now says that the application
  decides.
- The helpdesk example needed no change: its escalations are created
  by the agent and approved by a person through the generated
  function.

## Noted in the review of the implementation (2026-12-06)

- Found: the test of a gate that throws knew one exception, where the
  decision says every exception. Fixed: it runs with an
  `IllegalArgumentException` and an `IllegalStateException`.
- Nothing else found. The gate is asked after the arguments were
  decoded and before anything is written, as decided.
