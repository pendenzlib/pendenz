# Test database: Testcontainers with embedded PostgreSQL as fallback

- Status: accepted
- Date: 2026-10-18

## Context

The claim query depends on `FOR UPDATE SKIP LOCKED`, the payload column on
`jsonb`. H2 has neither; tests against H2 would not check what matters.
Testcontainers provides a real PostgreSQL but needs Docker. Not every
developer machine has Docker, and on the machine where Pendenz is being
built it was not reachable when the first feature was written.

## Decision

The test helper `PostgresDatabase` starts PostgreSQL through Testcontainers
when Docker is reachable, and otherwise through the embedded PostgreSQL of
`io.zonky.test:embedded-postgres`, which runs real PostgreSQL binaries as a
process of the current user. Both are real PostgreSQL servers. The test log
states which path was taken.

CI runs on GitHub runners with Docker and therefore through Testcontainers.

## Rejected alternatives

- **Testcontainers only.** Tests could not run on machines without Docker.
  That contradicts principle 9, testable without infrastructure.
- **Embedded PostgreSQL only.** Does not work on every platform and does not
  reflect the version users run in production.
- **H2 in PostgreSQL mode.** Knows neither `SKIP LOCKED` nor `jsonb`.

## Consequences

- One additional test dependency. The core is untouched.
- Tests may run at different speeds on the two paths; assertions therefore
  wait on states with Awaitility, not on time.

Amended on review (2026-10-25): the embedded fallback ran whatever
PostgreSQL its library brought, 14, while Testcontainers ran 17, so the
same tests checked two majors depending on the machine. Both paths now
run PostgreSQL 17: the Testcontainers image `postgres:17-alpine`, the
embedded binaries through `embedded-postgres-binaries-bom` 17.x in the
version catalog. The two are raised together.

Amended (2026-12-26): `-Ppendenz.testPostgres` names another major for the
Testcontainers image; without Docker such a run fails instead of testing
the embedded 17. A nightly workflow runs the tests on the supported majors
besides 17, today 15, 16, 18 and 19. A pull request is still tested on 17
alone, so that it does not wait for four more runs. Before the amendment
the tests passed once on each of 14, 15, 16, 18 and 19; 14 is left out
because its support ended on 2026-11-12.
