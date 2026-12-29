# The documentation of parameters

- Status: proposed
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

No tool reports a missing description. Dokka fails on a link that leads
nowhere, and detekt runs with its default rules, which require none.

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

Of the 371 that are missing outside `core-java`, 80 are named
`transaction` and 9 `connection`.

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
  the class, with `@property` for a property and `@param` for the rest. A
  class is read by its fields, and an internal class has no other
  documentation.
- **Every parameter of a public function**, with `@param` or, where a
  sentence already says it, with the link `[name]` in the prose. Kotlin's
  coding conventions prefer the second form.

Left out are:

- overrides and the setters of a builder, as today: a setter sets what the
  `@property` of the built type describes;
- a function of the Java facade that links to its counterpart in `core`;
- parameters `transaction: StoreTransaction` and `connection: Connection`
  of a function. The interface says once what its functions do with them;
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
  - a tag that names no parameter of the declaration;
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
missing, and the test of a module is added when its sources pass. An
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
    internal and a private class; with `@property`, with `@param`: none;
  - a class without KDoc and with one parameter: one finding; without
    parameters: none;
  - a parameter of a public function that is linked in the prose: none;
    neither linked nor tagged: one; of an internal function, an override, a
    setter of a builder: none; `transaction: StoreTransaction`: none;
  - a function of the facade that links to its counterpart: none; one that
    does not: one finding per parameter;
  - `@param taskStore the task store`: one finding; with a purpose: none;
  - a tag for a parameter that was renamed: one finding;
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
  signature and needs no code here. Not taken: it is meant for KDoc whose
  tags no longer fit, and 182 classes have no tag. Not tried on this
  repository; if it reports missing tags too, it can replace that part of
  the test.
- **A description before each parameter** instead of tags. Closer to the
  declaration. Not taken: `CLAUDE.md` has decided for `@property`, and two
  forms would stand side by side.

## Consequences

- **About 584 descriptions of constructor parameters and at most 282 of
  function parameters are written.** Reviewing them takes longer than
  reviewing a rename: a wrong text passes every check.
- **A new parameter costs a line**, also in a private class.
- **The sources get longer** by about one line per description. Types that
  carry the same values (`TaskRecord`, `ClaimedTask`, `NewTask`,
  `InMemoryRow`) repeat a part of the text, and a change of meaning has to
  reach each of them.
- **The check for empty descriptions** can report a short text that is
  right; it is then written differently.
- **The published API documentation** describes every parameter of a
  constructor. An application sees no other change.
- **The blind reading costs a call of a model** per change that adds or
  changes a class. 94 parameters took under two minutes.
- **Documents**: `CLAUDE.md`, section "KDoc"; the skills `name-review`,
  `adr-implement` and `implementation-review`. No entry in
  `CHANGELOG.md`.

## Open decisions

Each with the proposal this draft follows.

1. The rule holds for classes of every visibility (proposed). Alternatives:
   public and internal, which leaves out 48 parameters; public only.
2. It holds for the parameters of public functions, by a tag or by a link
   in the prose (proposed). Alternatives: classes only; tags only.
3. `transaction` and `connection` of a function are left out (proposed).
   Alternative: each function describes them, 89 descriptions more.
4. The existing sources are described in one pass, package by package
   (proposed). Alternative: a list of excepted classes that shrinks with
   each change.
5. A description that repeats the name and the type is a finding of the
   test (proposed). Alternative: the blind reading alone finds it.
6. The blind reading of the documentation is a step of the skills
   (proposed). Alternative: only on request, before a release.
