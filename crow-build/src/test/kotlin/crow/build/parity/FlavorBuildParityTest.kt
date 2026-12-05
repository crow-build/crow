package crow.build.parity

import crow.build.android.AndroidBuildOptions
import crow.build.android.AndroidBuildPipeline
import crow.build.android.AndroidSdkLocator
import crow.codegen.CrowVersion
import crow.codegen.manifest.RepositorySpec
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Verifies build parity for a flavored Crow app (`docs/proposal/FLAVORS.md` §6): both
 * `crow-build` and `build.crow.app` (Gradle + AGP) must produce matching `applicationId`,
 * `versionName`, `versionCode`, flavor `label`, flavor resources, flavor Kotlin sources, and
 * identical generated `<package>.CrowConfig`.
 *
 * Run via `gradle checkBuildParity`; skipped when `crow.parity.repo` is not set.
 */
class FlavorBuildParityTest {

    @Test
    fun flavoredAppBuildsIdenticallyWithCrowBuildAndGradle() {
        val repo = System.getProperty("crow.parity.repo")?.let(::File)
        val repoRoot = System.getProperty("crow.repo.root")?.let(::File)
        if (repo == null || !repo.isDirectory || repoRoot == null) {
            println("Skipping FlavorBuildParityTest: run `gradle checkBuildParity`")
            return
        }
        val crowVersion = System.getProperty("crow.version") ?: CrowVersion.CURRENT
        val sdk = AndroidSdkLocator.locate()

        val work = Files.createTempDirectory("crow-flavor-parity-").toFile()
        try {
            val appDir = File(work, "flavored-app").apply { mkdirs() }
            val repoUri = repo.toURI().toString()

            File(appDir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "${'$'}schema": "https://crow.build/schemas/crow.v1.schema.json",
                      "name": "flavor-parity",
                      "package": "com.example.flavorparity",
                      "version": "1.0.0",
                      "crow": {
                        "version": "$crowVersion",
                        "jvmTarget": 17,
                        "routes": false
                      },
                      "defaultFlavor": "free",
                      "android": {
                        "label": "Parity Base",
                        "minSdk": 26,
                        "targetSdk": 36,
                        "compileSdk": 36,
                        "versionCode": 1
                      },
                      "config": {
                        "API_URL": "https://api.example.com",
                        "MAX_RETRIES": 3
                      },
                      "dependencies": {
                        "crow-ui": "bom"
                      },
                      "flavors": {
                        "free": {
                          "applicationIdSuffix": ".free",
                          "versionNameSuffix": "-free",
                          "label": "Parity Free",
                          "config": {
                            "IS_PRO": false
                          }
                        },
                        "pro": {
                          "applicationIdSuffix": ".pro",
                          "versionNameSuffix": "-pro",
                          "label": "Parity Pro",
                          "dependencies": {
                            "crow-color": "bom"
                          },
                          "config": {
                            "API_URL": "https://pro.example.com",
                            "IS_PRO": true
                          }
                        }
                      }
                    }
                    """
                        .trimIndent()
                )

            // Main Kotlin source referencing CrowConfig + flavor-specific function.
            File(appDir, "src/main/kotlin/com/example/flavorparity/App.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.flavorparity

                    import crow.runtime.CrowApp
                    import crow.runtime.Ui
                    import crow.ui.Text

                    @CrowApp
                    @Ui
                    fun App() {
                        val summary =
                            "${'$'}{CrowConfig.APPLICATION_ID}|${'$'}{CrowConfig.VERSION_NAME}|" +
                                "${'$'}{CrowConfig.VERSION_CODE}|${'$'}{CrowConfig.FLAVOR}|" +
                                "${'$'}{CrowConfig.IS_DEBUG}|${'$'}{CrowConfig.API_URL}|" +
                                "${'$'}{CrowConfig.IS_PRO}|${'$'}{CrowConfig.MAX_RETRIES}|" +
                                flavorGreeting()
                        Text(summary)
                    }
                    """
                        .trimIndent()
                )
            }

