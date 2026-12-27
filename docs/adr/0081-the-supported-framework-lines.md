# The supported framework lines

- Status: accepted
- Date: 2026-12-27

## Context

Three ADRs tie the versions Pendenz is compiled against to the
open-source support of a framework:

- ADR 0022 compiles `pendenz-micrometer` against the oldest Micrometer
  line in open-source support, today 1.16.
- ADR 0023 compiles `pendenz-spring` against Spring Framework 6.2 and runs
  its tests on 7.0 as well, and compiles the starter against Boot 4.0.
- ADR 0024 compiles every library module against the kotlinx-coroutines,
  kotlinx-serialization and Kotlin language level of the oldest supported
  Spring Boot line, today 4.0. It says that raising this floor is a
  decision taken when that line moves.

The lines move now. End of open-source support, read on 2026-12-27 from
`api.spring.io` and `micrometer.io/support`:

| Line | End of open-source support | Newest free release |
|---|---|---|
| Spring Framework 6.2 | 2026-06-30 | 6.2.19 |
| Spring Boot 4.0 | 2026-12-31 | 4.0.11 |
| Micrometer 1.16 | 2026-12 | 1.16.10 |
| Spring Framework 7.0 | 2027-07-31 | 7.0.12 |
| Spring Boot 4.1 | 2027-07-31 | 4.1.4 |
| Micrometer 1.17 | 2027-07 | 1.17.4 |
| Spring Framework 7.1 | 2027-12-31 | 7.1.1 |
| Spring Boot 4.2 | 2027-12-31 | 4.2.1 |
| Micrometer 1.18 | 2027-12 | 1.18.1 |

What the Boot lines pin, read from `spring-boot-dependencies`:

| | Boot 4.0.11 | Boot 4.1.4 | Boot 4.2.1 |
|---|---|---|---|
| Kotlin | 2.2.21 | 2.3.21 | 2.4.21 |
| kotlinx-coroutines | 1.10.2 | 1.10.2 | 1.11.0 |
| kotlinx-serialization | 1.9.0 | 1.11.0 | 1.11.0 |
| Spring Framework | 7.0.12 | 7.0.12 | 7.1.1 |
| Micrometer | 1.16.10 | 1.17.4 | 1.18.1 |
| Hibernate | 7.2.26 | 7.4.18 | 7.4.18 |

Staying on the old lines has a cost that grows:

- `pendenz-spring` names `spring-jdbc` 6.2.19 in its POM. CVE-2026-59282
  in `spring-beans` is fixed for 6.2 only in 6.2.20, which has no free
  release. The code of `pendenz-spring` does not use the affected classes,
  but an application without dependency management resolves the affected
  version, and further findings in 6.2 get no free fix either.
- Kotlin 2.5 reports language level 2.2 as deprecated, and warnings are
  errors here. `renovate.json` holds Kotlin below 2.5 for that reason.
- Boot 4.2 is released, and no test runs on it.

### Tried before the decision

On 2026-12-27, in a throwaway copy of `main` (`3fe05d1`), with the
versions of the decision below and no change to any source file:

- `./gradlew build` is green, `apiCheck` included, with `pendenz-spring`
  compiled against 7.0.12 and its second run on 7.1.1.
- The 100 tests of the starter, compiled against Boot 4.1.4, pass on the
  versions of Boot 4.2.1.
- The same 100 tests pass on the versions of Boot 4.0.11, with
  serialization 1.9.0 and the Kotlin 2.2.21 standard library. The 158
  tests of `core-java` pass on these two as well.
- The 22 tests of `pendenz-spring`, compiled against 7.0.12, pass on
  Spring 6.2.19 with Hibernate 6.6.
- The consumer in `compatibility/` compiles with Kotlin 2.2.21 against
  modules of language level 2.3.
- With Kotlin 2.5.0 and language level 2.3, the main sources of all eight
  modules compile. The test sources of `core` and `micrometer` do not:
  17 places with an unused return value, reported as warnings.

The old lines therefore still work after the change. What ends is the
promise and the test, not, today, the function. The tests of `core` were
not run on serialization 1.9.0 in this trial.

## Decision

Pendenz supports the framework lines that are in open-source support,
compiles against the oldest of them and tests on the oldest and the
newest.

### The versions

| Catalog entry | Today | New |
|---|---|---|
| `kotlin-floor`, language and API level | 2.2.21, 2.2 | 2.3.21, 2.3 |
| `coroutines` | 1.10.2 | 1.10.2 |
| `serialization` | 1.9.0 | 1.11.0 |
| `spring-boot` | 4.0.9 | 4.1.4 |
| `spring` | 6.2.19 | 7.0.12 |
| `micrometer` | 1.16.8 | 1.17.4 |
| `hibernate` (tests) | 6.6.59 | 7.4.18 |

- `spring7`, the version of the second test run, becomes `spring-latest`
  with 7.1.1. `hibernate7` is removed, since Boot 4.1 and 4.2 pin the
  same Hibernate line.
- A new entry `spring-boot-latest` with 4.2.1 is the version of a second
  test run of the starter, `testOnLatestSpringBoot`, with the Spring
  Framework, Micrometer, Kotlin and kotlinx versions that Boot 4.2 pins.
- `testOnSpring7` becomes `testOnLatestSpring`.
- The compiler stays Kotlin 2.4.21.

### The next time a line ends

When the open-source support of the oldest line ends, the floor moves to
the next line without a further ADR: a commit that raises the catalog, an
entry in the changelog, and the table "Requirements" in the README. An
ADR is needed only when the change needs a change to the public API, or
when a line is to be kept beyond its support. A release does not have to
follow; the checklist in `docs/releasing.md` asks for the lines before
each one.

