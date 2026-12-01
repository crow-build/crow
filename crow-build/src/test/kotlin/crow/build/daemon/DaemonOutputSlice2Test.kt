package crow.build.daemon

import crow.build.android.AndroidBuildOptions
import crow.build.android.AndroidBuildPipeline
import crow.build.android.BuildProgressEvent
import crow.build.android.ManifestDiagnostics
import crow.build.templates.ProjectScaffolder
import crow.codegen.manifest.ConfigNode
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies Slice 2 ("Output") daemon contracts (`docs/proposal/CLI.md`):
 * - `build/progress` notifications carry additive `status`, `durationMs`, `count`, and `subStep`.
 * - `daemon/log` notifications are emitted only when `verbose = true`.
 * - Manifest validation and syntax errors join `diagnostics[]` with absolute file paths and spans.
 * - `build/test` reports `failureLocation` on failed cases and errors when a filter matches 0 tests.
 * - `build/android` does not emit a duplicate `"done"` progress event and returns `apkName`/`apkSizeBytes`.
 */
class DaemonOutputSlice2Test {
    private fun shortTempDir(tag: String): File {
        val dir = File("/tmp/crow-slice2-$tag-${System.nanoTime() % 1_000_000L}")
        dir.deleteRecursively()
        dir.mkdirs()
        return dir
    }

