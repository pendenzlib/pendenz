plugins {
    id("pendenz.published-library")
    id("pendenz.kotlin-serialization")
    java
}

description = "Spring Boot 4 starter for Pendenz: the queue, its worker and its checks from configuration."

dependencies {
    api(project(":pendenz-spring"))
    api(project(":pendenz-core-java"))
    api(libs.spring.boot.starter.jdbc)
    // Configured when the application has them on its classpath (ADR 0023, ADR 0079).
    compileOnly(libs.spring.boot.health)
    compileOnly(project(":pendenz-micrometer"))
    compileOnly(project(":pendenz-postgres-notify"))

    testImplementation(testFixtures(project(":pendenz-core")))
    testImplementation(project(":pendenz-micrometer"))
    testImplementation(project(":pendenz-postgres-notify"))
    testImplementation(libs.spring.boot.starter.actuator)
    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.spring.boot.configuration.metadata)
    testImplementation(libs.awaitility)
    testImplementation(libs.awaitility.kotlin)
    testImplementation(libs.postgresql)
}

// The same tests once more on the newest Spring Boot line, so the starter compiled against the oldest
// supported one is shown to work on both (ADR 0081). The platform is enforced, as Spring Boot's
// dependency management is in an application: Spring, Micrometer and the Kotlin libraries follow it.
val latestSpringBootTestRuntimeClasspath: Configuration =
    configurations.create("latestSpringBootTestRuntimeClasspath") {
        isCanBeConsumed = false
        extendsFrom(configurations.testRuntimeClasspath.get())
        attributes.addAllLater(configurations.testRuntimeClasspath.get().attributes)
    }

dependencies {
    latestSpringBootTestRuntimeClasspath(enforcedPlatform(libs.spring.boot.dependencies.latest))
}

val testOnLatestSpringBoot =
    tasks.register<Test>("testOnLatestSpringBoot") {
        description = "Runs the tests on the newest Spring Boot line."
        group = "verification"
        testClassesDirs =
            sourceSets.test
                .get()
                .output.classesDirs
        classpath = sourceSets.test.get().output + sourceSets.main.get().output + latestSpringBootTestRuntimeClasspath
        // The copy does not carry the build dependencies, such as the jars of other projects.
        dependsOn(configurations.testRuntimeClasspath)
    }

tasks.check { dependsOn(testOnLatestSpringBoot) }
