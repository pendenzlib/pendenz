# One status for a task that is held

- Status: accepted
- Date: 2026-12-02

## Context

Two statuses say that a task does not run until somebody acts:

| | `AWAITING_APPROVAL` | `QUARANTINED` |
|---|---|---|
| Written by | `enqueue`, when the `Approval` rule of the type says so (ADR 0018) | an operator's `quarantine`, a handler's `HandOverException` (ADR 0035), the pause of a cycle (ADR 0016) |
| Text in `last_error` | none | the reason: the operator's, the handler's, or `cycle paused` |
| Leaves by | `approve` to `PENDING` or `SCHEDULED` by its run time, `decline` or `cancel` to `CANCELLED` | `restart` to `PENDING` now, `complete`, `cancel`, the resume of a cycle to `PENDING` or `SCHEDULED` by its run time |
| `restart`, `complete`, `quarantine` | refused | `restart` and `complete` allowed |
| An occurrence of a schedule in it | holds its series (ADR 0033) | does not |

For the worker the two are the same: the claim takes `PENDING` rows
only, the promotion takes neither, and nothing happens to the row by
itself. They differ in what an operator may do next, and those
differences come from one rule: a task that awaits approval must not
run by any other way than the approval, because a restart "would
bypass the approval, and a quarantine would forget that one was due"
(ADR 0002, amended with ADR 0018). ADR 0052 takes the decision who may
do what out of the core. With it, the core has no reason to tell a
task that waits for an approval from a task that waits for anything
else.

What remains particular to approval, read from the code:

- `Approval.requires(createdBy, payload)` is asked wherever a task is
  inserted: `enqueue`, `enqueueAll`, a cycle from a list, a cycle from
  a query (with a null payload), a follow-up, an occurrence of a
  schedule, and a repeat enqueue that replaces a waiting task
  (ADR 0044).
- `approve` and `approveCycle` write `approved_by` and `approved_at`.
  No other operation writes them; a replacement clears them.
- `approveCycle` releases the awaiting tasks of the cycle's type in
  the cycle's lane in one statement, for an `ACTIVE` cycle.
- `decline` is a cancel with a reason, written to `last_error`.
  `cancel` takes no reason.
- The listener has `onAwaitingApproval`, `onApproved`, `onDeclined`
  and `onCycleApproved`; `pendenz-micrometer` counts them as
  `pendenz.tasks.approvals`.
- The resume of a cycle recognises the tasks its pause set aside by
  the text `cycle paused` in `last_error`, so that a task an operator
  quarantined for another reason stays where it is.

The statuses a type never uses are still part of what an application
meets: the enum, the generated `CHECK`, one column per status in the
cycle progress view, the documents. An application without an approval
rule never has a row in `AWAITING_APPROVAL`.

The statements for an existing table were measured for this ADR, ADR
0053 and ADR 0055 together; ADR 0053 has the numbers. Nothing else in
this draft was measured. What it says about today is read from the
code.

## Decision

`AWAITING_APPROVAL` and `QUARANTINED` become one status, `ON_HOLD`:
the task has not finished and does not run until it is resumed. Why a
task is held is a text in the row, given by whoever holds it. A task
type can say that its tasks are held when they are enqueued; what they
wait for, and who may resume them, is the application's.

### The status

| Status | Group | Meaning |
|---|---|---|
| `ON_HOLD` | held | Not finished; does not run until it is resumed |

`TaskStatus.Kind.WAITING_FOR_HUMAN` becomes `HELD`. While a task is
`ON_HOLD`, the error column holds the reason of the hold. No operation
replaces the reason of a held task: a task that is held cannot be held
again, and the pause of a cycle leaves it alone.

### Four ways into it

- **The rule of the type.** `Approval` becomes `Hold`:

  ```kotlin
  public fun interface Hold<in P : Any> {
      /** The reason to hold this task when it is enqueued, or null to let it run. */
      public fun reason(createdBy: String?, payload: P?): String?
  }
  ```

  with `Hold.NEVER`, the default, `Hold.always(reason)` and
  `Hold.rule { createdBy, payload -> ... }`. `TaskType.approval`
  becomes `TaskType.hold`, in the constructors, the factories and the
  builder (ADR 0041). The rule is asked wherever `Approval` is asked
  today; a task it holds is inserted as `ON_HOLD` with the reason in
  the error column. For a cycle from a query the payload is null, as
  today. A blank reason is refused with an `IllegalArgumentException`
  at the enqueue, and so is the reason `cycle paused`: the resume of a
  cycle gives back the tasks that carry it, and would release a task
  the rule holds without anybody resuming it.
