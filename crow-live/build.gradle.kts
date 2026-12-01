plugins {
    alias(libs.plugins.kotlin.jvm)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Crow Live Android host hot-reload engine: warm K2 compiler, delta-DEX pusher, signal graph inspector, and LiveProtocol v2."

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    api(project(":crow-signals"))
    api(project(":crow-runtime"))
    implementation(libs.kotlin.compiler.embeddable)
    implementation(project(":crow-compiler"))
    implementation("org.ow2.asm:asm:9.11.1")

    testImplementation(kotlin("test"))
}

evaluationDependsOn(":crow-compiler")

val compilerJarTask = project(":crow-compiler").tasks.named<Jar>("jar")

tasks.withType<Test>().configureEach {
    dependsOn(compilerJarTask)
    systemProperty("crow.plugin.jar", compilerJarTask.get().archiveFile.get().asFile.absolutePath)
}
