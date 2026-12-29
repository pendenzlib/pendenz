# The operations of a queue

- Status: accepted
- Date: 2026-12-13

## Context

`Pendenz` is the one object an application calls. Every feature added
its operations to it: cycles twelve, recurrences three, limits, rates
and blocks three each, execution timeouts three. A caller who types
`pendenz.` gets the operations on a task, on a cycle, on a resource
and on a setting in one list.

The operations were added one at a time, and their shapes differ:

- **The order of reason and actor.** `hold(id, reason, actor)` and
  `resumeHeld(cycleId, reason, actor)` name the reason first,
  `cancel(id, actor, reason)` the actor. `cancel(42, "duplicate
  order")` compiles, in Kotlin and in Java, and records the text as
  the actor.
- **The attributes of a new task** are a parameter list that is
  written seven times: twice in `Pendenz.enqueue`, in
  `EnqueueRequest`, `NewTaskSpec`, `NewTask`, `TaskContext.enqueue`
  and `Chain.followUp`. `Pendenz.enqueue` orders them `runAt`, `id`,
  `idempotencyKey`, `createdBy`, `lane`, `priority`, `resource`,
  `correlationId`; `EnqueueRequest` starts with `idempotencyKey`,
  `runAt` and has neither `id` nor `createdBy`. The attributes of a
  cycle are written seven times as well.
- **Java has options types, Kotlin has not.** `core-java` declares
  `EnqueueOptions`, `CycleOptions` and `PlanOptions`, because a Java
  caller cannot name a parameter. Each repeats the list once more.
- **Names.** A task is cancelled with `cancel`, a cycle with
  `cancelCycle`; a limit is set with `setResourceLimit`, a block with
  `blockResource`; `resumeHeld` takes the id of a cycle, which its
  name does not say.

`PendenzJava` repeats every operation by hand, so each of these is
written twice.

ADR 0062 proposes the packages of the core. It moves types and changes
no signature. This decision changes signatures and moves no type that
ADR 0062 places; either can be accepted without the other.

### Measured before the decision

Counted on 2026-12-13 on `main` at `60df862`, in `Pendenz.kt` and
`PendenzJava.kt`, with `grep`.

- `Pendenz` has 46 public functions, 39 of them suspending, and 2
  public properties. Its nested `Builder` has 26 public functions.
  The file has 1 350 lines.
- By subject: enqueue 4, operations on a task 5, reads 3, schedules 1,
  cycles 12, recurrences 3, resources 9, execution timeouts 3, workers
  4, others 2 (`isRegistered`, `clockDifference`).
- `PendenzJava.kt` has 624 lines and 81 public functions.
- `Pendenz.enqueue` takes 10 parameters, or 11 with the connection;
  `startCycle` 8 or 9; `planCycle` 7 or 8.

Searched in the main sources of the other modules and the examples,
by the names of the operations: the operations on cycles and resources
are called in `core-java` (27 lines) and in the examples (6 lines),
and in no other module. `cancel` and `hold` have one caller each
there, both in `PendenzJava`.

In the tests of the repository, `cancel` is called with a text by
position four times: twice in Kotlin with one text
(`HandlerCycleEndToEndTest`), twice in Java, once with one text
(`RetentionByStatusFromJavaTest`) and once with two
(`HoldFromJavaTest`). The other callers name `actor` or `reason`.

Tried on 2026-12-13 in a prototype that was compiled, run and
deleted: an options class with a builder whose properties can be
assigned and whose setter functions have the same names; an
operation with the options as last parameter and a default, beside
an overload that takes a block on the builder. `enqueue(type,
payload)`, the call with a block, with a kept object and with a
connection each resolved to the function meant, and a test written in
Java built the options through the builder. Java also sees a getter
and a setter for each property of the builder.

A second prototype, the same day and deleted as well, for the
follow-ups of a handler: a function that takes a block on a builder
which starts with the lane and the priority of a context, beside an
overload that takes a `java.util.function.Consumer` of the builder.
A call without a block kept lane and priority, a block that set
another attribute kept them too, a block with `lane = null` left the
lane. The Kotlin calls resolved to the block, and a test written in
Java passed a lambda, `ctx.enqueue(type, o -> o.runAt(x))`.

Read from the code: `TaskContext.enqueue` has `lane` with the default
`this.lane` and `priority: Int?` with `null` for the priority of the
running task; `TaskContext.startCycle` takes `description`,
`priority`, `id` and `resource`. Both have `@JvmOverloads` for Java.

