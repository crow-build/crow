import crow.gradle.AwaitRepo1ArtifactsTask
import crow.gradle.BundleCentralPortalTask
import crow.gradle.CentralPortalClient
import crow.gradle.DropCentralDeploymentTask
import crow.gradle.GenerateSiteCounterArtifactTask
import crow.gradle.PublishCentralDeploymentTask
import crow.gradle.UploadToCentralPortalTask
import crow.gradle.ValidateLocalStagingTask
import crow.gradle.VerifySiteSnippetFixturesTask
import crow.gradle.VerifySiteSnippetsTask
import java.time.Duration
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.application) apply false
    id("crow.dokka")
}

// Crow's module rule: a module that needs Android is an Android library; every other module is
// plain
// JVM. These are the modules that must stay JVM whatever they grow into, because host tools load
// them off-device: crow-compiler and crow-live (signals, runtime, state, inject) and crow-build
// (schema). An android.* reference here breaks the compiler plugin, hot reload, or the build
// engine.
val pureCoreModules =
    listOf(
        "crow-signals",
        "crow-runtime",
        "crow-runtime-test",
        "crow-state",
        "crow-schema",
        "crow-inject",
        "crow-agent",
    )

val checkCorePurity =
    tasks.register("checkCorePurity") {
        group = "verification"
        description = "Fails if a module that host tools load imports or references android.* APIs"
        val base = rootDir
        val roots = pureCoreModules.map { File(base, "$it/src/main") }
        inputs.files(roots.filter { it.exists() })
        doLast {
            val forbidden = Regex("""^\s*import\s+android\.|[^\w.]android\.[a-z]+\.[A-Za-z]""")
            val offenders =
                roots
                    .filter { it.exists() }
                    .flatMap { root ->
                        root
                            .walkTopDown()
                            .filter { it.isFile && it.extension == "kt" }
                            .toList()
                            .flatMap { file ->
                                file
                                    .readLines()
                                    .withIndex()
                                    .filter { (_, line) ->
                                        val trimmed = line.trimStart()
                                        !trimmed.startsWith("*") &&
                                            !trimmed.startsWith("//") &&
                                            forbidden.containsMatchIn(line)
                                    }
                                    .map { (i, line) ->
                                        "${file.relativeTo(base)}:${i + 1}: ${line.trim()}"
                                    }
                            }
                    }
            if (offenders.isNotEmpty()) {
                throw GradleException(
                    "Android APIs found in modules that host tools load:\n" +
                        offenders.joinToString("\n")
                )
            }
        }
    }

subprojects {
    if (name in pureCoreModules) {
        tasks.matching { it.name == "check" }.configureEach { dependsOn(checkCorePurity) }
    }
    // Fail hung test JVMs promptly instead of running for hours in CI. All Crow modules run on
    // JUnit 4 (junit:4.13.2), which has no global per-test timeout property; CI also runs
    // scripts/ci-hang-watchdog.sh to dump every JVM's stack trace before this timeout triggers.
    tasks.withType<Test>().configureEach {
        timeout.set(Duration.ofMinutes(15))
        // CI keeps only the log: a failure has to say what it expected and what it got.
        testLogging.exceptionFormat = TestExceptionFormat.FULL
    }
}

// Design systems are optional, built on Crow's building blocks: core modules never depend on one.
val coreModules =
    pureCoreModules +
        listOf(
            "crow-router",
            "crow-image",
            "crow-query",
            "crow-store",
            "crow-color",
            "crow-motion",
            "crow-compiler",
            "crow-ui",
            "crow-agent-android",
            "crow-agent-bridge",
            "crow-agent-ui",
            "crow-ui-test",
            "crow-guide",
            "crow-markdown",
            "crow-genui",
            "crow-media",
            "crow-system",
        )

val checkDesignSystemHygiene =
    tasks.register("checkDesignSystemHygiene") {
        group = "verification"
        description =
            "Fails if a design-system skin reaches into Crow UI's internals or casts around the compiler"
        val base = rootDir
        val roots =
            listOf(
                    "crow-material3",
                    "crow-lens",
                    "crow-lens-agent",
                    "crow-guide",
                    "crow-markdown",
                    "crow-genui",
                )
                .map {
                File(base, it)
            }
        val sourceDirs = roots.map { File(it, "src/main") }.filter { it.isDirectory }
        inputs.files(sourceDirs)
        doLast {
            val forbidden =
                Regex("""\bUiNodeScope\b|currentUiScope\(|UNCHECKED_CAST|\(UiScope\) ->""")
            val offenders = sourceDirs.flatMap { dir ->
                dir.walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .toList()
                    .flatMap { file ->
                        file
                            .readLines()
                            .withIndex()
                            .filter { (_, line) -> forbidden.containsMatchIn(line) }
                            .map { (i, line) ->
                                "${file.relativeTo(base)}:${i + 1}: ${line.trim()}"
                            }
                    }
            }
            if (offenders.isNotEmpty()) {
                throw GradleException(
                    "Skins must use core's public API (report core gaps instead):\n" +
                        offenders.joinToString("\n")
                )
            }
        }
    }

