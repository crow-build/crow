import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.gradle.jvm.tasks.Jar
import org.gradle.plugins.signing.Sign

plugins {
    `maven-publish`
    signing
    id("crow.dokka")
}

group = providers.gradleProperty("crow.group").get()

version = providers.gradleProperty("crow.version").get()

// Maven Central requires a -javadoc.jar on every artifact. It holds one page linking to the
// module's API reference on crow.build: the full Dokka HTML was 31 MB of every 46 MB release,
// Central's monthly limits count release size, and IDEs read KDoc from the sources jar anyway.
val javadocJar =
    tasks.register<Jar>("javadocJar") {
        archiveClassifier.set("javadoc")
        val moduleName = project.name
        val apiUrl = "https://crow.build/api/$moduleName/"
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

// Plain Kotlin/JVM library.
pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
    extensions.configure<JavaPluginExtension> {
        withSourcesJar()
    }
    publishing {
        publications {
            register<MavenPublication>("maven") {
                from(components["java"])
                artifact(javadocJar)
            }
        }
    }
}

// Bill of Materials (BOM) platform module (crow-bom).
pluginManager.withPlugin("java-platform") {
    publishing {
        publications {
            register<MavenPublication>("bom") {
                from(components["javaPlatform"])
            }
        }
    }
}

// Android library (AGP 9).
pluginManager.withPlugin("com.android.library") {
    extensions.configure<LibraryExtension> {
        publishing {
            singleVariant("release") {
                withSourcesJar()
            }
        }
    }
    afterEvaluate {
        publishing {
            publications {
                register<MavenPublication>("release") {
                    from(components["release"])
                    artifact(javadocJar)
                }
            }
        }
    }
}

val pomName = providers.provider { project.name }
val pomDescription = providers.provider {
    project.description?.takeIf { it.isNotBlank() } ?: "Crow UI framework module: ${project.name}"
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set(pomName)
            description.set(pomDescription)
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
            url = uri(rootProject.layout.buildDirectory.dir("local-maven-repo"))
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