### Renovate

The rules that switch updates off for a floor line are replaced by rules
that hold it below the next line: `spring-boot` below 4.2, `spring` below
7.1, `micrometer` below 1.18. Patches then arrive on their own; today
they do not, which is why the catalog names Boot 4.0.9 while 4.0.11 is
out. The floors of Kotlin, coroutines and serialization stay switched
off, because Boot pins an exact version there. The rule that holds Kotlin
below 2.5 is removed.

### What stays as it is

- Applications on Boot 4.0 are not refused at startup. The starter's
  check still asks for the major 4 (ADR 0024 decided against a check of
  the kotlinx versions), and its message about Boot 3 stays true.
- Java 17, PostgreSQL, Jackson and the Servlet API keep their versions;
  their floors have reasons of their own (ADR 0003, 0004, 0012, 0021).
- Kotlin 2.5 as the compiler is a change of its own. Besides the 17
  places, an earlier trial found tests that need the standard library of
  2.5 and get the floor's at runtime.
- 0.5.0 on Maven Central keeps its versions.

### Tests

- `pendenz-spring`: the existing tests on 7.0 and on 7.1.
- The starter: the existing tests on Boot 4.1 and on Boot 4.2.
- `compatibility/`: the consumer compiles with Kotlin 2.3.21. Its source
  folder `kotlin22` is renamed to `kotlin-floor`, so that the next raise
  does not touch it.
- `examples/spring` runs on exactly the versions of Boot 4.1.4.
- Counter-check, once by hand: with language level 2.4, a Kotlin 2.3.21
  consumer should still compile, and one with 2.2.21 should be refused,
  by Kotlin's rule that a compiler reads the metadata of the next version.

## Rejected alternatives

- **Leave the versions and document the end of support.** Everything
  works on the old lines and on the new ones, so nothing forces the
  change this week. It leaves an affected `spring-beans` in the POM,
  keeps Kotlin 2.5 out, and promises support on lines that get no free
  fixes themselves.
- **Keep Spring Framework 6.2 in `pendenz-spring`, raise the rest.** The
  code runs on it today, at the price of one test run. Its applications
  are Spring 6.2 without Boot, since Boot 3 is not supported (ADR 0024),
  and they would stay on a line without free security fixes.
- **Compile against 7.0 and keep 6.2 as a third test run**, without
  naming it in the POM. Removes the affected version and keeps the
  promise, but binds the code to the API of two majors, for a line whose
  free support ended six months ago.
- **Go to Boot 4.2 at once.** One line less to test. Leaves out Boot 4.1,
  which has open-source support until 2027-07-31.
- **Refuse Boot 4.0 at startup.** The tests pass on it, so the check
  would stop applications that work.

## Consequences

- An application on Spring Framework 6.2 or Boot 4.0 is outside what is
  supported and tested. In the trial it worked; a later version may use
  what these lines lack, and then fails with `NoSuchMethodError` at the
  call, not at startup.
- A Kotlin application needs Kotlin 2.3 or later by the README. Kotlin
  2.2 could read the modules in the trial, which is not promised.
- An application without Boot's dependency management resolves
  serialization 1.11.0, Spring 7.0.12 and Micrometer 1.17.4 at least.
- Library code may use Kotlin 2.3 and serialization 1.11.
- No change to the public API and none to the schema.
- The build gets a third Spring-related test run. Its share of the build
  time was not measured on its own; four such runs in parallel took 31
  seconds together, with the classes already compiled.
- The floor moves about every six months, with the lines of Spring Boot.
  The next date is 2027-07-31.
- The three older ADRs get a note that points here. README,
  `docs/spring.md`, `docs/development.md`, the changelog and the comments
  in the catalog, `renovate.json` and the build files change with the
  implementation.

## Decisions taken with the acceptance (2026-12-27)

The maintainer took the proposal of the draft for each.

1. Spring Framework 6.2 is dropped, 7.0 is the minimum; it is neither
   the compile version nor a further test run.
2. The other floors rise to Boot 4.1 with Kotlin 2.3 and serialization
   1.11, and to Micrometer 1.17.
3. The next raise follows the rule above, without an ADR.
4. The starter runs its tests on the newest Boot line in every build, not
   only at night.
5. Boot 4.0 is accepted at startup, and nothing is logged.
6. Patches of the floor lines arrive through Renovate.

Noted during implementation:

- The second run of the starter takes its versions from Boot 4.2's own
  dependency management, `spring-boot-dependencies` as an enforced
  platform, instead of a list of versions in the catalog. It therefore
  runs with everything that line pins, Testcontainers and HikariCP
  included. Added to a copy of the runtime classpath, as the other second
  runs are built, the platform had no effect and the tests ran on 4.1
  unnoticed; the run has a configuration of its own, and its classpath was
  read once to confirm 4.2.1.
- The floor of serialization is now in the line `coroutines-latest` is
  in, 1.11. The Renovate rule that covered both libraries is two rules,
  or it would have switched off `coroutines-latest` as well.
- Hibernate is held at 7.4 by a Renovate rule, the line both supported
  Boot lines pin. The draft did not say how it is held.
- The Renovate rules were not run through Renovate's validator; whether
  patches arrive shows with its next run.
- The counter-check: with language level 2.4 the consumer compiles with
  Kotlin 2.3.21 and is refused with 2.2.21. `compatibility/` therefore
  notices a language level two steps above the floor, not one.
- The two runs of the starter's 100 tests take about as long as each
  other, 14 seconds of test time each on the maintainer's machine.
- No source file of a module changed, and no API file.
