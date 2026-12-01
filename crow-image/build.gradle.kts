plugins {
    alias(libs.plugins.kotlin.jvm)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Image caching, coalescing, disk cache, HTTP caching, and pluggable pipeline engine for Crow."

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    api(project(":crow-signals"))
    testImplementation(kotlin("test"))
}
