pluginManagement {
    // Shared Android codegen (crow-codegen) + Gradle plugins (build-logic).
    includeBuild("crow-codegen")
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
        google()
    }
}

rootProject.name = "crow"

includeBuild("crow-codegen")

includeBuild("build-logic")

include(":crow-bom")

include(":crow-signals")

include(":crow-compiler")

include(":crow-runtime")

include(":crow-runtime-test")

include(":crow-router")

include(":crow-image")

include(":crow-query")

include(":crow-store")

include(":crow-state")

include(":crow-color")

include(":crow-schema")

include(":crow-inject")

include(":crow-motion")

include(":crow-ui")

include(":crow-agent")

include(":crow-agent-android")

include(":crow-agent-bridge")

include(":crow-agent-ui")

include(":crow-ui-test")

include(":crow-build")

include(":crow-live")

include(":crow-live-android")

include(":crow-guide")

include(":crow-markdown")

include(":crow-genui")

include(":crow-media")

include(":crow-system")

include(":crow-material3")

include(":crow-lens")

include(":crow-lens-agent")

include(":crow-symbols")

include(":apps:showcase")

include(":apps:raven")

include(":benchmarks:e1")

include(":benchmarks:pokedex-crow")

include(":benchmarks:e2-crow")

include(":benchmarks:e2-compose")

include(":benchmarks:glass-lab")
include(":benchmarks:stream-md")
include(":benchmarks:text-rtl")
include(":benchmarks:splash-crow")
include(":benchmarks:splash-androidx")
