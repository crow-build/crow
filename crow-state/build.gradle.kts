plugins {
    alias(libs.plugins.kotlin.jvm)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Reactive stores, middleware, undo/redo, time travel, and typed Owner-scoped statecharts for Crow."

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    api(project(":crow-signals"))
    api(project(":crow-runtime"))
    api(libs.kotlinx.coroutines.core)
    testImplementation(kotlin("test"))
}
