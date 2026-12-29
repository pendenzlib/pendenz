---
name: name-review
description: Review the names of a package or a module of this repository against ADR 0070 (types and functions), ADR 0071 (properties, parameters and constants) and ADR 0088 (fields and local values), and the names outside the code against ADR 0072 (configuration keys, metrics, MCP tools) and ADR 0073 (the schema). Lists every name with its kind, the names that break a rule, and a proposal for each; renames nothing. Also describes how the documentation of parameters is read blind and compared with the code (ADR 0089). Use when asked to check, review or look through the names, the naming or the API names of a package, a module or a change.
---

# Reviewing names

For a pass over a package, a module, or the names a change adds. The
review reports; it renames nothing. A rename of a public name is a
change of the API and is the maintainer's decision.

## 1. Read

1. ADR 0070 and ADR 0071 as a whole, including "Noted during
   implementation": the two lists of last words, the table of verbs,
   the forms by kind of value, the words with a fixed meaning, and
   what stays as it is. ADR 0072 and ADR 0073 where the module has
   configuration keys, meters, tools or a schema. ADR 0082 for nested
   types, files, first words and the lists in `*/names/*.txt`. ADR 0088
   for fields and local values.
2. The sources of the package or the module, main code only. Tests
   are read only for the names of test classes that follow a class.
3. For each name, the KDoc and the callers, so that the proposal says
   what the thing is, not what its old name said.

## 2. List

One table per kind, each row with the name, its visibility and the
file and line:

- types, with their last word and the list it is on;
- functions, with their first word and the meaning the table gives
  it, or the form without a verb they use;
- properties and parameters of public and internal functions, with
  their kind of value;
- fields, also private ones, with their type, and the local values whose
  name says less than their value;
- constants, with their suffix or prefix;
- names outside the code: configuration keys, meters with their tag
  keys, MCP tools with their fields, tables, columns, views and
  generated functions.

## 3. Questions for every name

- **Alone.** Does a reader who sees only the name, without the
  package, the KDoc or the class around it, know what it is or does?
- **Of what, whose.** Do the words in front of the last word say of
  what and whose? Which word could be left out without losing that?
- **The last word.** Is the last word of a type on one of the two
  lists, and true of the type: does a `...Runner` run, does a
  `...Config` hold the parts of one feature?
- **The verb.** Does a function begin with a verb of the table, with
  the meaning the table gives it (`read` asks the database, `get`
  returns what is held, `find` may return null, `create` builds or
  returns SQL text)? A function without one uses one of the five
  forms, where it stands.
- **The kind of value.** `is...` for a public yes/no; `...At`,
  `...Until`, `...Before` or `...Time` for a point in time; `...Count`,
  `...Size`, `...Limit`, `max...` or `min...` for a count; no
  preposition or question word alone; no abbreviation.
- **Fields and local values.** Does the name say of what the value is,
  not only its role (`store`) or that something was done to it
  (`deleted`)? Does it agree with the type: no plural for a single
  definition, no `...Text` for a number, no thing for its column name?
- **One word, one thing.** Is a word of the project used with the
  meaning `docs/concepts.md` gives it? Does the same thing have the
  same word in the other places?

## 4. Reading blind

Whoever chose a name, or has read its KDoc, reads it with that knowledge.
A reader without it finds others (ADR 0082). For the names a change adds,
the lines `git diff '*/names/*'` shows, or for a whole module:

1. Write the signatures alone, one per line, without code, KDoc and
   file names: `TYPE name : supertypes` and
   `FUN [container] name(parameters): result`. A field stands as the list
   has it, `FIELD Type.field: type`; the type is missing where the source
   does not write it.
2. Put in front of them two sentences on what the library is, and the
   task: for every line one line `name | OK or UNCLEAR | what it is or
   does, at most 15 words | if UNCLEAR: why`.
3. Give the text to a process of its own, started in an empty directory,
   without tools and without the instructions of this repository:
   `claude -p --safe-mode --tools "" --no-session-persistence < input`.
   An agent started inside the session has its context and is no blind
   reader.
4. Compare each answer with the code. A guess that differs and an
   `UNCLEAR` are findings, reported with the name, the guess and what the
   code does.

The reader does not find everything: a name it guesses right can still
be poor. The questions above are asked as well.

### The documentation of parameters

The KDoc of the declarations a change adds or changes is read the same way
(ADR 0089); `DocumentationRulesTest` finds only what is missing or empty.

1. Write the KDoc and the signature of every class with constructor
   parameters and of every public function with parameters, without bodies,
   one package at a time.
2. The task: decide for every parameter, from the text alone, what it is
   for, what null, zero or empty means where the type allows it, and the
   unit and the bound. Report `Declaration.parameter | PROBLEM | reason`
   for each that has one: `UNCLEAR` when the purpose does not follow from
   the text, `CONTRADICTION` when two statements do not fit each other,
   `LANGUAGE` when a sentence can be read in two ways. At the end, the
   number of parameters read.
3. The same process as above, in an empty directory and without tools.
4. Each finding is checked against the code before the text is changed. A
   contradiction is often one with a KDoc the change did not touch; that
   one is corrected as well.

The blind reader finds what is unclear, not what is wrong: a sentence can
be understood at once and be false. So the descriptions are read a second
time, by a reader who has the code.

1. An agent without the conversation gets the commits or the diff, one
   agent for about 300 descriptions, and the task to compare every added or
   changed sentence with the code: the class, its callers, the statements
   and both stores. It looks above all at defaults, bounds, what null, zero
   and empty mean, who calls and when, and at the words `only`, `always`
   and `every`.
2. It reports `file:line | sentence | what the code does, with file:line |
   corrected sentence`, marks what it could not confirm as a suspicion, and
   says how many statements it read. It changes nothing.
3. Each report is checked at the line it names before the text is changed.
   The corrected sentences are read the same way once more.

## 5. Report

1. The names that break a rule, each with the rule, the file and
   line, and a proposal. A proposal that needs a new last word or a
   new verb says so: that is a change to ADR 0070.
2. The names that keep their form but read poorly, with the reason.
3. What was read and left as it is.
4. What the review did not read.

A public name is marked as such; its rename breaks applications and
needs a line in `CHANGELOG.md`. Names in strings, resources, Markdown,
KDoc, test names and build descriptions that would have to follow a
rename are listed with it.
