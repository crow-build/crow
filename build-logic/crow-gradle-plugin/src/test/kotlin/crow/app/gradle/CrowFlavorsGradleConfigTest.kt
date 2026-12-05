package crow.app.gradle

import com.android.build.api.dsl.ApplicationExtension
import crow.codegen.app.CrowConfigGenerator
import crow.codegen.manifest.AndroidSigningConfig
import crow.codegen.manifest.ConfigValue
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.gradle.api.GradleException
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder

class CrowFlavorsGradleConfigTest {

    @Test
    fun buildManifestGradlePlanMapsFlavorsConfigOverridesAndEnvPrefix() {
        val dir = Files.createTempDirectory("crow-gradle-flavors-").toFile()
        try {
            val manifestFile = File(dir, "crow.jsonc")
            manifestFile.writeText(
                """
                {
                  "name": "flavored-demo",
                  "package": "com.example.flavored",
                  "version": "1.0.0",
                  "defaultFlavor": "free",
                  "config": {
                    "API_URL": "${'$'}{env:API_BASE:-https://api.example.com}",
                    "RETRY_COUNT": 3
                  },
                  "dependencies": {
                    "crow-ui": "bom"
                  },
                  "flavors": {
                    "free": {
                      "applicationIdSuffix": ".free",
                      "versionNameSuffix": "-free",
                      "label": "Flavored Free",
                      "config": {
                        "IS_PRO": false
                      }
                    },
                    "pro": {
                      "applicationIdSuffix": ".pro",
                      "label": "Flavored Pro",
                      "android": {
                        "minSdk": 28,
                        "signingEnvPrefix": "CROW_RELEASE_PRO"
                      },
                      "dependencies": {
                        "crow-motion": "bom"
                      },
                      "config": {
                        "IS_PRO": true
                      }
                    }
                  }
                }
                """
                    .trimIndent()
            )
            val env = mapOf("API_BASE" to "https://ci.example.com")
            val loaded = ManifestLoader.loadFile(manifestFile, envLookup = env::get)
            val plan =
                buildManifestGradlePlan(
                    loaded = loaded,
                    hasSiblingProject = { false },
                    versionCodeOverride = 99,
                    versionNameOverride = "2.5.0-ci",
                    envLookup = env::get,
                )

            assertEquals("free", plan.defaultFlavor)
            assertEquals(99, plan.versionCode)
            assertEquals("2.5.0-ci", plan.versionName)
            assertEquals(2, plan.flavors.size)

            val free = plan.flavors.first { it.name == "free" }
            assertTrue(free.isDefault)
            assertEquals(".free", free.applicationIdSuffix)
            // When -Pcrow.versionName is explicitly passed, suffix is omitted so Gradle & crow-build agree.
            assertEquals(null, free.versionNameSuffix)
            assertEquals("com.example.flavored.free", free.resolvedManifest.applicationId)
            assertEquals("2.5.0-ci", free.resolvedManifest.versionName)
            assertEquals(99, free.resolvedManifest.versionCode)

            val pro = plan.flavors.first { it.name == "pro" }
            assertEquals(false, pro.isDefault)
            assertEquals(28, pro.minSdk)
            assertEquals("CROW_RELEASE_PRO", pro.signingEnvPrefix)
            assertEquals(1, pro.implementationDependencies.size)
            assertEquals(
                ConfigValue.StringValue("https://ci.example.com"),
                pro.resolvedManifest.config["API_URL"],
            )
            assertEquals(ConfigValue.BoolValue(true), pro.resolvedManifest.config["IS_PRO"])

            val generatedKt = CrowConfigGenerator.generate(pro.resolvedManifest, isDebug = true)
            assertTrue("""public const val APPLICATION_ID: String = "com.example.flavored.pro"""" in generatedKt)
            assertTrue("""public const val VERSION_NAME: String = "2.5.0-ci"""" in generatedKt)
            assertTrue("public const val VERSION_CODE: Int = 99" in generatedKt)
            assertTrue("""public const val FLAVOR: String = "pro"""" in generatedKt)
            assertTrue("""public const val API_URL: String = "https://ci.example.com"""" in generatedKt)
            assertTrue("public const val IS_PRO: Boolean = true" in generatedKt)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun perFlavorReleaseSigningResolvesCustomEnvPrefix() {
        val dir = Files.createTempDirectory("crow-flavor-sign-").toFile()
        try {
            val env =
                mapOf(
                    "CROW_RELEASE_PRO_STORE_FILE" to "pro.keystore",
                    "CROW_RELEASE_PRO_STORE_PASSWORD" to "storepass",
                    "CROW_RELEASE_PRO_KEY_ALIAS" to "prokey",
                    "CROW_RELEASE_PRO_KEY_PASSWORD" to "keypass",
                )
            val res =
                resolveReleaseSigning(
                    projectPath = ":app",
                    projectDir = dir,
                    envLookup = env::get,
                    propertiesText = null,
                    envPrefix = "CROW_RELEASE_PRO",
                    propertiesFileName = "keystore.pro.properties",
                )
            assertTrue(res is ReleaseSigningResolution.Configured, res.toString())
            assertEquals(File(dir, "pro.keystore").absoluteFile.normalize(), res.storeFile)
            assertEquals("prokey", res.keyAlias)
            assertEquals("storepass", res.storePassword)
            assertEquals("keypass", res.keyPassword)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun manifestSigningFallsBackKeyPasswordToStorePasswordAndPerFlavorErrorNamesPrefix() {
        val dir = Files.createTempDirectory("crow-flavor-sign-manifest-").toFile()
        try {
            val signing =
                AndroidSigningConfig(
                    storeFile = "keys/pro.jks",
                    keyAlias = "pro-upload",
                    storePasswordEnv = "PRO_STORE_PW",
                    keyPasswordEnv = null,
                )
            val configured =
                resolveReleaseSigning(
                    projectPath = ":app (flavor 'pro')",
                    projectDir = dir,
                    envLookup = mapOf("PRO_STORE_PW" to "s3cr3t")::get,
                    propertiesText = null,
                    envPrefix = "CROW_RELEASE_PRO",
                    propertiesFileName = "keystore.pro.properties",
                    manifestSigning = signing,
                )
            assertTrue(configured is ReleaseSigningResolution.Configured, configured.toString())
            assertEquals("s3cr3t", configured.storePassword)
            assertEquals("s3cr3t", configured.keyPassword)

            val missing =
                resolveReleaseSigning(
                    projectPath = ":app (flavor 'pro')",
                    projectDir = dir,
                    envLookup = { null },
                    propertiesText = null,
                    envPrefix = "CROW_RELEASE_PRO",
                    propertiesFileName = "keystore.pro.properties",
                )
            assertTrue(missing is ReleaseSigningResolution.Missing, missing.toString())
            assertTrue("CROW_RELEASE_PRO_STORE_FILE" in missing.errorMessage, missing.errorMessage)
            assertTrue("keystore.pro.properties" in missing.errorMessage, missing.errorMessage)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun detectsProductFlavorsAndFlavorDimensionsConflictWithBuildGradleKts() {
        val dir = Files.createTempDirectory("crow-flavor-conflict-").toFile()
        try {
            val manifestFile =
                File(dir, "crow.jsonc").apply {
                    writeText(
                        """
                        {
                          "name": "conflict-app",
                          "package": "com.example.conflict",
                          "flavors": {
                            "free": { "applicationIdSuffix": ".free" }
                          }
                        }
                        """
                            .trimIndent()
                    )
                }
            val loaded = ManifestLoader.loadFile(manifestFile)
            val plan = buildManifestGradlePlan(loaded = loaded, hasSiblingProject = { false })
            val conflicts =
                detectManifestGradleConflicts(
                    plan = plan,
                    snapshot =
                        GradleBuildScriptSnapshot(
                            productFlavorsDeclared = setOf("free"),
                            flavorDimensionsDeclared = setOf("tier"),
                        ),
                )
            val msg = formatManifestGradleConflicts("crow.jsonc", "build.gradle.kts", conflicts)
            assertTrue("productFlavor 'free'" in msg, msg)
            assertTrue("flavorDimensions" in msg, msg)
            assertTrue("crow.jsonc" in msg && "build.gradle.kts" in msg, msg)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun lazyConfigExpansionDefersInactiveFlavorEnvVarsAndPerFlavorSigningIsIndependent() {
        val dir = Files.createTempDirectory("crow-gradle-lazy-env-").toFile()
        try {
            val proKeystore = File(dir, "pro.keystore").apply { writeText("dummy") }
            File(dir, "keystore.pro.properties")
                .writeText(
                    """
                    storeFile=${proKeystore.name}
                    storePassword=pro-pass
                    keyAlias=pro-alias
                    keyPassword=pro-key-pass
                    """
                        .trimIndent()
                )
            File(dir, "src/main/res/mipmap-anydpi-v26/ic_launcher.xml").apply {
                parentFile.mkdirs()
                writeText("<adaptive-icon/>")
            }
            File(dir, "src/pro/res/values/strings.xml").apply {
                parentFile.mkdirs()
                writeText("<resources><string name=\"t\">Pro</string></resources>")
            }
            File(dir, "src/main/kotlin/com/example/lazyenv/App.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.lazyenv
                    import crow.runtime.CrowApp
                    import crow.runtime.Ui
                    @CrowApp @Ui fun App() {}
                    """
                        .trimIndent()
                )
            }
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "lazy-env-app",
                      "package": "com.example.lazyenv",
                      "defaultFlavor": "free",
                      "flavors": {
                        "free": {
                          "applicationIdSuffix": ".free",
                          "config": { "MODE": "free" }
                        },
                        "pro": {
                          "applicationIdSuffix": ".pro",
                          "android": { "signingEnvPrefix": "CROW_RELEASE_PRO" },
                          "config": { "SECRET": "${'$'}{env:UNSET_PRO_ONLY_SECRET_12345}" }
                        }
                      }
                    }
                    """
                        .trimIndent()
                )
            val project = ProjectBuilder.builder().withProjectDir(dir).withName("lazy-env-app").build()
            project.plugins.apply(CrowAppPlugin::class.java)
            // Configuration MUST succeed even though UNSET_PRO_ONLY_SECRET_12345 is not set!
            (project as ProjectInternal).evaluate()

            // Free variant CrowConfig task executes cleanly without the pro-only secret.
            val freeConfigTask =
                project.tasks
                    .named("generateCrowConfigFreeDebug", GenerateCrowConfigKotlin::class.java)
                    .get()
            freeConfigTask.generate()
            val freeKt =
                File(freeConfigTask.outputDir.get().asFile, "com/example/lazyenv/CrowConfig.kt")
                    .readText()
            assertTrue("""public const val MODE: String = "free"""" in freeKt, freeKt)

            // Pro variant CrowConfig task fails lazily with a clear error naming the unset env var.
            val proConfigTask =
                project.tasks
                    .named("generateCrowConfigProDebug", GenerateCrowConfigKotlin::class.java)
                    .get()
            val err = assertFailsWith<GradleException> { proConfigTask.generate() }
            assertTrue("UNSET_PRO_ONLY_SECRET_12345" in err.message.orEmpty(), err.message)

            // Per-flavor release signing task for `pro` succeeds even though base signing is unset!
            val proVerify =
                project.tasks
                    .named("verifyCrowProReleaseSigning", VerifyCrowReleaseSigningTask::class.java)
                    .get()
            proVerify.verify()
            val baseVerify =
                project.tasks
                    .named(VERIFY_RELEASE_SIGNING_TASK_NAME, VerifyCrowReleaseSigningTask::class.java)
                    .get()
            assertFailsWith<GradleException> { baseVerify.verify() }

            val assembleProRelease = project.tasks.findByName("assembleProRelease")
            assertNotNull(assembleProRelease)
            val proDeps = assembleProRelease.taskDependencies.getDependencies(assembleProRelease)
            assertTrue(proVerify in proDeps, "assembleProRelease must depend on verifyCrowProReleaseSigning")
            assertFalse(baseVerify in proDeps, "assembleProRelease must NOT depend on base verifyCrowReleaseSigning")

            // Fallback resDir detects ic_launcher from src/main/res even when src/pro/res exists.
            val proManifestTask =
                project.tasks
                    .named("generateCrowAppProDebugManifest", GenerateCrowAppManifest::class.java)
                    .get()
            proManifestTask.generate()
            val manifestXml = proManifestTask.outputFile.get().asFile.readText()
            assertTrue("android:icon=\"@mipmap/ic_launcher\"" in manifestXml, manifestXml)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun perFlavorSigningNotClobberedWhenBothBaseAndFlavorKeystoresExist() {
        val dir = Files.createTempDirectory("crow-gradle-both-signing-").toFile()
        try {
            val baseKeystore = File(dir, "base.keystore").apply { writeText("base") }
            val proKeystore = File(dir, "pro.keystore").apply { writeText("pro") }
            File(dir, "keystore.properties")
                .writeText(
                    """
                    storeFile=${baseKeystore.name}
                    storePassword=base-pass
                    keyAlias=base-alias
                    keyPassword=base-key-pass
                    """
                        .trimIndent()
                )
            File(dir, "keystore.pro.properties")
                .writeText(
                    """
                    storeFile=${proKeystore.name}
                    storePassword=pro-pass
                    keyAlias=pro-alias
                    keyPassword=pro-key-pass
                    """
                        .trimIndent()
                )
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "dual-sign-app",
                      "package": "com.example.dualsign",
                      "defaultFlavor": "free",
                      "flavors": {
                        "free": { "applicationIdSuffix": ".free" },
                        "pro": {
                          "applicationIdSuffix": ".pro",
                          "android": { "signingEnvPrefix": "CROW_RELEASE_PRO" }
                        }
                      }
                    }
                    """
                        .trimIndent()
                )
            val project = ProjectBuilder.builder().withProjectDir(dir).withName("dual-sign-app").build()
            project.plugins.apply(CrowAppPlugin::class.java)
            (project as ProjectInternal).evaluate()

            val android = project.extensions.getByType(ApplicationExtension::class.java)
            // release buildType must NOT set signingConfig when any flavor overrides signing,
            // otherwise AGP's buildType.signingConfig silently overrides productFlavor.signingConfig.
            assertEquals(null, android.buildTypes.getByName("release").signingConfig)
            assertEquals(
                baseKeystore.canonicalFile,
                android.productFlavors.getByName("free").signingConfig?.storeFile?.canonicalFile,
            )
            assertEquals(
                proKeystore.canonicalFile,
                android.productFlavors.getByName("pro").signingConfig?.storeFile?.canonicalFile,
            )
            // Debug buildType retains its own debug signing config (which overrides productFlavor).
            assertNotNull(android.buildTypes.getByName("debug").signingConfig)
        } finally {
            dir.deleteRecursively()
        }
    }
}