            // Flavor-specific Kotlin sources.
            File(appDir, "src/free/kotlin/com/example/flavorparity/FlavorGreeting.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.flavorparity
                    fun flavorGreeting(): String = "Hello Free"
                    """
                        .trimIndent()
                )
            }
            File(appDir, "src/pro/kotlin/com/example/flavorparity/FlavorGreeting.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.flavorparity
                    import crow.color.OklabColor
                    fun flavorGreeting(): String = "Hello Pro ${'$'}{OklabColor(0.6f, 0.1f, 0.2f).l}"
                    """
                        .trimIndent()
                )
            }

            // Main launcher icon (must still be detected when src/pro/res exists without its own icon).
            File(appDir, "src/main/res/mipmap-anydpi-v26/ic_launcher.xml").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    <adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
                        <background android:drawable="@android:color/black"/>
                        <foreground android:drawable="@android:color/white"/>
                    </adaptive-icon>
                    """
                        .trimIndent()
                )
            }

            // Base + Pro flavor resources (pro overrides tier_badge).
            File(appDir, "src/main/res/values/strings.xml").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    <resources>
                        <string name="tier_badge">Base Tier</string>
                    </resources>
                    """
                        .trimIndent()
                )
            }
            File(appDir, "src/pro/res/values/strings.xml").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    <resources>
                        <string name="tier_badge">Pro Tier</string>
                    </resources>
                    """
                        .trimIndent()
                )
            }

            // Gradle files using build.crow.app from the repo's local staging & composite build.
            File(appDir, "settings.gradle.kts")
                .writeText(
                    """
                    pluginManagement {
                        repositories {
                            maven { url = uri("$repoUri") }
                            google()
                            mavenCentral()
                            gradlePluginPortal()
                        }
                    }
                    dependencyResolutionManagement {
                        repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                        repositories {
                            maven { url = uri("$repoUri") }
                            google()
                            mavenCentral()
                        }
                    }
                    rootProject.name = "flavor-parity"
                    """
                        .trimIndent()
                )
            File(appDir, "build.gradle.kts")
                .writeText(
                    """
                    plugins {
                        id("com.android.application") version "${CrowVersion.AGP}"
                        id("build.crow.app") version "$crowVersion"
                    }
                    """
                        .trimIndent()
                )
            File(appDir, "gradle.properties")
                .writeText(
                    """
                    android.useAndroidX=false
                    org.gradle.jvmargs=-Xmx2g
                    """
                        .trimIndent()
                )

            // 1. Build `pro` flavor with crow-build (+ versionCode override = 7).
            val crowBuildResult =
                AndroidBuildPipeline()
                    .build(
                        projectDir = appDir,
                        options =
                            AndroidBuildOptions(
                                flavor = "pro",
                                versionCodeOverride = 7,
                                writeLockfile = false,
                                hotReload = false,
                                extraRepositories = listOf(RepositorySpec("crowStaging", repoUri)),
                            ),
                    )
            val crowApk = crowBuildResult.apkFile
            if (!crowBuildResult.ok || crowApk == null) {
                fail("crow-build flavor build failed: ${crowBuildResult.errorMessage}\n${crowBuildResult.diagnostics}")
            }

            // 2. Build `pro` flavor with Gradle (`build.crow.app`) + -Pcrow.versionCode=7.
            val gradleBin =
                File(repoRoot, "gradlew").takeIf { it.isFile && it.canExecute() }?.absolutePath
                    ?: "gradle"
            val proc =
                ProcessBuilder(
                        gradleBin,
                        "assembleProDebug",
                        "-Pcrow.versionCode=7",
                        "--no-daemon",
                    )
                    .directory(appDir)
                    .redirectErrorStream(true)
                    // The same SDK crow-build located, even when ANDROID_HOME isn't exported (local runs).
                    .apply { environment()["ANDROID_HOME"] = sdk.sdkDir.absolutePath }
                    .start()
            val gradleOut = proc.inputStream.bufferedReader().readText()
            val rc = proc.waitFor()
            assertEquals(0, rc, "Gradle assembleProDebug failed:\n$gradleOut")

            val gradleApk = File(appDir, "build/outputs/apk/pro/debug/flavor-parity-pro-debug.apk")
            assertTrue(gradleApk.isFile, "Expected Gradle APK at ${gradleApk.absolutePath}")

            // 3. Compare generated CrowConfig.kt byte-for-byte between crow-build and Gradle!
            val crowGeneratedConfig =
                File(
                        appDir,
                        ".crow/build/android/pro/debug/gen/config/com/example/flavorparity/CrowConfig.kt",
                    )
                    .readText()
            val gradleGeneratedConfig =
                File(
                        appDir,
                        "build/generated/crow/config/proDebug/kotlin/com/example/flavorparity/CrowConfig.kt",
                    )
                    .readText()
            assertEquals(
                gradleGeneratedConfig,
                crowGeneratedConfig,
                "Generated CrowConfig.kt differed between Gradle and crow-build",
            )

            // 4. Compare badging (package/applicationId, versionCode, versionName, application-label).
            val aapt2 = sdk.aapt2.absolutePath
            val crowBadging = runTool(aapt2, "dump", "badging", crowApk.absolutePath)
            val gradleBadging = runTool(aapt2, "dump", "badging", gradleApk.absolutePath)

            val crowPkgLine = crowBadging.lineSequence().first { it.startsWith("package:") }
            val gradlePkgLine = gradleBadging.lineSequence().first { it.startsWith("package:") }
            assertTrue("name='com.example.flavorparity.pro'" in crowPkgLine, crowPkgLine)
            assertTrue("name='com.example.flavorparity.pro'" in gradlePkgLine, gradlePkgLine)
            assertTrue("versionCode='7'" in crowPkgLine, crowPkgLine)
            assertTrue("versionCode='7'" in gradlePkgLine, gradlePkgLine)
            assertTrue("versionName='1.0.0-pro'" in crowPkgLine, crowPkgLine)
            assertTrue("versionName='1.0.0-pro'" in gradlePkgLine, gradlePkgLine)

            val crowLabel =
                crowBadging.lineSequence().first { it.startsWith("application-label:") }
            val gradleLabel =
                gradleBadging.lineSequence().first { it.startsWith("application-label:") }
            assertEquals("application-label:'Parity Pro'", crowLabel)
            assertEquals(gradleLabel, crowLabel)

            // 5. Verify overridden flavor string resource `tier_badge = "Pro Tier"` in both APKs.
            val crowRes = runTool(aapt2, "dump", "resources", crowApk.absolutePath)
            val gradleRes = runTool(aapt2, "dump", "resources", gradleApk.absolutePath)
            assertTrue("\"Pro Tier\"" in crowRes, "crow-build APK missing overridden flavor resource")
            assertTrue("\"Pro Tier\"" in gradleRes, "Gradle APK missing overridden flavor resource")

            // 6. Verify both DEX payloads include CrowConfig and FlavorGreetingKt.
            val dexdump = File(sdk.aapt2.parentFile, "dexdump").absolutePath
            val crowClasses = extractDexClasses(crowApk, dexdump)
            val gradleClasses = extractDexClasses(gradleApk, dexdump)
            assertTrue("Lcom/example/flavorparity/CrowConfig;" in crowClasses)
            assertTrue("Lcom/example/flavorparity/CrowConfig;" in gradleClasses)
            assertTrue("Lcom/example/flavorparity/FlavorGreetingKt;" in crowClasses)
            assertTrue("Lcom/example/flavorparity/FlavorGreetingKt;" in gradleClasses)
        } finally {
            work.deleteRecursively()
        }
    }

    private fun extractDexClasses(apk: File, dexdump: String): Set<String> {
        val out = HashSet<String>()
        val tmp = Files.createTempDirectory("crow-flavor-dex-").toFile()
        try {
            ZipFile(apk).use { zip ->
                for (entry in zip.entries()) {
                    if (!entry.isDirectory && entry.name.startsWith("classes") && entry.name.endsWith(".dex")) {
                        val dex = File(tmp, entry.name).apply {
                            writeBytes(zip.getInputStream(entry).use { it.readBytes() })
                        }
                        val dump = runTool(dexdump, "-l", "plain", dex.absolutePath)
                        Regex("""^\s*Class descriptor\s*:\s*'(.*)'""", RegexOption.MULTILINE)
                            .findAll(dump)
                            .forEach { out += it.groupValues[1] }
                    }
                }
            }
        } finally {
            tmp.deleteRecursively()
        }
        return out
    }

    private fun runTool(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        if (code != 0) error("${cmd.first()} exited $code:\n$text")
        return text
    }
}