- **An operator.** `hold(id, reason, actor)` replaces `quarantine`,
  from `PENDING` and `SCHEDULED`.
- **The handler.** `HandOverException` writes `ON_HOLD` with its
  reason, without asking the retry policy (ADR 0035).
- **The pause of a cycle**, with the reason `cycle paused`, for the
  tasks of the lane that are `PENDING` or `SCHEDULED`, as today.

### Three ways out of it

| Operation | To | Writes |
|---|---|---|
| `resume(id, actor)` | `PENDING`, or `SCHEDULED` when the run time lies ahead | the reason cleared; actor and time in the columns `resumedBy` and `resumedAt` |
| `complete(id, actor)` | `SUCCEEDED` | as today |
| `cancel(id, actor, reason)` | `CANCELLED` | the reason, when one is given, in the error column |

- `resume` replaces `approve`. It is the release of ADR 0031: the task
  keeps its run time. The actor is required, as for `approve`; the
  open decision 7 of ADR 0052 answers for both.
- `cancel` gains an optional reason and replaces `decline`. It takes
  the reason for every status it cancels from.
- `restart` no longer takes a held task. It runs a finished task again
  (ADR 0053); a held task is resumed. A held task whose run time lies
  ahead and that should run now is resumed and then given an earlier
  run time, with the recipe that postpones a task.
- A held task that was cancelled is finished and can be restarted
  (ADR 0053). It then runs without having been resumed, and the rule
  of its type is not asked again. Who may restart is the
  application's decision, as who may resume.
- The concepts `approvedBy` and `approvedAt` of the table mapping
  become `resumedBy` and `resumedAt`. A replacement (ADR 0044) clears
  them, as today.

In a cycle:

- `resumeCycle` moves a `PAUSED` cycle to `ACTIVE` and gives back the
  tasks held with the reason `cycle paused`, as today.
- `resumeHeld(cycleId, reason, actor)` replaces `approveCycle`: for an
  `ACTIVE` cycle it resumes every task of the lane that is held with
  exactly this reason, in one statement, and records the actor. It is
  `releaseLane` of today with the actor. Tasks of every type in the
  lane are covered when they carry the reason.
- A single `resume` of a task in a paused cycle lets that task run, as
  a single approval does today.

The generated functions follow: `_hold(id, version, reason)`,
`_resume(id, version, actor)` and `_cancel(id, version, reason)` with
a reason that may be NULL; `_approve`, `_decline` and `_quarantine`
go. `_resume` refuses a NULL actor and `_hold` a NULL reason, as their
predecessors do.

### Schedules

An occurrence that is `ON_HOLD` is open: while it is held, no further
occurrence of its series is inserted (ADR 0033). This is today's rule
for an occurrence that awaits approval. It is new for an occurrence an
operator held or a handler handed over: its series waits until the
occurrence is resumed, completed or cancelled, where today the next
occurrence runs. The worker therefore inserts no next occurrence with
a hand-over.

### What the listener hears

- `onHeld(id, type, reason)` replaces `onAwaitingApproval`: a task was
  inserted on hold, or a replacement put it on hold.
- `resume`, `hold` and `cancel` are operator moves and are reported by
  `onOperatorMove`, with the actor and the reason. `onApproved` and
  `onDeclined` go.
- `onCycleMoved` reports `resumeHeld` with the number of tasks;
  `onCycleApproved` goes. `CycleEvent.awaitingApproval` becomes
  `held`.
- `onHandedOver` stays.
- `Action` has `HOLD` in place of `QUARANTINE`, `RESUME`, and
  `RESUME_HELD` in place of `APPROVE_CYCLE`.
- `pendenz-micrometer`: `pendenz.tasks.approvals` goes. Tasks held at
  the enqueue are counted as `pendenz.tasks.held`; resumes, holds and
  cancels are in `pendenz.tasks.operator`, as the operator moves of
  today.

