plugins {
    alias(libs.plugins.kotlin.jvm)
    id("crow.publish")
    id("crow.abi")
}

description = "Owner-scoped dependency injection runtime for Crow."

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    api(project(":crow-runtime"))
    testImplementation(kotlin("test"))
}

configurations
    .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
    .configureEach {
        dependencies.add(project.dependencies.project(":crow-compiler"))
    }