    @Test
    fun newAddAndFormatEmitPairedProgressEventsWithDurationCountsAndVerboseLogs() {
        val base = shortTempDir("steps")
        val server =
            CrowDaemonServer(
                CrowDaemonConfig(
                    crowHome = base,
                    forceTcp = true,
                    projectScaffolder = { p -> ProjectScaffolder.handleRpc(p, crowVersion = "0.1.0") },
                )
            )
        try {
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                // 1. build/new with verbose=false -> paired scaffold running+done, no daemon/log.
                val newProgress = mutableListOf<ConfigNode.ObjectNode>()
                val newLogs = mutableListOf<String>()
                val newRes =
                    client.callRpc(
                        method = "build/new",
                        params =
                            mapOf(
                                "name" to ConfigNode.StringNode("my-app"),
                                "cwd" to ConfigNode.StringNode(base.absolutePath),
                                "designSystem" to ConfigNode.StringNode("material3"),
                            ),
                        streamId = 1,
                    ) { m, p ->
                        if (m == "build/progress") newProgress += p
                        if (m == "daemon/log") {
                            (p.entries["line"] as? ConfigNode.StringNode)?.value?.let {
                                newLogs += it
                            }
                        }
                    } as ConfigNode.ObjectNode

                assertEquals(true, (newRes.entries["ok"] as? ConfigNode.BoolNode)?.value)
                val createdDir =
                    File((newRes.entries["projectDir"] as ConfigNode.StringNode).value)
                assertTrue(newLogs.isEmpty(), "daemon/log must stay silent when verbose=false")
                assertTrue(
                    newProgress.any {
                        (it.entries["phase"] as? ConfigNode.StringNode)?.value == "scaffold" &&
                            (it.entries["status"] as? ConfigNode.StringNode)?.value ==
                                BuildProgressEvent.STATUS_RUNNING
                    },
                    "Expected running scaffold event: $newProgress",
                )
                val doneScaffold =
                    newProgress.firstOrNull {
                        (it.entries["phase"] as? ConfigNode.StringNode)?.value == "scaffold" &&
                            (it.entries["status"] as? ConfigNode.StringNode)?.value ==
                                BuildProgressEvent.STATUS_DONE
                    }
                assertNotNull(doneScaffold, "Expected settled scaffold event: $newProgress")
                assertNotNull(
                    (doneScaffold.entries["durationMs"] as? ConfigNode.IntNode)?.value,
                    "Expected durationMs on settled scaffold event: $doneScaffold",
                )
                assertTrue(
                    ((doneScaffold.entries["count"] as? ConfigNode.IntNode)?.value ?: 0L) > 0L,
                    "Expected positive file count on scaffold event: $doneScaffold",
                )

                // 2. build/add with verbose=true -> paired add step + daemon/log. The added
                //    library comes from a local file repository so the test stays offline.
                val repo = localRepoWith(base, "com.example", "lib", "1.0.0")
                val manifestFile = File(createdDir, "crow.jsonc")
                manifestFile.writeText(
                    manifestFile
                        .readText()
                        .replaceFirst("{", "{\n  \"repositories\": [\"${repo.toURI()}\"],")
                )
                val addProgress = mutableListOf<ConfigNode.ObjectNode>()
                val addLogs = mutableListOf<String>()
                val addRes =
                    client.callRpc(
                        method = "build/add",
                        params =
                            mapOf(
                                "projectDir" to ConfigNode.StringNode(createdDir.absolutePath),
                                "coordinate" to ConfigNode.StringNode("com.example:lib"),
                                "version" to ConfigNode.StringNode("1.0.0"),
                                "verbose" to ConfigNode.BoolNode(true),
                            ),
                        streamId = 1,
                    ) { m, p ->
                        if (m == "build/progress") addProgress += p
                        if (m == "daemon/log") {
                            (p.entries["line"] as? ConfigNode.StringNode)?.value?.let {
                                addLogs += it
                            }
                        }
                    } as ConfigNode.ObjectNode

                assertEquals(true, (addRes.entries["ok"] as? ConfigNode.BoolNode)?.value)
                assertTrue(addLogs.isNotEmpty(), "Expected daemon/log lines when verbose=true")
                val doneAdd =
                    addProgress.firstOrNull {
                        (it.entries["phase"] as? ConfigNode.StringNode)?.value == "add" &&
                            (it.entries["status"] as? ConfigNode.StringNode)?.value ==
                                BuildProgressEvent.STATUS_DONE
                    }
                assertNotNull(doneAdd, "Expected settled add event: $addProgress")
                assertNotNull((doneAdd.entries["durationMs"] as? ConfigNode.IntNode)?.value)

                // 3. build/format with verbose=true -> discover subStep + format done with count & durationMs.
                val fmtProgress = mutableListOf<ConfigNode.ObjectNode>()
                val fmtRes =
                    client.callRpc(
                        method = "build/format",
                        params =
                            mapOf(
                                "projectDir" to ConfigNode.StringNode(createdDir.absolutePath),
                                "check" to ConfigNode.BoolNode(false),
                                "verbose" to ConfigNode.BoolNode(true),
                            ),
                        streamId = 1,
                    ) { m, p ->
                        if (m == "build/progress") fmtProgress += p
                    } as ConfigNode.ObjectNode

                assertEquals(true, (fmtRes.entries["ok"] as? ConfigNode.BoolNode)?.value)
                assertNotNull((fmtRes.entries["durationMs"] as? ConfigNode.IntNode)?.value)
                assertTrue(
                    fmtProgress.any {
                        (it.entries["phase"] as? ConfigNode.StringNode)?.value == "discover" &&
                            (it.entries["subStep"] as? ConfigNode.BoolNode)?.value == true
                    },
                    "Expected discover subStep progress event: $fmtProgress",
                )
                val doneFmt =
                    fmtProgress.firstOrNull {
                        (it.entries["phase"] as? ConfigNode.StringNode)?.value == "format" &&
                            (it.entries["status"] as? ConfigNode.StringNode)?.value ==
                                BuildProgressEvent.STATUS_DONE
                    }
                assertNotNull(doneFmt, "Expected settled format event: $fmtProgress")
                assertNotNull((doneFmt.entries["durationMs"] as? ConfigNode.IntNode)?.value)
                assertTrue(((doneFmt.entries["count"] as? ConfigNode.IntNode)?.value ?: 0L) > 0L)
            }
        } finally {
            server.stop()
            base.deleteRecursively()
        }
    }

    @Test
    fun manifestValidationAndSyntaxErrorsJoinDiagnosticsArrayAcrossRpcs() {
        val base = shortTempDir("manifest-diags")
        val badValidationProj = File(base, "bad-val").apply { mkdirs() }
        val badValManifest = File(badValidationProj, "crow.jsonc")
        badValManifest.writeText(
            """
            {
              "name": "demo",
              "package": "Bad.Pkg",
              "android": {
                "minSdk": 35,
                "targetSdk": 26
              }
            }
            """
                .trimIndent()
        )

        val badSyntaxProj = File(base, "bad-syn").apply { mkdirs() }
        val badSynManifest = File(badSyntaxProj, "crow.jsonc")
        badSynManifest.writeText("{\n  \"name\": \"demo\"\n  \"package\": \"com.example.demo\"\n}\n")

        val server =
            CrowDaemonServer(
                CrowDaemonConfig(
                    crowHome = base,
                    forceTcp = true,
                    projectScaffolder = { p -> ProjectScaffolder.handleRpc(p, crowVersion = "0.1.0") },
                )
            )
        try {
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                for (method in listOf("build/android", "build/test", "build/format", "build/diagnostics")) {
                    val res =
                        client.callRpc(
                            method = method,
                            params =
                                mapOf("projectDir" to ConfigNode.StringNode(badValidationProj.absolutePath)),
                            streamId = 1,
                        ) as ConfigNode.ObjectNode

                    assertEquals(
                        false,
                        (res.entries["ok"] as? ConfigNode.BoolNode)?.value,
                        "$method should return ok=false on invalid manifest",
                    )
                    val err = res.entries["error"] as? ConfigNode.ObjectNode
                    assertEquals(
                        "invalid_manifest",
                        (err?.entries?.get("kind") as? ConfigNode.StringNode)?.value,
                        "$method error kind should be invalid_manifest: $res",
                    )
                    val diags = (res.entries["diagnostics"] as? ConfigNode.ArrayNode)?.elements
                    assertNotNull(diags, "$method should include diagnostics[]: $res")
                    assertTrue(diags.size >= 2, "$method expected >=2 manifest diagnostics: $diags")

                    val first = diags.first() as ConfigNode.ObjectNode
                    assertEquals(
                        badValManifest.canonicalPath,
                        (first.entries["file"] as? ConfigNode.StringNode)?.value,
                    )
                    assertTrue(((first.entries["line"] as? ConfigNode.IntNode)?.value ?: 0L) >= 1L)
                    assertTrue(((first.entries["column"] as? ConfigNode.IntNode)?.value ?: 0L) >= 1L)
                    assertEquals(
                        "error",
                        (first.entries["severity"] as? ConfigNode.StringNode)?.value,
                    )
                    assertNotNull((first.entries["code"] as? ConfigNode.StringNode)?.value)
                }

                // Syntax error in crow.jsonc -> manifest_syntax diagnostic with line/column.
                val synRes =
                    client.callRpc(
                        method = "build/android",
                        params =
                            mapOf("projectDir" to ConfigNode.StringNode(badSyntaxProj.absolutePath)),
                        streamId = 1,
                    ) as ConfigNode.ObjectNode
                assertEquals(false, (synRes.entries["ok"] as? ConfigNode.BoolNode)?.value)
                val synErr = synRes.entries["error"] as? ConfigNode.ObjectNode
                assertEquals(
                    "invalid_manifest",
                    (synErr?.entries?.get("kind") as? ConfigNode.StringNode)?.value,
                )
                val synDiags = (synRes.entries["diagnostics"] as? ConfigNode.ArrayNode)?.elements
                assertNotNull(synDiags)
                assertEquals(1, synDiags.size)
                val d = synDiags.first() as ConfigNode.ObjectNode
                assertEquals(
                    badSynManifest.canonicalPath,
                    (d.entries["file"] as? ConfigNode.StringNode)?.value,
                )
                assertEquals("manifest_syntax", (d.entries["code"] as? ConfigNode.StringNode)?.value)
                assertEquals(3L, (d.entries["line"] as? ConfigNode.IntNode)?.value)
            }
        } finally {
            server.stop()
            base.deleteRecursively()
        }
    }

    @Test
    fun testRunnerExtractsFailureLocationAndErrorsWhenFilterMatchesNothing() {
        val base = shortTempDir("test-runner")
        val projDir = File(base, "app").apply { mkdirs() }
        File(projDir, "crow.jsonc")
            .writeText(
                """
                {
                  "name": "app",
                  "package": "com.example.app",
                  "targets": ["android"]
                }
                """
                    .trimIndent()
            )
        val mainFile = File(projDir, "src/main/kotlin/com/example/app/Math.kt")
        mainFile.parentFile.mkdirs()
        mainFile.writeText(
            """
            package com.example.app

            fun add(a: Int, b: Int): Int = a + b
            """
                .trimIndent()
        )
        val testFile = File(projDir, "src/test/kotlin/com/example/app/MathTest.kt")
        testFile.parentFile.mkdirs()
        testFile.writeText(
            """
            package com.example.app

            import kotlin.test.Test
            import kotlin.test.assertEquals

            class MathTest {
                @Test
                fun addsTwoNumbers() {
                    assertEquals(4, add(2, 2))
                }

                @Test
                fun failsWithClearLocation() {
                    assertEquals(5, add(2, 2))
                }
            }
            """
                .trimIndent()
        )

        val server =
            CrowDaemonServer(
                CrowDaemonConfig(
                    crowHome = base,
                    forceTcp = true,
                    projectScaffolder = { p -> ProjectScaffolder.handleRpc(p, crowVersion = "0.1.0") },
                )
            )
        try {
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                val progress = mutableListOf<ConfigNode.ObjectNode>()
                val res =
                    client.callRpc(
                        method = "build/test",
                        params = mapOf("projectDir" to ConfigNode.StringNode(projDir.absolutePath)),
                        streamId = 1,
                    ) { m, p ->
                        if (m == "build/progress") progress += p
                    } as ConfigNode.ObjectNode

                assertEquals(false, (res.entries["ok"] as? ConfigNode.BoolNode)?.value)
                assertEquals(1L, (res.entries["exitCode"] as? ConfigNode.IntNode)?.value)
                assertEquals(1L, (res.entries["passed"] as? ConfigNode.IntNode)?.value)
                assertEquals(1L, (res.entries["failed"] as? ConfigNode.IntNode)?.value)

                val cases = (res.entries["cases"] as? ConfigNode.ArrayNode)?.elements
                assertNotNull(cases)
                assertEquals(2, cases.size)
                val failedCase =
                    cases
                        .map { it as ConfigNode.ObjectNode }
                        .first { (it.entries["passed"] as? ConfigNode.BoolNode)?.value == false }
                assertEquals(
                    "failsWithClearLocation",
                    (failedCase.entries["methodName"] as? ConfigNode.StringNode)?.value,
                )
                val loc = (failedCase.entries["failureLocation"] as? ConfigNode.StringNode)?.value
                assertNotNull(loc, "Expected failureLocation on failing case: $failedCase")
                assertTrue(
                    loc.startsWith("src/test/kotlin/com/example/app/MathTest.kt:"),
                    "Expected project-relative failureLocation, got: $loc",
                )

                // Verify settled progress steps emitted with durationMs and no redundant "done" phase.
                assertTrue(
                    progress.none { (it.entries["phase"] as? ConfigNode.StringNode)?.value == "done" },
                    "Test runner must not emit legacy 'done' progress phase: $progress",
                )
                val execDone =
                    progress.firstOrNull {
                        (it.entries["phase"] as? ConfigNode.StringNode)?.value == "execute" &&
                            (it.entries["status"] as? ConfigNode.StringNode)?.value ==
                                BuildProgressEvent.STATUS_FAILED
                    }
                assertNotNull(execDone, "Expected failed execute settled step: $progress")
                assertNotNull((execDone.entries["durationMs"] as? ConfigNode.IntNode)?.value)
                assertEquals(2L, (execDone.entries["count"] as? ConfigNode.IntNode)?.value)

                // Filter matching nothing -> error (ok=false, exitCode=1, kind=no_matching_tests).
                val emptyFilterRes =
                    client.callRpc(
                        method = "build/test",
                        params =
                            mapOf(
                                "projectDir" to ConfigNode.StringNode(projDir.absolutePath),
                                "filter" to ConfigNode.StringNode("DoesNotExistTest"),
                            ),
                        streamId = 1,
                    ) as ConfigNode.ObjectNode
                assertEquals(false, (emptyFilterRes.entries["ok"] as? ConfigNode.BoolNode)?.value)
                assertEquals(1L, (emptyFilterRes.entries["exitCode"] as? ConfigNode.IntNode)?.value)
                val emptyErr = emptyFilterRes.entries["error"] as? ConfigNode.ObjectNode
                assertEquals(
                    "no_matching_tests",
                    (emptyErr?.entries?.get("kind") as? ConfigNode.StringNode)?.value,
                )
            }
        } finally {
            server.stop()
            base.deleteRecursively()
        }
    }

    @Test
    fun androidBuildPipelineEmitsFailedManifestStepAndManifestDiagnostics() {
        val base = shortTempDir("pipeline-manifest")
        val projDir = File(base, "bad").apply { mkdirs() }
        File(projDir, "crow.jsonc")
            .writeText("""{"name":"bad","package":"com.example.bad","unknownField":123}""")

        val events = mutableListOf<BuildProgressEvent>()
        val result =
            AndroidBuildPipeline()
                .build(
                    projectDir = projDir,
                    options = AndroidBuildOptions(),
                    onProgress = { events += it },
                )
        assertFalse(result.ok)
        assertTrue(result.diagnostics.isNotEmpty(), "Expected manifest diagnostics on failed build")
        assertEquals("unknown_key", result.diagnostics.first().code)
        assertTrue(
            events.any {
                it.phase == "manifest" &&
                    it.status == BuildProgressEvent.STATUS_FAILED &&
                    it.durationMs != null
            },
            "Expected failed manifest step with durationMs: $events",
        )
        assertTrue(events.none { it.phase == "done" }, "Must never emit duplicate 'done' phase")
        base.deleteRecursively()
    }

    @Test
    fun manifestDiagnosticsHelperResolvesRelativeSpanAgainstProjectDir() {
        val base = shortTempDir("helper")
        val manifest = File(base, "crow.jsonc").apply {
            writeText("{\n  \"name\": \"demo\",\n  \"package\": \"INVALID\"\n}\n")
        }
        val ex =
            runCatching { crow.codegen.manifest.ManifestLoader.load(base) }.exceptionOrNull()
        assertNotNull(ex)
        val diags = ManifestDiagnostics.fromThrowable(ex, base)
        assertTrue(diags.isNotEmpty())
        assertEquals(manifest.canonicalPath, diags.first().file)
        assertEquals(3, diags.first().line)
        base.deleteRecursively()
    }

    /** A one-artifact Maven repository on disk (pom + jar), for offline resolution tests. */
    private fun localRepoWith(base: File, group: String, artifact: String, version: String): File {
        val repo = File(base, "repo")
        val dir = File(repo, "${group.replace('.', '/')}/$artifact/$version")
        dir.mkdirs()
        File(dir, "$artifact-$version.pom")
            .writeText(
                """<project><modelVersion>4.0.0</modelVersion><groupId>$group</groupId>""" +
                    """<artifactId>$artifact</artifactId><version>$version</version></project>"""
            )
        java.util.zip.ZipOutputStream(File(dir, "$artifact-$version.jar").outputStream()).use {
            it.putNextEntry(java.util.zip.ZipEntry("META-INF/MANIFEST.MF"))
            it.write("Manifest-Version: 1.0\n".toByteArray())
            it.closeEntry()
        }
        return repo
    }

    @Test
    fun addOfAMissingArtifactFailsAndLeavesTheManifestUnchanged() {
        val base = shortTempDir("addmiss")
        val repo = localRepoWith(base, "com.example", "lib", "1.0.0")
        val project = File(base, "app").apply { mkdirs() }
        val manifestText =
            """
            {
              "repositories": ["${repo.toURI()}"],
              "name": "app",
              "package": "com.example.app",
              "crow": "0.1.0",
              "android": { "applicationId": "com.example.app", "minSdk": 26, "compileSdk": 36, "targetSdk": 36 },
              "dependencies": {}
            }
            """
                .trimIndent()
        val manifestFile = File(project, "crow.jsonc").apply { writeText(manifestText) }
        val server = CrowDaemonServer(CrowDaemonConfig(crowHome = base, forceTcp = true))
        try {
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                val error =
                    kotlin.runCatching {
                            client.callRpc(
                                method = "build/add",
                                params =
                                    mapOf(
                                        "projectDir" to ConfigNode.StringNode(project.absolutePath),
                                        "coordinate" to ConfigNode.StringNode("com.example:missing"),
                                        "version" to ConfigNode.StringNode("1.0.0"),
                                    ),
                                streamId = 1,
                            ) { _, _ -> }
                        }
                        .exceptionOrNull()
                assertNotNull(error, "adding an artifact that doesn't exist must fail")
                assertTrue(
                    error.message.orEmpty().contains("crow.jsonc is unchanged"),
                    "${error.message}",
                )
                assertEquals(manifestText, manifestFile.readText(), "manifest must be rolled back")

                // The one that exists is added; the lock (whole graph: here just this library)
                // is written.
                client.callRpc(
                    method = "build/add",
                    params =
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(project.absolutePath),
                            "coordinate" to ConfigNode.StringNode("com.example:lib"),
                            "version" to ConfigNode.StringNode("1.0.0"),
                        ),
                    streamId = 2,
                ) { _, _ -> }
                assertTrue(manifestFile.readText().contains("\"com.example:lib\""))
                val lock = File(project, "crow.lock")
                assertTrue(lock.isFile, "crow add must update crow.lock")
                assertTrue(lock.readText().contains("com.example"), lock.readText())
            }
        } finally {
            server.stop()
        }
    }
}
