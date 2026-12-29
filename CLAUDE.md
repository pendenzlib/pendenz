# Working rules for this repository

Pendenz is a Kotlin library for the JVM. The principles are in the README,
decisions in `docs/adr/`. Both are binding: whoever wants to deviate changes
the document first.

Internal material such as planning notes and task lists lives in `intern/`.
That folder is excluded via `.gitignore` and is never committed, not even
with `git add -f`. Versioned files never link to anything in it.

## Language

- Everything in the repository is written in English: code, comments, API
  docs, README, ADRs, commit messages and this file.
- Prose is factual: README, docs, KDoc, comments, ADRs and commit
  messages alike. Describe other projects, frameworks and code by what
  they do, without judging them ("magic", "legacy", "riddle"); a claim
  about them must be checkable. No rhetoric aimed at the reader, such as
  an emphasised "you" or "you did not ask for", and no sweeping claims
  about what users or applications get wrong.

## Before every change

1. Read the "Principles" section of the README. Every change must fit all
   nine principles, in particular: flexible with good defaults, the schema
   belongs to the user, no framework in the core, leaving costs nothing.
2. Read the ADRs that are affected. A fundamental decision without an ADR is
   not implemented; it is proposed as an ADR first.

## Code

- Explicit API mode: every public signature is a deliberate decision. When in
  doubt, `internal`.
- The core (`core`) depends only on coroutines, kotlinx-serialization, the
  SLF4J API and `javax.sql.DataSource`. No further dependency without an ADR.
- Constructor injection, no DI container. Handlers are registered as
  instances.
- Everything called from Java gets `@JvmStatic`, `@JvmOverloads` or a facade
  in `core-java`. Java usability is proven by tests written in Java, not
  claimed.
- No reflection, no annotation processing in the core.

### Names

The rules hold for every visibility. ADR 0070 (types and functions) and
ADR 0071 (properties, parameters and constants) give the lists and the
reasons, ADR 0082 the rules for nested types, files and first words, ADR
0088 those for fields and local values;
`NameRulesTest` checks what the source text shows exactly.

- A type name is a noun phrase in the singular. Its last word comes from
  one of the two lists of ADR 0070: what the type does (`Policy`,
  `Store`, `Runner`, `Check` ...) or what it holds (`Task`, `Options`,
  `Result`, `Table` ...). The words in front say of what and whose:
  `HoldOnEnqueueRule`, not `Hold`; `ValidatedTaskResult`, not
  `Produced`. An object without state that groups functions ends in
  `Utils`. An implementation carries the whole name of what it
  implements: `ExponentialBackoffRetryPolicy`.
- A nested type follows the same rules and is understood without its
  outer type: `WorkerPollState`, not `State`. Excepted are `Builder` and
  a variant that extends its outer type (`Retention.Keep`).
- A file has the name of one of its types. A function that belongs to no
  type stands in an object ending in `Utils`; the file of a `main` ends
  in `Main` or has the name of its type.
- A function begins with a verb that says what kind of call it is:
  `read` for the database, `get` for what is held already, `find` for
  what may be missing, `create` for a new object or SQL text, `resolve`
  for a value derived from the arguments. Five forms have no verb: the
  setters of a builder, the functions of a companion object that create
  the type (`of`) and are not private, conversions with `to`/`as`, callbacks with `on`, and
  `@Bean` functions. The verbs are listed in `NameRules.VERBS`; a new one
  is added there and to the table of ADR 0070. `Or` joins no two
  behaviours; the only `Or` is `...OrNull`.
- `names/<module>.txt` lists the types, functions and fields of a module.
  `./gradlew namesDump` writes it. Before a commit adds lines to it, they
  are read blind, as the skill `name-review` describes.
- A public yes/no begins with `is`. A point in time is a participle with
  `At`, `Until` or `Before`, or a noun with `Time`; a count ends in
  `Count`, `Size` or `Limit` or begins with `max`/`min`. No preposition
  or question word alone (`from`, `to`, `at`, `what`), no abbreviation
  (`transaction`, not `tx`; `exception`, not `e`).
