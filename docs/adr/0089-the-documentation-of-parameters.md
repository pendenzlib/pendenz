# The documentation of parameters

- Status: accepted
- Date: 2026-12-29

## Context

`CLAUDE.md` has rules for KDoc. Those for parameters decide the form and
not whether there is a text: constructor properties are described with
`@property` and not inline, an option names its default and its unit. No
rule says that a parameter is described. The rule that public declarations
have KDoc is met by a sentence about the class. All rules hold "for new and
changed KDoc", so what was there before is not measured against them.

The result differs from class to class. The KDoc of `PollClaimContext`
describes one of seven parameters, that of `NewTaskDefinition` two of ten,
that of `MaintenancePass` none of five. `CycleEvent` describes six of
eight; `type` is one of the two that are missing. A reader who wants to
know what `NewTaskDefinition.id` means when it is null reads the code.

Nothing in the build reports a missing description. Dokka fails on a link
that leads nowhere, and detekt runs with its default rules, which require
none.

### Measured before the decision

On 2026-12-29, on `main` at `7f7fce6c`, by a script that matches
declarations by pattern over the main sources of the eight published
modules.

**Classes with a primary constructor that has parameters.** Described is a
parameter with `@param` or `@property` or with KDoc of its own.

| Visibility | Classes | None described | All described | Parameters | Described |
|---|---|---|---|---|---|
| public | 140 | 70 | 50 | 610 | 388 |
| internal | 104 | 92 | 5 | 342 | 28 |
| private | 21 | 20 | 0 | 49 | 1 |
| together | 265 | 182 | 55 | 1,001 | 417 |

584 parameters are not described. 64 of them are linked in the prose of
the class.

**Public functions**, without overrides and setters of a builder. Here a
link `[name]` in the prose counts too.

| | Functions | Parameters | Described or linked |
|---|---|---|---|
| all | 348 | 749 | 298 |
| of these in `core-java` | 54 | 107 | 27 |

Not counted there are the functions of the builders. 258 of their
parameters are not described: 212 are set on a builder whose built type has
the property, and 46 belong to 35 functions of `Pendenz.Builder`,
`PendenzJava.Builder`, `PendenzMcp.Builder` and `TaskRegistration`, for
which no such property exists.

Of the 371 that are missing outside `core-java`, 80 are named
`transaction` and 9 `connection`.

**detekt's `OutdatedDocumentation`**, switched on for one run over `core`,
reports 41 declarations of the main sources, among them `CycleEvent`,
`PollClaimContext` and `NewTaskDefinition`. It does not report
`MaintenancePass`, whose KDoc has no tag.

**What a reader learns from the KDoc.** A language model without this
repository got the KDoc and the constructor of 24 classes, 94 parameters,
and wrote for each whether the text says what it is for or whether it had
to infer that from the name and the type. One run. It inferred 54. Of the
23 parameters of the three classes above and `CycleEvent.type` it found
four explained: `NewTaskDefinition.resource` and `isWithoutResource`,
`MaintenancePass.options` and `PollClaimContext.types`.

## Decision

Every parameter of a primary constructor and every parameter of a public
function is described in KDoc, so that its purpose is understood without
the code. A test reports one that is missing. The rule holds for the whole
of the main sources, not only for new KDoc.

### Which parameters

- **Every parameter of a primary constructor**, whatever the visibility of
  the class. `@property` describes a property that is visible outside the
  class, `@param` a private one and a parameter that is no property. The
  sources have this form today: 357 visible properties with `@property`, 15
  private ones with `@param`. A class is read by its fields, and an internal
  class has no other documentation.
- **Every parameter of a public secondary constructor.** For those it shares
  with the primary one a sentence that links to the class is enough. The one
  of `TaskType` has 13.
- **Every parameter of a public function**, with `@param` or, where a
  sentence already says it, with the link `[name]` in the prose. Kotlin's
  coding conventions prefer the second form.
- **The functions of `Pendenz.Builder`, `PendenzJava.Builder` and
  `PendenzMcp.Builder`**, which are public functions like others: they are
  where an application configures the queue, and nothing else describes the
  value.

Left out are:

- overridden functions, and a constructor property with `override`, which
  the supertype describes: nine today, `provenance` in the outcomes of a run
  among them;
- the setters of every other builder: a setter sets what the `@property` of
  the built type describes;
- a function of the Java facade that links to its counterpart in `core`;
- the parameter `transaction: StoreTransaction` of a function in a store
  interface. The interface says once what its functions do with it. Of the
  eight that leave it undescribed `TaskStore` does so today; the other seven
  get the sentence. `connection` is described at every function: a caller has
  to know who commits;
- functions that are not public. Their names and signatures follow ADR
  0070 and ADR 0071, and their KDoc stays a choice.

