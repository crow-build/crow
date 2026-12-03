package crow.build.headless

import crow.build.android.K2BuildCompiler
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HeadlessWorkerTest {
    @Test
    fun runsJunit4TestsInForkedJvmWithNoisyStdoutIgnoreHooksAndNonDaemonThread() {
        val root = Files.createTempDirectory("crow-hl-worker-").toFile()
        try {
            val srcFile =
                File(root, "src/test/kotlin/com/example/WorkerSampleTest.kt").apply {
                    parentFile.mkdirs()
                    writeText(
                        """
                        package com.example

                        import org.junit.After
                        import org.junit.Assert.assertEquals
                        import org.junit.Before
                        import org.junit.Ignore
                        import org.junit.Test

                        class WorkerSampleTest {
                            private var setupCount = 0

                            @Before
                            fun setUp() {
                                setupCount += 1
                            }

                            @After
                            fun tearDown() {
                                println("{\"corrupt\": true} after-hook noise")
                            }

                            @Test
                            fun passesDespiteNoisyStdoutAndNonDaemonThread() {
                                println("{\"ok\":false,\"error\":\"stdout noise must not break IPC\"}")
                                System.err.println("stderr noise too")
                                // Spawn a non-daemon thread; WorkerMain must still exit promptly via System.exit.
                                Thread {
                                    try {
                                        Thread.sleep(60_000L)
                                    } catch (_: InterruptedException) {}
                                }.apply {
                                    isDaemon = false
                                    start()
                                }
                                assertEquals(1, setupCount)
                            }

                            @Ignore("skip check")
                            @Test
                            fun skippedCase() {
                                throw AssertionError("should not run")
                            }

                            @Test
                            fun failingCase() {
                                assertEquals("expected", "actual")
                            }
                        }
                        """
                            .trimIndent()
                    )
                }

            val classesDir = File(root, "classes")
            val hostCp =
                System.getProperty("java.class.path")
                    .split(File.pathSeparator)
                    .filter { it.isNotBlank() }
                    .map(::File)
                    .filter { it.exists() }
            val compile =
                K2BuildCompiler()
                    .compile(
                        moduleName = "worker_sample_test",
                        sources = listOf(srcFile),
                        classpath = hostCp,
                        outputDir = classesDir,
                        crowCompilerPluginJar = null,
                    )
            assertTrue(compile.ok, "Compile failed: ${compile.diagnostics}")

            val offlineSdkDir = File(root, "fake-sdk").apply { mkdirs() }
            val outcome =
                HeadlessWorker.runTests(
                    projectDir = root,
                    classpath = listOf(classesDir) + hostCp,
                    offlineSdkDir = offlineSdkDir,
                    tests =
                        listOf(
                            WorkerTestClass(
                                className = "com.example.WorkerSampleTest",
                                methods =
                                    listOf(
                                        "passesDespiteNoisyStdoutAndNonDaemonThread",
                                        "skippedCase",
                                        "failingCase",
                                    ),
                            )
                        ),
                    knownSources = listOf(srcFile),
                )

            assertFalse(outcome.ok, "Suite has one failing test")
            assertEquals(3, outcome.cases.size, "Expected 3 cases, got: ${outcome.cases}")

            val passedCase =
                outcome.cases.first { it.methodName == "passesDespiteNoisyStdoutAndNonDaemonThread" }
            assertTrue(passedCase.passed && !passedCase.skipped)

            val skippedCase = outcome.cases.first { it.methodName == "skippedCase" }
            assertTrue(skippedCase.skipped)

            val failedCase = outcome.cases.first { it.methodName == "failingCase" }
            assertFalse(failedCase.passed)
            assertFalse(failedCase.skipped)
            assertNotNull(failedCase.failureMessage)
            assertTrue(
                failedCase.failureLocation.orEmpty().contains("WorkerSampleTest.kt:"),
                "Expected located failure in WorkerSampleTest.kt, got: ${failedCase.failureLocation}",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun workerHaltReturnsCleanErrorWithoutCrashingParent() {
        val root = Files.createTempDirectory("crow-hl-halt-").toFile()
        try {
            val srcFile =
                File(root, "src/test/kotlin/com/example/CrashTest.kt").apply {
                    parentFile.mkdirs()
                    writeText(
                        """
                        package com.example

                        import org.junit.Test

                        class CrashTest {
                            @Test
                            fun haltsJvm() {
                                System.err.println("fatal native abort simulation")
                                Runtime.getRuntime().halt(1)
                            }
                        }
                        """
                            .trimIndent()
                    )
                }
            val classesDir = File(root, "classes")
            val hostCp =
                System.getProperty("java.class.path")
                    .split(File.pathSeparator)
                    .filter { it.isNotBlank() }
                    .map(::File)
                    .filter { it.exists() }
            val compile =
                K2BuildCompiler()
                    .compile(
                        moduleName = "worker_crash_test",
                        sources = listOf(srcFile),
                        classpath = hostCp,
                        outputDir = classesDir,
                        crowCompilerPluginJar = null,
                    )
            assertTrue(compile.ok, "Compile failed: ${compile.diagnostics}")

            val offlineSdkDir = File(root, "fake-sdk").apply { mkdirs() }
            val outcome =
                HeadlessWorker.runTests(
                    projectDir = root,
                    classpath = listOf(classesDir) + hostCp,
                    offlineSdkDir = offlineSdkDir,
                    tests =
                        listOf(
                            WorkerTestClass(
                                className = "com.example.CrashTest",
                                methods = listOf("haltsJvm"),
                            )
                        ),
                    knownSources = listOf(srcFile),
                )

            assertFalse(outcome.ok, "Crashed worker must return ok = false")
            val err = outcome.errorMessage.orEmpty()
            assertTrue(
                err.contains("exit", ignoreCase = true) || err.contains("crash", ignoreCase = true),
                "Expected clear crash message with exit code, got: $err",
            )
            assertTrue(
                err.contains("fatal native abort simulation"),
                "Expected worker stderr tail in crash message, got: $err",
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
