package crow.build.android

import crow.build.mcp.CrowMcpServer
import crow.codegen.manifest.AndroidSigningConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReleaseSigningResolverTest {
    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    @Test
    fun missingCredentialsHardFailAndNeverFallbackToDebugKeystore() {
        val dir = tempDir("crow-sign-missing-")
        try {
            val ex =
                assertFailsWith<IllegalStateException> {
                    ReleaseSigningResolver.resolveRelease(
                        projectDir = dir,
                        manifestSigning = null,
                        envLookup = { null },
                    )
                }
            val msg = ex.message.orEmpty()
            assertTrue("never fall back to the debug keystore" in msg, msg)
            assertTrue("CROW_RELEASE_STORE_FILE" in msg, msg)
            assertTrue("CROW_RELEASE_STORE_BASE64" in msg, msg)
            assertTrue("CROW_RELEASE_STORE_PASSWORD" in msg, msg)
            assertTrue("CROW_RELEASE_KEY_ALIAS" in msg, msg)
            assertTrue("CROW_RELEASE_KEY_PASSWORD" in msg, msg)
            assertTrue("keystore.properties" in msg, msg)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun envVarsWinPerFieldOverKeystorePropertiesAndManifestSigning() {
        val dir = tempDir("crow-sign-precedence-")
        try {
            val envKs = File(dir, "env.jks").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val propKs = File(dir, "prop.jks").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            File(dir, "keystore.properties")
                .writeText(
                    """
                    storeFile=${propKs.name}
                    storePassword=prop-store-pass
                    keyAlias=prop-alias
                    keyPassword=prop-key-pass
                    """
                        .trimIndent()
                )
            val env =
                mapOf(
                    "CROW_RELEASE_STORE_FILE" to envKs.absolutePath,
                    "CROW_RELEASE_KEY_PASSWORD" to "env-key-pass",
                )
            val resolved =
                ReleaseSigningResolver.resolveRelease(
                    projectDir = dir,
                    manifestSigning =
                        AndroidSigningConfig(
                            storeFile = "manifest.jks",
                            keyAlias = "manifest-alias",
                            storePasswordEnv = "M_PASS",
                        ),
                    envLookup = env::get,
                )
            resolved.use { r ->
                assertEquals(envKs.canonicalFile, r.credentials.keystoreFile.canonicalFile)
                assertEquals("prop-store-pass", r.credentials.storePassword)
                assertEquals("prop-alias", r.credentials.keyAlias)
                assertEquals("env-key-pass", r.credentials.keyPassword)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun keystorePropertiesAloneResolvesRelativePath() {
        val dir = tempDir("crow-sign-props-")
        try {
            val ks = File(dir, "keys/upload.jks").apply {
                parentFile.mkdirs()
                writeBytes(byteArrayOf(9, 8, 7))
            }
            File(dir, "keystore.properties")
                .writeText(
                    """
                    storeFile=keys/upload.jks
                    storePassword=store-secret
                    keyAlias=upload
                    keyPassword=key-secret
                    """
                        .trimIndent()
                )
            ReleaseSigningResolver.resolveRelease(
                    projectDir = dir,
                    manifestSigning = null,
                    envLookup = { null },
                )
                .use { r ->
                    assertEquals(ks.canonicalFile, r.credentials.keystoreFile.canonicalFile)
                    assertEquals("store-secret", r.credentials.storePassword)
                    assertEquals("upload", r.credentials.keyAlias)
                    assertEquals("key-secret", r.credentials.keyPassword)
                }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun storeBase64DecodesTo0600FileIn0700DirAndDeletesOnClose() {
        val dir = tempDir("crow-sign-b64-")
        try {
            val payload = byteArrayOf(0x30, 0x82.toByte(), 0x01, 0x02, 0x7F)
            val b64 = Base64.getMimeEncoder().encodeToString(payload)
            val env =
                mapOf(
                    "CROW_RELEASE_STORE_BASE64" to b64,
                    "CROW_RELEASE_STORE_PASSWORD" to "s-pass",
                    "CROW_RELEASE_KEY_ALIAS" to "upload",
                    "CROW_RELEASE_KEY_PASSWORD" to "k-pass",
                )
            var tempKsFile: File? = null
            var tempKsDir: File? = null
            ReleaseSigningResolver.resolveRelease(
                    projectDir = dir,
                    manifestSigning = null,
                    envLookup = env::get,
                    materializeBase64 = true,
                )
                .use { r ->
                    tempKsFile = r.credentials.keystoreFile
                    tempKsDir = r.credentials.keystoreFile.parentFile
                    assertTrue(r.credentials.keystoreFile.isFile)
                    assertTrue(payload.contentEquals(r.credentials.keystoreFile.readBytes()))
                    // Verify POSIX permissions on Unix/macOS hosts
                    runCatching {
                        val filePerms =
                            PosixFilePermissions.toString(
                                Files.getPosixFilePermissions(r.credentials.keystoreFile.toPath())
                            )
                        val dirPerms =
                            PosixFilePermissions.toString(
                                Files.getPosixFilePermissions(
                                    r.credentials.keystoreFile.parentFile.toPath()
                                )
                            )
                        assertEquals("rw-------", filePerms, "Keystore file must be 0600")
                        assertEquals("rwx------", dirPerms, "Keystore temp dir must be 0700")
                    }
                }
            assertFalse(assertNotNull(tempKsFile).exists(), "Temp keystore file must be deleted on close")
            assertFalse(assertNotNull(tempKsDir).exists(), "Temp keystore dir must be deleted on close")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun invalidBase64FailsWithoutLeakingSecret() {
        val dir = tempDir("crow-sign-bad-b64-")
        try {
            val badSecret = "NOT_VALID_BASE64_SECRET_XYZ!!!"
            val env =
                mapOf(
                    "CROW_RELEASE_STORE_BASE64" to badSecret,
                    "CROW_RELEASE_STORE_PASSWORD" to "s-pass",
                    "CROW_RELEASE_KEY_ALIAS" to "upload",
                    "CROW_RELEASE_KEY_PASSWORD" to "k-pass",
                )
            val ex =
                assertFailsWith<IllegalStateException> {
                    ReleaseSigningResolver.resolveRelease(
                        projectDir = dir,
                        manifestSigning = null,
                        envLookup = env::get,
                    )
                }
            assertTrue("CROW_RELEASE_STORE_BASE64" in ex.message.orEmpty())
            assertFalse(badSecret in ex.message.orEmpty(), "Error must never echo secret payload")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun legacyAndroidSigningInCrowJsoncStillWorks() {
        val dir = tempDir("crow-sign-legacy-")
        try {
            val ks = File(dir, "legacy.keystore").apply { writeBytes(byteArrayOf(42, 43)) }
            val env = mapOf("MY_LEGACY_PASS" to "legacy-secret")
            ReleaseSigningResolver.resolveRelease(
                    projectDir = dir,
                    manifestSigning =
                        AndroidSigningConfig(
                            storeFile = "legacy.keystore",
                            keyAlias = "legacy-alias",
                            storePasswordEnv = "MY_LEGACY_PASS",
                            keyPasswordEnv = null,
                        ),
                    envLookup = env::get,
                )
                .use { r ->
                    assertEquals(ks.canonicalFile, r.credentials.keystoreFile.canonicalFile)
                    assertEquals("legacy-alias", r.credentials.keyAlias)
                    assertEquals("legacy-secret", r.credentials.storePassword)
                    assertEquals("legacy-secret", r.credentials.keyPassword)
                }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun releaseBuildOptionsDefaultMinifyToRelease() {
        val debugOpts = AndroidBuildOptions()
        assertFalse(debugOpts.release)
        assertFalse(debugOpts.minify)

        val releaseOpts = AndroidBuildOptions(release = true)
        assertTrue(releaseOpts.release)
        assertTrue(releaseOpts.minify)

        val unminifiedRelease = AndroidBuildOptions(release = true, minify = false)
        assertTrue(unminifiedRelease.release)
        assertFalse(unminifiedRelease.minify)
    }

    @Test
    fun mcpCrowBuildRejectsConflictingMinifyAndNoMinify() {
        val dir = tempDir("crow-mcp-minify-")
        try {
            val server = CrowMcpServer(defaultProjectDir = dir)
            val resp =
                server.handleMessage(
                    """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"crow_build","arguments":{"projectDir":"${dir.absolutePath.replace("\\", "\\\\")}","release":true,"minify":true,"noMinify":true}}}"""
                )
            assertTrue(resp != null && "Cannot combine" in resp, "Expected conflict error, got: $resp")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun endToEndReleaseWithBase64SignsApkAndDefaultMinifiesUnlessNoMinify() {
        val sdkTools = runCatching { AndroidSdkLocator.locate() }.getOrNull() ?: return
        val dir = tempDir("crow-sign-e2e-")
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "sign-e2e",
                      "package": "com.example.signe2e",
                      "android": { "minSdk": 26, "compileSdk": 35, "targetSdk": 35 }
                    }
                    """
                        .trimIndent()
                )
            File(dir, "src/main/AndroidManifest.xml").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                      <application android:label="SignE2E">
                        <activity android:name=".MainActivity" android:exported="true">
                          <intent-filter>
                            <action android:name="android.intent.action.MAIN" />
                            <category android:name="android.intent.category.LAUNCHER" />
                          </intent-filter>
                        </activity>
                      </application>
                    </manifest>
                    """
                        .trimIndent()
                )
            }
            File(dir, "src/main/kotlin/com/example/signe2e/MainActivity.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.signe2e
                    import android.app.Activity
                    import android.os.Bundle
                    class MainActivity : Activity() {
                        override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState) }
                    }
                    class DeadClassForMinifyCheck { fun dead(): String = "DEAD_CHECK_SENTINEL" }
                    """
                        .trimIndent()
                )
            }
            val ks = ApkSigner.ensureDebugKeystore(File(dir, "src-ks.jks"))
            val b64 = Base64.getEncoder().encodeToString(ks.keystoreFile.readBytes())
            val env =
                mapOf(
                    "CROW_RELEASE_STORE_BASE64" to b64,
                    "CROW_RELEASE_STORE_PASSWORD" to ks.storePassword,
                    "CROW_RELEASE_KEY_ALIAS" to ks.keyAlias,
                    "CROW_RELEASE_KEY_PASSWORD" to ks.keyPassword,
                )
            val pipeline = AndroidBuildPipeline()
            // Default release minifies (produces mapping.txt)
            val minified =
                pipeline.build(
                    projectDir = dir,
                    options =
                        AndroidBuildOptions(
                            release = true,
                            androidSdkDir = sdkTools.sdkDir,
                            crowCompilerPluginJar = null,
                            writeLockfile = false,
                            env = env,
                        ),
                )
            assertTrue(minified.ok, "Release build failed: ${minified.errorMessage}")
            assertNotNull(minified.mappingFile, "Default --release must minify and produce mapping.txt")
            assertTrue(ApkSigner.verifyApk(sdkTools, assertNotNull(minified.apkFile)).ok)

            // --no-minify skips R8
            val unminified =
                pipeline.build(
                    projectDir = dir,
                    options =
                        AndroidBuildOptions(
                            release = true,
                            minify = false,
                            androidSdkDir = sdkTools.sdkDir,
                            crowCompilerPluginJar = null,
                            writeLockfile = false,
                            env = env,
                        ),
                )
            assertTrue(unminified.ok, "Unminified release failed: ${unminified.errorMessage}")
            assertEquals(null, unminified.mappingFile, "--no-minify must skip R8")
        } finally {
            dir.deleteRecursively()
        }
    }
}
