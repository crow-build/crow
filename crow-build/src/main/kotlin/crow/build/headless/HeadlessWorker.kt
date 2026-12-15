package crow.build.headless

import crow.build.android.BuildCancellation
import crow.build.android.TestCaseResult
import crow.build.daemon.MemoryProfile
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** One compiled test class and its filtered `@Test` method names to execute in [HeadlessWorker]. */
public data class WorkerTestClass(
    public val className: String,
    public val methods: List<String>,
)

/** Aggregate result returned by [HeadlessWorker.runTests]. */
public data class WorkerTestOutcome(
    public val ok: Boolean,
    public val cases: List<TestCaseResult>,
    public val errorMessage: String? = null,
)

/** One `@Preview` target scheduled to render inside [HeadlessWorker.runPreviews]. */
public data class WorkerPreviewTarget(
    public val className: String,
    public val functionName: String,
    public val name: String,
    public val widthDp: Int,
    public val heightDp: Int,
    public val darkTheme: Boolean,
    public val fontScale: Float,
    public val rtl: Boolean,
    public val graphClassName: String?,
    public val outPng: File,
    public val outTree: File?,
)

/** Result of rendering one `@Preview` inside [HeadlessWorker.runPreviews]. */
public data class WorkerPreviewItemResult(
    public val function: String,
    public val name: String,
    public val widthDp: Int,
    public val heightDp: Int,
    public val widthPx: Int,
    public val heightPx: Int,
    public val darkTheme: Boolean,
    public val rtl: Boolean,
    public val fontScale: Float,
    public val png: String,
    public val tree: String?,
    public val durationMs: Long,
    public val ok: Boolean,
    public val error: String? = null,
)

/** Aggregate result returned by [HeadlessWorker.runPreviews]. */
public data class WorkerPreviewOutcome(
    public val ok: Boolean,
    public val previews: List<WorkerPreviewItemResult>,
    public val errorMessage: String? = null,
)

/**
 * Forks an isolated JVM running [WorkerMain] for Robolectric headless tests and `crow preview --out`
 * (`DX-TESTING-0.1.1.md §2.4`).
 *
 * Robolectric and Skia native libraries NEVER run in-process inside `crow-daemon`: peak RSS is
 * ~350 MiB and JNI aborts terminate the hosting JVM. This worker isolates all Robolectric execution
 * behind JSON-file IPC (so user `println` never corrupts responses), passes classpaths via JVM
 * `@argfile` (avoiding `ARG_MAX` on 100+ jar classpaths), honors [BuildCancellation], and returns
 * a structured `ok = false` outcome if the worker crashes.
 */
public object HeadlessWorker {
    private const val WORKER_MAIN_CLASS: String = "crow.build.headless.WorkerMain"
    private const val MAX_CAPTURED_OUTPUT_CHARS: Int = 16_384
    private val runCounter = AtomicLong(0L)

    /** Runs JUnit 4 / Robolectric [tests] in a forked JVM and returns structured [WorkerTestOutcome]. */
    public fun runTests(
        projectDir: File,
        classpath: List<File>,
        offlineSdkDir: File,
        tests: List<WorkerTestClass>,
        knownSources: List<File>,
    ): WorkerTestOutcome {
        if (tests.isEmpty()) {
            return WorkerTestOutcome(ok = true, cases = emptyList())
        }
        val payload =
            linkedMapOf<String, Any?>(
                "mode" to "test",
                "projectDir" to projectDir.canonicalPath,
                "knownSources" to knownSources.map { it.canonicalPath },
                "tests" to
                    tests.map { tc ->
                        linkedMapOf<String, Any?>(
                            "className" to tc.className,
                            "methods" to tc.methods,
                        )
                    },
            )
        val exec = invokeWorker(projectDir, classpath, offlineSdkDir, payload)
        val response = exec.response
        if (response == null) {
            return WorkerTestOutcome(
                ok = false,
                cases = emptyList(),
                errorMessage = formatWorkerCrash("Headless test worker", exec.exitCode, exec.output),
            )
        }

        val ok = (response["ok"] as? Boolean) ?: false
        val errorMessage = response["errorMessage"] as? String
        val rawCases = (response["cases"] as? List<*>) ?: emptyList<Any?>()
        val cases =
            rawCases.mapNotNull { item ->
                // WorkerJson.parseObject produces Map<String, Any?> elements inside JSON arrays.
                @Suppress("UNCHECKED_CAST")
                val m = item as? Map<String, Any?> ?: return@mapNotNull null
                TestCaseResult(
                    className = (m["className"] as? String).orEmpty(),
                    methodName = (m["methodName"] as? String).orEmpty(),
                    passed = (m["passed"] as? Boolean) ?: false,
                    durationMs = (m["durationMs"] as? Number)?.toLong() ?: 0L,
                    failureMessage = m["failureMessage"] as? String,
                    stackTrace = m["stackTrace"] as? String,
                    skipped = (m["skipped"] as? Boolean) ?: false,
                    failureLocation = m["failureLocation"] as? String,
                )
            }
        val finalError =
            if (!ok && errorMessage.isNullOrBlank() && cases.none { !it.passed && !it.skipped }) {
                formatWorkerCrash("Headless test worker", exec.exitCode, exec.output)
            } else {
                errorMessage
            }
        return WorkerTestOutcome(ok = ok, cases = cases, errorMessage = finalError)
    }

