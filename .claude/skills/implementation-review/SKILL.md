---
name: implementation-review
description: Review the implementation of an ADR or another finished change of this repository against its decision and against eleven fixed criteria - completeness, correctness, concurrency, failure paths, performance, resources, security, maintainability, names, API and Java use, tests. Use when asked to review, check or look through an implementation, a branch or a set of commits. Complements the general code review for bugs; it adds what only this project's ADRs and conventions say.
---

# Reviewing an implementation

For a change that is implemented and committed: usually the commits of
one ADR on its topic branch. The review reads the diff, the code
around it and the ADR, reports findings, and fixes only what the
maintainer asks for.

A general review for bugs in the diff is a different tool. This review
asks what that one cannot know: whether the code does what the ADR
decided, and whether it holds where this library has failed before.

## 1. Read

1. The ADR, including "Noted during implementation".
2. The whole diff of the change, `git diff <base>...<branch>`, and
   each commit by itself: a commit in the middle must compile and
   pass the API check alone.
3. The code the diff calls and the code that calls the diff. A finding
   names a line that was read, not one that was assumed.

## 2. The criteria

Each criterion is answered, also when the answer is "nothing found".

**Completeness**
- Every rule in the ADR's decision has code and a test. Every test the
  ADR lists exists.
- Documentation, the ADR index, the changelog and the notes in older
  ADRs follow the change (the list in `adr-implement`, section 7).
- Every module the change reaches has it: Java facade, Micrometer,
  Spring properties with their metadata.

**Correctness**
- The behaviour matches the ADR's text sentence by sentence; a
  difference is a bug or a missing note under "Noted during
  implementation".
- The rule itself is questioned, not only its implementation: for each
  rule, look for a concrete case in which the rule, followed to the
  letter, gives the wrong result. A rule that was added during the
  implementation is checked on every path that reaches it, not only on
  the one it was written for.
- Both directions: what the change misses, and what it refuses or
  reports that worked before. An application that ran and no longer
  starts, or a value that fits and is reported, weighs more than a
  case the change overlooks.
- Bounds: the value at the bound, one below, one above.
- Time comes from the injected `Clock`; where wall time is used, the
  code says why.

**Concurrency**
- Two workers on the same row at the same moment: who waits, who
  skips, can they deadlock?
- State a worker keeps between polls: who reads and writes it, from
  which coroutine?
- Cancellation: a transaction that has started runs to its end, and a
  worker that is stopping does not start the next one.
- A version check protects only against writes that raise the version;
  the heartbeat does not.

**Failure paths**
- For every call into the store: what happens when it throws with an
  answer of the database, without one, and wrapped by a store or
  `ConnectionProvider` of an application? Causes are searched through
  the chain, not only at the top.
- No path ends without a trace: an exception is thrown, logged, or
  reported to the listener.
- `runPending` returns or throws; it does not hide a failure behind a
  normal return.
- A `CancellationException` of the worker's own scope is rethrown;
  another scope's is a failure.

**Performance**
- Statements and round trips per poll on the path without a fault,
  compared with before.
- Rows read and locked per statement: a read that needs one row asks
  for one.
- A new or changed statement has a plan test, or uses an index a plan
  test already covers (ADR 0028).

**Resources**
- Connections held at once, and for how long; row locks held over a
  wait.
- Memory that grows with the data: every collection kept between polls
  has a bound or a time after which entries leave.
- Log volume while a fault lasts: entries per poll interval and per
  row, and at which level. Stack traces not more often than the fault
  is news.

**Security**
- Identifiers that reach SQL text go through `SqlIdentifierQuoter`; values
  are bound.
- What an exception, a log entry or a listener event quotes from a
  row: the database's messages can carry column values, and the KDoc
  says so where they are passed on.
- The core checks no permission (ADR 0052): an operation an actor can
  trigger records the actor, and the documentation says that the
  application decides who may call it. A new operator move has a
  `QueueOperation` of its own or names the one it uses.
- What an agent sees through `pendenz-mcp` does not tell it of tasks
  that are not its own.

**Maintainability**
- A class or function split for a detekt limit is split along a
  responsibility, and its name says which.
- No suppression without a reason in the code.
- Helpers of tests that exist twice or more in different modules: say
  so; moving them to the test fixtures is the maintainer's choice.
- KDoc states the contract, comments state the reason; neither
  repeats the code.
- New and changed KDoc follows the section "KDoc" of CLAUDE.md. Read
  it as a caller who has neither the code nor the ADR: is it
  understood, does an option name its default value and unit, does an
  exception the caller can cause have a `@throws`?
- The descriptions of the parameters the change adds or changes were read
  blind, or are now, as the skill `name-review` describes (ADR 0089).
- Each statement of that KDoc was compared with the code by a reader of its
  own, or is now, as the same section describes. The KDoc of
  declarations the diff does not touch is searched for the behaviour
  the change replaces.

