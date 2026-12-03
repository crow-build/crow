package crow.build.headless

import crow.live.CompileDiagnostic
import java.io.File
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

/**
 * Single validated `@Preview` declaration discovered from compiled bytecode by [PreviewScanner].
 */
public data class DiscoveredPreview(
    public val className: String,
    public val functionName: String,
    public val name: String,
    public val widthDp: Int,
    public val heightDp: Int,
    public val darkTheme: Boolean,
    public val fontScale: Float,
    public val rtl: Boolean,
    public val graphClassName: String?,
    public val sourceFile: String?,
    public val line: Int,
) {
    /** Fully qualified Kotlin function identifier (`com.example.AppKt.AppPreview`). */
    public val qualifiedFunction: String
        get() = "$className.$functionName"
}

/** Result of scanning compiled classes for `@Preview` declarations. */
public data class PreviewScanResult(
    public val previews: List<DiscoveredPreview>,
    public val diagnostics: List<CompileDiagnostic>,
)

/**
 * ASM bytecode scanner for `@crow.runtime.Preview` (including repeatable `@Preview.Container`) and
 * `@crow.runtime.PreviewGraph` (`DX-TESTING-0.1.1.md §2.4`).
 *
 * Validates that every `@Preview` target is a top-level `static` `@Ui` function with JVM
 * descriptor `(Lcrow/runtime/UiScope;)V`, emitting located [CompileDiagnostic]s for invalid targets
 * (missing `@Ui`, parameters, non-top-level declarations, or invalid viewport/fontScale values).
 */
public object PreviewScanner {
    private const val PREVIEW_DESC: String = "Lcrow/runtime/Preview;"
    private const val PREVIEW_CONTAINER_DESC: String = "Lcrow/runtime/Preview\$Container;"
    private const val PREVIEW_GRAPH_DESC: String = "Lcrow/runtime/PreviewGraph;"
    private const val UI_SCOPE_DESC: String = "Lcrow/runtime/UiScope;"
    private const val VALID_UI_NOARG_DESC: String = "($UI_SCOPE_DESC)V"

    private const val DEFAULT_WIDTH_DP: Int = 390
    private const val DEFAULT_HEIGHT_DP: Int = 844
    private const val DEFAULT_FONT_SCALE: Float = 1f

    private data class RawPreviewAttrs(
        val name: String = "",
        val widthDp: Int = DEFAULT_WIDTH_DP,
        val heightDp: Int = DEFAULT_HEIGHT_DP,
        val darkTheme: Boolean = false,
        val fontScale: Float = DEFAULT_FONT_SCALE,
        val rtl: Boolean = false,
    )