### What a description says

It says what the name and the type do not:

- what the value is for in this class or function;
- what null, zero or an empty collection means, where the type allows it;
- the unit and the bound of a number, and which end of a scale comes first;
- where it comes from, when it has to fit another value (`now` is the time
  the poll read once);
- the default of an option, as today.

`the task store` for `taskStore: TaskStore` says nothing of this. For
`PollClaimContext`:

```kotlin
 * @param taskStore runs the claim statements of the poll.
 * @param transaction the transaction of the poll; the claims are visible to others once it commits.
 * @param taskTypes the names of the task types that may be claimed: those of the worker that are not paused.
 * @param workerId written to each claimed row as the owner of its lock.
 * @param now the time the poll began; a task is due when its run time is not after it.
 * @param lockedUntil when the locks of the claimed tasks expire, unless a heartbeat extends them.
 * @param resourceState the limits, rates and blocks read for this poll, with what it has claimed so far.
```

### How the rule is kept

- **`DocumentationRules`**, a test fixture beside `NameRules` and
  `ConstructorRules`, reads the main sources of each published module and
  reports:
  - a parameter without a description, with file and line;
  - a tag that names no parameter, type parameter or property of the
    declaration;
  - a description whose words, without articles and prepositions, are all
    words of the name or the type.
- **The blind reading.** For the classes a change adds or changes, the KDoc
  and the constructor are given to the reader of ADR 0082, who writes for
  each parameter what it is for and whether the text said so. A parameter
  it had to infer, or got wrong, is a finding. The skill `name-review`
  describes the step; `adr-implement` and `implementation-review` call for
  it. It is no part of the build.
- **`CLAUDE.md`** gets the rule in the section "KDoc", and the sentence
  "The rules hold for new and changed KDoc" goes.

### The order of the work

The names of ADR 0088 come first, so that a description is written once
and under the new name. Then one commit per package describes what is
missing, read blind before it is made, and the test of a module is added when its sources pass. An
exception list that shrinks is not used. Each description is written from
the code and its callers, not from the name; where the code contradicts
existing KDoc, the KDoc is corrected in the same commit.

### What stays as it is

- Behaviour and the public API.
- The rules for the form of KDoc.
- The examples and the test sources.
- Whether a description is right is judged by a reader. The test finds one
  that is missing or empty, not one that is wrong.

### Tests

- `DocumentationRulesTest`, cases in `core`:
  - a constructor parameter without a tag: one finding, for a public, an
    internal and a private class; described: none; a private property with
    `@property` and a visible one with `@param`: one finding each;
  - a constructor property with `override`: none;
  - a public secondary constructor whose KDoc links to the class: none for
    shared parameters, one for a parameter of its own;
  - a class without KDoc and with one parameter: one finding; without
    parameters: none;
  - a parameter of a public function that is linked in the prose: none;
    neither linked nor tagged: one; of an internal function, an override, a
    setter of `WorkerOptions.Builder`: none; of a function of
    `Pendenz.Builder`: one; `transaction: StoreTransaction` in a store:
    none; `connection: Connection`: one;
  - a function of the facade that links to its counterpart: none; one that
    does not: one finding per parameter;
  - `@param taskStore the task store`: one finding; with a purpose: none;
  - a tag for a parameter that was renamed: one finding; `@param ID` for a
    type parameter: none;
  - an annotation between the KDoc and the class, a default value with a
    lambda, a type with type arguments: read as one parameter each.
- The sources of each published module as they are: no finding.
- `apiCheck` shows no difference.

## Rejected alternatives

- **The rule for new and changed KDoc only.** No large change. Not taken:
  182 classes would stay without a description until each is touched, and a
  reader finds the same gaps again.
- **Public classes only.** 222 descriptions instead of 584. Not taken:
  `PollClaimContext`, `NewTaskDefinition` and `MaintenancePass` are
  internal, and 92 of the 104 internal classes describe no parameter.
- **Functions of every visibility.** Not taken: 215 parameters of internal
  and 416 of private functions more, whose callers stand in the same module
  or file.
- **No description where name and type say enough** (`clock: Clock`). Not
  taken as a rule: who decides that something is evident is the one who
  wrote it. `clock` has something to say: the time of the queue, which a
  test replaces.
- **detekt's `OutdatedDocumentation`.** It compares tags with the
  signature, reports a tag that is missing beside others, and needs no code
  here. Not taken: it leaves out KDoc without any tag, which 182 classes
  have, so the test is needed anyway and covers its cases.
- **A description before each parameter** instead of tags. Closer to the
  declaration. Not taken: `CLAUDE.md` has decided for `@property`, and two
  forms would stand side by side.

## Consequences