### What follows for readers of the schema

- The view `_needs_human` becomes `_on_hold`: the tasks with the
  status `ON_HOLD`, with the columns of today.
- The cycle progress view has one column `on_hold` in place of two.
- The MCP module answers an enqueue that was held with the status and
  the reason, and `ErrorText.REASONS` shows the text of a held task.

### What stays as it is

- What the worker does with a held task: nothing. The claim, the
  promotion and the lock expiry take no row in this status.
- The preview of a type (ADR 0020), computed at the enqueue.
- A repeat enqueue replaces a task only while it is `PENDING` or
  `SCHEDULED` (ADR 0044). A held task is not replaced; a replacement
  whose new payload the rule holds puts the task on hold. The
  statement of the replacement then writes the reason into the error
  column, over the error of an earlier attempt; a replacement the
  rule does not hold keeps that error, as today.
- The two guards of ADR 0018 that keep a task from getting around the
  rule of its type: `enqueue` takes only the registered instance of a
  type, and lanes that start with `cycle:` are reserved for
  `startCycle`.
- The reason `cycle paused` is not reserved for an operator. A task
  an operator holds with exactly this text in a cycle is given back
  by the resume of that cycle, as today. Only the rule of a type may
  not return it.
- A cycle with a held task is not `FINISHED`.
- `RETRY_PENDING` is treated as today wherever this ADR names
  `SCHEDULED`: an operator may hold such a task and the pause of a
  cycle holds it. ADR 0055 is about that status.
- The known limits of pausing (ADR 0016): a task of a paused cycle
  that was running is released or retried without consulting the
  cycle, and a task paused during its backoff loses the text of its
  last failure to the reason.
- The core has no column for what a task waits for beyond the text.
  An application that needs more, a kind of approval, a deadline, an
  approver, keeps it in columns of its own (principle 2).

### Tests

Unit tests of the model:

- `ON_HOLD` is neither active nor finished; from it a task may become
  `PENDING`, `SCHEDULED`, `SUCCEEDED` or `CANCELLED` and nothing else;
- `PENDING`, `SCHEDULED` and `RUNNING` may become `ON_HOLD`, and no
  other status may;
- `restartable` and `holdable` do not contain it; `completable` and
  `cancellable` do.

In-memory store, through the public API with `runPending`:

- a type with `Hold.always("second pair of eyes")`: an enqueued task
  is `ON_HOLD` with the reason, is not run, and `onHeld` was heard
  once; `resume` clears the reason, records the actor, and the task
  runs;
- a rule that holds one payload and not another; a rule that returns a
  blank reason, and one that returns `cycle paused`: the enqueue fails
  and no row exists;
- `resume` of a held task whose run time lies ahead: `SCHEDULED` with
  that run time;
- `hold` of a pending task with a reason, and of a held task: the
  second returns false and the first reason stays;
- `restart` of a held task: false; `complete` and `cancel` with a
  reason: `SUCCEEDED`, and `CANCELLED` with the reason; `restart` of
  the cancelled one: the task runs;
- a handler that throws `HandOverException`: `ON_HOLD` with its
  reason;
- a cycle whose type holds its tasks, paused and resumed: the tasks
  are still held with the reason of the rule; `resumeHeld` with that
  reason resumes them and returns their number; with another reason it
  returns 0;
- `resumeHeld` on a paused cycle: 0;
- an occurrence of a schedule that is held by the rule, by an operator
  and by its handler: no next occurrence while it is held, the next
  one after it was resumed and ran, and after it was cancelled;
- a follow-up and a replacement that the rule holds; the replacement
  of a task that failed once carries the reason and not the error.

Store contract, for both stores: an insert on hold stores the reason;
`resume` and the release of a lane by reason; the test of ADR 0031
over every operation and every status.

PostgreSQL: the generated table takes `ON_HOLD`; a cycle from a query
of a type that holds; the row the API leaves and the row the generated
function leaves are equal for `_hold`, `_resume` and `_cancel` with
and without a reason; the view `_on_hold`.