## Decision

The operations on cycles and on resources move behind two properties
of `Pendenz`. The optional attributes of an enqueue, of a cycle and of
a plan travel in one options type each, declared in the core and used
from Kotlin and Java alike; a Kotlin caller sets them in a block. One
rule orders the parameters of an operation.

### Cycles and resources behind a property

| Today | Proposed |
|---|---|
| `startCycle`, `planCycle`, `replanCycle` | `cycles.start`, `cycles.plan`, `cycles.replan` |
| `findCycle`, `cycleProgress` | `cycles.find`, `cycles.progress` |
| `pauseCycle`, `resumeCycle`, `cancelCycle` | `cycles.pause`, `cycles.resume`, `cycles.cancel` |
| `resumeHeld` | `cycles.resumeHeld` |
| `setCycleRecurrence`, `removeCycleRecurrence`, `cycleRecurrences` | `cycles.setRecurrence`, `cycles.removeRecurrence`, `cycles.recurrences` |
| `setResourceLimit`, `removeResourceLimit`, `resourceLimits` | `resources.setLimit`, `resources.removeLimit`, `resources.limits` |
| `setResourceRate`, `removeResourceRate`, `resourceRates` | `resources.setRate`, `resources.removeRate`, `resources.rates` |
| `blockResource`, `unblockResource`, `resourceBlocks` | `resources.block`, `resources.unblock`, `resources.blocks` |

- `Pendenz.cycles` is a `Cycles<ID>`, `Pendenz.resources` a
  `Resources`. Both are classes of the core with an internal
  constructor; an application gets them from its queue only.
- `Pendenz` keeps 22 functions: enqueue, the five operations on a
  task, `find`, `tasks`, `backlog`, `schedules`, the three for
  execution timeouts, the four for workers, `isRegistered` and
  `clockDifference`.
- The properties are always there. An operation whose table is not
  enabled throws the `IllegalStateException` it throws today, with the
  same message, when it is called.
- `PendenzJava` gets `cycles()` and `resources()`, which return the
  blocking counterparts `CyclesJava` and `ResourcesJava`.

### One options type for each list of attributes

- `EnqueueOptions<ID>`: `runAt`, `id`, `idempotencyKey`, `createdBy`,
  `lane`, `priority`, `resource`, `correlationId`.
- `CycleOptions<ID>`: `description`, `createdBy`, `priority`, `id`,
  `resource`, `correlationId`.
- `PlanOptions<ID>`: `startsAt`, `startsAfter`, `startsAfterEnd`,
  `description`, `createdBy`, `id`.

Each is a class of the core with a constructor of named parameters
that all have a default, and with `builder()` and `toBuilder()` after
the pattern of `TaskType` and `WorkerOptions`. The three classes of
`core-java` with these names are removed; Java uses those of the core.

The operations take the options as their last parameter, with a
default. Beside each stands an overload for Kotlin that takes a block
on the builder of the options type in that place, and passes what the
block built to the first:

```kotlin
pendenz.enqueue(sendInvoice, invoice)
pendenz.enqueue(sendInvoice, invoice) { runAt = tomorrow; idempotencyKey = "invoice-42" }
pendenz.enqueue(connection, sendInvoice, invoice) { lane = "tenant-7" }
pendenz.cycles.start(sendInvoice, CycleTasks.query(sql)) { description = "October invoices" }
pendenz.cycles.plan(sendReminder) { startsAfter = invoices }

val nightly = EnqueueOptions<Long>(lane = "nightly", priority = -1)    // kept and passed as a value
pendenz.enqueue(sendInvoice, invoice, nightly)
```

- The block form is what `Pendenz.create { ... }` is for the queue:
  the properties of the builder are set by name, and a call with one
  attribute is as long as with a named parameter today.
- Only the overload with the options object has a default, so
  `enqueue(type, payload)` resolves to one function.
- The block overloads are six: `enqueue` and `enqueue` with a
  connection, `cycles.start` and `cycles.plan` each with and without
  one. Each is one expression. They are marked `@JvmSynthetic`;
  Java passes the object.
- The builders of the three options types get properties that can be
  assigned, beside setter functions of the same names for Java. The
  accessors of the properties are marked `@JvmSynthetic`, so that a
  Java caller has one way to set a value. The builders of `TaskType`
  and `WorkerOptions` have setter functions only and stay so.