val checkCoreIndependence =
    tasks.register("checkCoreIndependence") {
        group = "verification"
        description =
            "Fails if a core module imports or depends on an optional design-system module (crow-material3, crow-lens, crow-symbols)"
        val base = rootDir
        val roots = coreModules.map { File(base, it) }
        inputs.files(roots.map { File(it, "src") } + roots.map { File(it, "build.gradle.kts") })
        doLast {
            val forbidden =
                Regex(
                    """crow\.material3|:crow-material3|crow\.lens\.|:crow-lens|crow\.symbols|:crow-symbols"""
                )
            val offenders = roots.flatMap { root ->
                (root.resolve("src").walkTopDown().filter { it.isFile && it.extension == "kt" } +
                        sequenceOf(root.resolve("build.gradle.kts")).filter { it.isFile })
                    .toList()
                    .flatMap { file ->
                        file
                            .readLines()
                            .withIndex()
                            .filter { (_, line) ->
                                forbidden.containsMatchIn(line) && !line.trimStart().startsWith("*")
                            }
                            .map { (i, line) ->
                                "${file.relativeTo(base)}:${i + 1}: ${line.trim()}"
                            }
                    }
            }
            if (offenders.isNotEmpty()) {
                throw GradleException(
                    "Core modules must not reach optional skins:\n" + offenders.joinToString("\n")
                )
            }
        }
    }

val publishedModules =
    listOf(
        "crow-signals",
        "crow-compiler",
        "crow-runtime",
        "crow-runtime-test",
        "crow-router",
        "crow-image",
        "crow-query",
        "crow-store",
        "crow-state",
        "crow-color",
        "crow-schema",
        "crow-inject",
        "crow-motion",
        "crow-ui",
        "crow-agent",
        "crow-agent-android",
        "crow-agent-bridge",
        "crow-agent-ui",
        "crow-ui-test",
        "crow-build",
        "crow-live",
        "crow-live-android",
        "crow-guide",
        "crow-markdown",
        "crow-genui",
        "crow-media",
        "crow-system",
        "crow-material3",
        "crow-lens",
        "crow-lens-agent",
        "crow-symbols",
    )

val publishedWithBom = publishedModules + "crow-bom"

tasks.register("checkApi") {
    group = "verification"
    description = "Checks committed public ABI dumps for every published library module."
    dependsOn(publishedModules.map { ":$it:checkKotlinAbi" })
}

tasks.register("updateApi") {
    group = "verification"
    description = "Regenerates committed public ABI dumps for every published library module."
    dependsOn(publishedModules.map { ":$it:updateKotlinAbi" })
}

tasks.register("checkBuildParity") {
    group = "verification"
    description =
        "Checks that crow-build builds apps/showcase the same as Gradle + AGP (docs/proposal/BUILD-PATHS.md §4)."
    dependsOn(":crow-build:parityTest")
}

val crowGroup = providers.gradleProperty("crow.group").get()
val crowVersion = providers.gradleProperty("crow.version").get()
val crowRequireSigning =
    providers.gradleProperty("crow.requireSigning").map { it.toBoolean() }.orElse(false)
val localStagingDir = layout.buildDirectory.dir("local-maven-repo")

val cleanLocalStaging =
    tasks.register<Delete>("cleanLocalStaging") {
        group = "publishing"
        description =
            "Removes build/local-maven-repo so no stale versions leak into a staging dry run or release bundle."
        delete(localStagingDir)
    }

subprojects {
    tasks
        .matching { it.name.endsWith("ToLocalStagingRepository") }
        .configureEach {
            mustRunAfter(cleanLocalStaging)
        }
}

val publishToLocalStaging =
    tasks.register("publishToLocalStaging") {
        group = "publishing"
        description =
            "Publishes every library module, crow-codegen, crow-gradle-plugin (+ markers), and the BOM to build/local-maven-repo as a dry run."
        dependsOn(publishedWithBom.map { ":$it:publishAllPublicationsToLocalStagingRepository" })
        dependsOn(
            gradle
                .includedBuild("crow-codegen")
                .task(":publishAllPublicationsToLocalStagingRepository")
        )
        dependsOn(
            gradle
                .includedBuild("build-logic")
                .task(":crow-gradle-plugin:publishAllPublicationsToLocalStagingRepository")
        )
    }

