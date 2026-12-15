package crow.build.android

import crow.build.daemon.CrowDaemonClient
import crow.build.daemon.CrowDaemonConfig
import crow.build.daemon.CrowDaemonServer
import crow.build.resolve.CrowLock
import crow.codegen.manifest.ConfigNode
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/**
 * End-to-end tests for whole-build up-to-date fingerprinting and per-stage skipping in
 * [AndroidBuildPipeline].
 */
class IncrementalBuildTest {

    @Test
    fun unchangedSecondBuildIsUpToDateAndRunsNoStage() {
        val sdkDir = AndroidSdkLocator.findSdkDir() ?: return
        val root = Files.createTempDirectory("crow-inc-utd-").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val keystoreFile = File(root, "debug.keystore")
            val proj = createMinimalAndroidProject(File(root, "app"))
            val pipeline = AndroidBuildPipeline()
            val opts =
                AndroidBuildOptions(
                    release = false,
                    locked = false,
                    androidSdkDir = sdkDir,
                    cacheDir = cacheDir,
                    crowCompilerPluginJar = null,
                    keystoreFile = keystoreFile,
                )

            val phases1 = ArrayList<String>()
            val r1 = pipeline.build(proj, opts) { phases1 += it.phase }
            assertTrue(r1.ok, "Initial build failed: ${r1.errorMessage}")
            assertFalse(r1.upToDate, "First build must not report upToDate")
            assertTrue(
                "aapt2" in phases1 &&
                    "r-class" in phases1 &&
                    "compile" in phases1 &&
                    "dex" in phases1 &&
                    "package" in phases1,
                "Expected all stages on cold build, got: $phases1",
            )
            val buildRoot = androidBuildRoot(proj, null, "debug")
            assertTrue(
                BuildFingerprint.fingerprintFile(buildRoot).isFile,
                "Fingerprint file must be stored next to build output",
            )

            // Second build with nothing changed must skip every stage and report upToDate = true.
            val phases2 = ArrayList<String>()
            val r2 = pipeline.build(proj, opts) { phases2 += it.phase }
            assertTrue(r2.ok, "Second build failed: ${r2.errorMessage}")
            assertTrue(r2.upToDate, "Unchanged second build must report upToDate = true")
            assertTrue(phases2.isEmpty(), "Up-to-date build must run zero stages, got: $phases2")
            assertEquals(r1.apkFile?.canonicalPath, r2.apkFile?.canonicalPath)
            assertEquals(r1.applicationId, r2.applicationId)
            assertEquals(r1.launchActivity, r2.launchActivity)
            assertTrue(r2.apkFile?.isFile == true)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun daemonBuildRpcReportsUpToDateFieldInJson() {
        val sdkDir = AndroidSdkLocator.findSdkDir() ?: return
        val root = Files.createTempDirectory("crow-inc-daemon-").toFile()
        val server = CrowDaemonServer(CrowDaemonConfig(crowHome = File(root, "home"), forceTcp = true))
        try {
            val info = server.startAsync()
            val proj = createMinimalAndroidProject(File(root, "app"))
            val params =
                mapOf(
                    "projectDir" to ConfigNode.StringNode(proj.absolutePath),
                    "androidSdkDir" to ConfigNode.StringNode(sdkDir.absolutePath),
                )

            CrowDaemonClient.connect(info).use { client ->
                val first = client.callRpc("build/android", params) as ConfigNode.ObjectNode
                assertEquals(true, (first.entries["ok"] as? ConfigNode.BoolNode)?.value, "$first")
                assertEquals(false, (first.entries["upToDate"] as? ConfigNode.BoolNode)?.value, "$first")

                val second = client.callRpc("build/android", params) as ConfigNode.ObjectNode
                assertEquals(true, (second.entries["ok"] as? ConfigNode.BoolNode)?.value, "$second")
                assertEquals(true, (second.entries["upToDate"] as? ConfigNode.BoolNode)?.value, "$second")
                val outputStr = (second.entries["output"] as? ConfigNode.StringNode)?.value.orEmpty()
                assertTrue(outputStr.contains("up to date", ignoreCase = true), "output=$outputStr")
            }
        } finally {
            server.stop()
            root.deleteRecursively()
        }
    }

    @Test
    fun deletedOrModifiedOutputForcesRebuild() {
        val sdkDir = AndroidSdkLocator.findSdkDir() ?: return
        val sdkTools = AndroidSdkLocator.locate(explicitSdkDir = sdkDir)
        val root = Files.createTempDirectory("crow-inc-out-").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val keystoreFile = File(root, "debug.keystore")
            val proj = createMinimalAndroidProject(File(root, "app"))
            val pipeline = AndroidBuildPipeline()
            val opts =
                AndroidBuildOptions(
                    release = false,
                    androidSdkDir = sdkDir,
                    cacheDir = cacheDir,
                    crowCompilerPluginJar = null,
                    keystoreFile = keystoreFile,
                )

            val r1 = pipeline.build(proj, opts)
            assertTrue(r1.ok, "Build 1 failed: ${r1.errorMessage}")
            val apk = assertNotNull(r1.apkFile)
            assertTrue(apk.isFile)

            // 1. Delete the output APK -> must rebuild, skipping upstream stages and only running package.
            assertTrue(apk.delete())
            val phasesAfterDelete = ArrayList<String>()
            val r2 = pipeline.build(proj, opts) { phasesAfterDelete += it.phase }
            assertTrue(r2.ok, "Build 2 after delete failed: ${r2.errorMessage}")
            assertFalse(r2.upToDate, "Deleted output must force a rebuild")
            assertTrue(apk.isFile)
            assertTrue("package" in phasesAfterDelete, "Expected package stage: $phasesAfterDelete")
            assertFalse("aapt2" in phasesAfterDelete, "Expected aapt2 skipped: $phasesAfterDelete")
            assertFalse("compile" in phasesAfterDelete, "Expected compile skipped: $phasesAfterDelete")
            assertFalse("dex" in phasesAfterDelete, "Expected dex skipped: $phasesAfterDelete")

            // 2. Tamper with the output APK in place (preserving length AND mtime!) -> must detect via SHA-256.
            val origBytes = apk.readBytes()
            val origMtime = apk.lastModified()
            val tampered = origBytes.copyOf()
            tampered[tampered.size / 2] = (tampered[tampered.size / 2].toInt() xor 0xFF).toByte()
            apk.writeBytes(tampered)
            apk.setLastModified(origMtime)

            val phasesAfterTamper = ArrayList<String>()
            val r3 = pipeline.build(proj, opts) { phasesAfterTamper += it.phase }
            assertTrue(r3.ok, "Build 3 after tamper failed: ${r3.errorMessage}")
            assertFalse(r3.upToDate, "Modified output (even with same size & mtime) must force rebuild")
            assertTrue("package" in phasesAfterTamper, "Expected package stage: $phasesAfterTamper")
            assertTrue(
                ApkSigner.verifyApk(sdkTools, apk).ok,
                "Rebuilt APK after tamper must pass apksigner verify",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun perStageSkippingForKotlinResourceAndAssetEdits() {
        val sdkDir = AndroidSdkLocator.findSdkDir() ?: return
        val root = Files.createTempDirectory("crow-inc-stages-").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val keystoreFile = File(root, "debug.keystore")
            val proj = createMinimalAndroidProject(File(root, "app"))
            val pipeline = AndroidBuildPipeline()
            val opts =
                AndroidBuildOptions(
                    release = false,
                    androidSdkDir = sdkDir,
                    cacheDir = cacheDir,
                    crowCompilerPluginJar = null,
                    keystoreFile = keystoreFile,
                )

            assertTrue(pipeline.build(proj, opts).ok)

            // 1. Kotlin-only edit: must skip aapt2 and r-class, and re-run compile, dex, package.
            val greetingKt = File(proj, "src/main/kotlin/com/example/incapp/Greeting.kt")
            greetingKt.writeText(
                """
                package com.example.incapp

                fun formatGreeting(prefix: String, count: Int): String = "${'$'}prefix -> #${'$'}count"
                """
                    .trimIndent()
            )
            val ktPhases = ArrayList<String>()
            val rKt = pipeline.build(proj, opts) { ktPhases += it.phase }
            assertTrue(rKt.ok, "Kotlin edit build failed: ${rKt.errorMessage}")
            assertFalse(rKt.upToDate)
            assertFalse("aapt2" in ktPhases, "Kotlin-only edit must skip aapt2: $ktPhases")
            assertFalse("r-class" in ktPhases, "Kotlin-only edit must skip r-class: $ktPhases")
            assertTrue("compile" in ktPhases, "Kotlin edit must run compile: $ktPhases")
            assertTrue("dex" in ktPhases, "Kotlin edit must run dex: $ktPhases")
            assertTrue("package" in ktPhases, "Kotlin edit must run package: $ktPhases")

            // 2. Resource value-only edit (R.txt unchanged): must run aapt2 + package, skip r-class + compile + dex!
            val stringsXml = File(proj, "src/main/res/values/strings.xml")
            stringsXml.writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="app_name">Inc App Renamed</string>
                    <string name="greeting_prefix">Updated Prefix</string>
                </resources>
                """
                    .trimIndent()
            )
            val resValPhases = ArrayList<String>()
            val rResVal = pipeline.build(proj, opts) { resValPhases += it.phase }
            assertTrue(rResVal.ok, "Resource value edit build failed: ${rResVal.errorMessage}")
            assertFalse(rResVal.upToDate)
            assertTrue("aapt2" in resValPhases, "Resource edit must run aapt2: $resValPhases")
            assertFalse("r-class" in resValPhases, "Value-only resource edit must skip r-class: $resValPhases")
            assertFalse("compile" in resValPhases, "Value-only resource edit must skip compile: $resValPhases")
            assertFalse("dex" in resValPhases, "Value-only resource edit must skip dex: $resValPhases")
            assertTrue("package" in resValPhases, "Resource edit must run package: $resValPhases")

            // 3. Adding a new resource ID (changes R.txt): must run aapt2, r-class, compile, dex, package.
            stringsXml.writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="app_name">Inc App Renamed</string>
                    <string name="greeting_prefix">Updated Prefix</string>
                    <string name="brand_new_id">Brand New</string>
                </resources>
                """
                    .trimIndent()
            )
            val resIdPhases = ArrayList<String>()
            val rResId = pipeline.build(proj, opts) { resIdPhases += it.phase }
            assertTrue(rResId.ok, "New resource ID build failed: ${rResId.errorMessage}")
            assertFalse(rResId.upToDate)
            assertTrue("aapt2" in resIdPhases && "r-class" in resIdPhases, "$resIdPhases")
            assertTrue("compile" in resIdPhases && "dex" in resIdPhases && "package" in resIdPhases, "$resIdPhases")

            // 4. Asset-only edit (APK build): must skip aapt2, r-class, compile, dex and run only package!
            File(proj, "src/main/assets/data.txt").apply {
                parentFile.mkdirs()
                writeText("asset-v1")
            }
            val assetPhases = ArrayList<String>()
            val rAsset = pipeline.build(proj, opts) { assetPhases += it.phase }
            assertTrue(rAsset.ok, "Asset edit build failed: ${rAsset.errorMessage}")
            assertFalse(rAsset.upToDate)
            assertFalse("aapt2" in assetPhases, "APK asset edit must skip aapt2: $assetPhases")
            assertFalse("compile" in assetPhases, "APK asset edit must skip compile: $assetPhases")
            assertFalse("dex" in assetPhases, "APK asset edit must skip dex: $assetPhases")
            assertTrue("package" in assetPhases, "Asset edit must run package: $assetPhases")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun manifestFlagsDependenciesAndLockfileChangesTriggerRebuild() {
        val sdkDir = AndroidSdkLocator.findSdkDir() ?: return
        val root = Files.createTempDirectory("crow-inc-inputs-").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val keystoreFile = File(root, "debug.keystore")
            val localRepo = File(root, "maven-repo").apply { mkdirs() }

            // Publish a tiny JAR artifact into a local file: Maven repository.
            val helperJar = writeMavenArtifact(localRepo, "com.example.dep", "helper", "1.0.0", "com/example/dep/HelperOne")
            writeMavenArtifact(localRepo, "com.example.dep", "extra", "1.0.0", "com/example/dep/HelperTwo")

            val proj =
                createMinimalAndroidProject(
                    dir = File(root, "app"),
                    repoUrl = localRepo.toURI().toString(),
                    dependenciesJson = """"com.example.dep:helper": "1.0.0"""",
                )
            val pipeline = AndroidBuildPipeline()
            val baseOpts =
                AndroidBuildOptions(
                    release = false,
                    androidSdkDir = sdkDir,
                    cacheDir = cacheDir,
                    crowCompilerPluginJar = null,
                    keystoreFile = keystoreFile,
                )

            val r1 = pipeline.build(proj, baseOpts)
            assertTrue(r1.ok, "Build 1 failed: ${r1.errorMessage}")
            assertFalse(r1.upToDate)
            val lockFile = File(proj, CrowLock.FILENAME)
            assertTrue(lockFile.isFile, "Expected crow.lock to be written")

            // Unchanged build with local file: repo is still up to date!
            val r2 = pipeline.build(proj, baseOpts)
            assertTrue(r2.ok && r2.upToDate, "Unchanged build with local repo must be up to date")

            // 1. In-place artifact update in file: repo (simulating mavenLocal republish) -> must rebuild!
            writeTinyClassJar(helperJar, "com/example/dep/HelperOneUpdated")
            val phasesRepub = ArrayList<String>()
            val rRepub = pipeline.build(proj, baseOpts) { phasesRepub += it.phase }
            assertTrue(rRepub.ok, "Build after in-place repo update failed: ${rRepub.errorMessage}")
            assertFalse(rRepub.upToDate, "In-place file: artifact change must invalidate up-to-date")
            assertTrue("compile" in phasesRepub && "dex" in phasesRepub && "package" in phasesRepub, "$phasesRepub")

            // 2. Delete crow.lock -> must rebuild and regenerate crow.lock.
            assertTrue(lockFile.delete())
            val rLockDel = pipeline.build(proj, baseOpts)
            assertTrue(rLockDel.ok && !rLockDel.upToDate, "Deleted crow.lock must trigger rebuild")
            assertTrue(lockFile.isFile, "crow.lock must be regenerated")

            // 3. Edit crow.jsonc (add a dependency) -> must rebuild!
            val manifestFile = File(proj, "crow.jsonc")
            manifestFile.writeText(
                manifestFile.readText().replace(
                    """"com.example.dep:helper": "1.0.0"""",
                    """"com.example.dep:helper": "1.0.0", "com.example.dep:extra": "1.0.0"""",
                )
            )
            val rAddDep = pipeline.build(proj, baseOpts)
            assertTrue(rAddDep.ok && !rAddDep.upToDate, "Adding dependency in crow.jsonc must trigger rebuild")

            // 4. Build flag change (--version-code) -> must rebuild!
            val rFlag = pipeline.build(proj, baseOpts.copy(versionCodeOverride = 99))
            assertTrue(rFlag.ok && !rFlag.upToDate, "Changing --version-code must trigger rebuild")
            val rFlagUtd = pipeline.build(proj, baseOpts.copy(versionCodeOverride = 99))
            assertTrue(rFlagUtd.ok && rFlagUtd.upToDate, "Repeated --version-code=99 must be up to date")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun debugVsReleaseMinifySigningAndToolVersionChangesTriggerRebuild() {
        val sdkDir = AndroidSdkLocator.findSdkDir() ?: return
        val root = Files.createTempDirectory("crow-inc-rel-").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val debugKs = File(root, "debug.keystore")
            val proj = createMinimalAndroidProject(File(root, "app"))
            val pipeline = AndroidBuildPipeline()

            val ks1 =
                KeystoreManager.createUploadKeystore(
                    applicationId = "com.example.incapp",
                    crowHome = File(root, "ks1"),
                    alias = "upload1",
                )
            val ks2 =
                KeystoreManager.createUploadKeystore(
                    applicationId = "com.example.incapp",
                    crowHome = File(root, "ks2"),
                    alias = "upload2",
                )

            // 1. Debug build
            val debugOpts =
                AndroidBuildOptions(
                    release = false,
                    androidSdkDir = sdkDir,
                    cacheDir = cacheDir,
                    crowCompilerPluginJar = null,
                    keystoreFile = debugKs,
                )
            val rDbg = pipeline.build(proj, debugOpts)
            assertTrue(rDbg.ok && !rDbg.upToDate)

            // 2. Switch debug -> release (unminified) with ks1
            val relEnv1 =
                mapOf(
                    "CROW_RELEASE_STORE_FILE" to ks1.keystoreFile.absolutePath,
                    "CROW_RELEASE_STORE_PASSWORD" to ks1.password,
                    "CROW_RELEASE_KEY_ALIAS" to ks1.alias,
                    "CROW_RELEASE_KEY_PASSWORD" to ks1.password,
                )
            val relOpts1 =
                AndroidBuildOptions(
                    release = true,
                    minify = false,
                    androidSdkDir = sdkDir,
                    cacheDir = cacheDir,
                    crowCompilerPluginJar = null,
                    env = relEnv1,
                )
            val rRel1 = pipeline.build(proj, relOpts1)
            assertTrue(rRel1.ok && !rRel1.upToDate, "Release build failed: ${rRel1.errorMessage}")
            val rRel1Utd = pipeline.build(proj, relOpts1)
            assertTrue(rRel1Utd.ok && rRel1Utd.upToDate, "Second unchanged release build must be up to date")

            // Verify signing secrets are NEVER stored in plaintext in fingerprint or stage stamps.
            val relRoot = androidBuildRoot(proj, null, "release")
            val fpText = BuildFingerprint.fingerprintFile(relRoot).readText()
            val pkgStampText = BuildFingerprint.stageFile(relRoot, "package").readText()
            assertFalse(ks1.password in fpText, "Release password must never appear in build-fingerprint.json")
            assertFalse(ks1.password in pkgStampText, "Release password must never appear in package stage stamp")

            // 3. Switch release signing keystore ks1 -> ks2: must re-sign (package only)!
            val relEnv2 =
                mapOf(
                    "CROW_RELEASE_STORE_FILE" to ks2.keystoreFile.absolutePath,
                    "CROW_RELEASE_STORE_PASSWORD" to ks2.password,
                    "CROW_RELEASE_KEY_ALIAS" to ks2.alias,
                    "CROW_RELEASE_KEY_PASSWORD" to ks2.password,
                )
            val signingPhases = ArrayList<String>()
            val rRel2 = pipeline.build(proj, relOpts1.copy(env = relEnv2)) { signingPhases += it.phase }
            assertTrue(rRel2.ok && !rRel2.upToDate, "Changing signing keystore must trigger rebuild")
            assertTrue("package" in signingPhases, "Signing change must run package: $signingPhases")
            assertFalse("aapt2" in signingPhases, "Signing change must skip aapt2: $signingPhases")
            assertFalse("compile" in signingPhases, "Signing change must skip compile: $signingPhases")
            assertFalse("dex" in signingPhases, "Signing change must skip dex: $signingPhases")

            // 4. Wrong release password must trigger rebuild and FAIL (never falsely report upToDate).
            val badPass = pipeline.build(proj, relOpts1.copy(env = relEnv2 + ("CROW_RELEASE_STORE_PASSWORD" to "wrong-pass")))
            assertFalse(badPass.ok, "Wrong signing password must fail the build instead of returning upToDate")

            // 5. Switch release minify=false -> minify=true (R8): must rebuild with R8!
            val r8Phases = ArrayList<String>()
            val rMin = pipeline.build(proj, relOpts1.copy(minify = true, env = relEnv2)) { r8Phases += it.phase }
            assertTrue(rMin.ok && !rMin.upToDate, "Enabling --minify failed: ${rMin.errorMessage}")
            assertTrue("r8" in r8Phases && "package" in r8Phases, "$r8Phases")
            val rMinUtd = pipeline.build(proj, relOpts1.copy(minify = true, env = relEnv2))
            assertTrue(rMinUtd.ok && rMinUtd.upToDate, "Second unchanged --release --minify build must be up to date")

            // 6. Compiler / tool version change:
            // 6a. Simulated Crow/daemon version upgrade reruns every stage: a new crow-build can
            // change compiler, aapt2, D8 or signing flags without any input file changing.
            try {
                BuildFingerprint.toolVersionOverrideForTests = "9.9.9-upgrade"
                val verPhases = ArrayList<String>()
                val rVer = pipeline.build(proj, debugOpts) { verPhases += it.phase }
                assertTrue(rVer.ok && !rVer.upToDate, "Tool/daemon version change must trigger rebuild")
                for (stage in listOf("aapt2", "r-class", "compile", "dex", "package")) {
                    assertTrue(stage in verPhases, "Version change must rerun $stage, got: $verPhases")
                }
            } finally {
                BuildFingerprint.toolVersionOverrideForTests = null
            }

            // 6b. Switching crowCompilerPluginJar (null -> real plugin jar) forces compile rebuild while skipping aapt2.
            val pluginJar = System.getProperty("crow.plugin.jar")?.let(::File)?.takeIf { it.isFile }
            if (pluginJar != null) {
                // First settle debugOpts back with null plugin.
                assertTrue(pipeline.build(proj, debugOpts).ok)
                val pluginPhases = ArrayList<String>()
                val rPlugin =
                    pipeline.build(proj, debugOpts.copy(crowCompilerPluginJar = pluginJar)) {
                        pluginPhases += it.phase
                    }
                assertTrue(rPlugin.ok && !rPlugin.upToDate, "Changing crowCompilerPluginJar must trigger rebuild")
                assertFalse("aapt2" in pluginPhases, "Plugin change must skip aapt2: $pluginPhases")
                assertTrue("compile" in pluginPhases, "Plugin change must run compile: $pluginPhases")
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun createMinimalAndroidProject(
        dir: File,
        repoUrl: String? = null,
        dependenciesJson: String = "",
    ): File {
        dir.mkdirs()
        val reposSection =
            if (repoUrl != null) """"repositories": ["$repoUrl"],""" else ""
        val depsSection =
            if (dependenciesJson.isNotEmpty()) """"dependencies": { $dependenciesJson },""" else ""
        File(dir, "crow.jsonc")
            .writeText(
                """
                {
                  "${'$'}schema": "https://crow.build/schemas/crow.v1.schema.json",
                  "schemaVersion": 1,
                  "name": "inc-app",
                  "version": "1.0.0",
                  "package": "com.example.incapp",
                  "targets": ["android"],
                  $reposSection
                  $depsSection
                  "android": {
                    "applicationId": "com.example.incapp",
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
        File(dir, "src/main/res/values/strings.xml").apply {
            parentFile.mkdirs()
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="app_name">Inc App</string>
                    <string name="greeting_prefix">Hello</string>
                </resources>
                """
                    .trimIndent()
            )
        }
        File(dir, "src/main/AndroidManifest.xml").apply {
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
        File(dir, "src/main/kotlin/com/example/incapp/Greeting.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package com.example.incapp

                fun formatGreeting(prefix: String, count: Int): String = "${'$'}prefix #${'$'}count"
                """
                    .trimIndent()
            )
        }
        File(dir, "src/main/kotlin/com/example/incapp/MainActivity.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package com.example.incapp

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
        return dir
    }

    private fun writeMavenArtifact(
        repoRoot: File,
        group: String,
        artifact: String,
        version: String,
        internalClassName: String,
    ): File {
        val dir = File(repoRoot, "${group.replace('.', '/')}/$artifact/$version").apply { mkdirs() }
        val pom = File(dir, "$artifact-$version.pom")
        pom.writeText(
            """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>$group</groupId>
              <artifactId>$artifact</artifactId>
              <version>$version</version>
              <packaging>jar</packaging>
            </project>
            """
                .trimIndent()
        )
        val jar = File(dir, "$artifact-$version.jar")
        writeTinyClassJar(jar, internalClassName)
        return jar
    }

    private fun writeTinyClassJar(target: File, internalClassName: String) {
        target.parentFile?.mkdirs()
        ZipOutputStream(target.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("$internalClassName.class"))
            zos.write(minimalClassBytes(internalClassName))
            zos.closeEntry()
        }
    }

    private fun minimalClassBytes(internalName: String): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
        mv.visitCode()
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(1, 1)
        mv.visitEnd()
        cw.visitEnd()
        return cw.toByteArray()
    }
}
