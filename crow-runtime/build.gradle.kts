plugins {
    alias(libs.plugins.kotlin.jvm)
    id("crow.publish")
    id("crow.abi")
}

description = "Crow UI runtime: @Ui annotations, control flow, navigation, and saved state."

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    api(project(":crow-signals"))
    testImplementation(kotlin("test"))
}

configurations
    .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
    .configureEach {
        dependencies.add(project.dependencies.project(":crow-compiler"))
    }