val expectedPublishedCoordinates =
    publishedWithBom.map { "$crowGroup:$it" } +
        listOf(
            "$crowGroup:crow-codegen",
            "$crowGroup:crow-gradle-plugin",
            "$crowGroup.app:$crowGroup.app.gradle.plugin",
            "$crowGroup.routes:$crowGroup.routes.gradle.plugin",
        )

val validateLocalStaging =
    tasks.register<ValidateLocalStagingTask>("validateLocalStaging") {
        group = "verification"
        description =
            "Validates build/local-maven-repo against Sonatype Central Portal rules (namespace, POMs, sources, javadocs, checksums, signatures)."
        dependsOn(publishToLocalStaging)
        stagingDir.set(localStagingDir)
        groupPrefix.set(crowGroup)
        expectedVersion.set(crowVersion)
        expectedArtifacts.set(expectedPublishedCoordinates.toSet())
        requireSigning.set(crowRequireSigning)
        allowSnapshots.set(crowVersion.endsWith("-SNAPSHOT"))
    }

val bundleCentralPortal =
    tasks.register<BundleCentralPortalTask>("bundleCentralPortal") {
        group = "publishing"
        description =
            "Packages the validated build/local-maven-repo into a Central Portal deployment bundle zip."
        dependsOn(validateLocalStaging)
        stagingDir.set(localStagingDir)
        outputZip.set(
            layout.buildDirectory.file("central-portal/crow-$crowVersion-central-bundle.zip")
        )
        // The release workflow passes -Pcrow.centralBudget=false when the run doesn't upload to
        // Central (rcs and stable releases go to maven.crow.build).
        enforceBudget.set(
            providers.gradleProperty("crow.centralBudget").map { it.toBoolean() }.orElse(true)
        )
    }

val centralUsername =
    providers
        .environmentVariable("MAVEN_CENTRAL_USERNAME")
        .orElse(providers.gradleProperty("mavenCentralUsername"))
val centralPassword =
    providers
        .environmentVariable("MAVEN_CENTRAL_PASSWORD")
        .orElse(providers.gradleProperty("mavenCentralPassword"))
val centralBaseUrl =
    providers.environmentVariable("MAVEN_CENTRAL_URL").orElse(CentralPortalClient.DEFAULT_BASE_URL)
val centralDeploymentId =
    providers
        .gradleProperty("crow.deploymentId")
        .orElse(providers.environmentVariable("CENTRAL_DEPLOYMENT_ID"))

tasks.register<UploadToCentralPortalTask>("uploadToCentralPortal") {
    group = "publishing"
    description =
        "Uploads the signed Central Portal bundle as USER_MANAGED and waits until VALIDATED."
    dependsOn(bundleCentralPortal)
    bundleZip.set(bundleCentralPortal.flatMap { it.outputZip })
    deploymentName.set("crow-$crowVersion")
    publishingType.set("USER_MANAGED")
    baseUrl.set(centralBaseUrl)
    username.set(centralUsername)
    password.set(centralPassword)
    deploymentIdFile.set(layout.buildDirectory.file("central-portal/deployment-id.txt"))
}

tasks.register<PublishCentralDeploymentTask>("publishCentralDeployment") {
    group = "publishing"
    description =
        "Publishes a VALIDATED Central Portal deployment (-Pcrow.deploymentId=...) and polls repo1.maven.org."
    deploymentId.set(centralDeploymentId)
    expectedArtifacts.set(expectedPublishedCoordinates.toSet())
    expectedVersion.set(crowVersion)
    baseUrl.set(centralBaseUrl)
    repo1BaseUrl.set(CentralPortalClient.DEFAULT_REPO1_URL)
    username.set(centralUsername)
    password.set(centralPassword)
}

tasks.register<AwaitRepo1ArtifactsTask>("awaitRepo1Artifacts") {
    group = "publishing"
    description =
        "Polls repo1.maven.org until every expected Crow artifact POM resolves (45 min cap)."
    expectedArtifacts.set(expectedPublishedCoordinates.toSet())
    expectedVersion.set(crowVersion)
    repo1BaseUrl.set(CentralPortalClient.DEFAULT_REPO1_URL)
}

tasks.register<DropCentralDeploymentTask>("dropCentralDeployment") {
    group = "publishing"
    description = "Drops an unpublished Central Portal deployment (-Pcrow.deploymentId=...)."
    deploymentId.set(centralDeploymentId)
    baseUrl.set(centralBaseUrl)
    username.set(centralUsername)
    password.set(centralPassword)
}

dependencies {
    publishedModules.forEach { dokka(project(":$it")) }
}

