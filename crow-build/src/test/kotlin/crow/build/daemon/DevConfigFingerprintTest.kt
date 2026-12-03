package crow.build.daemon

import crow.build.resolve.CrowLock
import crow.build.resolve.LockedArtifact
import crow.build.resolve.LockedVariant
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Unit tests for dev-APK runtime fingerprinting (`DX-TESTING-0.1.1.md §3.2 & §3.5`).
 *
 * Non-runtime edits (comments, `$schema`, `testDependencies`, `sourceRoots.test`, release-only
 * `android.proguardFiles` / `android.signing`, and `crow.lock` `"android-test"` variants) must keep
 * the fingerprint identical; runtime-affecting edits must change it and report concise reasons.
 */
class DevConfigFingerprintTest {
    private fun parseManifest(jsonc: String) =
        Files.createTempDirectory("crow-fp-").toFile().let { dir ->
            try {
                File(dir, "crow.jsonc").writeText(jsonc)
                ManifestLoader.load(dir).manifest
            } finally {
                dir.deleteRecursively()
            }
        }

    private fun baseJson(extraTop: String = "", extraAndroid: String = ""): String =
        """
        {
          "schemaVersion": 1,
          "name": "demo",
          "version": "1.0.0",
          "package": "com.example.demo",
          "crow": "0.1.0",
          "android": {
            "applicationId": "com.example.demo",
            "minSdk": 26,
            "compileSdk": 36,
            "targetSdk": 36,
            "permissions": ["android.permission.INTERNET"]
            ${if (extraAndroid.isBlank()) "" else ", $extraAndroid"}
          },
          "routes": { "enabled": false },
          "symbols": { "subsetFonts": true, "keep": ["rounded:home"] },
          "dependencies": {
            "build.crow:crow-ui": "bom"
          },
          "testDependencies": {
            "org.jetbrains.kotlin:kotlin-test-junit": "2.4.21"
          },
          "sourceRoots": {
            "main": ["src/main/kotlin"],
            "test": ["src/test/kotlin"]
          }
          ${if (extraTop.isBlank()) "" else ", $extraTop"}
        }
        """
            .trimIndent()

