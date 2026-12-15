import java.time.Duration
import java.util.Properties
import java.util.zip.GZIPInputStream
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.gradle.jvm.tasks.Jar
import org.gradle.plugins.signing.Sign

plugins {
    alias(libs.plugins.kotlin.jvm)
    `maven-publish`
    signing
}

val rootProps =
    Properties().apply {
        val f = file("../gradle.properties")
        if (f.isFile) f.inputStream().use(::load)
    }

group =
    providers
        .gradleProperty("crow.group")
        .orElse(rootProps.getProperty("crow.group", "build.crow"))
        .get()

version =
    providers
        .gradleProperty("crow.version")
        .orElse(rootProps.getProperty("crow.version", "0.1.0"))
        .get()

description =
    "Pure-Kotlin, build-tool-agnostic Android code generators for Crow (@CrowApp, build.crow.routes)."

val generatedVersionDir = layout.buildDirectory.dir("generated/crow-version")
val crowVersionValue = version.toString()
// The one Kotlin pin (gradle/libs.versions.toml): crow-compiler is built against it, and
// generated code reads it as CrowVersion.KOTLIN.
val kotlinVersionValue = libs.versions.kotlin.get()
val agpVersionValue = libs.versions.agp.get()

val generateCrowVersion =
    tasks.register("generateCrowVersion") {
        group = "build"
        description = "Generates crow.codegen.CrowVersion from crow.version and the Kotlin/AGP pins."
        inputs.property("crowVersion", crowVersionValue)
        inputs.property("kotlinVersion", kotlinVersionValue)
        inputs.property("agpVersion", agpVersionValue)
        outputs.dir(generatedVersionDir)
        doLast {
            val outFile = generatedVersionDir.get().file("crow/codegen/CrowVersion.kt").asFile
            outFile.parentFile.mkdirs()
            outFile.writeText(
                """
            package crow.codegen

            /** Crow framework release version, generated from `crow.version` in `gradle.properties`. */
            public object CrowVersion {
                /** Current Crow framework version string (e.g. `"$crowVersionValue"`). */
                public const val CURRENT: String = "$crowVersionValue"

                /**
                 * The Kotlin version Crow is built with, generated from `gradle/libs.versions.toml`.
                 * Crow's K2 compiler plugin works only with this exact Kotlin compiler.
                 */
                public const val KOTLIN: String = "$kotlinVersionValue"

                /**
                 * The Android Gradle Plugin version Crow targets, generated from
                 * `gradle/libs.versions.toml`. Used by `crow new --gradle`.
                 */
                public const val AGP: String = "$agpVersionValue"
            }
            """
                    .trimIndent() + "\n"
            )
        }
    }

val generatedSymbolCatalogDir = layout.buildDirectory.dir("generated/symbol-catalog")
val symbolCatalogSource = file("../crow-symbols/data/rounded.txt.gz")

val generateSymbolCatalog =
    tasks.register("generateSymbolCatalog") {
        group = "build"
        description =
            "Generates the list of real Material Symbol names shipped by crow-symbols for build-time validation."
        inputs.file(symbolCatalogSource).withPathSensitivity(PathSensitivity.RELATIVE)
        outputs.dir(generatedSymbolCatalogDir)
        doLast {
            val names =
                GZIPInputStream(symbolCatalogSource.inputStream().buffered()).bufferedReader().useLines {
                    lines ->
                    lines
                        .map { it.substringBefore('\t').trim() }
                        .filter { it.isNotEmpty() }
                        .toSortedSet()
                }
            val outFile =
                generatedSymbolCatalogDir
                    .get()
                    .file("crow/codegen/symbols/material-symbols.txt")
                    .asFile
            outFile.parentFile.mkdirs()
            outFile.writeText(names.joinToString("\n", postfix = "\n"))
        }
    }

kotlin {
    explicitApi()
    jvmToolchain(17)
    sourceSets {
        main {
            kotlin.srcDir(generateCrowVersion.map { generatedVersionDir.get() })
            resources.srcDir(generateSymbolCatalog.map { generatedSymbolCatalogDir.get() })
        }
    }
}

java {
    withSourcesJar()
}

// Maven Central requires a -javadoc.jar on every artifact. It holds one page linking to the
// module's API reference on crow.build: the full Dokka HTML was 31 MB of every 46 MB release,
// Central's monthly limits count release size, and IDEs read KDoc from the sources jar anyway.
val javadocJar =
    tasks.register<Jar>("javadocJar") {
        archiveClassifier.set("javadoc")
        val moduleName = project.name
        val apiUrl = "https://crow.build/api/"
        val pageDir = layout.buildDirectory.dir("javadoc-page")
        inputs.property("apiUrl", apiUrl)
        doFirst {
            pageDir
                .get()
                .asFile
                .apply { mkdirs() }
                .resolve("index.html")
                .writeText(
                    "<!doctype html><meta charset=utf-8><title>$moduleName API</title>" +
                        "<meta http-equiv=refresh content=\"0; url=$apiUrl\">" +
                        "<p>The API reference for $moduleName is at <a href=\"$apiUrl\">$apiUrl</a>.</p>\n"
                )
        }
        from(pageDir)
    }

dependencies {
    testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofMinutes(15))
}

publishing {
    publications {
        register<MavenPublication>("maven") {
            from(components["java"])
            artifact(javadocJar)
            pom {
                name.set(project.name)
                description.set(project.description)
                url.set("https://github.com/crow-build/crow")
                licenses {
                    license {
                        name.set("Apache-2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("crow-build")
                        name.set("Crow Contributors")
                        url.set("https://github.com/crow-build")
                    }
                }
                scm {
                    url.set("https://github.com/crow-build/crow")
                    connection.set("scm:git:git://github.com/crow-build/crow.git")
                    developerConnection.set("scm:git:ssh://git@github.com/crow-build/crow.git")
                }
            }
        }
    }
    repositories {
        // Shared local staging repository with the root Crow build for CI dry runs and releases.
        maven {
            name = "localStaging"
            url = uri(layout.projectDirectory.dir("../build/local-maven-repo"))
        }
    }
}

val signingKey =
    providers
        .environmentVariable("SIGNING_KEY")
        .orElse(providers.gradleProperty("signingKey"))
        .orNull
val signingPassword =
    providers
        .environmentVariable("SIGNING_PASSWORD")
        .orElse(providers.gradleProperty("signingPassword"))
        .orNull
val requireSigning =
    providers.gradleProperty("crow.requireSigning").map { it.toBoolean() }.orElse(false).get()

signing {
    isRequired = requireSigning
    if (!signingKey.isNullOrBlank()) {
        useInMemoryPgpKeys(signingKey, signingPassword.orEmpty())
        sign(publishing.publications)
    } else if (requireSigning) {
        throw GradleException(
            "Signing is required (-Pcrow.requireSigning=true) but SIGNING_KEY (or -PsigningKey) is not set."
        )
    }
}

tasks.withType<AbstractPublishToMaven>().configureEach {
    dependsOn(tasks.withType<Sign>())
}