- `EnqueueRequest`, the element of `enqueueAll`, becomes `type`,
  `payload` and an `EnqueueOptions`. It gains `id` and `createdBy`
  that way. `enqueueAll(requests, createdBy)` keeps its own
  parameter for the whole batch: the creator of an element is the one
  in its options, else the one of the call, else that of
  `CallerDefaults`. Each task of a batch is built from a
  `NewTaskSpec` today, which has both fields (read, not tried).
- `replan` keeps its three parameters: it gives the whole plan, and a
  parameter that is left out removes the condition (ADR 0057).
- Inside the core the options are what `NewTaskSpec` and `CycleStart`
  are built from. A new attribute is then added in the options type,
  in the internal type and in the store's `NewTask` or `NewCycle`.

### The follow-ups of a handler

`TaskContext.enqueue` and `TaskContext.startCycle` take the same
builders, in a block:

```kotlin
ctx.enqueue(sendReminder, reminder)
ctx.enqueue(sendReminder, reminder) { runAt = inAWeek }
ctx.enqueue(auditEntry, entry) { lane = null }                 // leaves the lane of this task
ctx.startCycle(sendInvoice, CycleTasks.query(sql)) { description = "October invoices" }
```

- **The builder starts with what a follow-up inherits.** For
  `enqueue` that is the lane and the priority of the running task,
  for `startCycle` its priority. A block that does not name them
  keeps them, as a call without those parameters does today; a
  block reads them and may set another value.
- **There is no overload that takes a finished options object.** An
  `EnqueueOptions` built elsewhere has no lane and priority 0, and
  would drop what the follow-up inherits without a sign of it.
- **What a handler cannot set is refused.** `id`, `createdBy` and
  `correlationId` in the block of `enqueue`, `createdBy` and
  `correlationId` in that of `startCycle`, end the call with an
  `IllegalArgumentException` that names the attribute. Creator and
  correlation are inherited (ADR 0019), and a follow-up has no
  parameter for an id today; this decision adds none. The compiler
  refuses the three today; that is the price of one form.
- **Java** passes a lambda: an overload takes a
  `java.util.function.Consumer` of the builder,
  `ctx.enqueue(SEND_REMINDER, reminder, o -> o.runAt(inAWeek))`. The
  overloads `@JvmOverloads` generates today are removed.

### The order of parameters

An operation names, in this order:

1. what it acts on: an id, a task type, the name of a resource;
2. what the action needs: a reason, a value;
3. who acts: `actor`, last, and optional wherever an accepted ADR
   does not require it.

The one signature this changes is `cancel`:

| Today | Proposed |
|---|---|
| `cancel(id, actor = null, reason = null)` | `cancel(id, reason = null, actor = null)` |

`PendenzJava.cancel(id, actor, reason)` changes the same way.

Every caller that passes a text by position goes on compiling and
means something else: `cancel(id, "ops")` now records the text as the
reason, and `cancel(id, "ops", "duplicate")` records the two texts
the other way round. This holds for Kotlin and for Java, and nothing
of the compiler shows it. The changelog says so in an entry of its
own. In the repository the four calls in the tests named above change
with the signature.

### What stays as it is

- `resume(id, actor)` and `resumeHeld(cycleId, reason, actor)` require
  the actor (ADR 0054).
- `set...` takes a `TaskType`, which has to be registered, and
  `remove...` the name of a type: a row can outlive the type it was
  written for, and an operator has to be able to remove it.
- What an operation returns: `Boolean` for an operation on a row,
  `Unit` for `set...` and `block`, `Boolean` for `remove...` and
  `unblock`, `Int` for `resumeHeld`.
- What a follow-up inherits and when it is written (ADR 0019,
  ADR 0047). Only the form of the call changes.
- The `Builder` with its `enable...`, `register` and `cycleSource`
  functions, and how a feature is switched on.
- `callerDefaults`, `tables`, and the listener with its events.
- The operations on a task stay on `Pendenz` without a prefix:
  `cancel`, not `tasks.cancel`.
- The generated SQL functions and their parameters (ADR 0056).
- No operation is added: there is still no list of cycles.
- Where the new types live: with ADR 0062 accepted, `Cycles`,
  `CycleOptions` and `PlanOptions` are in `cycle`, `Resources` in
  `resource` and `EnqueueOptions` in the root package; without it,
  all five are in the root package.
- `PendenzJava` stays a mirror written by hand, now of three classes.

### Tests

- `cancel` with a reason and no actor, by position: the reason is in
  `status_reason`, the actor is that of `CallerDefaults`;
