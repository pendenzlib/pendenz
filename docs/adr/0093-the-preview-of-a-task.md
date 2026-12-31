# The preview of a task

- Status: proposed
- Date: 2026-12-31

## Context

A task type can carry a function that describes one of its tasks in a
sentence ([ADR 0020](0020-results-validation-provenance-preview.md)):

```kotlin
val refundType = TaskType.withJsonPayload<Refund>(
    "refund",
    preview = { "Refund ${it.amount} EUR to customer ${it.customer}" },
)
```

The function gets the payload and nothing else. `enqueue` calls it and
stores the text in the column `preview`, for the operator who decides about
a held task. No statement of the library reads the column to decide
anything: it is written, returned in `TaskRecord` and selected by the view
`_on_hold`. `pendenz-mcp` shows it to an agent and adds a tool
`preview_<type>` ([ADR 0021](0021-mcp-module.md),
[ADR 0090](0090-what-an-agent-reads-of-a-task.md)).

The text says nothing the row does not hold already, because it is computed
from the payload in the same row. As a copy it has three limits:

- it does not follow a payload that SQL changes, and SQL is a supported way
  to change a task (principle 3);
- it is empty for the tasks of a cycle from a query and for a task that SQL
  inserted, since the function runs in the JVM;
- its column is part of every task table, also of an application that holds
  no task and describes none.

An application can store such a text without the library. The table is its
own (principle 2), a payload mapping writes any column it declares
([ADR 0013](0013-payload-columns.md)), and a view can build the text from
the payload.

### Measured before the decision

On 2026-12-31 at commit `b02b9096`, against PostgreSQL 17.11 through the
test helper of ADR 0004, in a throwaway test. The library was unchanged.
Each step was run once; times were not measured.

What the column does today:

| Step | Seen |
|---|---|
| `enqueue` with 120 EUR | `Refund 120 EUR to customer 42` |
| SQL sets the amount in the payload to 900 | the preview still says 120 |
| a cycle from a query with three rows | three tasks, none with a preview |

What an application can use instead:

| Step | Seen |
|---|---|
| a view with `payload ->> 'amount'` in its text, after the same change | 900, and a text for each task of the cycle |
| a `PayloadMapping` with the columns `payload` and `summary` | the text is in `summary` after `enqueue` |
| a repeat that replaces the waiting task ([ADR 0044](0044-repeat-enqueue-replaces-a-waiting-task.md)) | `summary` has the new text |
| a cycle whose query selects both columns | each task has its text |
| the same mapping on the in-memory store | the text is in `TaskRecord.payload` |

What removing the column from an existing table meets:

| Step | Seen |
|---|---|
| `DROP COLUMN preview` while the view `_on_hold` exists | refused: other objects depend on it |
| `CREATE OR REPLACE VIEW` without the column | refused: `cannot drop columns from view` |
| `DROP COLUMN` after `DROP VIEW` | works |
| the column dropped in the task table and not in the archive table, then the `INSERT ... SELECT *` of `Retention.archive` | no error; the JSON of the payload is in `preview` of the archived row, and its `payload` is null |
| the column dropped in both | the row is archived as it was |

## Decision

The library no longer computes, stores or shows a preview. An application
that wants a text for its tasks builds it from the payload, in a view, in
its own code or in a payload column. This replaces the parts of ADR 0020
about the preview; results, validation and provenance stay.

### What is removed

- `TaskType.preview`, with its parameter in the constructors and factories
  and its setter on the builder.
- `TaskRecord.preview`, `NewTask.preview` and `TaskColumnMapping.preview`,
  with their setters.
- The column `preview` in the generated table and in the view `_on_hold`,
  and in every statement of the PostgreSQL dialect.
- In `pendenz-mcp`: the tool `preview_<type>`, and the field `preview` in
  the answers of the enqueue tools, `get_task` and `list_tasks`.

### What an application does instead

The guide describes three ways, and `docs/sql-recipes.md` has the view:

- **A view** builds the text in SQL from the payload. It follows a changed
  payload and covers cycles from a query. It needs a payload SQL can read.
- **The application's own code** builds it when it shows the task:
  `TaskType.decode` gives the payload of a `TaskRecord`.
- **A payload column** holds it. A `PayloadMapping` declares the column
  beside those of the payload and writes the text in `toColumnValues`; the
  payload class does not know it. The text is stored at the enqueue, as the
  preview is today, and does not follow a payload that SQL changes.

The guide also says what does not serve:

- A field of the payload class is written by the caller. For a task an
  agent enqueues, the operator would read what the agent says about the
  task, not what the application computes from it.
- The reason of a hold is one text for many tasks.
  `cycles.resumeHeldTasks` selects by it, and a resume clears it
  ([ADR 0054](0054-one-status-for-a-task-that-is-held.md),
  [ADR 0056](0056-the-reason-for-the-status-of-a-task.md)).

### An input the preview refuses

A preview that throws an `IllegalArgumentException` refuses the enqueue
today, and an agent reads its message. The hold rule goes on doing that. A
payload class can check its values in `init`; an enqueue tool then answers
that the payload does not fit, with the message.

### An existing table

A worker of the new version does not name the column. A table that still
has it works: the column is nullable, and nothing writes it. An application
has three choices, described in `docs/upgrading.md`:

- leave the column;
- drop it. The view `_on_hold` is dropped first and created again from the
  generated DDL. With `Retention.archive` the archive table loses the column
  in the same transaction, since rows are archived by position;
