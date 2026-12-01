plugins {
    alias(libs.plugins.kotlin.jvm)
    id("crow.publish")
    id("crow.abi")
}

description = "Fine-grained synchronous reactive signals core for Crow."

kotlin {
    explicitApi()
    jvmToolchain(17)
    compilerOptions {
        optIn.add("crow.signals.GeneratedCodeApi")
    }
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach {
    // Seeds for the differential fuzzer (E3). CI runs the full 100k: -Pcrow.fuzz.seeds=100000
    systemProperty("crow.fuzz.seeds", providers.gradleProperty("crow.fuzz.seeds").getOrElse("2000"))
}