- `enqueue` with every attribute set through `EnqueueOptions`: the
  record has each of them; the same through the block, and through the
  builder from Java;
- `enqueue(type, payload)` without options compiles and stores the
  defaults of today;
- `enqueue` with a connection and a block: the task is in the
  caller's transaction and has the attributes of the block;
- `enqueueAll` with an id and a creator in the options of an element:
  the task has both;
- `enqueueAll` with a creator for the call and two elements, one with
  a creator of its own: each task has the creator that applies to it;
- `cancel` with reason and actor by position: each is in its column,
  from Kotlin and from Java;
- a follow-up without a block, and with a block that sets only
  `runAt`: it has the lane and the priority of its parent;
- a follow-up with `lane = null` in the block: it has no lane;
- a follow-up whose block sets `id`, `createdBy` or `correlationId`,
  one case each: the call throws and names the attribute, and no
  follow-up is written;
- `startCycle` from a handler with every attribute it may set, and
  with `createdBy` set: the cycle has the attributes; the second
  throws;
- a follow-up and a cycle from a handler written in Java, with a
  lambda;
- `cycles.start` and `cycles.plan` with every attribute of their
  options: the cycle record has each of them; the same through the
  block, and from Java through the builders;
- an operation of `cycles` on a queue without `enableCycles()`, and
  one of `resources` without the limit table: `IllegalStateException`
  with the message of today;
- every existing test of an operation that moves passes under its new
  name with no other change;
- Java: `cycles()` and `resources()` are called from a test written
  in Java, each operation once.

## Rejected alternatives

- **Extension functions in files of their own**, `suspend fun
  Pendenz<ID>.startCycle(...)` in `PendenzCycles.kt`. The file gets
  shorter and no caller changes. Not taken: the list a caller sees
  stays as long, the functions need internal access to what they
  extend, and Java sees them as static functions of a file class.
- **A facade per subject that the application constructs**,
  `Cycles(pendenz)`. Not taken: a second object to pass around for
  what the queue already owns.
- **Named parameters in one order, without options types.** The call
  in Kotlin stays as it is today. Not taken: the list is still written
  in every signature, the Java facade still needs its own types, and
  `enqueueAll` still has a second shape.
- **The follow-ups keep their parameters.** The compiler goes on
  refusing an id and a creator in a handler. Not taken: `enqueue`
  would have two forms, a block at the queue and named parameters in
  a handler, and the list of attributes would be written twice more.
- **The follow-ups take a finished options object as well.** Not
  taken: an object built without the context has no lane and
  priority 0, so the call would drop both inherited values
  silently.
- **The options object only, without the block.** Six functions
  fewer. Not taken: `enqueue(t, p, runAt = x)` would become
  `enqueue(t, p, EnqueueOptions(runAt = x))`, a longer call for the
  operation that is called most.
- **Operations on a task behind a property as well**, `tasks.cancel`.
  It is uniform. Not taken: `tasks(query)` is the read of today, and
  the five operations are what most callers of the operator API use.
- **A reason and an actor that cannot be confused**, as two small
  types instead of two strings. Not taken: every call gets longer for
  one signature that is changed once.
- **Leaving `cancel` and changing `hold` and `resumeHeld`.** The
  actor would come first everywhere. Not taken: two signatures change
  instead of one, and the generated functions `_hold` and `_cancel`
  take the reason in that place, after id and version, and no actor.

## Consequences

- Every caller of a cycle or resource operation changes its call, in
  Kotlin and in Java; every caller that passes an optional attribute
  to `enqueue`, `startCycle` or `planCycle` wraps it in the options.
  `enqueue(type, payload)` stays.
- `cancel` with a text by position changes its meaning without a
  compile error, in Kotlin and in Java, with one text and with two.
- A call with an attribute changes its form and not its length:
  `enqueue(t, p, runAt = x)` becomes `enqueue(t, p) { runAt = x }`.
- A handler changes its follow-ups from named parameters to a block,
  in Kotlin, and from positional parameters to a lambda, in Java.
  An id, a creator or a correlation id set there is refused when the
  handler runs, not when it is compiled.
- An operation that takes options exists twice in the core, with the
  object and with the block. A new operation with options adds both.
- `Pendenz.kt` loses the 24 functions of cycles and resources; the
  file of the class and its `Builder` stays the largest of the core.
- `core-java`, the examples and the documentation change where they
  call a moved operation; the main sources of the other modules call
  none. Tests of every module change where they call one.
