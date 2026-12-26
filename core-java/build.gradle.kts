plugins {
    id("pendenz.published-library")
    java
    id("pendenz.latest-libraries-test")
}

description = "The Java facade of Pendenz: blocking calls, builders and handlers without coroutines."

dependencies {
    api(project(":pendenz-core"))
    implementation(libs.slf4j.api)

    testImplementation(testFixtures(project(":pendenz-core")))
    testImplementation(libs.awaitility)
    testImplementation(libs.logback.classic)
}
