package crow.build.android

import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.Collections

/** Result of an in-process offline `R8` shrinking, optimization, and dexing invocation. */
public data class R8Outcome(
    public val dexFiles: List<File>,
    public val mappingFile: File?,
    public val durationMs: Long,
)

/**
 * Offline-first in-process `R8` release shrinker & dexer (`BUILD.md`).
 *
 * Loads `com.android.tools.r8.R8` from [R8Toolchain]'s pinned R8 (or the SDK build-tools
 * `lib/d8.jar` when that's unavailable), sharing [InProcessD8]'s isolated classloader cache,
 * consuming:
 * - `aapt2 link --proguard` generated keep rules,
 * - consumer ProGuard rules from unpacked AAR dependencies,
 * - user-declared `android.proguardFiles`, and
 * - Crow's default Android component keep rules.
 *
 * Zero Gradle, zero AGP and zero subprocess spawns; the R8 jar is downloaded once and cached.
 */
public class InProcessR8(private val r8Jar: File) {
    /**
     * Shrinks, optimizes, and dexes [programInputs] (compiled app classes, `R.class` JAR, and
     * runtime library JARs) against [androidJar], emitting `classes.dex` (and multidex shards if
     * needed) into [outputDir] and optionally writing an obfuscation map to [mappingOut].
     */
    public fun shrinkAndDex(
        programInputs: List<File>,
        androidJar: File,
        proguardFiles: List<File>,
        outputDir: File,
        minSdk: Int = 26,
        mappingOut: File? = null,
        extraRules: String = DEFAULT_CROW_KEEP_RULES,
    ): R8Outcome {
        val startNs = System.nanoTime()
        if (outputDir.exists()) outputDir.deleteRecursively()
        outputDir.mkdirs()
        if (mappingOut != null && mappingOut.exists()) {
            mappingOut.delete()
        }

        val inputs = collectClassFilesAndJars(programInputs)
        require(inputs.isNotEmpty()) { "No .class or .jar inputs provided to InProcessR8" }

        val effectiveRules = ArrayList<File>()
        val generatedRulesFile =
            if (extraRules.isNotBlank()) {
                Files.createTempFile("crow-default-r8-rules-", ".pro").toFile().apply {
                    writeText(extraRules)
                }
            } else {
                null
            }
        try {
            if (generatedRulesFile != null) effectiveRules += generatedRulesFile
            for (pf in proguardFiles) {
                if (pf.isFile && pf.length() > 0L) effectiveRules += pf
            }

            val args =
                ArrayList<String>().apply {
                    add("--release")
                    add("--dex")
                    add("--min-api")
                    add(minSdk.toString())
                    add("--lib")
                    add(androidJar.absolutePath)
                    add("--output")
                    add(outputDir.absolutePath)
                    if (mappingOut != null) {
                        mappingOut.parentFile?.mkdirs()
                        add("--pg-map-output")
                        add(mappingOut.absolutePath)
                    }
                    for (ruleFile in effectiveRules.distinctBy { it.canonicalPath }) {
                        add("--pg-conf")
                        add(ruleFile.absolutePath)
                    }
                    for (inp in inputs) {
                        add(inp.absolutePath)
                    }
                }

            runR8InProcess(args)
        } finally {
            generatedRulesFile?.let {
                try {
                    it.delete()
                } catch (_: Throwable) {}
            }
            // Drop the cached R8 classloader after every release shrink so its metaspace and
            // loaded tables are reclaimable under small-machine memory budgets.
            InProcessD8.evictCachedLoader(r8Jar)
        }

        val dexFiles =
            outputDir
                .listFiles()
                ?.filter { it.isFile && it.extension == "dex" }
                ?.sortedWith(compareBy({ InProcessD8.dexIndexOf(it.name) }, { it.name }))
                .orEmpty()
        check(dexFiles.isNotEmpty()) {
            "InProcessR8 completed without producing classes.dex in ${outputDir.absolutePath}"
        }

        return R8Outcome(
            dexFiles = dexFiles,
            mappingFile = mappingOut?.takeIf { it.isFile },
            durationMs = (System.nanoTime() - startNs) / 1_000_000L,
        )
    }