- The API dumps of `core` and `core-java` change: 24 functions leave
  `Pendenz`, two classes, three options types and six block overloads
  are added to the core, three options types leave `core-java`.
- The schema, the stores and the dialect do not change.
- This decision does not change how a feature is switched on, what a
  `false` of an operation means, or that the blocking API is the Java
  facade. The stock-take of 2026-12-13 found each of them; they need
  decisions of their own.

## Decisions taken with the acceptance (2026-12-14)

All as proposed. Before the acceptance the maintainer had chosen the
block form of 3 and the proposal of 6 (2026-12-13).

1. The operations on cycles, with recurrences, and on resources move;
   those for execution timeouts stay on `Pendenz`.
2. The short names lose their suffix: `cycles.start`.
3. Options types in the core, shared with Java, set in a block from
   Kotlin.
4. An options type has a constructor with named parameters, a builder,
   and the block on that builder.
5. `EnqueueRequest` is type, payload and options.
6. The follow-ups of a handler take a block on a builder that starts
   with what is inherited, and refuse at run time what a handler
   cannot set.
7. Reason first: `cancel` changes.
8. `remove...` takes the name, a `String`.
9. The properties are always there; the operation throws when its
   table is missing.
10. The Java facade gets two more classes written by hand.
11. `enqueueAll` keeps `createdBy`, and an element's own creator comes
    first.
12. The accessors of the assignable properties are hidden from Java.

## Noted during implementation

Deviations from the text above, and what was decided without asking.

- **`EnqueueRequest` has the id type as a type parameter**:
  `EnqueueRequest<ID, P>`, and `enqueueAll` takes a
  `List<EnqueueRequest<ID, *>>`. The decision gives a request an
  `EnqueueOptions`, which carries an id, and does not name what that
  does to the type. ADR 0046 had rejected an id per request for this
  reason. Kotlin infers the id type where the request is built in the
  call of `enqueueAll`, also inside `map { ... }`; a list that is built
  before the call names it. In the repository three lists of the tests
  changed to `listOf<EnqueueRequest<Long, *>>(...)`, and the one of the
  Java test names it in its declaration. Not taken: an
  `EnqueueOptions<*>` in the request, which would let a request carry
  an id of another type than the table's.
- **The six block overloads are `inline`.** The block is then part of
  the calling function, and a value in it may come from a suspending
  call: two calls in the tests read
  `plan(type) { startsAfter = pendenz.finishedCycle() }`. Each calls
  only public API. The block of a follow-up is not inline; its
  function calls a private one.
- **A name of the caller with the name of an attribute.** Inside the
  block the attributes are properties of the builder. With a parameter
  or a local `val lane`, `{ lane = lane }` does not compile: the local
  name comes first and cannot be assigned; `{ this.lane = lane }` is
  the form. With a property `lane` of the surrounding class,
  `{ lane = lane }` compiles without a warning, assigns the builder's
  property to itself and sets nothing (tried with a probe that was not
  kept). The guide and the changelog say so. The rewrite of the call
  sites passed the options object in the ten calls where a value named
  an attribute.
- **The builders start from an instance.** `builder()` is
  `Builder(Options())`, the block overloads use
  `Options().toBuilder()`, and a follow-up starts from
  `EnqueueOptions(lane = lane, priority = priority)` of its context.
- **The setter functions take nullable values**, so that Java can
  write `o -> o.lane(null)` in a follow-up. The two-argument
  `PlanOptions.startsAfter(cycle, end)` of `core-java` has no
  counterpart: the builder has `startsAfter` and `startsAfterEnd`.
- **The options have a `toString` and no `equals`**, as
  `WorkerOptions` has neither; two instances with the same values are
  not equal.
- **What a handler cannot set is refused in `Chain`**, the internal
  class that builds follow-ups, with the messages
  `a follow-up cannot set <attribute>: ...; remove it from the call`
  and `a cycle started by a handler cannot set <attribute>: ...`. The
  exception is thrown by the call in the handler; a handler that does
  not catch it fails its attempt, and nothing of the attempt is
  written.
- **A follow-up and a cycle of a handler have three functions each**:
  without options, with the block, hidden from Java, and with a
  `Consumer` of the builder. A Kotlin lambda resolves to the block.
- **`Reporting` is a new internal class** of the root package. It
  holds what `Pendenz` had as private functions: running an operation
  in a transaction of the store or of the caller, delivering its
  events, and filling the caller's identity. `Pendenz` and `Cycles`
  share one instance.
- **`Resources` gets a function for the event of a block** instead of
  the listener, so that the package `resource` does not import from
  `listener`.