- A field says of what it is, not only its role: `taskStore`,
  `workerOptions`, `failureLogLimiter`, not `store`, `options`,
  `limiter`. The words in front come from the type; two fields of one
  type say what tells them apart. A parameter of a function may be
  `store`.
- No participle and no adjective alone, for fields, parameters and local
  values: `deletedBlockCount`, `claimedTasks`, `isReplaced`, not
  `deleted`, `claimed`, `replaced`. The name agrees with the type.
- A field that holds a task type or its name is `taskType`, several are
  `taskTypes`; so is a function parameter that holds the name as a
  `String`. `type` stays where it is the type of the task itself, as in
  `TaskRecord` and `TaskContext`.
- A name outside the code follows the same rules in the form of its
  medium (ADR 0072, ADR 0073): a configuration key in kebab-case with
  the name of its option, a meter name with dots, a tool and a column
  in snake_case. A yes/no key or column has no `is`.
- A rename reaches strings, resources, Markdown, KDoc, test names and
  build descriptions only by hand: search for the old name in all of
  them.

### KDoc

- Every parameter of a primary constructor is described, whatever the
  visibility of the class: with `@property` when the property is visible
  outside the class, with `@param` otherwise. Every parameter of a public
  function is described, with `@param` or as a link `[name]` in a
  sentence. Excepted are overrides, setters of a builder other than
  `Pendenz.Builder`, `PendenzJava.Builder` and `PendenzMcp.Builder`, a
  function of the facade that links to its counterpart, and `transaction`
  in a store, which the interface describes once (ADR 0089).
- A description says what the name and the type do not: what the value is
  for, what null, zero or empty means, the unit and the bound, where the
  value comes from, the default. `the task store` for `taskStore:
  TaskStore` is none. `DocumentationRulesTest` finds one that is missing
  or empty. Before the commit, one that is unclear is found by the blind
  reading, one that is wrong by comparing each sentence with the code, both
  as the skill `name-review` describes.
- KDoc says what a caller needs to use the declaration: what it does, what
  it returns, when it refuses, the default. How it works inside belongs in a
  comment or in `docs/concepts.md`.
- The text is understood without opening an ADR. An ADR is named only where
  it explains more than the text, at most once per declaration or
  `@property`.
- Public declarations have KDoc. Excepted are overrides, `build()`, and
  builder setters and constants whose name says everything.
- An option names its default value and unit, not only the constant.
- An exception a caller can cause by its arguments or by the state of the
  queue has a `@throws`.
- A function of the Java facade says in one sentence what it does and links
  to its counterpart in `core`.
- Names of the API are links (`[Pendenz.readTasks]`), not backticks, wherever
  the module can see them: Dokka checks links only.
- Constructor properties are described with `@property`, not inline.
- A change in behaviour searches the KDoc for the old behaviour, as a rename
  searches for the old name. After a rename, the sentences around the
  changed links are read again.

## Tests

Principle: every change in behaviour comes with a test. Tests exercise
behaviour through the public API, not implementation. No test compares SQL
text, no test checks a getter.

### Naming

- A test name has three parts separated by ` - `: what is tested, the
  situation, the expected outcome.
  `enqueue - run time in the future - stores the task as SCHEDULED`.
- The first part names an operation or behaviour (`enqueue`, `claim`,
  `retry policy`). The second part is the condition. The third part is a
  concrete state, value or exception, not "works" or "is correct".
- Kotlin test names are written in backticks, lower case, no `test` prefix.
- Java test names use the same three parts in camelCase, separated by
  underscores: `transitions_pendingTask_mayBecomeRunning`.
- Names must fit the 120 character line limit; be terse rather than wrap.

### Grouping

- Guiding question: *if I change this behaviour, which tests do I have to
  read?* Tests are grouped by the contract of one operation or behaviour
  area, so that everything that changes together is read together.
- Groups are `@Nested inner class`es in PascalCase, named after an
  operation (`Enqueue`, `Claim`) or a behaviour area (`Retry`, `Scheduling`,
  `OperatorInterventions`). Never after a judgement: no `EdgeCases`, `Misc`,
  `Other`. An edge case is a situation and belongs in the second part of the
  name, right next to the happy path of the same operation.