Java, in `core-java`: a type built with a `Hold` rule from a lambda,
`resume`, `hold`, `cancel` with a reason and `resumeHeld`.
Micrometer: a held enqueue counts in `pendenz.tasks.held`; the
backlog gauge has a series for `ON_HOLD`. MCP: the answer of an
enqueue that was held names the reason.

## Rejected alternatives

- **Keep both statuses.** Nothing changes for existing rows. Every
  application keeps a status for a function most types do not use,
  and the difference between the two, what an operator may do, is a
  rule about permissions that ADR 0052 takes out of the core.
- **A column for the kind of hold** beside the status, with values the
  library knows (`approval`, `operator`, `cycle`, `handler`) and
  values of the application. It would make "why" a value to filter on.
  It is a column more in the minimum schema (principle 8) for
  something the library itself needs in one place, the resume of a
  cycle, where the text serves today.
- **A rule that answers yes or no**, as `Approval` does, with no text
  for a task held at the enqueue. Then a held task of a cycle could
  only be told from the others by the absence of a text, and
  `resumeHeld` would have nothing to select by.
- **Pause without touching the tasks:** the tasks stay `PENDING` or
  `SCHEDULED`, and the claim skips the lanes of paused cycles. Pause
  and resume would change one row, and nothing would have to be
  recognised. Read from the claim statements, not measured: `dueGroups`
  and the plain claim would read past the paused rows at every poll of
  every worker for as long as the pause lasts, the claim would have to
  learn which cycles are paused, and the backlog and its age would
  count paused tasks as waiting for a worker.
- **`restart` takes a held task as well**, as it takes a quarantined
  one today. Two operations would then lead from `ON_HOLD` to running,
  differing only in the run time.
- **Keep `decline`** beside `cancel`. It is a cancel with a reason,
  and the reason is useful for every cancel.
- **A held occurrence does not hold its series.** The next occurrence
  would run as after a quarantine today. A type whose rule holds every
  occurrence would then collect one held task per fire time, which
  ADR 0033 decided against.
- **`WAITING` or `HELD` as the name.** `SCHEDULED` and `PENDING` wait
  as well; `ON_HOLD` says that somebody holds the task and somebody
  has to let it go.

## Consequences

- An application with an approval rule changes the rule to a `Hold`
  that returns a reason, calls `resume` in place of `approve`, and
  `cancel` with a reason in place of `decline`. With ADR 0052 it also
  checks itself who may resume.
- An operator can complete a task that was held before its first run,
  which `AWAITING_APPROVAL` did not allow, and can no longer restart a
  held task.
- An occurrence of a schedule that an operator holds or that its
  handler hands over stops its series until somebody acts. A handler
  that hands over a nightly task, and an application that reads
  `onHandedOver`, have to expect that; today the next night runs.
- The insert statements and the statement of a replacement gain the
  error column, for the reason of a task the rule holds. A custom
  dialect and a custom store change with them.
- A reason that does not fit the error column fails the enqueue at
  the caller with the error of the database. `PostgresSchemaCheck`
  (ADR 0051) does not know the reasons a rule returns and reports
  nothing.
- `cancel` followed by `restart` runs a task the rule of its type
  held, without a resume. The guide says so with the checks of
  ADR 0052.
- An existing table needs, before workers of this version start: its
  `AWAITING_APPROVAL` and `QUARANTINED` rows renamed to `ON_HOLD`, and
  the `CHECK` of the status column replaced, since the generated one
  refuses `ON_HOLD`. Until then an enqueue that is held and the pause
  of a cycle fail at the caller, and a hand-over is refused and goes
  the way of ADR 0048. The columns `approved_by` and `approved_at`
  need no change: the mapping names them for the new concepts. Views
  and functions are dropped and generated anew, since they are created
  without `OR REPLACE`: `_approve`, `_decline`, `_quarantine`, the
  `_cancel` with two arguments and the view `_needs_human` have no
  successor of the same name and stay until they are dropped. On a
  table without a `CHECK` on the status, a `_quarantine` left behind
  writes a status this version cannot read. Workers of the earlier
  version are stopped first.
- Going back to the earlier version needs a decision per held row,
  `AWAITING_APPROVAL` or `QUARANTINED`; the earlier version does not
  read `ON_HOLD`.
