package crow.build.android

import crow.build.resolve.UnpackedAar
import java.io.File
import java.io.FileOutputStream
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Regression tests for STEP 2 fixes in `crow.build.android` core utilities (B7, B8, B9, B10, B14,
 * B19, RK4, N1).
 */
class AndroidCoreAuditRegressionTest {

    @Test
    fun b7_inProcessD8ProxyHandlesEqualsHashCodeAndConcurrentErrors() {
        val dir = Files.createTempDirectory("crow-audit-b7-").toFile()
        try {
            // Compile a minimal fake R8/D8 API jar that exercises
            // DiagnosticsHandler.hashCode/equals/toString
            // and reports errors from 8 worker threads concurrently.
            val srcDir = File(dir, "src").apply { mkdirs() }
            val fakeR8Src =
                File(srcDir, "FakeD8.kt").apply {
                    writeText(
                        """
                        package com.android.tools.r8.origin
                        class Origin {
                            companion object {
                                @JvmStatic fun unknown(): Origin = Origin()
                            }
                        }
                        """
                            .trimIndent()
                    )
                }
            val fakeDiagSrc =
                File(srcDir, "FakeDiag.kt").apply {
                    writeText(
                        """
                        package com.android.tools.r8
                        import com.android.tools.r8.origin.Origin
                        import java.util.concurrent.CountDownLatch
                        interface Diagnostic {
                            fun getDiagnosticMessage(): String
                        }
                        interface DiagnosticsHandler {
                            fun error(error: Diagnostic)
                            fun warning(warning: Diagnostic)
                            fun info(info: Diagnostic)
                        }
                        class D8Command(val handler: DiagnosticsHandler) {
                            class Builder(val handler: DiagnosticsHandler) {
                                fun build(): D8Command = D8Command(handler)
                            }
                            companion object {
                                @JvmStatic fun parse(args: Array<String>, origin: Origin, handler: DiagnosticsHandler): Builder {
                                    // Exercise Object methods on the dynamic proxy (NPE if proxy returns null!).
                                    handler.hashCode()
                                    check(handler == handler) { "Proxy must equal itself" }
                                    handler.toString()
                                    return Builder(handler)
                                }
                            }
                        }
                        object D8 {
                            @JvmStatic fun run(command: D8Command) {
                                val threads = 8
                                val perThread = 40
                                val start = CountDownLatch(1)
                                val workers = (0 until threads).map { t ->
                                    Thread {
                                        start.await()
                                        for (i in 0 until perThread) {
                                            command.handler.error(object : Diagnostic {
                                                override fun getDiagnosticMessage(): String = "err-${'$'}t-${'$'}i"
                                            })
                                        }
                                    }.apply { this.start() }
                                }
                                start.countDown()
                                workers.forEach { it.join() }
                            }
                        }
                        """
                            .trimIndent()
                    )
                }

            val classesDir = File(dir, "classes")
            val compileRes =
                K2BuildCompiler()
                    .compile(
                        moduleName = "fake_d8",
                        sources = listOf(fakeR8Src, fakeDiagSrc),
                        classpath = emptyList(),
                        outputDir = classesDir,
                        crowCompilerPluginJar = null,
                    )
            assertTrue(compileRes.ok, "Failed to compile fake D8: ${compileRes.diagnostics}")

            // Package fake D8 + kotlin-stdlib classes into fake-d8.jar so PlatformClassLoader can
            // load it.
            val fakeD8Jar = File(dir, "fake-d8.jar")
            val stdlibJar = K2BuildCompiler.ensureKotlinStdlibOnClasspath(emptyList()).single()
            ZipOutputStream(FileOutputStream(fakeD8Jar)).use { zos ->
                val seen = HashSet<String>()
                classesDir
                    .walkTopDown()
                    .filter { it.isFile }
                    .forEach { f ->
                        val rel = f.relativeTo(classesDir).path.replace(File.separatorChar, '/')
                        if (seen.add(rel)) {
                            zos.putNextEntry(ZipEntry(rel))
                            zos.write(f.readBytes())
                            zos.closeEntry()
                        }
                    }
                ZipFile(stdlibJar).use { zf ->
                    for (entry in zf.entries()) {
                        if (entry.isDirectory || !seen.add(entry.name)) continue
                        zos.putNextEntry(ZipEntry(entry.name))
                        zf.getInputStream(entry).use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                }
            }

            val dummyClass = File(dir, "Dummy.class").apply { writeBytes(byteArrayOf(0)) }
            val outDir = File(dir, "out")
            val d8 = InProcessD8(fakeD8Jar, File(dir, "cache"))
            val ex =
                assertFailsWith<IllegalStateException> {
                    d8.dexDelta(
                        classFiles = listOf(dummyClass),
                        classpathJars = emptyList(),
                        androidJar = null,
                        outputDir = outDir,
                    )
                }
            val msg = ex.message.orEmpty()
            assertFalse("NullPointerException" in msg, "Proxy threw NPE on hashCode/equals: $msg")
            val reportedLines = msg.lines().filter { it.startsWith("err-") }
            assertEquals(
                320,
                reportedLines.size,
                "Expected all 320 concurrent D8 errors, got ${reportedLines.size}",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun b8_sdkLocatorParsesLocalPropertiesWithSpacesAndFailsFastOnInvalidExplicitDir() {
        val root = Files.createTempDirectory("crow-audit-b8-").toFile()
        try {
            val spacedSdk = File(root, "Android SDK With Spaces").apply { mkdirs() }
            val projectDir = File(root, "app").apply { mkdirs() }
            val escapedPath =
                spacedSdk.absolutePath.replace("\\", "\\\\").replace(" ", "\\ ").replace(":", "\\:")
            File(projectDir, "local.properties").writeText("sdk.dir = $escapedPath\n")

            val found =
                AndroidSdkLocator.findSdkDir(
                    projectDir = projectDir,
                    env = emptyMap(),
                    userHome = "",
                )
            assertEquals(
                spacedSdk.canonicalFile,
                found?.canonicalFile,
                "Should unescape spaces and whitespace around '=' in local.properties",
            )

            // Invalid explicitSdkDir must fail fast instead of falling back to ANDROID_HOME.
            val missingDir = File(root, "definitely-missing-sdk")
            val ex =
                assertFailsWith<IllegalStateException> {
                    AndroidSdkLocator.locate(
                        projectDir = projectDir,
                        explicitSdkDir = missingDir,
                        env = mapOf("ANDROID_HOME" to spacedSdk.absolutePath),
                        userHome = "",
                    )
                }
            assertTrue("definitely-missing-sdk" in ex.message.orEmpty(), ex.message)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun b9_manifestMergerHandlesMetaDataDedupeTargetParentActivityQueriesAndProperty() {
        val userXml =
            """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.app">
                <queries>
                    <package android:name="com.partner.app" />
                </queries>
                <application>
                    <meta-data android:name="api_key" android:value="user_val" />
                    <activity android:name=".ChildActivity" android:parentActivityName=".ParentActivity" />
                    <activity-alias android:name=".LauncherAlias" android:targetActivity=".ChildActivity" />
                </application>
            </manifest>
            """
                .trimIndent()

        val libA =
            LibraryManifestInput(
                sourceLabel = "AAR com.lib:a:1.0 AndroidManifest.xml",
                xml =
                    """
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.lib.a">
                        <queries>
                            <package android:name="com.partner.app" />
                        </queries>
                        <application>
                            <meta-data android:name="api_key" android:value="lib_val" />
                            <property android:name="android.window.PROPERTY_SPLITS" android:value="true" />
                            <uses-native-library android:name="libOpenCL.so" android:required="false" />
                        </application>
                    </manifest>
                    """
                        .trimIndent(),
            )

        val merged =
            ManifestMerger.mergeWithPackage(
                applicationId = "com.example.app.debug",
                packageName = "com.example.app",
                minSdk = 26,
                targetSdk = 36,
                versionCode = 1,
                versionName = "1.0",
                userManifestXml = userXml,
                libraryManifests = listOf(libA),
            )

        // 1. <meta-data android:name="api_key"> deduplicated cleanly across packages; user value
        // wins.
        assertEquals(1, Regex("""android:name="api_key"""").findAll(merged).count(), merged)
        assertTrue("""android:value="user_val"""" in merged, merged)
        assertFalse("""android:value="lib_val"""" in merged, merged)

        // 2. parentActivityName and targetActivity qualified against docPkg (not applicationId!).
        assertTrue(
            """android:parentActivityName="com.example.app.ParentActivity"""" in merged,
            merged,
        )
        assertTrue("""android:targetActivity="com.example.app.ChildActivity"""" in merged, merged)

        // 3. <queries> children deduplicated.
        assertEquals(1, Regex("""com\.partner\.app""").findAll(merged).count(), merged)

        // 4. <property> and <uses-native-library> preserved.
        assertTrue("android.window.PROPERTY_SPLITS" in merged, merged)
        assertTrue("libOpenCL.so" in merged, merged)
    }

    @Test
    fun b10_rClassEmitterMergesMultipleAarsSharingSamePackage() {
        val dir = Files.createTempDirectory("crow-audit-b10-").toFile()
        try {
            val appRTxt =
                File(dir, "app-R.txt").apply {
                    writeText(
                        """
                        int string first_label 0x7f050001
                        int string second_label 0x7f050002
                        """
                            .trimIndent()
                    )
                }
            val lib1RTxt =
                File(dir, "lib1-R.txt").apply { writeText("int string first_label 0x0\n") }
            val lib2RTxt =
                File(dir, "lib2-R.txt").apply { writeText("int string second_label 0x0\n") }
            val outJar = File(dir, "r-classes.jar")

            RClassEmitter.emitJar(
                appPackage = "com.example.app",
                appRTxt = appRTxt,
                outputJar = outJar,
                libraryPackagesAndRTxt =
                    listOf(
                        "androidx.shared" to lib1RTxt,
                        "androidx.shared" to lib2RTxt,
                    ),
            )

            URLClassLoader(arrayOf(outJar.toURI().toURL()), ClassLoader.getPlatformClassLoader())
                .use { loader ->
                    val cls = loader.loadClass("androidx.shared.R\$string")
                    assertEquals(0x7f050001, cls.getField("first_label").getInt(null))
                    assertEquals(0x7f050002, cls.getField("second_label").getInt(null))
                }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun b14_k2CompilerRejectsMissingExplicitPluginAndDoesNotTreatJdk8ShimAsStdlib() {
        val dir = Files.createTempDirectory("crow-audit-b14-").toFile()
        try {
            val shimJar =
                File(dir, "kotlin-stdlib-jdk8-1.9.20.jar").apply { writeBytes(byteArrayOf(0)) }
            val cp = K2BuildCompiler.ensureKotlinStdlibOnClasspath(listOf(shimJar))
            assertTrue(
                cp.size >= 2,
                "kotlin-stdlib-jdk8 shim must not satisfy core kotlin-stdlib check: $cp",
            )

            val src = File(dir, "Hello.kt").apply { writeText("fun hello(): Int = 1\n") }
            val missingPlugin = File(dir, "missing-crow-compiler.jar")
            val outcome =
                K2BuildCompiler()
                    .compile(
                        moduleName = "test_missing_plugin",
                        sources = listOf(src),
                        classpath = emptyList(),
                        outputDir = File(dir, "classes"),
                        crowCompilerPluginJar = missingPlugin,
                    )
            assertFalse(outcome.ok, "Missing explicit crowCompilerPluginJar must fail compilation")
            assertTrue(
                outcome.diagnostics.any { "missing-crow-compiler.jar" in it.message },
                "Expected diagnostic naming missing plugin jar: ${outcome.diagnostics}",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun b19_adbRunnerDetectsAmStartFailureWithZeroExitCodeAndValidatesPort() {
        val dir = Files.createTempDirectory("crow-audit-b19-").toFile()
        try {
            val fakeAdb =
                File(dir, "adb").apply {
                    writeText(
                        """
                        #!/bin/sh
                        echo "Starting: Intent { cmp=com.example.app/.Missing }"
                        echo "Error type 3"
                        echo "Error: Activity class {com.example.app/com.example.app.Missing} does not exist."
                        exit 0
                        """
                            .trimIndent() + "\n"
                    )
                    setExecutable(true)
                }
            val runner = AdbRunner(fakeAdb)
            val res = runner.launchActivity("com.example.app", ".Missing")
            assertFalse(
                res.ok,
                "am start reporting Error type 3 must return ok=false even when adb exits 0: $res",
            )

            assertFailsWith<IllegalArgumentException> {
                runner.forwardToDevAgent(0, "com.example.app")
            }
            assertFailsWith<IllegalArgumentException> {
                runner.forwardToDevAgent(70000, "com.example.app")
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rk4_aapt2CacheIsKeyedByAapt2ToolVersion() {
        val dir = Files.createTempDirectory("crow-audit-rk4-").toFile()
        try {
            fun makeFakeAapt2(version: String): File =
                File(dir, "build-tools/$version/aapt2").apply {
                    parentFile.mkdirs()
                    writeText(
                        """
                    #!/bin/sh
                    out=""
                    while [ "${'$'}#" -gt 0 ]; do
                      if [ "${'$'}1" = "-o" ]; then out="${'$'}2"; shift 2; else shift; fi
                    done
                    printf "%s" "$version" > "${'$'}out"
                    """
                            .trimIndent() + "\n"
                    )
                    setExecutable(true)
                }

            val resDir = File(dir, "aar/res/values").apply { mkdirs() }
            File(resDir, "strings.xml").writeText("<resources/>")
            val aar =
                UnpackedAar(
                    coordinate = "com.ex:lib:1.0",
                    sha256 = "a".repeat(64),
                    rootDir = File(dir, "aar"),
                    jars = emptyList(),
                    resDir = File(dir, "aar/res"),
                    manifestFile = null,
                    rTxtFile = null,
                    proguardFiles = emptyList(),
                    jniDir = null,
                    assetsDir = null,
                )

            val cache = File(dir, "cache")
            val out35 = Aapt2Driver(makeFakeAapt2("35.0.0"), cache).compileCachedAarRes(aar)!!
            val out36 = Aapt2Driver(makeFakeAapt2("36.0.0"), cache).compileCachedAarRes(aar)!!
            assertNotEquals(
                out35.canonicalPath,
                out36.canonicalPath,
                "Different build-tools aapt2 versions must not share cache file",
            )
            assertEquals("35.0.0", out35.readText())
            assertEquals("36.0.0", out36.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun n1_apkPackagerSortsMultidexEntriesNumerically() {
        val dir = Files.createTempDirectory("crow-audit-n1-").toFile()
        try {
            val baseApk = File(dir, "base.apk")
            ZipOutputStream(FileOutputStream(baseApk)).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml").apply { time = 0L })
                zos.write("m".encodeToByteArray())
                zos.closeEntry()
            }
            val dex1 = File(dir, "classes.dex").apply { writeBytes(byteArrayOf(1)) }
            val dex2 = File(dir, "classes2.dex").apply { writeBytes(byteArrayOf(2)) }
            val dex10 = File(dir, "classes10.dex").apply { writeBytes(byteArrayOf(10)) }
            val outApk =
                ApkPackager.packageApk(
                    baseApk = baseApk,
                    dexFiles = listOf(dex10, dex1, dex2),
                    outputUnsignedApk = File(dir, "out.apk"),
                )
            val dexNames =
                ZipFile(outApk).use { zf ->
                    zf.entries()
                        .asSequence()
                        .map { it.name }
                        .filter { it.endsWith(".dex") }
                        .toList()
                }
            assertEquals(listOf("classes.dex", "classes2.dex", "classes10.dex"), dexNames)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun b19_amStartFailureRecognisesEachFailureShapeOnItsOwn() {
        // Each shape `am start` reports a failure in, alone (exit code 0 in every case).
        for (failure in
            listOf(
                "Error: Activity class {com.example.app/com.example.app.Missing} does not exist.",
                "Error type 3",
                "Exception occurred while executing 'start':",
                "java.lang.SecurityException: Permission Denial: starting Intent",
            )) {
            assertTrue(
                isAmStartFailure("Starting: Intent { cmp=com.example.app/.Main }\n$failure"),
                failure,
            )
        }
        // A successful launch, including `am start -W` timing output, is not a failure.
        val ok =
            "Starting: Intent { cmp=com.example.app/.Main }\nStatus: ok\nLaunchState: COLD\nActivity: com.example.app/.Main\nTotalTime: 412\nComplete"
        assertFalse(isAmStartFailure(ok), ok)
    }
}
