// Crow's build logic: internal convention plugins (crow.abi, crow.dokka, crow.publish) in the root
// project, and the published user-facing Gradle plugins (build.crow.app, build.crow.routes) in the
// :crow-gradle-plugin subproject.
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"

include(":crow-gradle-plugin")

includeBuild("../crow-codegen")