    /** Renders all [previews] sequentially in one warm Robolectric sandbox inside a forked JVM. */
    public fun runPreviews(
        projectDir: File,
        classpath: List<File>,
        offlineSdkDir: File,
        previews: List<WorkerPreviewTarget>,
        density: Float,
        dumpTree: Boolean,
    ): WorkerPreviewOutcome {
        if (previews.isEmpty()) {
            return WorkerPreviewOutcome(ok = true, previews = emptyList())
        }
        val payload =
            linkedMapOf<String, Any?>(
                "mode" to "preview",
                "density" to density.toDouble(),
                "dumpTree" to dumpTree,
                "previews" to
                    previews.map { p ->
                        linkedMapOf<String, Any?>(
                            "className" to p.className,
                            "functionName" to p.functionName,
                            "name" to p.name,
                            "widthDp" to p.widthDp,
                            "heightDp" to p.heightDp,
                            "darkTheme" to p.darkTheme,
                            "fontScale" to p.fontScale.toDouble(),
                            "rtl" to p.rtl,
                            "graphClassName" to p.graphClassName,
                            "outPng" to p.outPng.absolutePath,
                            "outTree" to p.outTree?.absolutePath,
                        )
                    },
            )
        val exec = invokeWorker(projectDir, classpath, offlineSdkDir, payload)
        val response = exec.response
        if (response == null) {
            return WorkerPreviewOutcome(
                ok = false,
                previews = emptyList(),
                errorMessage =
                    formatWorkerCrash("Headless preview worker", exec.exitCode, exec.output),
            )
        }

        val ok = (response["ok"] as? Boolean) ?: false
        val errorMessage = response["errorMessage"] as? String
        val rawPreviews = (response["previews"] as? List<*>) ?: emptyList<Any?>()
        val items =
            rawPreviews.mapNotNull { item ->
                // WorkerJson.parseObject produces Map<String, Any?> elements inside JSON arrays.
                @Suppress("UNCHECKED_CAST")
                val m = item as? Map<String, Any?> ?: return@mapNotNull null
                WorkerPreviewItemResult(
                    function = (m["function"] as? String).orEmpty(),
                    name = (m["name"] as? String).orEmpty(),
                    widthDp = (m["widthDp"] as? Number)?.toInt() ?: 390,
                    heightDp = (m["heightDp"] as? Number)?.toInt() ?: 844,
                    widthPx = (m["widthPx"] as? Number)?.toInt() ?: 0,
                    heightPx = (m["heightPx"] as? Number)?.toInt() ?: 0,
                    darkTheme = (m["darkTheme"] as? Boolean) ?: false,
                    rtl = (m["rtl"] as? Boolean) ?: false,
                    fontScale = (m["fontScale"] as? Number)?.toFloat() ?: 1f,
                    png = (m["png"] as? String).orEmpty(),
                    tree = m["tree"] as? String,
                    durationMs = (m["durationMs"] as? Number)?.toLong() ?: 0L,
                    ok = (m["ok"] as? Boolean) ?: false,
                    error = m["error"] as? String,
                )
            }
        val finalError =
            if (!ok && errorMessage.isNullOrBlank() && items.none { !it.ok }) {
                formatWorkerCrash("Headless preview worker", exec.exitCode, exec.output)
            } else {
                errorMessage
            }
        return WorkerPreviewOutcome(ok = ok, previews = items, errorMessage = finalError)
    }

    private data class WorkerExecResult(
        val exitCode: Int,
        val response: Map<String, Any?>?,
        val output: String,
    )