- Rules that span the whole unit, such as an invariant over all status
  values, stay at the top level of the test class.
- A second nesting level is the exception, used only when one group grows
  too large to read, and then split by situation type (`HappyPath`,
  `Failures`).
- `@BeforeEach` sets up infrastructure only: table, worker, scope. Business
  preconditions belong in the Arrange block of the test that needs them.

### Arrange, Act, Assert

- Every test body has three blocks in this order, separated by blank lines,
  with exactly one Act.
- Blocks with more than one statement are labelled `// Arrange`, `// Act`,
  `// Assert`. Single-statement blocks may omit the label. End-to-end tests
  always carry the labels.
- Act is the trigger whose effect is asserted. Enqueuing and starting the
  worker are Act.
- Waiting with Awaitility is Assert: it states the expected state and gives
  it time to arrive.

### Layout

- Unit tests sit next to the class and are named `<Class>Test`.
- Tests that go through database and worker are named `<Topic>EndToEndTest`.
- Test helpers live under `testing/` in the test source tree, never in main
  code. Helpers that other modules' tests need, such as the PostgreSQL
  helper, live in `core/src/testFixtures`, same package, not published.
- Tests of the Java facade are written in Java under
  `core-java/src/test/java`. They are compile-time proof that the API is
  usable from Java; Kotlin tests cannot provide that.

### Database

- Tests run against a real PostgreSQL: Testcontainers when Docker is
  available, embedded PostgreSQL otherwise (ADR 0004). Never H2.
- Every test gets its own freshly created table via
  `PostgresDatabase.createTable()`. No shared tables, no cleanup between
  tests; tests are therefore independent and can run in parallel.
- Changing rows with SQL inside a test is welcome when that is what the test
  checks, for example a restart or a cancellation by an operator.

### Concurrency and time

- Wait for state, not for time: Awaitility `await atMost ... untilAsserted`.
  A `delay` or `Thread.sleep` to wait for success is a bug.
- A fixed `delay` is allowed only to show that something did *not* happen,
  and then carries a comment saying so.
- Coroutine tests write `runBlocking<Unit> { ... }`. JUnit silently ignores
  test methods that return a value, and `runBlocking` without the type
  argument returns the last expression.
- Time-dependent logic takes a `Clock` or short intervals through the
  options, never sleeps in the test.
- No uncontrolled randomness: jitter 0 in tests, or `Random(seed)`.

### Style

- One test checks one behaviour. Several assertions are fine when they show
  the same behaviour from different sides.
- AssertJ for all assertions. Inside loops use `describedAs`, so the failure
  message names the case that broke.
- Fakes over mocks. MockK only for third-party interfaces without a fake,
  never for our own classes.
- Test data has meaningful values (`Greeting("Ada")`), no `foo`, no `test1`.
- Parameterised tests for rules that hold for many values, for example
  across all status values.

### When a test flakes

- Do not rerun, do not comment out. Find the cause: almost always a wait on
  time where a wait on state belongs, or shared state.
- The upper bound for `atMost` is 10 seconds. Needing more points to a
  design problem in the test or in the code.

## Quality

- `./gradlew build` is green after every commit: ktlint, detekt, tests,
  `apiCheck`. Run it before committing; only a change to Markdown alone
  may skip it.
- Changes to `*/api/*.api` are intentional and explained in the commit.
- Warnings are errors (`allWarningsAsErrors`). No suppression without a
  justification in the code.
- The entries under "Unreleased" in `CHANGELOG.md` describe the final
  state against the last release. A change that renames or alters
  something an earlier entry of this version names rewrites that entry
  as well.

## Commits

- Conventional Commits: `feat:`, `fix:`, `docs:`, `refactor:`, `test:`,
  `build:`, `chore:`. The scope is the module, e.g. `feat(core): ...`.
- Small, traceable commits. One commit, one intention.
- The Co-Authored-By line for AI involvement stays.
- AI tools commit locally and only on request. They never push, never add
  remotes and never open pull requests. Publishing is the human's decision
  alone.

## What does not belong in the core

- No AI features, no model client.
- No dashboard, no server process, no workflow engine.
- No Spring, no Ktor, no other framework. Adapters are separate modules.