- **The guard against a call from a cycle's own source** names the
  operations `cycles.plan`, `cycles.replan` and `cycles.cancel` in its
  message; three tests assert that part of the text and changed with
  it.
- **Existing tests changed more than their names.** The calls with
  optional attributes took the block or the object, 306 calls in
  Kotlin, and the names of tests that began with an old operation name
  follow the new one. No assertion changed apart from the three above.
- **`enqueueAll` checks the creator of each request** against the
  marks reserved for schedules and recurrences, as it checks the one
  of the call.
- **Counter-check.** With the refusal switched off, the builders of
  the follow-ups started from the defaults, the id of a request
  dropped and the order of the creators reversed, twelve tests failed:
  the ten new ones for these rules and two that existed. The two tests
  for `cancel` by position failed against the old order.
- **Not changed.** Older ADRs keep the names of their time,
  `startCycle` and `setResourceLimit` among them; ADR 0046 has a note
  about the request. `PendenzJava` still has no `enqueueAllAsync`, and
  `CyclesJava` and `ResourcesJava` have no `*Async` methods, as the
  operations they mirror had none.

## Noted in the review of the implementation (2026-12-15)

Read against the decision: the functions of `Cycles` and `Resources`
are the ones `Pendenz` had, line by line, with `reported`,
`reportedIn` and the caller's identity taken from `Reporting`; the
event of a block is delivered after the commit as before. The options
reach `NewTaskSpec` and `CycleStart` in the order of their fields. A
follow-up and a cycle of a handler get the priority of the running
task from the builder where they got it from `priority ?:
parent.priority`. Each of the five commits with code compiles every
source set and passes `apiCheck` alone. Every test the decision lists
exists; the Java tests call each operation of `cycles()` and
`resources()`, the variants of `plan` and `replan` with a connection
excepted, which `start` with a connection stands for.

Found and fixed, in documents only:

- the roadmap of the README named `planCycle`, now `cycles.plan`;
- `docs/sql-recipes.md` named `cancel(id, actor, reason)`, now
  `cancel(id, reason, actor)`.

Found and not changed, the first excepted:

- **The changelog named operations by a name no release had.** The
  entries under "Added" of the unreleased version said `planCycle`,
  `replanCycle`, `setCycleRecurrence`, `setResourceRate`,
  `blockResource` and their companions, which were added after 0.5.0
  and renamed by this decision before a release. The table under
  "Changed" listed them as "Before". Of the renamed operations 0.5.0
  had `startCycle`, `setResourceLimit` and the others of ADR 0016 and
  ADR 0017. Changed the same day on the maintainer's word: the
  entries of the unreleased version name the operations as 0.6.0 has
  them, and the table keeps the rows whose old name 0.5.0 had, each
  checked against the tag `v0.5.0`. The entries for `cancel`, for the
  request of `enqueueAll`, for the options types of Java and for the
  follow-ups were rewritten the same way: 0.5.0 had
  `cancel(id, actor)`, no `EnqueueRequest`, no `PlanOptions` and no
  `TaskContext.startCycle`, so what this decision did to them is part
  of what the release adds, not a change.
- A Java caller writes the id type at the builder of an options type,
  `EnqueueOptions.<Long>builder()`, as the changelog says.
- `PendenzJava.cycles()` and `resources()` return a new object at
  every call; each holds one reference.

The general review of the diff (2026-12-15) found nothing in this
change.

## Amended by ADR 0070 (2026-12-19)

ADR 0070 gives every function a verb. The operations that read keep
their place and their parameters and change their names: `tasks`
becomes `readTasks`, `backlog` `readBacklog`, `schedules`
`readSchedules`, `executionTimeouts` `readExecutionTimeouts`,
`clockDifference` `measureClockDifference`, and on the services
`progress`, `recurrences`, `limits`, `rates` and `blocks` get `read`
in front. The types `Cycles` and `Resources` become `CycleService`
and `ResourceService`; the properties `pendenz.cycles` and
`pendenz.resources` and the operations that write keep their names.
ADR 0071 names a function with a builder as its receiver `configure`
where this decision said "a block".

Note of 2026-12-24: [ADR 0075](0075-the-list-of-cycles.md) adds the list
of cycles this decision left out, `cycles.read(CycleQuery)`.

Note of 2026-12-29: [ADR 0087](0087-the-pause-of-a-queue.md) adds a third
property beside `cycles` and `resources`: `pauses`, a `PauseService`.
