// A module published to Maven Central: applying this plugin is what makes a module a published
// artifact, with explicit API, the Kotlin floor of ADR 0024, Dokka and the POM.
import org.gradle.accessors.dm.LibrariesForLibs

plugins {
    id("pendenz.kotlin-common")
    id("org.jetbrains.dokka")
    id("com.vanniktech.maven.publish")
}

val libs = the<LibrariesForLibs>()

// A KDoc link Dokka cannot resolve fails the generation of the API docs, which CI runs; the local
// build does not run Dokka.
dokka {
    dokkaPublications.html {
        failOnWarning.set(true)
    }
}

kotlin {
    // Every public signature must be declared public explicitly: no accidental API.
    explicitApi()
    // The standard library the published metadata names: the floor, not the compiler's own,
    // or an application on that Kotlin would resolve a standard library it cannot read (ADR 0024).
    coreLibrariesVersion = libs.versions.kotlin.floor.get()
}

// The language and API level of the oldest Kotlin a supported framework ships, so its
// compiler can read these classes; the compiler itself stays the newest (ADR 0024).
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileKotlin") {
    compilerOptions {
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_3)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_3)
        // Interface defaults as JVM default methods only, without DefaultImpls classes: nothing compiled
        // against an older Pendenz exists yet, and Java implementers see real default methods
        jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY)
    }
}

// NameRulesTest compares the sources with the list of names, so a line lost in the list alone has to
// rerun the tests (ADR 0082).
tasks.withType<Test>().configureEach {
    inputs
        .files(fileTree("names"))
        .withPropertyName("listOfNames")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // Only the order when both are asked for: a build alone does not write the list, so a missing line fails
    mustRunAfter("namesDump")
}

val nameTool =
    configurations.create("nameTool") {
        isCanBeConsumed = false
    }
dependencies {
    nameTool(testFixtures(project(":pendenz-core")))
}

// Writes names/<module>.txt, as apiDump writes the file of the public API.
tasks.register<JavaExec>("namesDump") {
    group = "verification"
    description = "Writes the list of the types, functions and fields of this module."
    classpath = nameTool
    mainClass.set("io.github.pendenzlib.testing.NamesDumpMainKt")
    val sources = layout.projectDirectory.dir("src/main/kotlin")
    val list = layout.projectDirectory.file("names/${project.name}.txt")
    inputs.dir(sources).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(list)
    args(sources.asFile.path, list.asFile.path)
}

// The version a running application can read from the jar, as the MCP server reports it to its clients
tasks.named<Jar>("jar") {
    manifest {
        attributes("Implementation-Title" to project.name, "Implementation-Version" to project.version)
    }
}

mavenPublishing {
    publishToMavenCentral()
    // Signs only when a key is given, so builds without one can still publish to Maven Local. A Gradle
    // property is read from -P, ~/.gradle/gradle.properties and ORG_GRADLE_PROJECT_signingInMemoryKey alike.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }
    coordinates(
        groupId = project.group.toString(),
        artifactId = project.name,
        version = project.version.toString(),
    )
    pom {
        name.set(project.name)
        // Read when the POM is written, after the module's build script has set its own description
        description.set(provider { requireNotNull(project.description) { "${project.path} has no description" } })
        url.set("https://github.com/pendenzlib/pendenz")
        licenses {
            license {
                name.set("Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("daniel-laskow")
                name.set("Daniel Laskow")
            }
        }
        scm {
            url.set("https://github.com/pendenzlib/pendenz")
            connection.set("scm:git:https://github.com/pendenzlib/pendenz.git")
            developerConnection.set("scm:git:ssh://git@github.com/pendenzlib/pendenz.git")
        }
    }
}