    private fun runR8InProcess(args: List<String>) {
        val loader = InProcessD8.cachedLoaderFor(r8Jar)
        val errors = Collections.synchronizedList(ArrayList<String>())

        val originClass = loader.loadClass("com.android.tools.r8.origin.Origin")
        val unknownOrigin = originClass.getMethod("unknown").invoke(null)

        val diagHandlerClass = loader.loadClass("com.android.tools.r8.DiagnosticsHandler")
        val diagProxy =
            Proxy.newProxyInstance(loader, arrayOf(diagHandlerClass)) { proxy, method, mArgs ->
                when (method.name) {
                    "error" -> {
                        val diag = mArgs?.firstOrNull()
                        val msg =
                            diag
                                ?.javaClass
                                ?.getMethod("getDiagnosticMessage")
                                ?.invoke(diag)
                                ?.toString() ?: diag?.toString() ?: "Unknown R8 error"
                        errors += msg
                        null
                    }
                    "warning",
                    "info" -> null
                    "modifyDiagnosticsLevel" -> mArgs?.firstOrNull()
                    "equals" -> proxy === mArgs?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "InProcessR8.DiagnosticsHandler"
                    else -> null
                }
            }

        val r8CommandClass = loader.loadClass("com.android.tools.r8.R8Command")
        val parseMethod =
            r8CommandClass.getMethod(
                "parse",
                Array<String>::class.java,
                originClass,
                diagHandlerClass,
            )
        val builder =
            try {
                parseMethod.invoke(null, args.toTypedArray(), unknownOrigin, diagProxy)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                val cause = e.targetException ?: e
                throw IllegalStateException(
                    "InProcessR8 argument parse failed: ${cause.message}\n${errors.joinToString("\n")}",
                    cause,
                )
            }
        val buildMethod = builder.javaClass.getMethod("build")
        val command =
            try {
                buildMethod.invoke(builder)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                val cause = e.targetException ?: e
                throw IllegalStateException(
                    "InProcessR8 command build failed: ${cause.message}\n${errors.joinToString("\n")}",
                    cause,
                )
            }

        val r8Class = loader.loadClass("com.android.tools.r8.R8")
        val runMethod = r8Class.getMethod("run", r8CommandClass)
        try {
            runMethod.invoke(null, command)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            val cause = e.targetException ?: e
            throw IllegalStateException(
                "InProcessR8 failed: ${cause.message}\n${errors.joinToString("\n")}",
                cause,
            )
        }
        val snapshot = synchronized(errors) { errors.toList() }
        if (snapshot.isNotEmpty()) {
            throw IllegalStateException(
                "InProcessR8 reported errors:\n${snapshot.joinToString("\n")}"
            )
        }
    }

    private fun collectClassFilesAndJars(inputs: List<File>): List<File> {
        val out = ArrayList<File>()
        for (f in inputs) {
            when {
                f.isFile && (f.extension == "class" || f.extension == "jar") -> out += f
                f.isDirectory -> {
                    f.walkTopDown()
                        .filter { it.isFile && it.extension == "class" }
                        .sortedBy { it.canonicalPath }
                        .forEach { out += it }
                }
            }
        }
        return out.distinctBy { it.canonicalPath }
    }

    public companion object {
        /**
         * Default keep rules preserving Android manifest components, constructors, and standard
         * attributes.
         */
        public val DEFAULT_CROW_KEEP_RULES: String =
            """
            -keep public class * extends android.app.Activity { <init>(); }
            -keep public class * extends android.app.Application { <init>(); }
            -keep public class * extends android.app.Service { <init>(); }
            -keep public class * extends android.content.BroadcastReceiver { <init>(); }
            -keep public class * extends android.content.ContentProvider { <init>(); }
            -keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*
            -dontwarn kotlin.annotations.jvm.**
            -dontwarn org.jetbrains.annotations.**
            -dontwarn javax.annotation.**
            -dontwarn java.lang.invoke.StringConcatFactory
            """
                .trimIndent() + "\n"
    }
}