- keep filling it, by declaring `preview` as a payload column of its own.
  The name is free once the queue has no column of that name.

Workers of the earlier version write the column. They are stopped before it
is dropped.

### What stays as it is

- `result`, `provenance` and `status_reason`, their columns and their
  filters in `pendenz-mcp`.
- `tool(...)` and `readableType(...)`, and the rule of ADR 0090 that a type
  has to be named before an agent reads the result of its tasks.
- The hold rule, which gets creator and payload.
- An archive table with other columns than the task table takes rows by
  position without an error where the types allow it. That holds for every
  column and is not changed here.

### Tests

- Generated DDL, PostgreSQL: a table and its views created from it; a task
  held by its rule is listed in `_on_hold` with its reason.
- A table that still has a nullable column `preview`, PostgreSQL: a task is
  enqueued, held, resumed and run to `SUCCEEDED`, the column stays null, and
  the schema check reports nothing.
- The same table with an archive table that has the column too: the archived
  row has its payload in `payload`.
- The statements of `docs/upgrading.md`, read from the page and run on a
  table with the column, its views and an archive table: afterwards neither
  table has the column, and a task that ends is archived with its payload.
- A payload column named `preview`, both stores: the text is in the payload
  of the record after an enqueue and after a replacement.
- The view of the recipe, read from the page: its text follows a payload
  that SQL changed.
- `pendenz-mcp`: two types give two enqueue tools, `get_task` and
  `list_tasks`, and no other; none of the answers has a field `preview`; a
  payload whose class refuses it in `init` is an error with the message, and
  no task is written.
- The Java facade: a task type is built without a preview, and a mapping
  with a text column is written in Java.

The tests of the preview itself are removed. Those that use the column for
another purpose, such as the one for a missing column in the schema check,
take another column.

## Rejected alternatives

- **Keep it.** An application that holds tasks gets a text for the operator
  with one line of code, also for a payload that SQL cannot read. The price
  is a column in every task table and a copy with the limits above, for
  something the application can store in its own column.
- **Keep the function and compute the text on read**, without the column.
  `TaskRecord` would have to know its type, and a task whose type this queue
  does not register or whose payload cannot be decoded has no text. Screens
  on SQL would not see it, which is why ADR 0020 rejected it.
- **An optional column.** Statements, views and the schema check would each
  need a second form; [ADR 0092](0092-the-last-operation-on-a-task.md)
  names the same reason. No column of the task table is optional today.
- **A generated column** in the DDL, `GENERATED ALWAYS AS (...)`. It would
  follow the payload, but the expression is SQL the library does not know.
  An application may add one to its table. With `Retention.archive`, how the
  archive table takes it has to be tried first; that was not measured.
- **Keep the preview in `pendenz-mcp` alone**, as a function given to
  `tool(...)` and `readableType(...)` and computed from the stored payload.
  An agent would go on telling its tasks apart by a text. The module would
  then decode payloads on every read, and needs a rule for a payload it
  cannot decode, a function that throws, and a list of a hundred tasks. It
  can be added later without a break, when an application needs it.

## Consequences

- The task table has 24 columns of the queue instead of 25, and one concept
  less to map.
- An operator who reads the table or `_on_hold` sees the payload only where
  the application gives them a view, or declares a column.
- For an encrypted payload the text in clear needs a payload column, which
  the application then fills deliberately. A view cannot build it.
- An agent has less to tell its tasks apart: `list_tasks` shows id, type,
  status and creation time. It can give a `correlationId` when it enqueues
  and filter by it; `get_task` shows it. A preview before the enqueue is
  gone; the agent has the arguments it is about to send.
- An application whose preview refuses input moves that check to the payload
  class or the hold rule. Without it, the input is accepted.
- Breaking for callers: the properties, parameters and setters named above.
  Positional calls of the constructors and factories of `TaskType` that pass
  an argument after the preview change; the compiler reports them, except
  where a caller passed `null` at that place.
- Breaking for a store or a dialect of an application: `NewTask` and
  `TaskRecord` have no `preview`, and the insert and the replacement bind one
  value less.
- An application that drops the column in its task table and forgets the
  archive table gets archived rows with the payload in the wrong column and
  no error, as measured. `docs/upgrading.md` puts the statements for both
  tables together.
- Every enqueue writes one value less. The effect on its duration was not
  measured and is not a reason for this decision.
- Documents: `README.md`, `docs/concepts.md`, `docs/guide.md`,
  `docs/agents.md`, `docs/sql-recipes.md`, `docs/upgrading.md` and the
  changelog; notes in ADR 0020, ADR 0021, ADR 0044, ADR 0054 and ADR 0090.
  The helpdesk example loses its two previews.

## Open decisions

Each with the proposal this draft follows.

1. **Whether the preview goes.** Remove function and column (proposed), or
   keep both.
2. **What an agent sees.** Nothing in place of the preview (proposed); a
   function on `tool(...)` and `readableType(...)`, computed on read; or
   `correlationId` in the answers of `list_tasks` as well, so that an agent
   can tell its tasks apart by a value it chose.
3. **The column of an existing table.** The application decides, and leaving
   it is supported (proposed), or the upgrade asks for it to be dropped.
4. **What the helpdesk example shows.** A view that builds the text for the
   operator (proposed), a payload column, or no text at all.
