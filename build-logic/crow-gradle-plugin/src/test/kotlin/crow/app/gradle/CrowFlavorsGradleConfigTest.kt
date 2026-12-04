package crow.app.gradle

import crow.codegen.app.CrowConfigGenerator
import crow.codegen.manifest.ConfigValue
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
}
