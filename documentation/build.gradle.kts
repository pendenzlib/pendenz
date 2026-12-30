import org.jlleitschuh.gradle.ktlint.tasks.KtLintCheckTask

// Compiles the Kotlin and Java examples of the README and of docs/ against the modules, so an
// example that no longer fits the API fails the build, and checks the links between the Markdown
// files. Not published, and nothing here is run.
plugins {
    id("pendenz.kotlin-common")
    id("pendenz.kotlin-serialization")
}

dependencies {
    implementation(project(":pendenz-core"))
    implementation(project(":pendenz-core-java"))
    implementation(project(":pendenz-serialization-jackson"))
    implementation(project(":pendenz-postgres-notify"))
    implementation(project(":pendenz-mcp"))
    implementation(project(":pendenz-micrometer"))
    implementation(project(":pendenz-spring"))
    implementation(project(":pendenz-spring-boot-starter"))
    implementation(testFixtures(project(":pendenz-core")))
    implementation(libs.kotlinx.coroutines.slf4j)
    implementation(libs.slf4j.api)
    implementation(libs.jakarta.servlet.api)
    implementation(libs.assertj.core)
}

val writeExamples =
    tasks.register<DocumentationExamplesTask>("writeExamples") {
        description = "Writes a source file for each Kotlin and Java example of the documentation."
        group = "verification"
        pages.from(rootProject.file("README.md"), rootProject.fileTree("docs") { include("*.md") })
        kotlinImports.set(
            listOf(
                "documentation.*",
                "io.github.pendenzlib.*",
                // By name: with the asterisk alone the annotation of the same name in Kotlin wins
                "io.github.pendenzlib.Retention",
                "io.github.pendenzlib.claim.*",
                "io.github.pendenzlib.connection.ConnectionProvider",
                "io.github.pendenzlib.cycle.*",
                "io.github.pendenzlib.javaapi.*",
                "io.github.pendenzlib.listener.*",
                "io.github.pendenzlib.mcp.*",
                "io.github.pendenzlib.micrometer.*",
                "io.github.pendenzlib.payload.*",
                "io.github.pendenzlib.resource.*",
                "io.github.pendenzlib.schedule.*",
                "io.github.pendenzlib.schema.*",
                "io.github.pendenzlib.spring.*",
                "io.github.pendenzlib.spring.boot.*",
                "io.github.pendenzlib.store.*",
                "io.github.pendenzlib.worker.*",
                "io.github.pendenzlib.testing.MutableClock",
                "io.micrometer.core.instrument.Tags",
                "java.io.IOException",
                "java.time.*",
                "javax.sql.DataSource",
                "kotlinx.coroutines.*",
                "kotlinx.coroutines.slf4j.*",
                "kotlinx.serialization.*",
                "kotlinx.serialization.json.*",
                "org.assertj.core.api.Assertions.assertThat",
                "org.slf4j.LoggerFactory",
                "org.slf4j.MDC",
                "org.springframework.beans.factory.annotation.Qualifier",
                "org.springframework.context.annotation.Bean",
                "org.springframework.context.annotation.Configuration",
                "org.springframework.jdbc.core.simple.JdbcClient",
                "org.springframework.scheduling.support.CronExpression",
                "org.springframework.stereotype.Component",
                "org.springframework.stereotype.Service",
                "org.springframework.transaction.annotation.Transactional",
            ),
        )
        javaImports.set(
            listOf(
                "static documentation.JavaApplication.*",
                "documentation.JavaApplication.SendInvoice",
                "io.github.pendenzlib.*",
                "io.github.pendenzlib.cycle.*",
                "io.github.pendenzlib.jackson.*",
                "io.github.pendenzlib.javaapi.*",
                "io.github.pendenzlib.payload.*",
                "io.github.pendenzlib.resource.*",
                "io.github.pendenzlib.schema.*",
                "io.github.pendenzlib.store.*",
                "java.io.*",
                "java.time.*",
                "java.util.*",
                "static org.assertj.core.api.Assertions.assertThat",
                "org.slf4j.MDC",
            ),
        )
        kotlinSources.set(layout.buildDirectory.dir("generated/examples/kotlin"))
        javaSources.set(layout.buildDirectory.dir("generated/examples/java"))
    }

sourceSets.main {
    kotlin.srcDir(writeExamples.flatMap { it.kotlinSources })
    java.srcDir(writeExamples.flatMap { it.javaSources })
}

// An example opens a worker in a try statement and leaves the rest to the reader
tasks.compileJava { options.compilerArgs.add("-Xlint:-try") }

// The linter reads what is written by hand; the examples are laid out for the page they stand on
tasks.withType<KtLintCheckTask>().matching { it.name == "runKtlintCheckOverMainSourceSet" }.configureEach {
    setSource(layout.projectDirectory.dir("src/main/kotlin"))
}

val checkLinks =
    tasks.register<MarkdownLinkCheckTask>("checkLinks") {
        description = "Checks the links between the Markdown files of the repository."
        group = "verification"
        // CLAUDE.local.md is a file of one machine and not part of the repository
        pages.from(rootProject.fileTree(".") { include("*.md", "docs/**/*.md").exclude("CLAUDE.local.md") })
    }

tasks.check { dependsOn(checkLinks) }
