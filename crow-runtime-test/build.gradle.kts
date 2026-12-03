plugins {
    alias(libs.plugins.kotlin.jvm)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Pure-JVM test harnesses (TestProcessHost, TestAppHost, TestNavRuntime) for Crow applications."

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    api(project(":crow-signals"))
    api(project(":crow-runtime"))
    testImplementation(kotlin("test"))
}
