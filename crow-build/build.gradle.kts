import java.time.Duration

plugins {
    alias(libs.plugins.kotlin.jvm)
    application
    id("crow.publish")
    id("crow.abi")
}

description =
    "Crow zero-Gradle, zero-AGP Android build engine and persistent crow-daemon: crow.jsonc/crow.toml manifest IR, Maven/AAR resolver, project scaffolder, Android APK pipeline, and LiveProtocol v2 host."

kotlin {
    explicitApi()
    jvmToolchain(17)
}

application {
    applicationName = "crow-daemon"
    mainClass.set("crow.daemon.CrowDaemonMain")
}

val crowVersion = providers.gradleProperty("crow.version").orElse("0.1.0").get()

tasks.named<Jar>("jar") {
    manifest {
        attributes("Implementation-Version" to crowVersion)
    }
}

dependencies {
    api("build.crow:crow-codegen:$crowVersion")
    api(project(":crow-schema"))
    api(project(":crow-live"))
    implementation(libs.kotlin.compiler.embeddable)
    implementation(libs.kotlin.build.tools.api)
    implementation(libs.kotlin.build.tools.impl) {
        // JS/Wasm-only TypeScript declaration exporter (~10.85 MB); Crow only compiles JVM/Android.
        exclude(group = "org.jetbrains.kotlin", module = "typescript-export-standalone-embeddable")
    }
    implementation(project(":crow-compiler"))
    implementation("org.ow2.asm:asm:9.11.1")
    // Shipped in crow-daemon/lib so `hostTestLibraries()` provides JUnit 4, Hamcrest, and
    // kotlin-test to `crow test`, `crow preview`, `crow_session`, and `crow lsp` when a project's
    // `testDependencies` omit them (e.g. declaring only `crow-ui-test` and `crow-runtime-test`).
    // Never loaded inside crow-daemon itself; only forwarded to test / forked worker classpaths.
    implementation("junit:junit:4.13.2")
    runtimeOnly(kotlin("test-junit"))
    // Compile-only for WorkerMain / PreviewWorkerSuite, which only ever execute inside the forked
    // HeadlessWorker JVM (never loaded inside crow-daemon).
    compileOnly("org.robolectric:robolectric:4.18.1")

    testImplementation(kotlin("test"))
}

evaluationDependsOn(":crow-compiler")
evaluationDependsOn(":crow-signals")
evaluationDependsOn(":crow-runtime")
evaluationDependsOn(":crow-runtime-test")

val compilerJarTask = project(":crow-compiler").tasks.named<Jar>("jar")
val signalsJarTask = project(":crow-signals").tasks.named<Jar>("jar")
val runtimeJarTask = project(":crow-runtime").tasks.named<Jar>("jar")
val runtimeTestJarTask = project(":crow-runtime-test").tasks.named<Jar>("jar")

val headlessStageModules =
    listOf(
        "crow-bom",
        "crow-signals",
        "crow-runtime",
        "crow-runtime-test",
        "crow-router",
        "crow-image",
        "crow-motion",
        "crow-store",
        "crow-schema",
        "crow-color",
        "crow-inject",
        "crow-ui",
        "crow-agent-bridge",
        "crow-live-android",
        "crow-ui-test",
        "crow-symbols",
        "crow-material3",
        "crow-lens",
    )

tasks.withType<Test>().configureEach {
    dependsOn(compilerJarTask, signalsJarTask, runtimeJarTask, runtimeTestJarTask)
    dependsOn(headlessStageModules.map { ":$it:publishAllPublicationsToLocalStagingRepository" })
    systemProperty("crow.plugin.jar", compilerJarTask.get().archiveFile.get().asFile.absolutePath)
    systemProperty("crow.signals.jar", signalsJarTask.get().archiveFile.get().asFile.absolutePath)
    systemProperty("crow.runtime.jar", runtimeJarTask.get().archiveFile.get().asFile.absolutePath)
    systemProperty(
        "crow.runtime.test.jar",
        runtimeTestJarTask.get().archiveFile.get().asFile.absolutePath,
    )
    systemProperty(
        "crow.local.repo",
        rootProject.layout.buildDirectory.dir("local-maven-repo").get().asFile.absolutePath,
    )
    systemProperty("crow.version", crowVersion)
    systemProperty("crow.repo.root", rootProject.projectDir.absolutePath)
    systemProperty("crow.daemon.runtime.cp", configurations.runtimeClasspath.get().asPath)
    // Overrides the root's 15-minute hang limit: this suite runs real builds, headless sessions and
    // incremental-compile property tests (about 9 minutes on an M1 Pro, more than 15 on CI's
    // 2-core runner).
    timeout.set(Duration.ofMinutes(30))
}

// The parity check of docs/proposal/BUILD-PATHS.md §4: builds apps/showcase with crow-build and
// compares it with the APK Gradle + AGP built. Needs the Android SDK (and the network the first
// time
// crow-build resolves showcase's dependencies). Run through the root `checkBuildParity` task.
val parityTest =
    tasks.register<Test>("parityTest") {
        description =
            "Builds apps/showcase with crow-build and compares it with Gradle's debug APK (and release AAB when signing env is set)."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter { includeTestsMatching("crow.build.parity.*") }
        dependsOn(":apps:showcase:assembleDebug", ":publishToLocalStaging")
        systemProperty(
            "crow.parity.gradleApk",
            rootProject
                .file("apps/showcase/build/outputs/apk/debug/showcase-debug.apk")
                .absolutePath,
        )
        // The release App Bundle comparison needs Gradle's signed release AAB, and release signing
        // never falls back to a debug key: it runs when release signing env is set
        // (scripts/check-build-parity.sh supplies a throwaway key) and is skipped otherwise.
        if (providers.environmentVariable("CROW_RELEASE_STORE_FILE").isPresent) {
            dependsOn(":apps:showcase:bundleRelease")
            systemProperty(
                "crow.parity.gradleAab",
                rootProject
                    .file("apps/showcase/build/outputs/bundle/release/showcase-release.aab")
                    .absolutePath,
            )
        }
        systemProperty("crow.parity.project", rootProject.file("apps/showcase").absolutePath)
        systemProperty(
            "crow.parity.repo",
            rootProject.layout.buildDirectory.dir("local-maven-repo").get().asFile.absolutePath,
        )
        systemProperty("crow.version", crowVersion)
        systemProperty("crow.repo.root", rootProject.projectDir.absolutePath)
        outputs.upToDateWhen { false } // a check of other projects' outputs: always run it
        maxHeapSize = "4g" // a full in-process K2 compile and D8 of showcase
    }

tasks.named<Test>("test") {
    filter { excludeTestsMatching("crow.build.parity.*") }
    // PublishedSchemaTest compares these site files with the schema; track them so an edit reruns it.
    inputs
        .files(
            rootProject.layout.projectDirectory.file("site/public/schemas/crow.v1.schema.json"),
            rootProject.layout.projectDirectory.file("site/content/docs/reference/crow-jsonc.mdx"),
        )
        .withPropertyName("publishedSchemaFiles")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
