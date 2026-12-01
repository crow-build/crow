package crow.build.android

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real end-to-end zero-Gradle, zero-AGP Android build test exercising local Android SDK tools
 * (`aapt2` + ASM `R.class` + `K2JVMCompiler` + offline `InProcessD8` + aligned `ApkPackager` +
 * `apksigner verify`).
 */
class AndroidApkEndToEndTest {
    @Test
    fun buildsAndVerifiesSignedAndroidApkWithZeroGradle() {
        val sdkDir = AndroidSdkLocator.findSdkDir()
        if (sdkDir == null) {
            println(
                "Skipping AndroidApkEndToEndTest: ANDROID_HOME not available in this environment"
            )
            return
        }
        val sdkTools = AndroidSdkLocator.locate(explicitSdkDir = sdkDir)

        val root = Files.createTempDirectory("crow-e2e-apk-").toFile()
        val cacheDir = File(root, "cache").apply { mkdirs() }
        val keystoreFile = File(root, "debug.keystore")
        val proj = File(root, "zero-gradle-app").apply { mkdirs() }

        try {
            // Write declarative crow.jsonc (no Gradle files anywhere!)
            File(proj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "${'$'}schema": "https://crow.build/schemas/crow.v1.schema.json",
                      "schemaVersion": 1,
                      "name": "hello-crow",
                      "version": "1.0.0",
                      "package": "com.example.hellocrow",
                      "targets": ["android"],
                      "android": {
                        "applicationId": "com.example.hellocrow",
                        "minSdk": 26,
                        "compileSdk": 36,
                        "targetSdk": 36,
                        "versionCode": 1,
                        "hotReload": false
                      }
                    }
                    """
                        .trimIndent()
                )

            // Android resources + manifest
            File(proj, "src/main/res/values/strings.xml").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <string name="app_name">Hello Crow</string>
                        <string name="greeting_prefix">Crow Zero-Gradle</string>
                    </resources>
                    """
                        .trimIndent()
                )
            }
            File(proj, "src/main/AndroidManifest.xml").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                        <application android:label="@string/app_name">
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

            // Pure Kotlin helper
            File(proj, "src/main/kotlin/com/example/hellocrow/Greeting.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.hellocrow

                    fun formatGreeting(prefix: String, count: Int): String = "${'$'}prefix #${'$'}count"
                    """
                        .trimIndent()
                )
            }

            // Android Activity referencing ASM-generated R.string.* and Greeting.kt
            File(proj, "src/main/kotlin/com/example/hellocrow/MainActivity.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.hellocrow

                    import android.app.Activity
                    import android.os.Bundle
                    import android.widget.TextView

                    class MainActivity : Activity() {
                        override fun onCreate(savedInstanceState: Bundle?) {
                            super.onCreate(savedInstanceState)
                            val prefix = getString(R.string.greeting_prefix)
                            val tv = TextView(this)
                            tv.text = formatGreeting(prefix, 1)
                            setContentView(tv)
                        }
                    }
                    """
                        .trimIndent()
                )
            }

            val phases = ArrayList<String>()
            val pipeline = AndroidBuildPipeline()
            val opts =
                AndroidBuildOptions(
                    release = false,
                    locked = false,
                    androidSdkDir = sdkDir,
                    cacheDir = cacheDir,
                    crowCompilerPluginJar =
                        null, // pure Kotlin Activity test; crow-compiler tested separately
                    keystoreFile = keystoreFile,
                )
            val result = pipeline.build(proj, opts) { ev -> phases += ev.phase }

            assertTrue(result.ok, "Zero-Gradle Android APK build failed: ${result.errorMessage}")
            val apk = assertNotNull(result.apkFile)
            assertTrue(
                apk.isFile && apk.length() > 0L,
                "Expected non-empty APK at ${apk.absolutePath}",
            )
            assertEquals("com.example.hellocrow", result.applicationId)
            assertEquals("com.example.hellocrow.MainActivity", result.launchActivity)
            assertTrue(
                "aapt2" in phases &&
                    "r-class" in phases &&
                    "compile" in phases &&
                    "dex" in phases &&
                    "package" in phases
            )

            // Verify APK contents: AndroidManifest.xml, resources.arsc (STORED), classes.dex (valid
            // DEX header)
            ZipFile(apk).use { zip ->
                assertNotNull(
                    zip.getEntry("AndroidManifest.xml"),
                    "APK missing AndroidManifest.xml",
                )
                val arsc =
                    assertNotNull(zip.getEntry("resources.arsc"), "APK missing resources.arsc")
                assertEquals(
                    ZipEntry.STORED,
                    arsc.method,
                    "resources.arsc must be STORED uncompressed",
                )
                val dexEntry = assertNotNull(zip.getEntry("classes.dex"), "APK missing classes.dex")
                val dexHeader =
                    zip.getInputStream(dexEntry).use { inp -> ByteArray(4).also { inp.read(it) } }
                assertEquals(
                    "dex\n",
                    dexHeader.decodeToString(),
                    "classes.dex must start with DEX magic",
                )
            }

            // Run real `apksigner verify` on the produced APK!
            val verify = ApkSigner.verifyApk(sdkTools, apk)
            assertTrue(verify.ok, "apksigner verify failed:\n${verify.output}")

            // Verify second build hits per-library SHA-256 DEX cache cleanly
            val second = pipeline.build(proj, opts)
            assertTrue(second.ok, "Second incremental APK build failed: ${second.errorMessage}")
        } finally {
            root.deleteRecursively()
        }
    }
}
