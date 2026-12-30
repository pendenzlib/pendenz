plugins {
    id("pendenz.published-library")
    id("pendenz.kotlin-serialization")
    `java-test-fixtures`
    id("pendenz.latest-libraries-test")
}

description =
    "A task queue for the JVM that stores its tasks as rows in your own tables: queue, worker and PostgreSQL store."

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    implementation(libs.slf4j.api)

    // The PostgreSQL test helper, shared with the tests of the other modules.
    testFixturesImplementation(libs.junit.jupiter)
    testFixturesImplementation(libs.testcontainers.postgresql)
    testFixturesImplementation(libs.embedded.postgres)
    testFixturesImplementation(enforcedPlatform(libs.embedded.postgres.binaries.bom))
    testFixturesImplementation(libs.postgresql)
    testFixturesImplementation(libs.slf4j.api)
    testFixturesImplementation(libs.kotlinx.coroutines.core)
    testFixturesImplementation(libs.awaitility)
    testFixturesImplementation(libs.awaitility.kotlin)
    testFixturesImplementation(libs.assertj.core)

    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.awaitility)
    testImplementation(libs.awaitility.kotlin)
    testImplementation(libs.logback.classic)
}

// Tests run the statements of these pages, so a change to one is a reason to run the tests.
tasks.withType<Test>().configureEach {
    inputs
        .files(
            rootProject.layout.projectDirectory.file("docs/sql-recipes.md"),
            rootProject.layout.projectDirectory.file("docs/guide.md"),
        ).withPropertyName("sqlOfTheDocumentation")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

// How many random sequences RandomSequenceEndToEndTest runs and with which seed it begins, unless its defaults suffice.
listOf("pendenz.randomSequences", "pendenz.firstRandomSeed").forEach { name ->
    providers.gradleProperty(name).orNull?.let { value ->
        tasks.withType<Test>().configureEach { systemProperty(name, value) }
    }
}

// The fixtures are for this repository's tests, not for users.
val javaComponent = components["java"] as AdhocComponentWithVariants
javaComponent.withVariantsFromConfiguration(configurations["testFixturesApiElements"]) { skip() }
javaComponent.withVariantsFromConfiguration(configurations["testFixturesRuntimeElements"]) { skip() }
// The publish plugin adds the sources variant only after this script has been evaluated.
afterEvaluate {
    javaComponent.withVariantsFromConfiguration(configurations["testFixturesSourcesElements"]) { skip() }
}