**Names** (ADR 0070 to ADR 0073, ADR 0082, ADR 0088)
- The lines the change adds to `*/names/*.txt` were read blind, or are
  read now, as `name-review` describes under "Reading blind". What the
  reader marked was renamed, or a commit message or the ADR says why it
  stays.
- For every type and function the change adds or renames: does the
  name say of what and whose to a reader who sees it alone? Which word
  could be left out? Is the last word of a type true of it, and is it
  on one of the two lists? Does a function begin with a verb of the
  table, with the meaning the table gives it?
- Fields and local values: does the name say of what the value is, and
  not only its role or that something was done to it (ADR 0088)? Does the
  name agree with the declared type? Local values are in no list, so they
  are read in the diff.
- Properties, parameters and constants: the form for their kind of
  value (`is...`, `...At`, `...Time`, `...Count`), no preposition or
  question word alone, no abbreviation, the fixed words (`taskType`,
  `create`, `resolve`, `run`) with their one meaning.
- Configuration keys, meters, tag keys, MCP tools (ADR 0072), columns,
  views and generated functions (ADR 0073): the same questions, in the
  form of the medium.
- A renamed name is searched in strings, resources, Markdown, KDoc,
  test names and build descriptions, and in
  `compatibility/src/kotlin-floor/Consumer.kt`, which no IDE indexes.
- `NameRulesTest` passes; it checks only what the text shows exactly.

**API and Java use**
- Every change in `*/api/*.api` is intended and named in a commit
  message. Nothing public that could be `internal`.
- A new default parameter on a published function breaks its
  synthetic `$default` signature; an overload does not.
- What is called from Java has `@JvmStatic`, `@JvmOverloads` or a
  facade, and a test written in Java.

**Tests**
- The conventions of CLAUDE.md: names in three parts, groups by
  operation, Arrange/Act/Assert with one Act, a fresh table per test.
- Waiting for state with Awaitility, never a sleep for success. A test
  that reads a listener event or a meter after a status waits for the
  event too.
- A fixed delay only to show that something did not happen, with a
  comment.
- Were the new tests run against the old behaviour? If the
  implementation did not report a counter-check, run it for the tests
  that carry the change.

## 3. Verify before reporting

A finding is confirmed before it is reported: by a line in the code,
by a test written for it, or by running the case. What could not be
confirmed is reported as a suspicion and marked as such. A finding that
turns out to be wrong during the review is dropped, not softened.

## 4. Report

Findings in the order of their weight:

1. bugs: behaviour that differs from the ADR or loses, repeats or
   hides work;
2. gaps: a rule without a test, a document that was not followed up;
3. costs: statements, locks, memory or log volume that can be
   lowered;
4. what was checked and left as it is, with the reason.

Each finding names the file and line, what happens, and the proposed
fix. The report ends with the criteria that produced nothing.

## 5. After this review

This review reads the code as someone who knows the decision, and when
its author runs it, as someone who knows the code. Both carry the same
assumptions. A general review of the diff by readers who know neither
(`/code-review`) follows it as a step of its own; the report says so
and does not call the change reviewed before that has run. Twice it
found what this review had not: a rule that was implemented and tested
as worded, and whose wording did not cover every case.

## 6. Fixes

Fixes follow the maintainer's choice. Code and its tests in one commit
when their changes share files, documents in another. The ADR gets a
section "Noted in the review of the implementation (date)" with what
was found, what was fixed and what was left. `./gradlew build` is green
before each commit.

### Sort a finding before proposing its fix

A finding is not yet a task. The report puts each one, from this
review and from the general review after it, into one of three kinds
and proposes accordingly:

1. **A fault in what was decided**: the code does not do what the ADR
   says. It is fixed.
2. **A gap in the decision**: the ADR does not say what should happen,
   for example what the in-memory store promises when several threads
   call it. The maintainer decides first; the fix follows the
   decision, and the ADR records it.
3. **Use outside the contract**: code of an application that does
   what the documentation rules out, or could rule out. The limit is
   documented, or the call is refused with an error. It is not made to
   work.

### A fix that adds a mechanism is a decision

A fix that adds state, a mark, a lock or a wait is a change of the
design, not a repair. Before it is written, it gets the questions of
`adr-review`, section 3: who else reads and writes this state, on
which paths, and what happens on each of them when the new mechanism
is in the way or fails halfway. A fix that closes only the reported
sequence opens the next one.

Where the database gives a guarantee through a transaction or a row
lock, the in-memory store gets one lock over the whole operation or a
documented limit. Single effects of a database lock are not rebuilt
there one by one.

### When a fix breeds the next finding

A review of the fixes is asked of the general review like the first
one. When it reports a finding that exists only because of the
previous fix, the report says so first, and the first proposal is to
take that fix back and look for a smaller one, or for a limit to
document. A second patch in the same direction is the last option, not
the next step.

A review of code that runs concurrently rarely comes back empty. The
aim is no finding of the first kind; findings of the third kind end as
documented limits, in the ADR and in the KDoc of what they limit.
