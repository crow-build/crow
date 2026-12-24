package crow.build.android

import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * Unit, integration, and property tests for real incremental Kotlin K2 compilation
 * ([K2IncrementalCompiler] / [K2BuildCompiler.compileIncremental] and [AndroidBuildPipeline]).
 */
class K2IncrementalCompilerTest {
    private val compilerPluginJar: File by lazy {
        File(requireNotNull(System.getProperty("crow.plugin.jar")))
    }
    private val signalsJar: File by lazy {
        File(requireNotNull(System.getProperty("crow.signals.jar")))
    }
    private val runtimeJar: File by lazy {
        File(requireNotNull(System.getProperty("crow.runtime.jar")))
    }

    @Test
    fun constValChangeRecompilesInliningCallerAndSkipsUnrelatedFile() {
        val root = Files.createTempDirectory("crow-ic-const-").toFile()
        try {
            val srcDir = File(root, "src").apply { mkdirs() }
            val outDir = File(root, "classes")
            val fullOutDir = File(root, "full-classes")
            val icDir = File(root, "ic")
            val snapDir = File(root, "snaps")

            val constsKt =
                File(srcDir, "Consts.kt").apply {
                    writeText(
                        """
                        package demo

                        const val GREETING: String = "hello-v1"
                        """.trimIndent()
                    )
                }
            val callerKt =
                File(srcDir, "Caller.kt").apply {
                    writeText(
                        """
                        package demo

                        fun readGreeting(): String = GREETING
                        """.trimIndent()
                    )
                }
            val unrelatedKt =
                File(srcDir, "Unrelated.kt").apply {
                    writeText(
                        """
                        package demo

                        fun unrelatedValue(): Int = 42
                        """.trimIndent()
                    )
                }

            val compiler = K2BuildCompiler()
            val sources = listOf(constsKt, callerKt, unrelatedKt)

            val first =
                compiler.compileIncremental(
                    moduleName = "const_mod",
                    sources = sources,
                    classpath = emptyList(),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertTrue(first.outcome.ok, "Initial compile failed: ${first.outcome.diagnostics}")
            assertEquals("hello-v1", invokeStaticString(outDir, "demo.CallerKt", "readGreeting"))

            // Edit const val in Consts.kt -> Caller.kt MUST recompile, Unrelated.kt must NOT.
            constsKt.writeText(
                """
                package demo

                const val GREETING: String = "hello-v2"
                """.trimIndent()
            )
            val second =
                compiler.compileIncremental(
                    moduleName = "const_mod",
                    sources = sources,
                    classpath = emptyList(),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertTrue(second.outcome.ok, "Incremental compile failed: ${second.outcome.diagnostics}")
            assertTrue(second.incremental, "Expected incremental compile, got fallback: ${second.fallbackReason}")
            val compiledNames = second.compiledFiles.map { it.name }.toSet()
            assertTrue("Consts.kt" in compiledNames, "Expected Consts.kt compiled: $compiledNames")
            assertTrue("Caller.kt" in compiledNames, "Expected Caller.kt compiled: $compiledNames")
            assertFalse(
                "Unrelated.kt" in compiledNames,
                "Unrelated.kt must not be recompiled on Consts.kt edit: $compiledNames",
            )
            assertEquals("hello-v2", invokeStaticString(outDir, "demo.CallerKt", "readGreeting"))

            val clean = compiler.compile("const_mod", sources, emptyList(), fullOutDir)
            assertTrue(clean.ok)
            assertNormalizedClassesEqual(fullOutDir, outDir)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun inlineFunBodyChangeRecompilesCallerAndSkipsUnrelatedFile() {
        val root = Files.createTempDirectory("crow-ic-inline-").toFile()
        try {
            val srcDir = File(root, "src").apply { mkdirs() }
            val outDir = File(root, "classes")
            val fullOutDir = File(root, "full-classes")
            val icDir = File(root, "ic")
            val snapDir = File(root, "snaps")

            val inlineKt =
                File(srcDir, "InlineUtil.kt").apply {
                    writeText(
                        """
                        package demo

                        inline fun wrapTag(value: String): String = "[v1:" + value + "]"
                        """.trimIndent()
                    )
                }
            val callerKt =
                File(srcDir, "UseInline.kt").apply {
                    writeText(
                        """
                        package demo

                        fun renderTagged(): String = wrapTag("item")
                        """.trimIndent()
                    )
                }
            val unrelatedKt =
                File(srcDir, "Unrelated.kt").apply {
                    writeText(
                        """
                        package demo

                        fun plainNumber(): Int = 7
                        """.trimIndent()
                    )
                }

            val compiler = K2BuildCompiler()
            val sources = listOf(inlineKt, callerKt, unrelatedKt)
            val first =
                compiler.compileIncremental(
                    moduleName = "inline_mod",
                    sources = sources,
                    classpath = emptyList(),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertTrue(first.outcome.ok, "${first.outcome.diagnostics}")
            assertEquals("[v1:item]", invokeStaticString(outDir, "demo.UseInlineKt", "renderTagged"))

            inlineKt.writeText(
                """
                package demo

                inline fun wrapTag(value: String): String = "<v2:" + value + ">"
                """.trimIndent()
            )
            val second =
                compiler.compileIncremental(
                    moduleName = "inline_mod",
                    sources = sources,
                    classpath = emptyList(),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertTrue(second.outcome.ok, "${second.outcome.diagnostics}")
            assertTrue(second.incremental, "Expected incremental compile: ${second.fallbackReason}")
            val compiledNames = second.compiledFiles.map { it.name }.toSet()
            assertTrue("InlineUtil.kt" in compiledNames, "$compiledNames")
            assertTrue("UseInline.kt" in compiledNames, "$compiledNames")
            assertFalse("Unrelated.kt" in compiledNames, "Unrelated.kt must be skipped: $compiledNames")
            assertEquals("<v2:item>", invokeStaticString(outDir, "demo.UseInlineKt", "renderTagged"))

            val clean = compiler.compile("inline_mod", sources, emptyList(), fullOutDir)
            assertTrue(clean.ok)
            assertNormalizedClassesEqual(fullOutDir, outDir)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deletedFileRemovesClassesFromClassesDirAndApkDex() {
        val sdkDir = AndroidSdkLocator.findSdkDir() ?: return
        val root = Files.createTempDirectory("crow-ic-delete-").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val keystoreFile = File(root, "debug.keystore")
            val proj = createMinimalAndroidProject(File(root, "app"))
            val pkgDir = File(proj, "src/main/kotlin/com/example/incic")
            val obsoleteKt =
                File(pkgDir, "ObsoleteWidget.kt").apply {
                    writeText(
                        """
                        package com.example.incic

                        class ObsoleteWidget {
                            fun marker(): String = "obsolete-widget-v1"
                        }
                        """.trimIndent()
                    )
                }

            val compiler = K2BuildCompiler()
            val pipeline = AndroidBuildPipeline(compiler)
            val opts =
                AndroidBuildOptions(
                    release = false,
                    androidSdkDir = sdkDir,
                    cacheDir = cacheDir,
                    crowCompilerPluginJar = null,
                    keystoreFile = keystoreFile,
                    // A hot-reload build adds crow-live-android at this checkout's Crow version,
                    // which isn't published until its release: the test would then pass only
                    // between a release and the next version bump.
                    hotReload = false,
                )

            val r1 = pipeline.build(proj, opts)
            assertTrue(r1.ok, "Build 1 failed: ${r1.errorMessage}")
            val apk1 = assertNotNull(r1.apkFile)
            val buildRoot = androidBuildRoot(proj, null, "debug")
            val classesDir = File(buildRoot, "classes")
            val obsoleteClass = File(classesDir, "com/example/incic/ObsoleteWidget.class")
            assertTrue(obsoleteClass.isFile, "Expected ObsoleteWidget.class after build 1")
            assertTrue(
                apkDexContainsText(apk1, "Lcom/example/incic/ObsoleteWidget;"),
                "Expected ObsoleteWidget descriptor in APK dex after build 1",
            )

            // Delete ObsoleteWidget.kt and rebuild -> class must disappear from classesDir AND APK dex.
            assertTrue(obsoleteKt.delete())
            val r2 = pipeline.build(proj, opts)
            assertTrue(r2.ok, "Build 2 after delete failed: ${r2.errorMessage}")
            val apk2 = assertNotNull(r2.apkFile)
            assertFalse(obsoleteClass.exists(), "Deleted file's .class must be removed from classesDir")
            assertFalse(
                apkDexContainsText(apk2, "Lcom/example/incic/ObsoleteWidget;"),
                "Deleted file's class descriptor must be absent from APK dex",
            )
            val lastIc = assertNotNull(compiler.lastIncrementalOutcomeForTests)
            assertTrue(lastIc.incremental, "Delete build must remain incremental: ${lastIc.fallbackReason}")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun signatureBreakReportsErrorAndFixingCallerCompilesCleanly() {
        val root = Files.createTempDirectory("crow-ic-sig-").toFile()
        try {
            val srcDir = File(root, "src").apply { mkdirs() }
            val outDir = File(root, "classes")
            val fullOutDir = File(root, "full-classes")
            val icDir = File(root, "ic")
            val snapDir = File(root, "snaps")

            val apiKt =
                File(srcDir, "Api.kt").apply {
                    writeText(
                        """
                        package demo

                        fun formatUser(name: String): String = "user:" + name
                        """.trimIndent()
                    )
                }
            val callerKt =
                File(srcDir, "Caller.kt").apply {
                    writeText(
                        """
                        package demo

                        fun runCaller(): String = formatUser("alice")
                        """.trimIndent()
                    )
                }
            val unrelatedKt =
                File(srcDir, "Unrelated.kt").apply {
                    writeText(
                        """
                        package demo

                        fun other(): String = "untouched"
                        """.trimIndent()
                    )
                }

            val compiler = K2BuildCompiler()
            val sources = listOf(apiKt, callerKt, unrelatedKt)

            val init =
                compiler.compileIncremental(
                    moduleName = "sig_mod",
                    sources = sources,
                    classpath = emptyList(),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertTrue(init.outcome.ok)
            assertEquals("user:alice", invokeStaticString(outDir, "demo.CallerKt", "runCaller"))

            // 1. Break signature in Api.kt -> Caller.kt must fail with compile error.
            apiKt.writeText(
                """
                package demo

                fun formatUser(name: String, level: Int): String = "user:" + name + ":" + level
                """.trimIndent()
            )
            val broken =
                compiler.compileIncremental(
                    moduleName = "sig_mod",
                    sources = sources,
                    classpath = emptyList(),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertFalse(broken.outcome.ok, "Expected compile failure when signature breaks caller")
            assertTrue(
                broken.outcome.diagnostics.any { d ->
                    d.severity == "error" && (d.file?.endsWith("Caller.kt") == true)
                },
                "Expected error diagnostic in Caller.kt, got: ${broken.outcome.diagnostics}",
            )

            // 2. Fix Caller.kt -> next compile must succeed incrementally without touching Unrelated.kt.
            callerKt.writeText(
                """
                package demo

                fun runCaller(): String = formatUser("alice", 3)
                """.trimIndent()
            )
            val fixed =
                compiler.compileIncremental(
                    moduleName = "sig_mod",
                    sources = sources,
                    classpath = emptyList(),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertTrue(fixed.outcome.ok, "Compile after fix failed: ${fixed.outcome.diagnostics}")
            assertTrue(fixed.incremental, "Expected incremental compile after fix: ${fixed.fallbackReason}")
            val compiledNames = fixed.compiledFiles.map { it.name }.toSet()
            assertTrue("Api.kt" in compiledNames && "Caller.kt" in compiledNames, "$compiledNames")
            assertFalse("Unrelated.kt" in compiledNames, "Unrelated.kt must not recompile: $compiledNames")
            assertEquals("user:alice:3", invokeStaticString(outDir, "demo.CallerKt", "runCaller"))

            val clean = compiler.compile("sig_mod", sources, emptyList(), fullOutDir)
            assertTrue(clean.ok)
            assertNormalizedClassesEqual(fullOutDir, outDir)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun uiFileChangeWithCrowCompilerPluginMatchesCleanFullCompile() {
        val root = Files.createTempDirectory("crow-ic-ui-").toFile()
        try {
            val srcDir = File(root, "src").apply { mkdirs() }
            val outDir = File(root, "classes")
            val fullOutDir = File(root, "full-classes")
            val icDir = File(root, "ic")
            val snapDir = File(root, "snaps")

            val labelKt =
                File(srcDir, "Label.kt").apply {
                    writeText(
                        """
                        package demo.ui

                        import crow.runtime.Ui

                        fun formatCount(n: Int): String = "Count=" + n

                        @Ui
                        fun LabelView(text: String) {
                            println(text)
                        }
                        """.trimIndent()
                    )
                }
            val screenKtV1 =
                """
                package demo.ui

                import crow.runtime.Ui
                import crow.signals.signal

                @Ui
                fun CounterScreen() {
                    val count = signal(1)
                    LabelView(formatCount(count.value))
                }
                """.trimIndent()
            val screenKt = File(srcDir, "Screen.kt").apply { writeText(screenKtV1) }
            val unrelatedKt =
                File(srcDir, "Unrelated.kt").apply {
                    writeText(
                        """
                        package demo.ui

                        fun unrelatedHelper(): Int = 99
                        """.trimIndent()
                    )
                }

            val compiler = K2BuildCompiler()
            val sources = listOf(labelKt, screenKt, unrelatedKt)
            val cp = listOf(signalsJar, runtimeJar)

            for (hotReload in listOf(false, true)) {
                screenKt.writeText(screenKtV1)
                val modeOut = File(outDir, "hr-$hotReload")
                val modeFull = File(fullOutDir, "hr-$hotReload")
                val modeIc = File(icDir, "hr-$hotReload")

                val init =
                    compiler.compileIncremental(
                        moduleName = "ui_mod",
                        sources = sources,
                        classpath = cp,
                        outputDir = modeOut,
                        icCacheDir = modeIc,
                        snapshotCacheDir = snapDir,
                        rootProjectDir = root,
                        crowCompilerPluginJar = compilerPluginJar,
                        hotReload = hotReload,
                    )
                assertTrue(init.outcome.ok, "Initial @Ui compile (hotReload=$hotReload) failed: ${init.outcome.diagnostics}")

                // Edit only Screen.kt -> ONLY Screen.kt should recompile, and output must equal clean full compile.
                screenKt.writeText(
                    """
                    package demo.ui

                    import crow.runtime.Ui
                    import crow.signals.signal

                    @Ui
                    fun CounterScreen() {
                        val count = signal(2)
                        LabelView(formatCount(count.value + 10))
                    }
                    """.trimIndent()
                )
                val inc =
                    compiler.compileIncremental(
                        moduleName = "ui_mod",
                        sources = sources,
                        classpath = cp,
                        outputDir = modeOut,
                        icCacheDir = modeIc,
                        snapshotCacheDir = snapDir,
                        rootProjectDir = root,
                        crowCompilerPluginJar = compilerPluginJar,
                        hotReload = hotReload,
                    )
                assertTrue(inc.outcome.ok, "Incremental @Ui compile (hotReload=$hotReload) failed: ${inc.outcome.diagnostics}")
                assertTrue(inc.incremental, "Expected incremental @Ui compile (hotReload=$hotReload): ${inc.fallbackReason}")
                assertEquals(
                    listOf("Screen.kt"),
                    inc.compiledFiles.map { it.name },
                    "Only Screen.kt should recompile (hotReload=$hotReload)",
                )

                val clean =
                    compiler.compile(
                        moduleName = "ui_mod",
                        sources = sources,
                        classpath = cp,
                        outputDir = modeFull,
                        crowCompilerPluginJar = compilerPluginJar,
                        hotReload = hotReload,
                    )
                assertTrue(clean.ok, "Clean @Ui compile failed: ${clean.diagnostics}")
                assertNormalizedClassesEqual(modeFull, modeOut)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * The checks that need to know a property is a signal must give the same answer when only the
     * reading file is recompiled: the state's own file is then a class file, not source.
     */
    @Test
    fun frozenReadOfObjectStateIsReportedWhenOnlyTheReaderIsRecompiled() {
        val root = Files.createTempDirectory("crow-ic-state-").toFile()
        try {
            val srcDir = File(root, "src").apply { mkdirs() }
            fun state(delegate: String) =
                """
                package demo.state

                import crow.signals.getValue
                import crow.signals.setValue
                import crow.signals.signal

                object Tasks {
                    var all: List<String> $delegate
                }
                """.trimIndent()
            fun screen(body: String) =
                """
                package demo.state

                import crow.runtime.Ui

                @Ui
                fun Screen() {
                    $body
                }
                """.trimIndent()
            val stateKt = File(srcDir, "State.kt").apply { writeText(state("by signal(emptyList())")) }
            val screenKt = File(srcDir, "Screen.kt").apply { writeText(screen("println()")) }

            val compiler = K2BuildCompiler()
            fun build() =
                compiler.compileIncremental(
                    moduleName = "state_mod",
                    sources = listOf(stateKt, screenKt),
                    classpath = listOf(signalsJar, runtimeJar),
                    outputDir = File(root, "classes"),
                    icCacheDir = File(root, "ic"),
                    snapshotCacheDir = File(root, "snaps"),
                    rootProjectDir = root,
                    crowCompilerPluginJar = compilerPluginJar,
                )
            fun K2IncrementalCompileOutcome.reports(code: String) =
                outcome.diagnostics.any { "[$code]" in it.message }

            val first = build()
            assertTrue(first.outcome.ok, "Initial compile failed: ${first.outcome.diagnostics}")

            screenKt.writeText(screen("for (task in Tasks.all) println(task)"))
            val loop = build()
            assertEquals(listOf("Screen.kt"), loop.compiledFiles.map { it.name })
            assertTrue(loop.outcome.ok && loop.reports("CR3001"), "${loop.outcome.diagnostics}")

            screenKt.writeText(screen("val now = Tasks.all; println(now)"))
            val frozen = build()
            assertEquals(listOf("Screen.kt"), frozen.compiledFiles.map { it.name })
            assertTrue(!frozen.outcome.ok && frozen.reports("CR1001"), "${frozen.outcome.diagnostics}")

            // The state stops being a signal, and later becomes one again: the reader, unchanged,
            // is recompiled each time and gets the right answer.
            stateKt.writeText(state("= emptyList()"))
            val plain = build()
            assertTrue(plain.outcome.ok, "${plain.outcome.diagnostics}")
            stateKt.writeText(state("by signal(emptyList())"))
            val signalAgain = build()
            assertTrue(
                !signalAgain.outcome.ok && signalAgain.reports("CR1001"),
                "${signalAgain.compiledFiles.map { it.name }}: ${signalAgain.outcome.diagnostics}",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun classpathJarChangeRecompilesOnlyDependentFiles() {
        val root = Files.createTempDirectory("crow-ic-cp-").toFile()
        try {
            val compiler = K2BuildCompiler()
            val libV1Jar =
                compileKotlinToJar(
                    compiler = compiler,
                    workDir = File(root, "lib-v1"),
                    sources =
                        mapOf(
                            "LibApi.kt" to
                                """
                                package extlib

                                const val LIB_TAG: String = "lib-v1"
                                fun libCall(x: Int): String = "v1:" + x
                                """.trimIndent()
                        ),
                    outJar = File(root, "lib.jar"),
                )

            val srcDir = File(root, "src").apply { mkdirs() }
            val outDir = File(root, "classes")
            val icDir = File(root, "ic")
            val snapDir = File(root, "snaps")

            val usesLibKt =
                File(srcDir, "UsesLib.kt").apply {
                    writeText(
                        """
                        package app

                        import extlib.LIB_TAG
                        import extlib.libCall

                        fun readLib(): String = LIB_TAG + "|" + libCall(1)
                        """.trimIndent()
                    )
                }
            val unrelatedKt =
                File(srcDir, "Unrelated.kt").apply {
                    writeText(
                        """
                        package app

                        fun localOnly(): String = "local-v1"
                        """.trimIndent()
                    )
                }

            val sources = listOf(usesLibKt, unrelatedKt)
            val init =
                compiler.compileIncremental(
                    moduleName = "cp_mod",
                    sources = sources,
                    classpath = listOf(libV1Jar),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertTrue(init.outcome.ok, "${init.outcome.diagnostics}")
            assertEquals("lib-v1|v1:1", invokeStaticString(outDir, "app.UsesLibKt", "readLib", extraCp = listOf(libV1Jar)))

            // 1. Update lib.jar in place (const val changed) -> ONLY UsesLib.kt must recompile!
            compileKotlinToJar(
                compiler = compiler,
                workDir = File(root, "lib-v2"),
                sources =
                    mapOf(
                        "LibApi.kt" to
                            """
                            package extlib

                            const val LIB_TAG: String = "lib-v2"
                            fun libCall(x: Int): String = "v2:" + x
                            """.trimIndent()
                    ),
                outJar = libV1Jar,
            )
            val afterConstJar =
                compiler.compileIncremental(
                    moduleName = "cp_mod",
                    sources = sources,
                    classpath = listOf(libV1Jar),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertTrue(afterConstJar.outcome.ok, "${afterConstJar.outcome.diagnostics}")
            assertTrue(afterConstJar.incremental, "Expected incremental compile on jar change: ${afterConstJar.fallbackReason}")
            assertEquals(
                listOf("UsesLib.kt"),
                afterConstJar.compiledFiles.map { it.name },
                "Only UsesLib.kt should recompile on lib.jar const change",
            )
            assertEquals("lib-v2|v2:1", invokeStaticString(outDir, "app.UsesLibKt", "readLib", extraCp = listOf(libV1Jar)))

            // 2. Kotlin-only edit makes Unrelated.kt start calling libCall() (ASSURED_NO_CLASSPATH_SNAPSHOT_CHANGES=true).
            //    Then breaking libCall() in lib.jar MUST still detect the new dependency via updated shrunk snapshot!
            unrelatedKt.writeText(
                """
                package app

                import extlib.libCall

                fun localOnly(): String = libCall(9)
                """.trimIndent()
            )
            val addedUsage =
                compiler.compileIncremental(
                    moduleName = "cp_mod",
                    sources = sources,
                    classpath = listOf(libV1Jar),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertTrue(addedUsage.outcome.ok, "${addedUsage.outcome.diagnostics}")
            assertTrue(addedUsage.incremental)
            assertEquals(listOf("Unrelated.kt"), addedUsage.compiledFiles.map { it.name })

            // Now change libCall signature in lib.jar -> BOTH UsesLib.kt and Unrelated.kt must fail!
            compileKotlinToJar(
                compiler = compiler,
                workDir = File(root, "lib-v3"),
                sources =
                    mapOf(
                        "LibApi.kt" to
                            """
                            package extlib

                            const val LIB_TAG: String = "lib-v3"
                            fun libCall(x: Int, extra: String): String = "v3:" + x + extra
                            """.trimIndent()
                    ),
                outJar = libV1Jar,
            )
            val brokenByJar =
                compiler.compileIncremental(
                    moduleName = "cp_mod",
                    sources = sources,
                    classpath = listOf(libV1Jar),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertFalse(brokenByJar.outcome.ok, "Expected compile error when lib.jar breaks callers")
            val errorFiles = brokenByJar.outcome.diagnostics.mapNotNull { it.file?.substringAfterLast(File.separatorChar) }.toSet()
            assertTrue("UsesLib.kt" in errorFiles, "Expected error in UsesLib.kt: $errorFiles")
            assertTrue("Unrelated.kt" in errorFiles, "Expected error in Unrelated.kt (shrunk snapshot must include new ref): $errorFiles")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun toolVersionAndPluginChangesForceFullCompile() {
        val root = Files.createTempDirectory("crow-ic-key-").toFile()
        try {
            val srcDir = File(root, "src").apply { mkdirs() }
            val outDir = File(root, "classes")
            val icDir = File(root, "ic")
            val snapDir = File(root, "snaps")

            val aKt = File(srcDir, "A.kt").apply { writeText("package k\nfun a(): Int = 1\n") }
            val bKt = File(srcDir, "B.kt").apply { writeText("package k\nfun b(): Int = 2\n") }
            val cKt = File(srcDir, "C.kt").apply { writeText("package k\nfun c(): Int = 3\n") }
            val sources = listOf(aKt, bKt, cKt)

            val compiler = K2BuildCompiler()
            val pluginCopy1 = File(root, "plugin-v1.jar").also { compilerPluginJar.copyTo(it, overwrite = true) }
            val pluginCopy2 = File(root, "plugin-v2.jar").also { compilerPluginJar.copyTo(it, overwrite = true) }

            val init =
                compiler.compileIncremental(
                    moduleName = "key_mod",
                    sources = sources,
                    classpath = listOf(signalsJar, runtimeJar),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                    crowCompilerPluginJar = pluginCopy1,
                )
            assertTrue(init.outcome.ok)

            // 1. Normal 1-file edit is incremental (only A.kt compiled).
            aKt.writeText("package k\nfun a(): Int = 10\n")
            val inc1 =
                compiler.compileIncremental(
                    moduleName = "key_mod",
                    sources = sources,
                    classpath = listOf(signalsJar, runtimeJar),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                    crowCompilerPluginJar = pluginCopy1,
                )
            assertTrue(inc1.outcome.ok)
            assertTrue(inc1.incremental, "Expected incremental compile before version change")
            assertEquals(listOf("A.kt"), inc1.compiledFiles.map { it.name })

            // 2. Crow version change via toolVersionOverrideForTests MUST force full compile of all 3 files.
            val prevOverride = BuildFingerprint.toolVersionOverrideForTests
            try {
                BuildFingerprint.toolVersionOverrideForTests = "9.9.9-ic-upgrade"
                val afterVersionBump =
                    compiler.compileIncremental(
                        moduleName = "key_mod",
                        sources = sources,
                        classpath = listOf(signalsJar, runtimeJar),
                        outputDir = outDir,
                        icCacheDir = icDir,
                        snapshotCacheDir = snapDir,
                        rootProjectDir = root,
                        crowCompilerPluginJar = pluginCopy1,
                    )
                assertTrue(afterVersionBump.outcome.ok)
                assertFalse(
                    afterVersionBump.incremental,
                    "Crow version change must wipe IC cache and force full compile",
                )
                assertEquals(
                    setOf("A.kt", "B.kt", "C.kt"),
                    afterVersionBump.compiledFiles.map { it.name }.toSet(),
                )
            } finally {
                BuildFingerprint.toolVersionOverrideForTests = prevOverride
            }

            // Re-establish clean baseline under normal version, then switch plugin jar identity.
            assertTrue(
                compiler.compileIncremental(
                    moduleName = "key_mod",
                    sources = sources,
                    classpath = listOf(signalsJar, runtimeJar),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                    crowCompilerPluginJar = pluginCopy1,
                ).outcome.ok
            )
            val afterPluginChange =
                compiler.compileIncremental(
                    moduleName = "key_mod",
                    sources = sources,
                    classpath = listOf(signalsJar, runtimeJar),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                    crowCompilerPluginJar = pluginCopy2,
                )
            assertTrue(afterPluginChange.outcome.ok)
            assertFalse(
                afterPluginChange.incremental,
                "Plugin jar identity change must wipe IC cache and force full compile",
            )
            assertEquals(
                setOf("A.kt", "B.kt", "C.kt"),
                afterPluginChange.compiledFiles.map { it.name }.toSet(),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun corruptIcCacheFallsBackToFullCompileAndProducesCorrectClasses() {
        val root = Files.createTempDirectory("crow-ic-corrupt-").toFile()
        try {
            val srcDir = File(root, "src").apply { mkdirs() }
            val outDir = File(root, "classes")
            val fullOutDir = File(root, "full-classes")
            val icDir = File(root, "ic")
            val snapDir = File(root, "snaps")

            val aKt = File(srcDir, "A.kt").apply { writeText("package corrupt\nconst val X = 1\n") }
            val bKt = File(srcDir, "B.kt").apply { writeText("package corrupt\nfun readX(): Int = X\n") }
            val sources = listOf(aKt, bKt)
            val compiler = K2BuildCompiler()

            assertTrue(
                compiler.compileIncremental(
                    moduleName = "corrupt_mod",
                    sources = sources,
                    classpath = emptyList(),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                ).outcome.ok
            )

            // 1. Corrupt ic-key.json -> must recover via full compile and produce exact classes.
            File(icDir, "ic-key.json").writeText("{ truncated-not-valid-json")
            aKt.writeText("package corrupt\nconst val X = 2\n")
            val afterKeyCorrupt =
                compiler.compileIncremental(
                    moduleName = "corrupt_mod",
                    sources = sources,
                    classpath = emptyList(),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertTrue(afterKeyCorrupt.outcome.ok, "${afterKeyCorrupt.outcome.diagnostics}")
            assertFalse(afterKeyCorrupt.incremental, "Corrupt ic-key.json must force full compile")
            assertEquals(2, invokeStaticInt(outDir, "corrupt.BKt", "readX"))

            // 2. Corrupt binary files inside ic/working/ -> must still recover cleanly!
            val workingDir = File(icDir, "working")
            assertTrue(workingDir.isDirectory)
            var corruptedCount = 0
            workingDir.walkTopDown().filter { it.isFile }.forEach { f ->
                f.writeBytes(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte(), 0x00))
                corruptedCount++
            }
            assertTrue(corruptedCount > 0, "Expected Kotlin IC working files to corrupt")

            aKt.writeText("package corrupt\nconst val X = 3\n")
            val afterWorkingCorrupt =
                compiler.compileIncremental(
                    moduleName = "corrupt_mod",
                    sources = sources,
                    classpath = emptyList(),
                    outputDir = outDir,
                    icCacheDir = icDir,
                    snapshotCacheDir = snapDir,
                    rootProjectDir = root,
                )
            assertTrue(afterWorkingCorrupt.outcome.ok, "${afterWorkingCorrupt.outcome.diagnostics}")
            assertFalse(
                afterWorkingCorrupt.incremental,
                "Corrupt IC working caches must fall back to full compile",
            )
            assertEquals(3, invokeStaticInt(outDir, "corrupt.BKt", "readX"))

            val clean = compiler.compile("corrupt_mod", sources, emptyList(), fullOutDir)
            assertTrue(clean.ok)
            assertNormalizedClassesEqual(fullOutDir, outDir)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun propertyTestRandomEditSequencesMatchCleanFullCompile() {
        val root = Files.createTempDirectory("crow-ic-prop-").toFile()
        try {
            val srcDir = File(root, "src").apply { mkdirs() }
            val incOutDir = File(root, "inc-classes")
            val fullOutDir = File(root, "full-classes")
            val icDir = File(root, "ic")
            val snapDir = File(root, "snaps")

            val compiler = K2BuildCompiler()
            val rng = Random(20261215L)

            var constVal = 1
            var inlinePrefix = "p1"
            var apiArity = 1 // 1 or 2
            var callerArity = 1 // 1 or 2 (mismatched arity intentionally tests compile-fail!)
            var unrelatedBody = 100
            var syntaxBroken = false
            var extraCounter = 0
            val activeExtras = LinkedHashMap<String, Int>() // filename -> value

            val constsKt = File(srcDir, "Consts.kt")
            val inlineKt = File(srcDir, "Inlines.kt")
            val apiKt = File(srcDir, "Api.kt")
            val callerKt = File(srcDir, "Caller.kt")
            val unrelatedKt = File(srcDir, "Unrelated.kt")

            fun syncCoreFiles() {
                BuildFingerprint.writeTextIfChanged(
                    constsKt,
                    """
                    package prop

                    const val SHARED_NUM: Int = $constVal
                    """.trimIndent(),
                )
                BuildFingerprint.writeTextIfChanged(
                    inlineKt,
                    """
                    package prop

                    inline fun decorate(v: Int): String = "$inlinePrefix:" + v
                    """.trimIndent(),
                )
                val apiSrc =
                    if (apiArity == 1) {
                        """
                        package prop

                        fun compute(a: Int): String = decorate(a + SHARED_NUM)
                        """.trimIndent()
                    } else {
                        """
                        package prop

                        fun compute(a: Int, b: Int): String = decorate(a + b + SHARED_NUM)
                        """.trimIndent()
                    }
                BuildFingerprint.writeTextIfChanged(apiKt, apiSrc)
                val callerSrc =
                    when {
                        syntaxBroken ->
                            """
                            package prop

                            fun runProp(): String = compute(
                            """.trimIndent()
                        callerArity == 1 ->
                            """
                            package prop

                            fun runProp(): String = compute(SHARED_NUM)
                            """.trimIndent()
                        else ->
                            """
                            package prop

                            fun runProp(): String = compute(SHARED_NUM, 5)
                            """.trimIndent()
                    }
                BuildFingerprint.writeTextIfChanged(callerKt, callerSrc)
                BuildFingerprint.writeTextIfChanged(
                    unrelatedKt,
                    """
                    package prop

                    fun standalone(): Int = $unrelatedBody
                    """.trimIndent(),
                )
            }

            fun currentSourceFiles(): List<File> =
                srcDir.listFiles()?.filter { it.isFile && it.extension == "kt" }?.sortedBy { it.name }.orEmpty()

            syncCoreFiles()

            var observedStrictIncrementalCount = 0
            var observedFailCompileSteps = 0

            // Run 24 randomized edit steps covering const, inline, signature break/fix, syntax break/fix,
            // unrelated body edit, add file, delete file, and rename file.
            for (step in 0 until 24) {
                if (step > 0) {
                    // If previous step was broken, fix it half the time or mutate further.
                    if (syntaxBroken) {
                        syntaxBroken = false
                    } else if (apiArity != callerArity) {
                        callerArity = apiArity
                    } else {
                        when (rng.nextInt(9)) {
                            0 -> constVal += rng.nextInt(1, 5)
                            1 -> inlinePrefix = "p${step}_${rng.nextInt(100)}"
                            2 -> {
                                // Break signature intentionally on Api.kt
                                apiArity = if (apiArity == 1) 2 else 1
                            }
                            3 -> {
                                // Coordinated signature change on both Api.kt and Caller.kt
                                apiArity = if (apiArity == 1) 2 else 1
                                callerArity = apiArity
                            }
                            4 -> unrelatedBody += rng.nextInt(1, 50)
                            5 -> {
                                // Add a new file
                                extraCounter++
                                val name = "Extra$extraCounter.kt"
                                activeExtras[name] = extraCounter
                                File(srcDir, name).writeText(
                                    """
                                    package prop

                                    class Extra$extraCounter {
                                        fun id(): Int = $extraCounter
                                    }
                                    """.trimIndent()
                                )
                            }
                            6 -> {
                                // Delete an existing extra file (or edit unrelated if none)
                                val victim = activeExtras.keys.firstOrNull()
                                if (victim != null) {
                                    activeExtras.remove(victim)
                                    assertTrue(File(srcDir, victim).delete())
                                } else {
                                    unrelatedBody += 1
                                }
                            }
                            7 -> {
                                // Rename an existing extra file (or add one if none)
                                val victim = activeExtras.keys.firstOrNull()
                                if (victim != null) {
                                    val v = activeExtras.remove(victim)!!
                                    assertTrue(File(srcDir, victim).delete())
                                    extraCounter++
                                    val renamed = "Renamed$extraCounter.kt"
                                    activeExtras[renamed] = v
                                    File(srcDir, renamed).writeText(
                                        """
                                        package prop

                                        class Renamed$extraCounter {
                                            fun id(): Int = $v
                                        }
                                        """.trimIndent()
                                    )
                                } else {
                                    unrelatedBody += 2
                                }
                            }
                            8 -> syntaxBroken = true
                        }
                    }
                    syncCoreFiles()
                }

                val sources = currentSourceFiles()
                val inc =
                    compiler.compileIncremental(
                        moduleName = "prop_mod",
                        sources = sources,
                        classpath = emptyList(),
                        outputDir = incOutDir,
                        icCacheDir = icDir,
                        snapshotCacheDir = snapDir,
                        rootProjectDir = root,
                    )
                val full =
                    compiler.compile(
                        moduleName = "prop_mod",
                        sources = sources,
                        classpath = emptyList(),
                        outputDir = fullOutDir,
                    )

                assertEquals(
                    full.ok,
                    inc.outcome.ok,
                    "Step $step mismatch: full.ok=${full.ok} inc.ok=${inc.outcome.ok}; " +
                        "fullDiags=${full.diagnostics}, incDiags=${inc.outcome.diagnostics}",
                )
                if (!full.ok) {
                    observedFailCompileSteps++
                } else {
                    assertNormalizedClassesEqual(fullOutDir, incOutDir, context = "step=$step")
                    if (inc.incremental && inc.compiledFiles.size < sources.size) {
                        observedStrictIncrementalCount++
                    }
                }
            }

            assertTrue(
                observedStrictIncrementalCount > 0,
                "Expected at least one strict incremental compile compiling fewer than all files",
            )
            assertTrue(
                observedFailCompileSteps > 0,
                "Expected property test to exercise compile-error steps",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    private fun invokeStaticString(
        classesDir: File,
        className: String,
        methodName: String,
        extraCp: List<File> = emptyList(),
    ): String {
        val urls = (listOf(classesDir) + extraCp).map { it.toURI().toURL() }.toTypedArray()
        return URLClassLoader(urls, javaClass.classLoader).use { cl ->
            val cls = cl.loadClass(className)
            cls.getMethod(methodName).invoke(null) as String
        }
    }

    private fun invokeStaticInt(
        classesDir: File,
        className: String,
        methodName: String,
    ): Int {
        val urls = arrayOf(classesDir.toURI().toURL())
        return URLClassLoader(urls, javaClass.classLoader).use { cl ->
            val cls = cl.loadClass(className)
            cls.getMethod(methodName).invoke(null) as Int
        }
    }

    private fun compileKotlinToJar(
        compiler: K2BuildCompiler,
        workDir: File,
        sources: Map<String, String>,
        outJar: File,
    ): File {
        val srcDir = File(workDir, "src").apply { mkdirs() }
        val clsDir = File(workDir, "classes")
        val ktFiles =
            sources.map { (name, text) ->
                File(srcDir, name).apply { writeText(text) }
            }
        val res = compiler.compile("ext_lib", ktFiles, emptyList(), clsDir)
        assertTrue(res.ok, "Helper library compile failed: ${res.diagnostics}")
        outJar.parentFile?.mkdirs()
        ZipOutputStream(outJar.outputStream()).use { zos ->
            clsDir
                .walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.canonicalPath }
                .forEach { f ->
                    val rel = f.relativeTo(clsDir).path.replace(File.separatorChar, '/')
                    zos.putNextEntry(ZipEntry(rel))
                    zos.write(f.readBytes())
                    zos.closeEntry()
                }
        }
        return outJar
    }

    private fun assertNormalizedClassesEqual(
        expectedDir: File,
        actualDir: File,
        context: String = "",
    ) {
        val expectedFiles =
            expectedDir
                .walkTopDown()
                .filter { it.isFile && it.extension == "class" }
                .associateBy { it.relativeTo(expectedDir).path.replace(File.separatorChar, '/') }
        val actualFiles =
            actualDir
                .walkTopDown()
                .filter { it.isFile && it.extension == "class" }
                .associateBy { it.relativeTo(actualDir).path.replace(File.separatorChar, '/') }
        assertEquals(
            expectedFiles.keys.sorted(),
            actualFiles.keys.sorted(),
            "Class file set mismatch ($context)",
        )
        for (rel in expectedFiles.keys.sorted()) {
            val expText = disassembleClass(expectedFiles.getValue(rel))
            val actText = disassembleClass(actualFiles.getValue(rel))
            assertEquals(expText, actText, "Normalized bytecode mismatch for $rel ($context)")
        }
    }

    private fun disassembleClass(classFile: File): String {
        val sb = StringBuilder()
        val reader = ClassReader(classFile.readBytes())
        reader.accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visit(
                    version: Int,
                    access: Int,
                    name: String?,
                    signature: String?,
                    superName: String?,
                    interfaces: Array<out String>?,
                ) {
                    sb.append("CLASS v=$version acc=$access name=$name sig=$signature super=$superName ifaces=${interfaces?.joinToString(",")}\n")
                }

                override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor {
                    sb.append("  ANN $descriptor vis=$visible\n")
                    return recordingAnnotationVisitor(sb, "    ")
                }

                override fun visitField(
                    access: Int,
                    name: String?,
                    descriptor: String?,
                    signature: String?,
                    value: Any?,
                ): FieldVisitor {
                    sb.append("  FIELD acc=$access $name:$descriptor sig=$signature val=$value\n")
                    return object : FieldVisitor(Opcodes.ASM9) {}
                }

                override fun visitMethod(
                    access: Int,
                    name: String?,
                    descriptor: String?,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor {
                    sb.append("  METHOD acc=$access $name$descriptor sig=$signature ex=${exceptions?.joinToString(",")}\n")
                    val labels = LinkedHashMap<Label, Int>()
                    fun lbl(l: Label): String = "L${labels.computeIfAbsent(l) { labels.size }}"
                    return object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitInsn(opcode: Int) { sb.append("    OP $opcode\n") }
                        override fun visitIntInsn(opcode: Int, operand: Int) { sb.append("    INT $opcode $operand\n") }
                        override fun visitVarInsn(opcode: Int, varIndex: Int) { sb.append("    VAR $opcode $varIndex\n") }
                        override fun visitTypeInsn(opcode: Int, type: String?) { sb.append("    TYPE $opcode $type\n") }
                        override fun visitFieldInsn(opcode: Int, owner: String?, fName: String?, desc: String?) { sb.append("    FIELDOP $opcode $owner.$fName:$desc\n") }
                        override fun visitMethodInsn(opcode: Int, owner: String?, mName: String?, desc: String?, isInterface: Boolean) { sb.append("    CALL $opcode $owner.$mName$desc itf=$isInterface\n") }
                        override fun visitInvokeDynamicInsn(mName: String?, desc: String?, bsm: Handle?, vararg bsmArgs: Any?) { sb.append("    INDY $mName$desc bsm=$bsm args=${bsmArgs.joinToString(",")}\n") }
                        override fun visitJumpInsn(opcode: Int, label: Label) { sb.append("    JUMP $opcode ${lbl(label)}\n") }
                        override fun visitLabel(label: Label) { sb.append("    ${lbl(label)}:\n") }
                        override fun visitLdcInsn(value: Any?) { sb.append("    LDC $value\n") }
                        override fun visitIincInsn(varIndex: Int, increment: Int) { sb.append("    IINC $varIndex $increment\n") }
                        override fun visitTableSwitchInsn(min: Int, max: Int, dflt: Label, vararg lbls: Label) { sb.append("    TSWITCH $min..$max d=${lbl(dflt)} ${lbls.joinToString(",") { lbl(it) }}\n") }
                        override fun visitLookupSwitchInsn(dflt: Label, keys: IntArray, lbls: Array<out Label>) { sb.append("    LSWITCH d=${lbl(dflt)} ${keys.zip(lbls).joinToString(",") { (k, l) -> "$k->${lbl(l)}" }}\n") }
                        override fun visitMultiANewArrayInsn(desc: String?, numDimensions: Int) { sb.append("    MANEW $desc $numDimensions\n") }
                        override fun visitTryCatchBlock(start: Label, end: Label, handler: Label, type: String?) { sb.append("    TRY ${lbl(start)}..${lbl(end)} -> ${lbl(handler)} ($type)\n") }
                    }
                }
            },
            ClassReader.SKIP_FRAMES or ClassReader.SKIP_DEBUG,
        )
        return sb.toString()
    }

    private fun recordingAnnotationVisitor(sb: StringBuilder, indent: String): AnnotationVisitor =
        object : AnnotationVisitor(Opcodes.ASM9) {
            override fun visit(name: String?, value: Any?) {
                val formatted =
                    when (value) {
                        is ByteArray -> value.contentToString()
                        is IntArray -> value.contentToString()
                        is Array<*> -> value.contentDeepToString()
                        else -> value.toString()
                    }
                sb.append("${indent}$name=$formatted\n")
            }

            override fun visitEnum(name: String?, descriptor: String?, value: String?) {
                sb.append("${indent}$name=$descriptor.$value\n")
            }

            override fun visitAnnotation(name: String?, descriptor: String?): AnnotationVisitor {
                sb.append("${indent}$name=@$descriptor\n")
                return recordingAnnotationVisitor(sb, "$indent  ")
            }

            override fun visitArray(name: String?): AnnotationVisitor {
                sb.append("${indent}$name=[\n")
                return recordingAnnotationVisitor(sb, "$indent  ")
            }
        }

    private fun apkDexContainsText(apk: File, needle: String): Boolean {
        val needleBytes = needle.encodeToByteArray()
        ZipFile(apk).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.name.endsWith(".dex")) continue
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                if (containsSubarray(bytes, needleBytes)) return true
            }
        }
        return false
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun createMinimalAndroidProject(dir: File): File {
        dir.mkdirs()
        File(dir, "crow.jsonc").writeText(
            """
            {
              "name": "inc-ic-app",
              "package": "com.example.incic",
              "android": {
                "minSdk": 26,
                "targetSdk": 35,
                "compileSdk": 35
              },
              "dependencies": {}
            }
            """.trimIndent()
        )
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
                """.trimIndent()
            )
        }
        File(dir, "src/main/res/values/strings.xml").apply {
            parentFile.mkdirs()
            writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="app_name">Inc IC App</string>
                </resources>
                """.trimIndent()
            )
        }
        File(dir, "src/main/kotlin/com/example/incic/MainActivity.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package com.example.incic

                import android.app.Activity
                import android.os.Bundle

                class MainActivity : Activity() {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                    }
                }
                """.trimIndent()
            )
        }
        return dir
    }
}
