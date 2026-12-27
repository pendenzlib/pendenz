# Releasing

The steps of a release, in order. `X.Y.Z` is the version to release. A
version on Maven Central can be neither changed nor deleted, so everything
that can fail comes before the step "Publish". The steps that push, publish
or change settings on GitHub are done by the maintainer, not by an AI tool.

## 1. Decide whether `main` is ready

- [ ] The last run of [CI](https://github.com/pendenzlib/pendenz/actions/workflows/ci.yml)
      on `main` is green on every JDK.
- [ ] A run of
      [PostgreSQL versions](https://github.com/pendenzlib/pendenz/actions/workflows/postgres-versions.yml)
      on the commit to release is green. Its matrix, with the 17 of CI,
      holds the majors the
      [PostgreSQL project supports](https://www.postgresql.org/support/versioning/).
- [ ] No Dependabot alert is open, or each open one is dismissed with a
      reason.
- [ ] The oldest supported lines of Spring Boot, Spring Framework and
      Micrometer are still the ones to build on (ADR 0081). A line
      whose open-source support has ended is raised, or kept on purpose.
- [ ] No ADR is `proposed` whose change is already in `main`.
- [ ] No known defect loses work, runs it more often than documented or
      exposes data.

## 2. Check the documents

- [ ] `CHANGELOG.md`: "Unreleased" describes the final state against the
      last release, names every break, and names nothing that existed only
      in between. The diff of the API files shows what it has to cover:
      `git diff vA.B.C -- '*.api'`, with the last release as `vA.B.C`.
- [ ] `docs/upgrading.md` has the SQL for every change of the schema since
      the last release.
- [ ] The examples in `README.md` and `docs/` that changed since the last
      release do what the text around them says. The build compiles the
      Kotlin and Java ones and runs the SQL recipes; what an example does
      when it runs is not tested.
- [ ] The links to other sites in `README.md` and `docs/` still lead where
      they should. The build checks only the links between the files.
- [ ] The table "Requirements" in `README.md` matches the version catalog
      and the workflows.

## 3. Prepare the release commit

On a branch, in one commit `chore: release X.Y.Z`:

- [ ] `gradle.properties`: the version without `-SNAPSHOT`.
- [ ] `CHANGELOG.md`: the heading `[X.Y.Z] - YYYY-MM-DD` in place of
      "Unreleased", a short introduction below it, and the two links at the
      end of the file.
- [ ] `SECURITY.md`: the supported version.
- [ ] `README.md`: the note at the top, the versions and the text about the
      checkout under "Installation", and the row of the roadmap without
      "(unreleased)".
- [ ] `docs/spring.md`: the version of the starter.
- [ ] Nothing else names the old state:
      `git grep -nE 'SNAPSHOT|[Uu]nreleased' -- '*.md' '*.properties'`
      shows only places that are meant.
- [ ] `./gradlew build dokkaGenerate` is green.
- [ ] The pull request is merged and CI on `main` is green.

## 4. Upload

The upload needs `mavenCentralUsername`, `mavenCentralPassword`,
`signingInMemoryKey` and `signingInMemoryKeyPassword` as Gradle properties
outside the repository: in `~/.gradle/gradle.properties`, or as an
environment variable with the prefix `ORG_GRADLE_PROJECT_`. Without
`signingInMemoryKey` the build signs nothing and does not fail; the portal
then refuses the deployment.

- [ ] The working tree is clean and on the commit to release:
      `git switch main`, `git pull`, `git status`.
- [ ] `./gradlew publishToMavenCentral` uploads without publishing.
      `publishAndReleaseToMavenCentral` would publish at once and is not
      used.
- [ ] In the [Central Portal](https://central.sonatype.com/publishing/deployments)
      the deployment is validated, has the eight modules in version
      `X.Y.Z`, and each file has a signature `.asc`.

If something is wrong, drop the deployment in the portal, fix it on `main`
and start again at step 3. Up to here nothing is public but the commit.

## 5. Publish

- [ ] Publish the deployment in the portal. This cannot be undone.
- [ ] Tag the commit that was uploaded and push the tag:
      `git tag -a vX.Y.Z -m "Pendenz X.Y.Z"`, `git push origin vX.Y.Z`.
- [ ] Create the GitHub release from the tag, with the introduction from
      the changelog and a link to it.

## 6. Check what was published

It can take a while until the files are served.

- [ ] All eight modules answer with 200:

```bash
version=X.Y.Z
for module in core core-java serialization-jackson postgres-notify \
    mcp micrometer spring spring-boot-starter; do
  name="pendenz-$module"
  curl -s -o /dev/null -w "%{http_code} $name\n" \
    "https://repo1.maven.org/maven2/io/github/pendenzlib/$name/$version/$name-$version.pom"
done
```

- [ ] Three new projects outside this repository, with Maven Central as
      their only repository, run a task against PostgreSQL: the example of
      the README in Kotlin, the one of `docs/java.md`, and a Spring Boot
      application with the starter. One of them is built with Maven.

## 7. Open the next version

In one commit `chore: start X.Y.Z development`, with the next version:

- [ ] `gradle.properties`: the next version with `-SNAPSHOT`.
- [ ] `CHANGELOG.md`: an empty "Unreleased" and its link, comparing with
      the new tag.
- [ ] `README.md`: the note at the top says that the page describes `main`
      and links to the README of the tag. The versions under
      "Installation" follow with the first change that the released
      version does not have.
