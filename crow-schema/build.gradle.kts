plugins {
    alias(libs.plugins.kotlin.jvm)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Type-safe validation schemas, JSON Schema export, and signal-backed reactive forms for Crow."

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    api(project(":crow-signals"))
    api(project(":crow-runtime"))
    testImplementation(kotlin("test"))
}