    @Test
    fun nonRuntimeManifestEditsProduceIdenticalFingerprint() {
        val base = parseManifest(baseJson())
        val baseFp = DevConfigFingerprint.devApkFingerprint(base)

        val withCommentsAndSchema =
            parseManifest(
                "// top comment\n" +
                    baseJson(
                        extraTop =
                            """"${'$'}schema": "https://crow.build/schemas/crow.v1.schema.json""""
                    ) +
                    "\n/* trailing */"
            )
        assertEquals(baseFp, DevConfigFingerprint.devApkFingerprint(withCommentsAndSchema))

        val withTestDepChanged =
            parseManifest(
                baseJson()
                    .replace(
                        """"org.jetbrains.kotlin:kotlin-test-junit": "2.4.21"""",
                        """"org.jetbrains.kotlin:kotlin-test-junit": "2.4.21", "build.crow:crow-runtime-test": "bom"""",
                    )
            )
        assertEquals(baseFp, DevConfigFingerprint.devApkFingerprint(withTestDepChanged))

        val withTestSourceRootChanged =
            parseManifest(
                baseJson()
                    .replace(""""src/test/kotlin"""", """"src/test/kotlin", "src/jvmTest/kotlin"""")
            )
        assertEquals(baseFp, DevConfigFingerprint.devApkFingerprint(withTestSourceRootChanged))

        val withReleaseOnlyFields =
            parseManifest(
                baseJson(
                    extraAndroid =
                        """
                        "proguardFiles": ["proguard-rules.pro"],
                        "signing": { "storeFile": "release.jks", "keyAlias": "rel" }
                        """
                            .trimIndent()
                )
            )
        assertEquals(baseFp, DevConfigFingerprint.devApkFingerprint(withReleaseOnlyFields))
    }

    @Test
    fun runtimeManifestEditsChangeFingerprintAndReportConciseReason() {
        val base = parseManifest(baseJson())
        val baseFp = DevConfigFingerprint.devApkFingerprint(base)

        val cases =
            listOf(
                "dependencies" to
                    parseManifest(
                        baseJson()
                            .replace(
                                """"build.crow:crow-ui": "bom"""",
                                """"build.crow:crow-ui": "bom", "build.crow:crow-lens": "bom"""",
                            )
                    ),
                "android.permissions" to
                    parseManifest(
                        baseJson()
                            .replace(
                                """"android.permission.INTERNET"""",
                                """"android.permission.INTERNET", "android.permission.CAMERA"""",
                            )
                    ),
                "symbols.keep" to
                    parseManifest(
                        baseJson()
                            .replace(
                                """"rounded:home"""",
                                """"rounded:home", "rounded:settings"""",
                            )
                    ),
                "routes.enabled" to
                    parseManifest(
                        baseJson().replace(""""enabled": false""", """"enabled": true""")
                    ),
                "android.applicationId" to
                    parseManifest(
                        baseJson()
                            .replace(
                                """"applicationId": "com.example.demo"""",
                                """"applicationId": "com.example.demo.dev"""",
                            )
                    ),
                "sourceRoots.main" to
                    parseManifest(
                        baseJson()
                            .replace(
                                """"src/main/kotlin"""",
                                """"src/main/kotlin", "src/extra/kotlin"""",
                            )
                    ),
            )

        for ((expectedReason, modified) in cases) {
            assertNotEquals(
                baseFp,
                DevConfigFingerprint.devApkFingerprint(modified),
                "Expected fingerprint to change for $expectedReason",
            )
            val summary = DevConfigFingerprint.summarizeChanges(base, modified, lockChanged = false)
            assertTrue(
                expectedReason in summary,
                "Expected reason '$expectedReason' in summary '$summary'",
            )
        }
    }

    @Test
    fun runtimeLockFingerprintIgnoresAndroidTestVariantsAndDetectsAndroidRuntimeChanges() {
        val runtimeVariant =
            LockedVariant(
                url = "https://repo1.maven.org/maven2/a/b/1.0/b-1.0.jar",
                sha256 = "aaaa",
                packaging = "jar",
            )
        val testVariant =
            LockedVariant(
                url = "https://repo1.maven.org/maven2/t/u/1.0/u-1.0.jar",
                sha256 = "bbbb",
                packaging = "jar",
            )
        val lockBase =
            CrowLock(
                manifestHash = "sha256:1111",
                repositories = listOf("https://repo1.maven.org/maven2"),
                artifacts =
                    mapOf(
                        "a:b:1.0" to
                            LockedArtifact(
                                metadata = "pom",
                                variants = mapOf("android-runtime" to runtimeVariant),
                            )
                    ),
            )
        val lockWithTestArtifactAndDifferentManifestHash =
            CrowLock(
                manifestHash = "sha256:2222",
                repositories = listOf("https://repo1.maven.org/maven2"),
                artifacts =
                    mapOf(
                        "a:b:1.0" to
                            LockedArtifact(
                                metadata = "pom",
                                variants =
                                    mapOf(
                                        "android-runtime" to runtimeVariant,
                                        "android-test" to testVariant,
                                    ),
                            ),
                        "t:u:1.0" to
                            LockedArtifact(
                                metadata = "pom",
                                variants = mapOf("android-test" to testVariant),
                            ),
                    ),
            )
        assertEquals(
            DevConfigFingerprint.runtimeLockFingerprint(lockBase),
            DevConfigFingerprint.runtimeLockFingerprint(
                lockWithTestArtifactAndDifferentManifestHash
            ),
            "android-test variants and manifestHash updates must not change runtime lock fingerprint",
        )

        val lockWithUpdatedRuntimeSha =
            lockBase.copy(
                artifacts =
                    mapOf(
                        "a:b:1.0" to
                            LockedArtifact(
                                metadata = "pom",
                                variants =
                                    mapOf(
                                        "android-runtime" to runtimeVariant.copy(sha256 = "cccc")
                                    ),
                            )
                    )
            )
        assertNotEquals(
            DevConfigFingerprint.runtimeLockFingerprint(lockBase),
            DevConfigFingerprint.runtimeLockFingerprint(lockWithUpdatedRuntimeSha),
            "android-runtime variant change must change runtime lock fingerprint",
        )
    }
}
