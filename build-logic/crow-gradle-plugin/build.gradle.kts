import java.util.Properties
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.gradle.jvm.tasks.Jar
import org.gradle.plugins.signing.Sign

plugins {
    kotlin("jvm")
    kotlin("plugin.sam.with.receiver")
    `java-gradle-plugin`
    `maven-publish`
    signing
}

samWithReceiver {
    annotation("org.gradle.api.HasImplicitReceiver")
}

val rootProps =
    Properties().apply {
        val f = file("../../gradle.properties")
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
    "Crow Android Gradle plugins (build.crow.app and build.crow.routes) reading crow.jsonc and generating @CrowApp / file-based routes."

kotlin {
    jvmToolchain(17)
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
        val apiUrl = "https://crow.build/docs/installation"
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
    implementation("build.crow:crow-codegen:$version")
    // Crow's K2 compiler plugin is pinned to this exact Kotlin version; exposing KGP at runtime
    // ensures AGP 9's built-in Kotlin runs the matching compiler in standalone Gradle projects.
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:${libs.versions.kotlin.get()}")
    compileOnly("com.android.tools.build:gradle:${libs.versions.agp.get()}")

    testImplementation(kotlin("test"))
    testImplementation("com.android.tools.build:gradle:${libs.versions.agp.get()}")
}

tasks.withType<Test>().configureEach {
    // Keep ProjectBuilder release-signing tests independent of any CROW_RELEASE_* vars in the
    // caller's shell.
    listOf(
            "CROW_RELEASE_STORE_FILE",
            "CROW_RELEASE_STORE_PASSWORD",
            "CROW_RELEASE_KEY_ALIAS",
            "CROW_RELEASE_KEY_PASSWORD",
        )
        .forEach { environment.remove(it) }
}

gradlePlugin {
    plugins {
        create("routes") {
            id = "build.crow.routes"
            displayName = "Crow Routes Gradle Plugin"
            description = "File-based routing code generator for Crow Android apps."
            implementationClass = "crow.routes.gradle.RoutesPlugin"
        }
        create("app") {
            id = "build.crow.app"
            displayName = "Crow App Gradle Plugin"
            description =
                "Configures AGP, dependencies, compiler plugin, and entry-point codegen from crow.jsonc."
            implementationClass = "crow.app.gradle.CrowAppPlugin"
        }
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        if (name == "pluginMaven") {
            artifact(javadocJar)
        }
        val pubName = name
        pom {
            name.set(
                when (pubName) {
                    "appPluginMarkerMaven" -> "Crow App Gradle Plugin Marker"
                    "routesPluginMarkerMaven" -> "Crow Routes Gradle Plugin Marker"
                    else -> "crow-gradle-plugin"
                }
            )
            description.set(
                when (pubName) {
                    "appPluginMarkerMaven" -> "Gradle plugin marker for build.crow.app."
                    "routesPluginMarkerMaven" -> "Gradle plugin marker for build.crow.routes."
                    else -> project.description
                }
            )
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

    repositories {
        maven {
            name = "localStaging"
            url = uri(layout.projectDirectory.dir("../../build/local-maven-repo"))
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
