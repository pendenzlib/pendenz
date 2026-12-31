---
name: adr-draft
description: Draft a new ADR of this repository as `proposed`. Gives the draft the form the ADRs since 0033 have - context, measurements, decision, what stays, tests, rejected alternatives, consequences, open decisions with a proposal each - and asks the questions of the review while writing. Use when asked to draft, write or propose an ADR, or when a change needs a fundamental decision that no ADR covers.
---

# Drafting an ADR

A fundamental decision without an ADR is not implemented; it is
proposed as an ADR first (CLAUDE.md, "Before every change"). A draft
has the status `proposed`. Accepting it is the maintainer's decision,
and nothing of it is implemented before that.

One ADR decides one mechanism. A draft that needs more than about ten
open decisions, or that changes two things which could be accepted
apart, is split.

## 1. Before writing

1. Read the "Principles" section of the README. The draft has to fit
   all nine; where one of them is under strain, the draft says so.
2. Read the ADRs that decided what the draft changes or builds on, and
   the index `docs/adr/README.md` for the next free number.
3. Read the code as it is: the classes and statements the draft will
   name, and their callers. What the draft says about today's
   behaviour is read from the code or measured, not remembered.
4. Find what today's behaviour costs: the failure, the limit or the
   missing piece that makes the decision necessary. If it can be shown
   on PostgreSQL, measure it (section 3).
5. Weigh the change in a few lines before the draft: what prompted it (a
   failure, a finding, a request), what an application that uses the feature
   does today and would do afterwards, what one that does not use it gains,
   and the strongest reason against it. When nothing prompted it, or the
   reason against it is the stronger one, say so and ask before drafting.
   This is a first look; many consequences show only in the draft, and
   section 6 asks again.

## 2. The form

The file is `docs/adr/nnnn-short-title.md`, the title a noun phrase
that names the subject, not the solution.

```markdown
# Title

- Status: proposed
- Date: yyyy-mm-dd

## Context
### Measured before the decision
## Decision
### (one heading per rule or part of the mechanism)
### What stays as it is
### Tests
## Rejected alternatives
## Consequences
## Open decisions
```

**Context.** What the library does today, with the statement or the
signature where that is the subject, and what goes wrong or is
missing. Examples from an application's schema or code are concrete: a
named constraint, a column width, a number of rows.

**Measured before the decision.** When, against what and how; the
numbers; and what was read from the code or derived instead of
measured, marked as such. A draft without anything to measure leaves
the section out.

**Decision.** Starts with one or two sentences that state the whole
decision. Then one subsection per rule. Each rule says what happens,
in which order, and what bounds it. Names of new public API are given
where the decision needs them.

**What stays as it is.** What a reader could expect the decision to
change and it does not, and every limit the decision leaves in place.

**Tests.** The cases that will prove the decision, by store or module,
each as a situation and a state that can be observed.

**Rejected alternatives.** Each with what it would have given and the
reason it was not taken, a reason that can be checked. "Leave it and
document it" is among them when it is a real option.

**Consequences.** What changes for an application, for an operator and
for a custom store or dialect; what gets slower, larger or louder;
which public API is added or broken; which documents change.

**Open decisions.** Begins with "Each with the proposal this draft
follows." Numbered. Every choice in the text that the maintainer could
make differently is one, with the proposal marked `(proposed)` and the
alternatives named in a clause each.

## 3. Measurements

As in the skill `adr-review`, section 5: a throwaway test against
PostgreSQL through `PostgresDatabase`, deleted afterwards and never
committed; the statements as the draft describes them, on a table with
the generated indexes; one connection for a sequence of transactions;
medians, with runs far from the median named.

A number the decision rests on is measured. A default the draft
proposes, a batch size or a bound, is shown with the measurement that
makes it reasonable.

## 4. Questions to answer while writing

The review asks these of every draft (`adr-review`, section 3). A draft
that answers them in its text needs fewer rounds:

- What happens when the failure is not the row's: the database refuses
  every write, or does not answer? What bounds the cost?
- What happens when the new mechanism fails halfway?
- What do several workers do that meet the same row?
- What do `runPending`, the in-memory store and a store or
  `ConnectionProvider` of an application do with it?
- What does the in-memory store promise for the new behaviour, and
  what not? Where the decision rests on a transaction or a row lock of
  the database, the draft says which of its guarantees the in-memory
  store keeps, by which means, and which limit an application meets
  there instead. The tests section names the cases that run against
  both stores in the store's contract test.
- Does the database check at the statement or at the commit?
- Which other ADR acts in the same transaction or on the same rows?
- What does the path without a fault cost that it does not cost today?
- For every "at most" and "once per": what happens one past it?
- What is logged while a fault lasts, how often and at which level?
- What breaks for a store, a dialect or a caller of an application?
- Which application that works today does the change refuse or report,
  and is each number and severity in the draft right for a concrete
  example of it?

For every answer that adds a rule, ask what that rule brings in turn.
A rule that needs a second rule to be safe is a sign to look for a
smaller mechanism first.

## 5. Check the document

Before the draft is handed over:

- every open decision names its proposal, and the decision text
  follows the proposals;
- every bound and limit of the decision appears among the
  consequences;
- the tests cover every rule and every bound from both sides;
- every number is marked as measured, read or derived, and agrees
  wherever it is repeated;
- the prose follows the language rules of CLAUDE.md: English, factual,
  other projects described by what they do;
- every new public name the draft gives follows ADR 0070, ADR 0071
  and ADR 0088,
  a key, a meter, a tool or a column ADR 0072 and ADR 0073:
  a type ends in a word of one of the two lists and the words in front
  say of what and whose, a function begins with a verb of the table,
  a value has the form for its kind; where a name needs a new last
  word or verb, the draft says so as an open decision.

## 6. Ask whether it is an improvement

The consequences are known now. Compare the decision with today's behaviour
once more, as if somebody else had written the draft:

- What does an application that uses the feature have to do before and
  after? One that does not use it?
- What gets better that an application cannot reach today by another way?
- What does the change bring in turn: rules, public API, documentation, a
  break, a step in an upgrade that can go wrong?
- Would the draft be written today, knowing its consequences?

The answer goes into the report, with a recommendation: accept, change or
reject. A draft that turns out to be no improvement has done its work; the
recommendation is then to reject it, with the reasons, as ADR 0092 and
ADR 0093 have them. The status stays `proposed` until the maintainer
decides.

## 7. Hand over

- The draft is added to the index `docs/adr/README.md` as `proposed`.
- It is committed on a topic branch of its own as
  `docs: propose ADR nnnn for <subject>`, alone: no code, no other
  document.
- The report begins with the recommendation of section 6 and its reason. It
  names the open decisions with their proposals, what was
  measured, and what was not. It says plainly where the draft is
  uncertain.

The draft is then the maintainer's to read. A review (`adr-review`) and
the implementation (`adr-implement`) are separate steps.