    /**
     * Scans all `.class` files under [classesDir] for `@Preview` and `@PreviewGraph` annotations,
     * resolving diagnostic source paths against [knownSources].
     */
    public fun scan(
        classesDir: File,
        projectDir: File,
        knownSources: List<File>,
    ): PreviewScanResult {
        if (!classesDir.isDirectory) {
            return PreviewScanResult(emptyList(), emptyList())
        }
        val previews = ArrayList<DiscoveredPreview>()
        val diagnostics = ArrayList<CompileDiagnostic>()

        classesDir
            .walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .sortedBy { it.canonicalPath }
            .forEach { classFile ->
                var internalName = ""
                var sourceName: String? = null
                val reader = ClassReader(classFile.readBytes())
                reader.accept(
                    object : ClassVisitor(Opcodes.ASM9) {
                        override fun visit(
                            version: Int,
                            access: Int,
                            name: String,
                            signature: String?,
                            superName: String?,
                            interfaces: Array<out String>?,
                        ) {
                            internalName = name
                        }

                        override fun visitSource(source: String?, debug: String?) {
                            sourceName = source
                        }

                        override fun visitMethod(
                            access: Int,
                            name: String,
                            descriptor: String,
                            signature: String?,
                            exceptions: Array<out String>?,
                        ): MethodVisitor {
                            val rawPreviews = ArrayList<RawPreviewAttrs>()
                            var graphClassName: String? = null
                            var firstLine = 0

                            return object : MethodVisitor(Opcodes.ASM9) {
                                override fun visitAnnotation(
                                    desc: String,
                                    visible: Boolean,
                                ): AnnotationVisitor? =
                                    when (desc) {
                                        PREVIEW_DESC ->
                                            previewAnnotationVisitor { rawPreviews += it }
                                        PREVIEW_CONTAINER_DESC ->
                                            object : AnnotationVisitor(Opcodes.ASM9) {
                                                override fun visitArray(
                                                    attrName: String?
                                                ): AnnotationVisitor? {
                                                    if (attrName != "value") return null
                                                    return object :
                                                        AnnotationVisitor(Opcodes.ASM9) {
                                                        override fun visitAnnotation(
                                                            elemName: String?,
                                                            elemDesc: String?,
                                                        ): AnnotationVisitor? {
                                                            if (elemDesc != PREVIEW_DESC) {
                                                                return null
                                                            }
                                                            return previewAnnotationVisitor {
                                                                rawPreviews += it
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        PREVIEW_GRAPH_DESC ->
                                            object : AnnotationVisitor(Opcodes.ASM9) {
                                                override fun visit(
                                                    attrName: String?,
                                                    value: Any?,
                                                ) {
                                                    if (
                                                        (attrName == "graph" ||
                                                            attrName == "value") && value is Type
                                                    ) {
                                                        graphClassName = value.className
                                                    }
                                                }
                                            }
                                        else -> null
                                    }

                                override fun visitLineNumber(line: Int, start: Label?) {
                                    if (firstLine == 0 && line > 0) firstLine = line
                                }

                                override fun visitEnd() {
                                    if (rawPreviews.isEmpty()) return
                                    val className = internalName.replace('/', '.')
                                    val fqName = "$className.$name"
                                    val resolvedSource =
                                        resolveSourceFile(className, sourceName, knownSources)
                                    val diagPath =
                                        resolvedSource?.absolutePath
                                            ?: sourceName
                                            ?: classFile.relativeToOrNull(projectDir)?.path
                                    val diagLine =
                                        findDeclarationLine(resolvedSource, name, firstLine)

                                    val isStatic = (access and Opcodes.ACC_STATIC) != 0
                                    if (!isStatic) {
                                        diagnostics +=
                                            CompileDiagnostic(
                                                severity = "ERROR",
                                                file = diagPath,
                                                line = diagLine,
                                                column = 1,
                                                message =
                                                    "Invalid @Preview target '$fqName': @Preview functions must be top-level functions (not class or object members).",
                                                code = "CR_PREVIEW",
                                            )
                                        return
                                    }

                                    if (descriptor != VALID_UI_NOARG_DESC) {
                                        val reason = describeInvalidDescriptor(descriptor)
                                        diagnostics +=
                                            CompileDiagnostic(
                                                severity = "ERROR",
                                                file = diagPath,
                                                line = diagLine,
                                                column = 1,
                                                message = "Invalid @Preview target '$fqName': $reason",
                                                code = "CR_PREVIEW",
                                            )
                                        return
                                    }

                                    for (raw in rawPreviews) {
                                        if (raw.widthDp <= 0 || raw.heightDp <= 0) {
                                            diagnostics +=
                                                CompileDiagnostic(
                                                    severity = "ERROR",
                                                    file = diagPath,
                                                    line = diagLine,
                                                    column = 1,
                                                    message =
                                                        "Invalid @Preview '${raw.name}' on '$fqName': widthDp (${raw.widthDp}) and heightDp (${raw.heightDp}) must be positive.",
                                                    code = "CR_PREVIEW",
                                                )
                                            continue
                                        }
                                        if (!raw.fontScale.isFinite() || raw.fontScale <= 0f) {
                                            diagnostics +=
                                                CompileDiagnostic(
                                                    severity = "ERROR",
                                                    file = diagPath,
                                                    line = diagLine,
                                                    column = 1,
                                                    message =
                                                        "Invalid @Preview '${raw.name}' on '$fqName': fontScale (${raw.fontScale}) must be positive.",
                                                    code = "CR_PREVIEW",
                                                )
                                            continue
                                        }
                                        previews +=
                                            DiscoveredPreview(
                                                className = className,
                                                functionName = name,
                                                name = raw.name,
                                                widthDp = raw.widthDp,
                                                heightDp = raw.heightDp,
                                                darkTheme = raw.darkTheme,
                                                fontScale = raw.fontScale,
                                                rtl = raw.rtl,
                                                graphClassName = graphClassName,
                                                sourceFile = diagPath,
                                                line = diagLine,
                                            )
                                    }
                                }
                            }
                        }
                    },
                    ClassReader.SKIP_FRAMES,
                )
            }

        return PreviewScanResult(previews = previews, diagnostics = diagnostics)
    }

    /**
     * Filters [previews] by [filter] (case-insensitive substring match on `ClassName.functionName`
     * or `@Preview(name = ...)`, matching `crow test --filter`).
     */
    public fun filter(previews: List<DiscoveredPreview>, filter: String?): List<DiscoveredPreview> {
        val query = filter?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: return previews
        return previews.filter { p ->
            p.qualifiedFunction.lowercase().contains(query) ||
                p.functionName.lowercase().contains(query) ||
                p.name.lowercase().contains(query)
        }
    }

    /**
     * Computes deterministic output file stems (without `.png` / `.tree.txt`) matching
     * `DX-TESTING-0.1.1.md §2.4`:
     * - `<FunctionName>__<slug(preview.name)>`
     * - Omits `__<slug>` when a function has a single unnamed `@Preview`
     * - Duplicate unnamed `@Preview`s get `__1`, `__2`
     * - When two files declare the same `@Preview` function name, prefixes with `<pkgLast>.` (or
     *   `<pkgLast>.<FileClass>.` if two files in the same package collide).
     */
    public fun assignOutputStems(previews: List<DiscoveredPreview>): List<Pair<DiscoveredPreview, String>> {
        val classesPerFunction =
            previews.groupBy { it.functionName }.mapValues { (_, list) ->
                list.map { it.className }.distinct()
            }
        val baseNamesByClassAndFn = HashMap<Pair<String, String>, String>()
        for ((fnName, classes) in classesPerFunction) {
            if (classes.size <= 1) {
                for (cls in classes) {
                    baseNamesByClassAndFn[cls to fnName] = fnName
                }
            } else {
                val pkgShort = classes.associateWith { lastPackageSegment(it) }
                val pkgCounts = pkgShort.values.groupingBy { it }.eachCount()
                val pkgSimpleCounts =
                    classes
                        .groupingBy { pkgShort[it].orEmpty() to it.substringAfterLast('.') }
                        .eachCount()
                for (cls in classes) {
                    val pkg = pkgShort[cls].orEmpty()
                    val simpleCls = cls.substringAfterLast('.')
                    val prefix =
                        when {
                            pkg.isNotEmpty() && (pkgCounts[pkg] ?: 0) == 1 -> "$pkg."
                            pkg.isNotEmpty() && (pkgSimpleCounts[pkg to simpleCls] ?: 0) == 1 ->
                                "$pkg.$simpleCls."
                            else -> "$cls."
                        }
                    baseNamesByClassAndFn[cls to fnName] = "$prefix$fnName"
                }
            }
        }

        val grouped = previews.groupBy { it.className to it.functionName }
        val result = ArrayList<Pair<DiscoveredPreview, String>>(previews.size)
        val emittedGroups = HashSet<Pair<String, String>>()
        for (p in previews) {
            val key = p.className to p.functionName
            if (!emittedGroups.add(key)) continue
            val group = grouped.getValue(key)
            val fnBase = baseNamesByClassAndFn.getValue(key)
            if (group.size == 1 && slugify(group[0].name).isEmpty()) {
                result += group[0] to fnBase
                continue
            }
            val usedStems = HashSet<String>()
            var unnamedIndex = 0
            for (item in group) {
                val slug = slugify(item.name)
                val stem =
                    if (slug.isEmpty()) {
                        unnamedIndex++
                        var candidate = "${fnBase}__$unnamedIndex"
                        while (!usedStems.add(candidate)) {
                            unnamedIndex++
                            candidate = "${fnBase}__$unnamedIndex"
                        }
                        candidate
                    } else {
                        var candidate = "${fnBase}__$slug"
                        if (!usedStems.add(candidate)) {
                            var dup = 2
                            while (!usedStems.add("${fnBase}__${slug}__$dup")) dup++
                            candidate = "${fnBase}__${slug}__$dup"
                        }
                        candidate
                    }
                result += item to stem
            }
        }
        return result
    }

    /** Converts a `@Preview(name = ...)` label into a deterministic filename slug. */
    public fun slugify(name: String): String =
        name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

    private fun previewAnnotationVisitor(onDone: (RawPreviewAttrs) -> Unit): AnnotationVisitor {
        var name = ""
        var widthDp = DEFAULT_WIDTH_DP
        var heightDp = DEFAULT_HEIGHT_DP
        var darkTheme = false
        var fontScale = DEFAULT_FONT_SCALE
        var rtl = false
        return object : AnnotationVisitor(Opcodes.ASM9) {
            override fun visit(attrName: String?, value: Any?) {
                when (attrName) {
                    "name" -> if (value is String) name = value
                    "widthDp" -> if (value is Number) widthDp = value.toInt()
                    "heightDp" -> if (value is Number) heightDp = value.toInt()
                    "darkTheme" -> if (value is Boolean) darkTheme = value
                    "fontScale" -> if (value is Number) fontScale = value.toFloat()
                    "rtl" -> if (value is Boolean) rtl = value
                }
            }

            override fun visitEnd() {
                onDone(
                    RawPreviewAttrs(
                        name = name,
                        widthDp = widthDp,
                        heightDp = heightDp,
                        darkTheme = darkTheme,
                        fontScale = fontScale,
                        rtl = rtl,
                    )
                )
            }
        }
    }

    private fun describeInvalidDescriptor(descriptor: String): String {
        val methodType = Type.getMethodType(descriptor)
        val returnType = methodType.returnType
        val argTypes = methodType.argumentTypes
        if (returnType != Type.VOID_TYPE) {
            return "@Preview functions must return Unit (found return type ${returnType.className})."
        }
        if (argTypes.isEmpty()) {
            return "missing @Ui annotation. Add @Ui to this @Preview function."
        }
        val hasTrailingUiScope = argTypes.last().descriptor == UI_SCOPE_DESC
        return if (hasTrailingUiScope && argTypes.size > 1) {
            "@Preview functions must not take parameters (found ${argTypes.size - 1} parameter(s))."
        } else {
            "@Preview functions must be annotated with @Ui and take no parameters."
        }
    }

    private fun resolveSourceFile(
        className: String,
        sourceName: String?,
        knownSources: List<File>,
    ): File? {
        val fileName = sourceName ?: return null
        val pkgDir = className.substringBeforeLast('.', "").replace('.', '/')
        val matching = knownSources.filter { it.name == fileName }
        return when {
            matching.size == 1 -> matching[0]
            matching.size > 1 && pkgDir.isNotEmpty() ->
                matching.firstOrNull {
                    it.path.replace(File.separatorChar, '/').endsWith("$pkgDir/$fileName")
                } ?: matching[0]
            else -> null
        }
    }

    private fun findDeclarationLine(sourceFile: File?, functionName: String, asmLine: Int): Int {
        if (sourceFile != null && sourceFile.isFile) {
            val regex = Regex("""\bfun\s+${Regex.escape(functionName)}\b""")
            val lines = sourceFile.readLines()
            val idx = lines.indexOfFirst { regex.containsMatchIn(it) }
            if (idx >= 0) return idx + 1
        }
        return if (asmLine > 0) asmLine else 1
    }

    private fun lastPackageSegment(className: String): String {
        val pkg = className.substringBeforeLast('.', "")
        if (pkg.isEmpty()) return ""
        return pkg.substringAfterLast('.')
    }
}