- **About 900 descriptions are written**: 575 of constructor parameters, at
  most 291 of parameters of public functions and at most 46 of the builders
  and `TaskRegistration`; fewer in the facade, where a link is enough.
  Reviewing them takes longer than reviewing a rename: a wrong text passes
  every check. That is why each package is a commit and is read blind.
- **Functions of the facade** that neither describe a parameter nor link to
  a counterpart, 16 of 54 today, get the link.
- **A new parameter costs a line**, also in a private class.
- **The sources get longer** by about one line per description. Types that
  carry the same values (`TaskRecord`, `ClaimedTask`, `NewTask`,
  `InMemoryRow`) repeat a part of the text, and a change of meaning has to
  reach each of them.
- **The check for empty descriptions is weak.** Run over the 403
  descriptions that exist as tags it reports none, so it raises no false
  alarm there; `the registry of the task types` would pass as well. It can
  report a short text that is right; that is then written differently.
- **The published API documentation** describes every parameter of a
  constructor. An application sees no other change.
- **The blind reading costs a call of a model** per change that adds or
  changes a class. 94 parameters took under two minutes.
- **Documents**: `CLAUDE.md`, section "KDoc"; the skills `name-review`,
  `adr-implement` and `implementation-review`. No entry in
  `CHANGELOG.md`.

## Decisions taken with the acceptance (2026-12-29)

The maintainer accepted the ADR with all of its proposals.

1. The rule holds for classes of every visibility. Not taken: public and
   internal, which leaves out 48 parameters; public only.
2. It holds for the parameters of public functions, by a tag or by a link
   in the prose. Not taken: classes only; tags only.
3. `transaction` of a store function is left out, `connection` is not. Not
   taken: each function describes both, 80 descriptions more.
4. The existing sources are described in one pass, package by package. Not
   taken: a list of excepted classes that shrinks with each change.
5. A description that repeats the name and the type is a finding of the
   test. Not taken: the blind reading alone finds it.
6. The blind reading of the documentation is a step of the skills. Not
   taken: only on request, before a release.
7. The functions of the three entry builders are described, the setters of
   the other builders are not. Not taken: every builder, 212 descriptions
   more that repeat the `@property`.

## Noted during implementation

Deviations and additions:

- A constructor parameter that is no property, and that a property of the
  same name in the body takes up, may have `@property`: that is the value a
  reader sees.
- The sentence on the transaction is in eight store interfaces.
  `TaskStore` had none that said who ends the transaction either. The rule
  accepts a missing `transaction` only when the KDoc of the interface
  contains the word.
- A function of the facade is excepted when its KDoc links to any member of
  a type, `[Pendenz.find]`; the check cannot tell whether that is the
  counterpart.
- A tag inside a code block does not count. The script that wrote the tags
  had put those of two classes into an example, where the first version of
  the rule found them.
- The blind reader reported only the parameters that have a problem, with
  the number it had read, instead of a line for each. The skill describes
  it so.
- The tests of all modules are one commit after the descriptions, not one
  per module.

The rules reported 1,059 findings on the sources before the work,
in all eight modules.

The blind reading of 1,852 parameters marked 130 of them, many in sentences
that existed before:

- texts that did not fit the code or each other were corrected, among them
  what a maintenance sweep does, what a taken idempotency key returns, when
  `openSince` is null and which limit a pattern sets: `maxRunning` and
  `maxStarts` hold for each resource a pattern matches, not for all of them
  together;
- sentences that could be read in two ways were rewritten;
- `provenance` in the outcomes stays described at `TaskRunOutcome`, which
  the reader of a single class does not see; the functions of the facade
  that link to their counterpart stay as short as they are.

A second reading of `store`, `store.jdbc`, `resource`, `schedule` and
`connection` marked 25. Twelve were changed. The others stay: `provenance`
seven times, `ResourceBlock.name`, and five statements of `CycleSql`,
`CycleRecurrenceSql` and `JdbcTaskStore`, whose text a writer of a dialect
reads beside the statement.

Found and not changed:

- The build does not run Dokka, which reports links that lead nowhere; CI
  does.

## Noted in the review of the implementation (2026-12-29)

- **About 70 descriptions were wrong or only partly true**, of more than
  1,000 that four readers compared with the code. Some were new, such as
  that the attempt of a task given back does not count, others older. The
  blind reading had passed them: it finds what is unclear, not what is
  false. They are corrected.
- The skills `name-review`, `adr-implement` and `implementation-review` now
  have a second reading that compares each sentence with the code.
- `CycleResource.fixed` documented a name that is not blank and took a blank
  one. It is refused, as `TaskResourceAssignment.fixed` refuses it.
- The corrected sentences were read the same way again. Of about 119, nine
  were still imprecise; a blind reading of 310 descriptions marked eight.
  All were changed.
