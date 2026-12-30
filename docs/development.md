# Development

The working rules, including the test conventions, are in
[`CLAUDE.md`](../CLAUDE.md); they apply to humans and AI tools alike.

## Build

Run Gradle on a JDK 17 or 21. detekt 1.23 does not run on JDK 25: the
Kotlin compiler inside it cannot parse that version, whatever the vendor.
The build provisions a JDK 17 toolchain for compilation automatically, so
the provisioned Temurin under `~/.gradle/jdks` will do.

```bash
./gradlew build
```

This runs ktlint, detekt, the tests on a real PostgreSQL (Testcontainers
when Docker is available, an embedded PostgreSQL otherwise), the API
compatibility check and the coverage check, which fails below 85 % line
coverage. `./gradlew dokkaGenerate` writes the API reference to
`*/build/dokka/html`; CI uploads it as an artifact. Public API changes
show up as a diff in `*/api/*.api`; regenerate with `./gradlew apiDump` in
a run of its own, since Gradle 9 refuses `apiDump` and `apiCheck` in the
same invocation. A type, function or field that is added or renamed, also a
private one, shows up in `*/names/*.txt`, which `./gradlew namesDump`
writes ([ADR 0082](adr/0082-the-names-the-checks-do-not-reach.md),
[ADR 0088](adr/0088-the-names-of-fields-and-local-values.md)).
`DocumentationRulesTest` reports a constructor parameter, or a parameter of
a public function, that KDoc does not describe
([ADR 0089](adr/0089-the-documentation-of-parameters.md)).

## Examples in the documentation

The build compiles every Kotlin and Java block of `README.md` and of the
pages directly under `docs/`, against the modules as they are.
`documentation/` holds what the examples take from the application around
them, such as `dataSource` or `sendInvoiceType`; the task `writeExamples`
writes a source file per block. The file is named after the page and the
line where the block begins, and its lines have the numbers of the page:
an error in `guide_352.kt:355` is in line 355 of `docs/guide.md`.

`./gradlew :documentation:classes` compiles the examples alone. Nothing
is run. A new example that uses a name the application does not have yet
gets it in `documentation/src/main`.

A block is compiled as the body of a function, or as a whole file if it is
Java and begins with `package`. A comment on the line before it, which the
rendered page does not show, says otherwise:

| Comment | Meaning |
|---|---|
| `<!-- example: builder -->` | the lines belong into `Pendenz.create { ... }` |
| `<!-- example: file -->` | the declarations stand at the top level of a file |
| `<!-- example: not compiled, REASON -->` | the block is left out |

## Links in the documentation

The build also checks the links in the Markdown files at the root and under
`docs/`: the file a link names exists, and the page has the heading behind
the `#`. A renamed heading therefore fails the build until the links to it
follow. `./gradlew :documentation:checkLinks` checks the links alone. Links
to other sites are not followed, so the build needs no network for them.

## Tests

The tests run on the JDK 17 toolchain. `-Ppendenz.testJdk=21` or `=25`
runs them on another JDK, which Gradle finds among the installed ones or
downloads; CI does that for each entry of its matrix, so the library is
tested on 17, 21 and 25 while Gradle stays on 17.

They run on PostgreSQL 17. `-Ppendenz.testPostgres=18` runs them on
another major, which needs Docker. The workflow `postgres-versions.yml`
does that every night for the other majors the PostgreSQL project
supports.

Tests create one fresh table per test and wait on states, never on time.
The end-to-end tests run workers against the real database, two of them
in a second JVM that the test kills mid-task, to show the heartbeat
protecting a living worker and the expired lock relieving a dead one.

`RandomSequenceEndToEndTest` carries out random sequences of steps on the
in-memory store and on PostgreSQL and compares answers, events, handler
runs and rows after every step. The seeds are fixed, 20 by default;
`./gradlew :pendenz-core:test --tests '*RandomSequence*'
-Ppendenz.randomSequences=700` runs more, and
`-Ppendenz.firstRandomSeed=5001` begins with another seed than 1. The
workflow `postgres-versions.yml` runs 700 every night, each night with
other seeds. A failure names the seed and the shortest sequence of steps it
found; `-Ppendenz.randomSequences=1 -Ppendenz.firstRandomSeed=<seed>`
repeats it. The steps come one after the other,
so the test says nothing about calls at the same time.

## Library versions

The libraries are compiled against the oldest kotlinx-coroutines,
kotlinx-serialization and Kotlin language level that a supported Spring
Boot line pins, so they run under its dependency management unchanged
([ADR 0024](adr/0024-kotlin-library-versions.md)). When the open-source
support of that line ends, the versions move to the next one
([ADR 0081](adr/0081-the-supported-framework-lines.md)). The build proves both
ends: `core` and `core-java` run their tests a second time with the
newest kotlinx releases, and `compatibility/` compiles a small consumer
with that oldest Kotlin compiler against the built jars. `pendenz-spring`
and the starter run their tests on the oldest supported line of Spring
Framework and Spring Boot and on the newest.

## Known vulnerabilities

On every push to `main`, the workflow `dependency-submission.yml` reports
the resolved runtime dependencies of the published modules to GitHub,
transitive ones included. GitHub compares them with its advisory database
and raises Dependabot alerts, if these are enabled in the repository
settings. Alerts do not fail the build: some versions are pinned to the
oldest supported line on purpose. Dependencies of the examples, the tests
and the build itself are not reported.

## Decisions

Architecture decisions are recorded in [`adr/`](adr). A fundamental
change is proposed as an ADR before it is implemented.
