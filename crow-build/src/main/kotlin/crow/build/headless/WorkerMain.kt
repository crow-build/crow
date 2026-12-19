package crow.build.headless

import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import org.junit.runner.RunWith
import org.junit.runner.manipulation.Filter
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunListener
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Entry point executed inside the forked [HeadlessWorker] JVM (`DX-TESTING-0.1.1.md §2.4`).
 *
 * Reads its JSON request file (`args[0]`), executes either:
 * - `"test"`: JUnit 4 (`RobolectricTestRunner` or any `@RunWith` runner) over the requested classes
 *   and filtered methods, recording per-case pass/fail/skip results and source-mapped locations.
 * - `"preview"`: invokes [PreviewWorkerSuite] so every matched `@Preview` renders sequentially in
 *   one warm Robolectric `AndroidSandbox` (~25 ms per preview after sandbox init).
 *
 * Writes its JSON response atomically to `args[1]` and terminates via `System.exit` because
 * Robolectric leaves a non-daemon thread alive after `JUnitCore.run()` returns.
 */
public object WorkerMain {
    internal const val PROP_PREVIEW_REQUEST: String = "crow.headless.preview.request"
    internal const val PROP_PREVIEW_RESPONSE: String = "crow.headless.preview.response"

    /** Main entry point for the forked worker process (`<requestJsonPath> <responseJsonPath>`). */
    @JvmStatic
    public fun main(args: Array<String>) {
        var exitCode = 1
        try {
            if (args.size < 2) {
                System.err.println("Usage: WorkerMain <request.json> <response.json>")
                exitCode = 2
                return
            }
            val requestFile = File(args[0])
            val responseFile = File(args[1])
            try {
                val req = WorkerJson.parseObject(requestFile.readText())
                when (val mode = req["mode"] as? String) {
                    "test" -> {
                        val response = runTestsMode(req)
                        writeResponseAtomically(responseFile, response)
                        exitCode = 0
                    }
                    "preview" -> {
                        runPreviewMode(requestFile, responseFile)
                        exitCode = 0
                    }
                    "session" -> {
                        HeadlessSessionWorker.runSessionMode(requestFile, responseFile)
                        exitCode = 0
                    }
                    else -> {
                        writeResponseAtomically(
                            responseFile,
                            mapOf(
                                "ok" to false,
                                "errorMessage" to "Unknown headless worker mode: '$mode'",
                            ),
                        )
                        exitCode = 1
                    }
                }
            } catch (t: Throwable) {
                val msg = formatThrowable(t)
                System.err.println("HeadlessWorker failed: $msg")
                try {
                    writeResponseAtomically(
                        responseFile,
                        mapOf(
                            "ok" to false,
                            "errorMessage" to msg,
                        ),
                    )
                } catch (_: Throwable) {}
                exitCode = 1
            }
        } finally {
            // Robolectric leaves a non-daemon thread running after JUnitCore finishes; explicit
            // System.exit prevents the worker JVM from hanging indefinitely.
            kotlin.system.exitProcess(exitCode)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun runTestsMode(req: Map<String, Any?>): Map<String, Any?> {
        val projectDir = File((req["projectDir"] as? String).orEmpty().ifBlank { "." })
        val knownSources =
            ((req["knownSources"] as? List<*>) ?: emptyList<Any?>())
                .mapNotNull { it as? String }
                .map(::File)
        val testEntries = (req["tests"] as? List<*>) ?: emptyList<Any?>()
        val cases = ArrayList<Map<String, Any?>>()
        var anyFailed = false
        var workerError: String? = null

        for (rawEntry in testEntries) {
            val entry = rawEntry as? Map<String, Any?> ?: continue
            val className = entry["className"] as? String ?: continue
            val allowedMethods =
                ((entry["methods"] as? List<*>) ?: emptyList<Any?>())
                    .mapNotNull { it as? String }
                    .toSet()
            val testClass =
                try {
                    Class.forName(className, false, Thread.currentThread().contextClassLoader)
                } catch (t: Throwable) {
                    anyFailed = true
                    cases +=
                        mapOf(
                            "className" to className,
                            "methodName" to "<load>",
                            "passed" to false,
                            "durationMs" to 0L,
                            "failureMessage" to formatThrowable(t),
                            "stackTrace" to t.stackTraceToString(),
                            "skipped" to false,
                            "failureLocation" to null,
                        )
                    continue
                }

            val baseRequest = Request.aClass(testClass)
            val request =
                if (allowedMethods.isEmpty()) {
                    baseRequest
                } else {
                    baseRequest.filterWith(
                        object : Filter() {
                            override fun shouldRun(description: Description): Boolean {
                                if (description.isTest) {
                                    val m = description.methodName ?: return false
                                    return m in allowedMethods ||
                                        m.substringBefore('[') in allowedMethods
                                }
                                return description.children.any { shouldRun(it) }
                            }

                            override fun describe(): String =
                                "Crow filter (${allowedMethods.joinToString(",")})"
                        }
                    )
                }

            val startTimes = LinkedHashMap<String, Long>()
            val failuresByKey = LinkedHashMap<String, Failure>()
            val recordedKeys = LinkedHashSet<String>()
            val classFailures = ArrayList<Failure>()

            val listener =
                object : RunListener() {
                    override fun testStarted(description: Description) {
                        val key = caseKey(className, description)
                        startTimes[key] = System.nanoTime()
                    }

                    override fun testFailure(failure: Failure) {
                        val desc = failure.description
                        val methodName = desc.methodName
                        if (methodName == null || !desc.isTest) {
                            classFailures += failure
                        } else {
                            val key = caseKey(className, desc)
                            if (key !in failuresByKey) {
                                failuresByKey[key] = failure
                            }
                        }
                    }

                    override fun testAssumptionFailure(failure: Failure) {
                        val desc = failure.description
                        val methodName = desc.methodName ?: return
                        val key = caseKey(className, desc)
                        if (recordedKeys.add(key)) {
                            val started = startTimes[key] ?: System.nanoTime()
                            val durMs = maxOf(0L, (System.nanoTime() - started) / 1_000_000L)
                            cases +=
                                mapOf(
                                    "className" to (desc.className ?: className),
                                    "methodName" to methodName,
                                    "passed" to true,
                                    "durationMs" to durMs,
                                    "failureMessage" to null,
                                    "stackTrace" to null,
                                    "skipped" to true,
                                    "failureLocation" to null,
                                )
                        }
                    }

                    override fun testFinished(description: Description) {
                        val methodName = description.methodName ?: return
                        val key = caseKey(className, description)
                        if (!recordedKeys.add(key)) return
                        val started = startTimes[key] ?: System.nanoTime()
                        val durMs = maxOf(0L, (System.nanoTime() - started) / 1_000_000L)
                        val failure = failuresByKey[key]
                        if (failure != null) anyFailed = true
                        val ex = failure?.exception
                        val loc =
                            ex?.let {
                                extractFailureLocation(it, className, projectDir, knownSources)
                            }
                        cases +=
                            mapOf(
                                "className" to (description.className ?: className),
                                "methodName" to methodName,
                                "passed" to (failure == null),
                                "durationMs" to durMs,
                                "failureMessage" to ex?.let(::formatThrowable),
                                "stackTrace" to ex?.stackTraceToString(),
                                "skipped" to false,
                                "failureLocation" to loc,
                            )
                    }

                    override fun testIgnored(description: Description) {
                        val methodName = description.methodName ?: return
                        val key = caseKey(className, description)
                        if (!recordedKeys.add(key)) return
                        cases +=
                            mapOf(
                                "className" to (description.className ?: className),
                                "methodName" to methodName,
                                "passed" to true,
                                "durationMs" to 0L,
                                "failureMessage" to null,
                                "stackTrace" to null,
                                "skipped" to true,
                                "failureLocation" to null,
                            )
                    }
                }

            val junit = JUnitCore()
            junit.addListener(listener)
            junit.run(request)

            // Surface class-level failures (e.g., initializationError, @BeforeClass, missing SDK).
            for (cf in classFailures) {
                // Skip JUnit's synthetic NoTestsRemainException if all methods were filtered out.
                if (cf.exception?.javaClass?.name == "org.junit.runner.manipulation.NoTestsRemainException") {
                    continue
                }
                anyFailed = true
                val ex = cf.exception
                val msg = ex?.let(::formatThrowable) ?: cf.message ?: "Test class failed"
                if (workerError == null) workerError = msg
                val loc = ex?.let { extractFailureLocation(it, className, projectDir, knownSources) }
                cases +=
                    mapOf(
                        "className" to className,
                        "methodName" to (cf.description.methodName ?: "<class>"),
                        "passed" to false,
                        "durationMs" to 0L,
                        "failureMessage" to msg,
                        "stackTrace" to ex?.stackTraceToString(),
                        "skipped" to false,
                        "failureLocation" to loc,
                    )
            }
        }

        return linkedMapOf(
            "ok" to !anyFailed,
            "cases" to cases,
            "errorMessage" to workerError,
        )
    }

    private fun runPreviewMode(requestFile: File, responseFile: File) {
        System.setProperty(PROP_PREVIEW_REQUEST, requestFile.absolutePath)
        System.setProperty(PROP_PREVIEW_RESPONSE, responseFile.absolutePath)
        val junit = JUnitCore()
        val result = junit.run(PreviewWorkerSuite::class.java)
        if (!responseFile.isFile) {
            val failureMsg =
                result.failures.firstOrNull()?.let { f ->
                    f.exception?.let(::formatThrowable) ?: f.message
                } ?: "Preview worker exited without writing results"
            writeResponseAtomically(
                responseFile,
                mapOf(
                    "ok" to false,
                    "previews" to emptyList<Any>(),
                    "errorMessage" to failureMsg,
                ),
            )
        }
    }

    private fun caseKey(fallbackClass: String, description: Description): String =
        "${description.className ?: fallbackClass}#${description.methodName.orEmpty()}"

    internal fun formatThrowable(t: Throwable): String {
        val unwrapped =
            if (t is InvocationTargetException && t.targetException != null) t.targetException
            else t
        val msg = unwrapped.message.orEmpty()
        return if (msg.isBlank()) unwrapped.javaClass.name else "${unwrapped.javaClass.name}: $msg"
    }

    internal fun extractFailureLocation(
        failure: Throwable,
        testClassName: String,
        projectDir: File,
        knownSources: List<File>,
    ): String? {
        val frames = failure.stackTrace
        val frame =
            frames.firstOrNull { el ->
                el.lineNumber > 0 &&
                    el.fileName != null &&
                    (el.className == testClassName || el.className.startsWith("$testClassName$"))
            }
                ?: frames.firstOrNull { el ->
                    el.lineNumber > 0 &&
                        el.fileName != null &&
                        el.fileName.endsWith(".kt") &&
                        !el.className.startsWith("kotlin.test.") &&
                        !el.className.startsWith("org.junit.") &&
                        !el.className.startsWith("org.robolectric.") &&
                        !el.className.startsWith("crow.build.")
                }
                ?: return null

        val fileName = frame.fileName ?: return null
        val pkgDir = frame.className.substringBeforeLast('.', "").replace('.', '/')
        val matchingFiles = knownSources.filter { it.name == fileName }
        val resolved =
            when {
                matchingFiles.size == 1 -> matchingFiles[0]
                matchingFiles.size > 1 && pkgDir.isNotEmpty() ->
                    matchingFiles.firstOrNull {
                        it.path.replace(File.separatorChar, '/').endsWith("$pkgDir/$fileName")
                    } ?: matchingFiles[0]
                else -> null
            }
        val displayPath =
            resolved?.relativeToOrNull(projectDir)?.path?.replace(File.separatorChar, '/')
                ?: resolved?.absolutePath
                ?: fileName
        return "$displayPath:${frame.lineNumber}"
    }

    internal fun writeResponseAtomically(responseFile: File, payload: Map<String, Any?>) {
        responseFile.parentFile?.mkdirs()
        val tmp = File(responseFile.parentFile, "${responseFile.name}.tmp")
        tmp.writeText(WorkerJson.encode(payload))
        try {
            Files.move(
                tmp.toPath(),
                responseFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), responseFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/**
 * Synthetic Robolectric test class executed inside the forked [HeadlessWorker] JVM for
 * `crow preview --out`.
 *
 * Runs every matched `@Preview` sequentially inside a single warm Robolectric `AndroidSandbox`
 * (~25 ms per preview after initial sandbox setup), mounting each preview with a fresh
 * `TestProcessHost`, optional `@PreviewGraph` via `InjectHost`, and `darkTheme` from frame 0.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [RobolectricToolchain.DEFAULT_SDK])
public class PreviewWorkerSuite {
    /** Renders all previews specified in [WorkerMain.PROP_PREVIEW_REQUEST]. */
    @Test
    @Suppress("UNCHECKED_CAST")
    public fun renderAllPreviews() {
        val reqPath =
            System.getProperty(WorkerMain.PROP_PREVIEW_REQUEST)
                ?: throw IllegalStateException("Missing ${WorkerMain.PROP_PREVIEW_REQUEST}")
        val resPath =
            System.getProperty(WorkerMain.PROP_PREVIEW_RESPONSE)
                ?: throw IllegalStateException("Missing ${WorkerMain.PROP_PREVIEW_RESPONSE}")

        val req = WorkerJson.parseObject(File(reqPath).readText())
        val density = ((req["density"] as? Number)?.toFloat()) ?: 2.625f
        val dumpTree = (req["dumpTree"] as? Boolean) ?: false
        val targets = (req["previews"] as? List<*>) ?: emptyList<Any?>()

        val loader = Thread.currentThread().contextClassLoader
        val uiScopeClass = Class.forName("crow.runtime.UiScope", true, loader)
        val processHostClass = Class.forName("crow.runtime.ProcessHost", true, loader)
        val testProcessHostClass = Class.forName("crow.runtime.TestProcessHost", true, loader)
        val layoutDirectionClass = Class.forName("crow.runtime.LayoutDirection", true, loader)
        val headlessKtClass = Class.forName("crow.ui.test.HeadlessKt", true, loader)
        val headlessSplashClass = Class.forName("crow.ui.test.HeadlessSplash", true, loader)
        val headlessAppClass = Class.forName("crow.ui.test.HeadlessApp", true, loader)
        // crow.runtime.LayoutDirection is a Kotlin enum class loaded dynamically inside Robolectric's sandbox.
        val layoutDirectionEnumClass = layoutDirectionClass as Class<out Enum<*>>
        val ltrEnum = java.lang.Enum.valueOf(layoutDirectionEnumClass, "Ltr")
        val rtlEnum = java.lang.Enum.valueOf(layoutDirectionEnumClass, "Rtl")

        // Prefer the 10-param headless(..., darkTheme, content) added in 0.1.1; fall back cleanly
        // to the 9-param 0.1.0 overload + setDarkTheme() if an older crow-ui-test is on classpath.
        val headlessWithDark: Method? =
            try {
                headlessKtClass.getDeclaredMethod(
                    "headless",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    processHostClass,
                    layoutDirectionClass,
                    Boolean::class.javaPrimitiveType,
                    headlessSplashClass,
                    Boolean::class.javaPrimitiveType,
                    Function1::class.java,
                )
            } catch (_: NoSuchMethodException) {
                null
            }
        val headlessLegacy: Method? =
            if (headlessWithDark == null) {
                headlessKtClass.getDeclaredMethod(
                    "headless",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    processHostClass,
                    layoutDirectionClass,
                    Boolean::class.javaPrimitiveType,
                    headlessSplashClass,
                    Function1::class.java,
                )
            } else {
                null
            }

        val settleMethod = headlessAppClass.getMethod("settle", Int::class.javaPrimitiveType)
        val pngMethod = headlessAppClass.getMethod("png", File::class.java)
        val dumpMethod = headlessAppClass.getMethod("dump", Boolean::class.javaPrimitiveType)
        val setDarkThemeMethod =
            headlessAppClass.getMethod("setDarkTheme", Boolean::class.javaPrimitiveType)
        val getWidthPxMethod = headlessAppClass.getMethod("getWidthPx")
        val getHeightPxMethod = headlessAppClass.getMethod("getHeightPx")
        val closeAppMethod = headlessAppClass.getMethod("close")

        val testProcessCtor = testProcessHostClass.getDeclaredConstructor()
        val closeProcessMethod = testProcessHostClass.getMethod("close")

        val rendered = ArrayList<Map<String, Any?>>()
        var allOk = true
        var firstError: String? = null

        for (rawTarget in targets) {
            val t = rawTarget as? Map<String, Any?> ?: continue
            val className = t["className"] as String
            val functionName = t["functionName"] as String
            val previewName = (t["name"] as? String).orEmpty()
            val widthDp = ((t["widthDp"] as? Number)?.toInt()) ?: 390
            val heightDp = ((t["heightDp"] as? Number)?.toInt()) ?: 844
            val darkTheme = (t["darkTheme"] as? Boolean) ?: false
            val fontScale = ((t["fontScale"] as? Number)?.toFloat()) ?: 1f
            val rtl = (t["rtl"] as? Boolean) ?: false
            val graphClassName = t["graphClassName"] as? String
            val outPngPath = t["outPng"] as String
            val outTreePath = t["outTree"] as? String

            val previewStartNs = System.nanoTime()
            var previewError: String? = null
            var widthPx = (widthDp * density + 0.5f).toInt()
            var heightPx = (heightDp * density + 0.5f).toInt()

            val processHost = testProcessCtor.newInstance()
            var graphInstance: AutoCloseable? = null
            var appInstance: Any? = null
            try {
                val targetClass = Class.forName(className, true, loader)
                val targetMethod =
                    targetClass.getDeclaredMethod(functionName, uiScopeClass).apply {
                        isAccessible = true
                    }

                var injectHostMethod: Method? = null
                if (!graphClassName.isNullOrBlank()) {
                    graphInstance = instantiatePreviewGraph(graphClassName, processHost, loader)
                    val crowGraphClass = Class.forName("crow.inject.CrowGraph", true, loader)
                    val crowGraphKtClass = Class.forName("crow.inject.CrowGraphKt", true, loader)
                    injectHostMethod =
                        crowGraphKtClass.getDeclaredMethod(
                            "InjectHost",
                            crowGraphClass,
                            Function1::class.java,
                            uiScopeClass,
                        )
                }

                val graphForLambda = graphInstance
                val injectMethodForLambda = injectHostMethod
                val innerContent: (Any?) -> Unit = { uiScope ->
                    try {
                        targetMethod.invoke(null, uiScope)
                    } catch (e: InvocationTargetException) {
                        throw (e.targetException ?: e)
                    }
                }
                val contentLambda: (Any?) -> Unit =
                    if (graphForLambda != null && injectMethodForLambda != null) {
                        { uiScope ->
                            try {
                                injectMethodForLambda.invoke(
                                    null,
                                    graphForLambda,
                                    innerContent,
                                    uiScope,
                                )
                            } catch (e: InvocationTargetException) {
                                throw (e.targetException ?: e)
                            }
                        }
                    } else {
                        innerContent
                    }

                val direction = if (rtl) rtlEnum else ltrEnum
                appInstance =
                    if (headlessWithDark != null) {
                        headlessWithDark.invoke(
                            null,
                            widthDp,
                            heightDp,
                            density,
                            fontScale,
                            processHost,
                            direction,
                            false,
                            null,
                            darkTheme,
                            contentLambda,
                        )
                    } else {
                        val legacyApp =
                            requireNotNull(headlessLegacy)
                                .invoke(
                                    null,
                                    widthDp,
                                    heightDp,
                                    density,
                                    fontScale,
                                    processHost,
                                    direction,
                                    false,
                                    null,
                                    contentLambda,
                                )
                        if (darkTheme) {
                            setDarkThemeMethod.invoke(legacyApp, true)
                        }
                        legacyApp
                    }

                settleMethod.invoke(appInstance, 120)
                widthPx = (getWidthPxMethod.invoke(appInstance) as Number).toInt()
                heightPx = (getHeightPxMethod.invoke(appInstance) as Number).toInt()

                val pngFile = File(outPngPath)
                pngFile.parentFile?.mkdirs()
                pngMethod.invoke(appInstance, pngFile)

                if (dumpTree && !outTreePath.isNullOrBlank()) {
                    val treeFile = File(outTreePath)
                    treeFile.parentFile?.mkdirs()
                    val dumpText = dumpMethod.invoke(appInstance, false) as String
                    treeFile.writeText(dumpText)
                }
            } catch (t: Throwable) {
                allOk = false
                val formatted = WorkerMain.formatThrowable(t)
                previewError = formatted
                if (firstError == null) {
                    firstError = "$className.$functionName ($previewName): $formatted"
                }
            } finally {
                if (appInstance != null) {
                    try {
                        closeAppMethod.invoke(appInstance)
                    } catch (_: Throwable) {}
                }
                if (graphInstance != null) {
                    try {
                        graphInstance.close()
                    } catch (_: Throwable) {}
                }
                try {
                    closeProcessMethod.invoke(processHost)
                } catch (_: Throwable) {}
            }

            val durMs = maxOf(0L, (System.nanoTime() - previewStartNs) / 1_000_000L)
            rendered +=
                linkedMapOf<String, Any?>(
                    "function" to "$className.$functionName",
                    "name" to previewName,
                    "widthDp" to widthDp,
                    "heightDp" to heightDp,
                    "widthPx" to widthPx,
                    "heightPx" to heightPx,
                    "darkTheme" to darkTheme,
                    "rtl" to rtl,
                    "fontScale" to fontScale.toDouble(),
                    "png" to outPngPath,
                    "tree" to if (dumpTree) outTreePath else null,
                    "durationMs" to durMs,
                    "ok" to (previewError == null),
                    "error" to previewError,
                )
        }

        WorkerMain.writeResponseAtomically(
            File(resPath),
            linkedMapOf(
                "ok" to allOk,
                "previews" to rendered,
                "errorMessage" to firstError,
            ),
        )
    }

    private fun instantiatePreviewGraph(
        graphClassName: String,
        processHost: Any,
        loader: ClassLoader,
    ): AutoCloseable {
        val replacementsClass = Class.forName("crow.inject.Replacements", true, loader)
        val replacements = replacementsClass.getDeclaredConstructor().newInstance()
        val appContext =
            try {
                val providerClass =
                    Class.forName("androidx.test.core.app.ApplicationProvider", true, loader)
                providerClass.getMethod("getApplicationContext").invoke(null)
            } catch (_: Throwable) {
                try {
                    val envClass =
                        Class.forName("org.robolectric.RuntimeEnvironment", true, loader)
                    envClass.getMethod("getApplication").invoke(null)
                } catch (_: Throwable) {
                    null
                }
            }
        val inputs: Array<Any> =
            if (appContext != null) arrayOf(processHost, appContext) else arrayOf(processHost)

        val implName = "$graphClassName\$CrowImpl"
        val implClass =
            try {
                Class.forName(implName, true, loader)
            } catch (_: ClassNotFoundException) {
                null
            }
        val instance =
            if (implClass != null) {
                val ctor =
                    implClass.getDeclaredConstructor(Array<Any>::class.java, replacementsClass)
                ctor.isAccessible = true
                ctor.newInstance(inputs, replacements)
            } else {
                val direct = Class.forName(graphClassName, true, loader)
                val ctor = direct.getDeclaredConstructor()
                ctor.isAccessible = true
                ctor.newInstance()
            }
        return instance as? AutoCloseable
            ?: throw IllegalStateException(
                "@PreviewGraph($graphClassName) does not implement crow.inject.CrowGraph"
            )
    }
}