- `pendenz-micrometer`: the gauge `pendenz.tasks.backlog` has the
  status `ON_HOLD` in place of two, and `pendenz.tasks.operator` the
  actions `hold` and `resume` in place of `quarantine`. Dashboards on
  the old values lose their series.
- User interfaces and queries on the schema filter by `ON_HOLD` and
  read the reason where they filtered by two statuses.
- A Kotlin `when` over `TaskStatus` stops compiling.
- Public API. Removed: `TaskStatus.AWAITING_APPROVAL` and
  `QUARANTINED`, `Approval`, `TaskType.approval`, `approve`,
  `decline`, `quarantine`, `approveCycle`, `onAwaitingApproval`,
  `onApproved`, `onDeclined`, `onCycleApproved`, the values of
  `Action` named above, `TaskColumns.approvedBy` and `approvedAt`,
  `TaskSql.approve` and `approveLane`, `TaskStore.approve` and
  `approveLane`. Added: `TaskStatus.ON_HOLD`, `Hold`, `TaskType.hold`,
  `hold`, `resume`, `resumeHeld`, the reason of `cancel`, `onHeld`,
  the new values of `Action`, `resumedBy` and `resumedAt`, and their
  counterparts in `PendenzJava`. `NewTask` gains the reason. The API
  files of `core`, `core-java` and `micrometer` change.
- ADR 0002, 0016, 0018, 0031, 0033, 0035 and 0044 get a note that
  points here.
