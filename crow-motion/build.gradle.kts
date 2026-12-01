plugins {
    alias(libs.plugins.kotlin.jvm)
    id("crow.publish")
    id("crow.abi")
}

description = "Spring physics, animated values, and motion schemes for Crow."

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    api(project(":crow-signals"))
    testImplementation(kotlin("test"))
}
