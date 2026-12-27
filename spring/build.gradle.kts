plugins {
    id("pendenz.published-library")
    id("pendenz.kotlin-serialization")
    java
}

description = "Spring transaction support for Pendenz: tasks enqueued inside the caller's Spring transaction."

dependencies {
    api(project(":pendenz-core"))
    api(libs.spring.jdbc)
    // Only for recognising a JpaTransactionManager; applications without JPA do not need it.
    compileOnly(libs.spring.orm)

    testImplementation(testFixtures(project(":pendenz-core")))
    testImplementation(project(":pendenz-core-java"))
    testImplementation(libs.spring.orm)
    testImplementation(libs.spring.context)
    testImplementation(libs.awaitility)
    testImplementation(libs.awaitility.kotlin)
    testImplementation(libs.hibernate.core)
    testRuntimeOnly(libs.logback.classic)
}

// The same tests once more on the newest Spring Framework line, so the module compiled against the
// oldest supported one is shown to work on both (ADR 0081).
val latestSpringTestRuntimeClasspath: Configuration =
    configurations.testRuntimeClasspath.get().copyRecursive().apply {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.springframework") {
                useVersion(
                    libs.versions.spring.latest
                        .get(),
                )
            }
        }
    }

val testOnLatestSpring =
    tasks.register<Test>("testOnLatestSpring") {
        description = "Runs the tests on the newest Spring Framework line."
        group = "verification"
        testClassesDirs =
            sourceSets.test
                .get()
                .output.classesDirs
        classpath = sourceSets.test.get().output + sourceSets.main.get().output + latestSpringTestRuntimeClasspath
        // The copy does not carry the build dependencies, such as the jars of other projects.
        dependsOn(configurations.testRuntimeClasspath)
    }

tasks.check { dependsOn(testOnLatestSpring) }