- Documents: the README and the concepts page ("Tasks and their
  status", "Approval and permissions", "Decisions a handler reports",
  "Recurring tasks"), the guide ("Read and steer from code", "Create
  the table" with the statements for an existing table), the SQL
  recipes for approving, pausing, setting aside and "What needs a
  human?", `agents.md`, `metrics.md`, `java.md`, the helpdesk and
  catalog examples, the changelog.

## Decisions taken with the acceptance (2026-12-06)

All as proposed.

1. `AWAITING_APPROVAL` and `QUARANTINED` become one status.
2. The names are `ON_HOLD`, `hold`, `resume`, `Hold` and `resumeHeld`.
3. The rule of the type returns the reason, or null.
4. `restart` refuses a held task; a held task is resumed.
5. `decline` is replaced by `cancel` with an optional reason.
6. `resumeHeld(cycleId, reason, actor)` resumes the tasks of every type
   in the lane that are held with this reason.
7. The columns for who resumed are kept and named `resumedBy` and
   `resumedAt` in the mapping.
8. A held occurrence of a schedule holds its series, whatever held it.
9. The listener has `onHeld`, and operator moves for the rest.
10. The view is `_on_hold`.
11. A rule that returns the reason `cycle paused` is refused at the
    enqueue, like a blank one.

## Noted during implementation

Deviation from the text:

- The default column names of the mapping are `resumed_by` and
  `resumed_at`, where the consequences say that `approved_by` and
  `approved_at` need no change. A table created by this version
  thereby names its columns after the concept. An existing table
  either renames the two columns or maps
  `TaskColumns(resumedBy = "approved_by", resumedAt = "approved_at")`;
  the guide shows both, and `PostgresSchemaCheck` reports the missing
  columns at startup when neither was done. Keeping the old defaults
  is a change of two default values in `TaskColumns`. The maintainer
  confirmed the default names on 2026-12-06. The guide's statements
  rename the two columns of an archive table as well: it takes the
  rows by position and works without, under the earlier names.

Decided without asking:

- `Hold.always(reason)` checks its reason when the rule is built, not
  at the first enqueue. A rule from a lambda is checked at every
  enqueue, since its reason may depend on the payload.
- `hold(id, reason)` refuses a blank reason with an
  `IllegalArgumentException`, as the rule of a type is refused. The
  generated `_hold` refuses NULL and takes any text.
- `cancel(id, actor, reason)`: without a reason the error column keeps
  its text, so a held task that is cancelled without one still says why
  it was held.
- `NewTask` has the parameter `reason` and requires it exactly when the
  status is `ON_HOLD`. A store therefore cannot be handed a held task
  without a reason.
- The seam of the stores: `TaskStore.resume` and
  `TaskStore.resumeLane(lane, reason, actor)` write the actor;
  `CycleStore.releaseLane` stays for `resumeCycle` and writes none,
  since the tasks a pause held were not resumed by a person one by one.
- A replacement (ADR 0044) writes the reason when the rule holds the
  new payload and leaves the error column otherwise, with
  `COALESCE(?, last_error)`.
- The operator move reported for `resume` computes its target from the
  run time read in the same transaction, before the update.
- `resumeHeld` reports `onCycleMoved` only when it resumed at least one
  task; the event carries `ACTIVE` as both statuses.
- `RETRY_PENDING` may become `ON_HOLD` and is in `holdable`, as it was
  in `quarantinable`, until ADR 0055 removes the status.
- `pendenz.tasks.held` carries the type and no reason: a rule may
  compute the reason from the payload, and tag values would grow with
  the data. It counts follow-ups and replacements that are held as
  well. The cycle counter names `resumeHeld` as `resume_held`.
- The MCP answer of a held enqueue has the field `reason` beside the
  note. `ErrorText.REASONS` shows the error column of every `ON_HOLD`
  task, which includes the reason a handler gave with
  `HandOverException`.
- The guide's statement for an existing table gives the rows that were
  `AWAITING_APPROVAL` the reason `awaiting approval`, since they had
  none and `resumeHeld` needs one to name them.
- The helpdesk example holds what the agent escalates with the reason
  `escalated by the agent`; its test resumes through
  `helpdesk_task_resume`.
- The longest status name `PostgresSchemaCheck` measures the status
  column with is now `RETRY_PENDING`.
- The events of follow-ups moved into a function of their own in
  `OutcomeWriter`, since the added condition took the method past the
  complexity limit of detekt.

Counter-check: with the reason not stored at the insert and the
replacement, the reason kept by `resume`, the series of a schedule
going on beside a held occurrence, and the reasons of a rule unchecked,
36 tests of the core fail.

Found and not changed:

- `ErrorText.REASONS` shows the error column of every `CANCELLED`
  task. A task cancelled without a reason after a failed attempt
  carries the text of that attempt there, as before this ADR.
- Entries of the unreleased changelog that were written for ADR 0035,
  0052 and 0053 keep the names `approve` and `quarantine`; the entry of
  this ADR says which names the release has.

## Noted in the review of the implementation (2026-12-06)

- Found and fixed: a test of the store contract still named
  `QUARANTINED` as the status of a hand-over.
- Left as it is: `ErrorText.REASONS` shows the error column of every
  `CANCELLED` task, noted above. A task cancelled without a reason
  after a failed attempt shows the agent the text of that attempt.

Found by the general review of the diff that followed, and fixed:

- The answer of an MCP enqueue tool put the error column of a held
  task into `reason` without asking `ErrorText`. A repeat with a taken
  key answers with the existing task, which an operator or its handler
  may have held meanwhile. The answer now shows what `ErrorText` shows.
- A reason of the hold rule that cannot be used, blank or `cycle
  paused`, was found for a cycle a handler starts only when the outcome
  was written. `TaskContext.startCycle` now asks the rule when it is
  called, so the attempt fails with the message of the rule; the rule
  is asked again when the tasks are inserted.
- Deviation from the text: such a reason is refused with an
  `IllegalStateException`, where the decision says
  `IllegalArgumentException`. The fault is the rule's and not the
  caller's; the MCP module reports an `IllegalArgumentException` of an
  enqueue to the agent as refused input. `Hold.always` and `hold(id,
  reason)` still refuse their argument with an
  `IllegalArgumentException`. Maintainer's decision in the review.
- `cancel` took a blank reason, which replaced the reason of a hold
  with an empty text. It refuses one as `hold` does. The generated
  `_cancel` takes any text, as `_hold` does.
- Tests: end-to-end tests without their labels got them, and the group
  `OtherWaysOut` of `HoldTest` is three groups named after the
  operations.

Counter-check: the six tests added or changed for these fixes fail
against the code before them.

Changed with ADR 0056 (2026-12-06): the reason of a hold and of a
cancel is in a column of its own, the status reason, and no longer in
the error column. A hold, a resume and a cancel leave the error column
as it is, so the limit named above, that a task held or paused during
its backoff loses the text of its last failure, no longer holds.