// Site Kotlin snippet verification (SITE.md §7): extracts every ```kotlin block from
// site/content/docs and the landing page, compiles them with crow-compiler against the local
// modules, enforces expect-error=CRxxxx diagnostics, and lists every no-compile block.
val siteSnippetsCompiler =
    configurations.create("siteSnippetsCompiler") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }

// Test libraries a docs snippet may use (a test file in a tutorial shows its real imports).
val siteSnippetsTestLibs =
    configurations.create("siteSnippetsTestLibs") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }

dependencies {
    siteSnippetsCompiler(libs.kotlin.compiler.embeddable)
    siteSnippetsTestLibs("org.jetbrains.kotlin:kotlin-test-junit:${libs.versions.kotlin.get()}")
}

val snippetClasspathModules = publishedModules.filterNot { it == "crow-compiler" }.toSet()
val siteSnippetClasspath = files(siteSnippetsTestLibs)

subprojects {
    if (name in snippetClasspathModules) {
        pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
            val compileTask = tasks.named<KotlinCompile>("compileKotlin")
            siteSnippetClasspath.from(compileTask.flatMap { it.destinationDirectory })
            siteSnippetClasspath.from(compileTask.map { it.libraries })
        }
        pluginManager.withPlugin("com.android.library") {
            afterEvaluate {
                val compileTask = tasks.named<KotlinCompile>("compileReleaseKotlin")
                siteSnippetClasspath.from(compileTask.flatMap { it.destinationDirectory })
                siteSnippetClasspath.from(compileTask.map { it.libraries })
                if (tasks.names.contains("compileReleaseJavaWithJavac")) {
                    siteSnippetClasspath.from(
                        tasks.named<JavaCompile>("compileReleaseJavaWithJavac").flatMap {
                            it.destinationDirectory
                        }
                    )
                }
            }
        }
    }
}

val checkSiteSnippetFixtures =
    tasks.register<VerifySiteSnippetFixturesTask>("checkSiteSnippetFixtures") {
        group = "verification"
        description =
            "Runs the 3 site snippet fence-mode fixtures (default + // hide, expect-error, no-compile) with crow-compiler."
        compilerClasspath.from(siteSnippetsCompiler)
        snippetClasspath.from(siteSnippetClasspath)
        rootDirPath.set(rootDir.absolutePath)
        fixtureFiles.from(
            fileTree("site/test-fixtures/snippets") {
                include("**/*.md", "**/*.mdx")
            }
        )
        workDir.set(layout.buildDirectory.dir("site-snippets-fixtures"))
    }

val checkSiteSnippets =
    tasks.register<VerifySiteSnippetsTask>("checkSiteSnippets") {
        group = "verification"
        description =
            "Extracts and compiles Kotlin code blocks from site/content/docs and the landing page with crow-compiler."
        dependsOn(checkSiteSnippetFixtures)
        compilerClasspath.from(siteSnippetsCompiler)
        snippetClasspath.from(siteSnippetClasspath)
        rootDirPath.set(rootDir.absolutePath)
        sourceFiles.from(
            fileTree("site/content/docs") {
                include("**/*.md", "**/*.mdx")
            },
            fileTree("site/content/home") {
                include("**/*.md", "**/*.mdx")
            },
            fileTree("site/src/pages") {
                include("index.tsx", "**/*.md", "**/*.mdx")
            },
            fileTree("site/src/components/home") {
                include("**/*.ts", "**/*.tsx", "**/*.md", "**/*.mdx")
                exclude("**/*.generated.ts")
            },
        )
        generatedSourcesDir.set(layout.buildDirectory.dir("site-snippets"))
        reportFile.set(layout.buildDirectory.file("site-snippets/report.txt"))
    }

val generateSiteCounterArtifact =
    tasks.register<GenerateSiteCounterArtifactTask>("generateSiteCounterArtifact") {
        group = "verification"
        description =
            "Runs crow-compiler on the landing-page @Ui Counter snippet and writes its lowered LocalGraph IR artifact."
        compilerClasspath.from(siteSnippetsCompiler)
        snippetClasspath.from(siteSnippetClasspath)
        snippetSourceFile.set(layout.projectDirectory.file("site/src/components/home/counter-snippet.ts"))
        workDir.set(layout.buildDirectory.dir("site-counter-artifact"))
        outputFile.set(
            layout.projectDirectory.file("site/src/components/home/counter-artifact.generated.ts")
        )
    }

project(":crow-compiler") {
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        val jarFile = tasks.named<Jar>("jar").flatMap { it.archiveFile }
        checkSiteSnippetFixtures.configure { crowCompilerPluginJar.set(jarFile) }
        checkSiteSnippets.configure { crowCompilerPluginJar.set(jarFile) }
        generateSiteCounterArtifact.configure { crowCompilerPluginJar.set(jarFile) }
    }
}