    private fun invokeWorker(
        projectDir: File,
        classpath: List<File>,
        offlineSdkDir: File,
        requestPayload: Map<String, Any?>,
    ): WorkerExecResult {
        BuildCancellation.checkCancelled()
        val canonicalDir = projectDir.canonicalFile
        val ipcDir = File(canonicalDir, ".crow/build/headless/ipc").apply { mkdirs() }
        val runId = "${ProcessHandle.current().pid()}-${runCounter.incrementAndGet()}"
        val requestFile = File(ipcDir, "req-$runId.json")
        val responseFile = File(ipcDir, "res-$runId.json")
        val argFile = File(ipcDir, "worker-$runId.args")

        try {
            requestFile.writeText(WorkerJson.encode(requestPayload))
            val workerCodeSource = workerCodeSourceLocation()
            val fullClasspath =
                buildList {
                    for (entry in classpath) {
                        if (entry.exists()) add(entry)
                    }
                    if (workerCodeSource != null && workerCodeSource.exists()) {
                        add(workerCodeSource)
                    }
                }
                    .distinctBy { it.canonicalPath }

            val cpString = fullClasspath.joinToString(File.pathSeparator) { it.absolutePath }
            argFile.writeText("-cp\n${quoteArgfileToken(cpString)}\n")

            val javaBin = resolveJavaExecutable()
            val memoryFlags =
                MemoryProfile.workerJvmFlags(MemoryProfile.current(), shortLived = true)
            val cmd =
                buildList {
                    add(javaBin.absolutePath)
                    addAll(memoryFlags)
                    add("-Djava.awt.headless=true")
                    add("--add-opens=java.base/java.io=ALL-UNNAMED")
                    add("-Drobolectric.offline=true")
                    add("-Drobolectric.dependency.dir=${offlineSdkDir.absolutePath}")
                    add("@${argFile.absolutePath}")
                    add(WORKER_MAIN_CLASS)
                    add(requestFile.absolutePath)
                    add(responseFile.absolutePath)
                }

            val pb = ProcessBuilder(cmd).directory(canonicalDir).redirectErrorStream(true)
            val (exitCode, output) =
                BuildCancellation.runTrackedProcess(pb) { proc ->
                    try {
                        proc.outputStream.close()
                    } catch (_: Throwable) {}
                    val captured = readBoundedTail(proc.inputStream)
                    proc.waitFor() to captured
                }

            val parsedResponse =
                if (responseFile.isFile && responseFile.length() > 0L) {
                    try {
                        WorkerJson.parseObject(responseFile.readText())
                    } catch (_: Throwable) {
                        null
                    }
                } else {
                    null
                }
            return WorkerExecResult(exitCode = exitCode, response = parsedResponse, output = output)
        } finally {
            for (f in listOf(requestFile, responseFile, argFile)) {
                if (f.exists()) {
                    try {
                        f.delete()
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun workerCodeSourceLocation(): File? {
        val loc = HeadlessWorker::class.java.protectionDomain?.codeSource?.location ?: return null
        return try {
            File(loc.toURI())
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveJavaExecutable(): File {
        val javaHome = System.getProperty("java.home")
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val exe = File(javaHome, if (isWin) "bin/java.exe" else "bin/java")
        if (exe.isFile) return exe
        return File(if (isWin) "java.exe" else "java")
    }

    /** Quotes a single token for Java `@argfile` syntax (handles spaces, quotes, and backslashes). */
    internal fun quoteArgfileToken(token: String): String = buildString {
        append('"')
        for (ch in token) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(ch)
            }
        }
        append('"')
    }

    private fun readBoundedTail(stream: java.io.InputStream): String {
        val sb = StringBuilder()
        stream.bufferedReader().use { reader ->
            val buf = CharArray(4096)
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                sb.append(buf, 0, n)
                if (sb.length > MAX_CAPTURED_OUTPUT_CHARS * 2) {
                    sb.delete(0, sb.length - MAX_CAPTURED_OUTPUT_CHARS)
                }
            }
        }
        return if (sb.length > MAX_CAPTURED_OUTPUT_CHARS) {
            sb.substring(sb.length - MAX_CAPTURED_OUTPUT_CHARS)
        } else {
            sb.toString()
        }
    }

    private fun formatWorkerCrash(label: String, exitCode: Int, output: String): String {
        val tail =
            output
                .lines()
                .map { it.trimEnd() }
                .filter { it.isNotBlank() }
                .takeLast(12)
                .joinToString("\n")
        return if (tail.isBlank()) {
            "$label crashed (exit code $exitCode) without returning results."
        } else {
            "$label crashed (exit code $exitCode):\n$tail"
        }
    }
}
