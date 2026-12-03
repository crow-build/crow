plugins {
    alias(libs.plugins.kotlin.jvm)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Pure-JVM durable agent harness for Crow: append-only event log, inbox, schema-typed tools, OpenRouter provider, deferred approvals, provenance tracking, vault placeholders, privacy receipts, deterministic replay, and archive export."

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    api(project(":crow-signals"))
    api(project(":crow-schema"))
    api(libs.kotlinx.coroutines.core)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.core)
}
