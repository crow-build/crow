plugins {
    alias(libs.plugins.kotlin.jvm)
    id("crow.publish")
    id("crow.abi")
}

description = "Kotlin K2 compiler plugin for Crow @Ui lowering and diagnostics."

kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.add("org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi")
        optIn.add("org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI")
    }
}

dependencies {
    compileOnly(libs.kotlin.compiler.embeddable)

    testImplementation(libs.kotlin.compiler.embeddable)
    testImplementation(kotlin("test"))
    // Classes the compiled test snippets run against (crow-runtime and crow-inject are compiled
    // with this plugin).
    testImplementation(project(":crow-runtime"))
    testImplementation(project(":crow-inject"))
    testImplementation(project(":crow-state"))
    // File-route pages and `crow.router.Route` (Screen graphs under RouterHost, CR2001's route rule).
    testImplementation(project(":crow-router"))
}

tasks.test {
    dependsOn(tasks.jar)
    systemProperty("crow.plugin.jar", tasks.jar.get().archiveFile.get().asFile.absolutePath)
    // DiagnosticsDocsTest checks the diagnostics reference page; without this input an edited
    // page leaves the test up to date and it never runs.
    inputs
        .file(rootProject.layout.projectDirectory.file("site/content/docs/reference/diagnostics.mdx"))
        .withPropertyName("diagnosticsReference")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
