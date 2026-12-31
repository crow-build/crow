package crow.gradle

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/** Parsed field declared on the compiler-generated `Local : LocalGraph` class. */
public data class CounterLocalField(
    public val name: String,
    public val typeSimple: String,
    public val typeFq: String,
)

/** Parsed update branch emitted inside `LocalGraph.update(mask: Long)`. */
public data class CounterUpdateBranch(
    public val signalName: String,
    public val mask: Long,
    public val targetField: String,
    public val targetTypeSimple: String,
    public val targetTypeFq: String,
    public val applyMethod: String,
    public val slot: Int,
    public val valueExpr: String,
    public val nodePropertySet: String,
    public val renderPhase: String,
    public val phaseNote: String,
    public val rawIrStartLine: Int,
    public val rawIrEndLine: Int,
)

/** Parsed summary of `crow-compiler`'s lowered `LocalGraph` IR for the landing-page counter. */
public data class ParsedCounterIr(
    public val localClassName: String,
    public val fields: List<CounterLocalField>,
    public val branches: List<CounterUpdateBranch>,
    public val renderedKotlinLines: List<RenderedLine>,
    public val rawIrUpdateLines: List<String>,
)

/** A single rendered Kotlin line with optional [branchSignal] association for interactive highlight. */
public data class RenderedLine(
    public val text: String,
    public val branchSignal: String? = null,
)

/**
 * Parses the official K2 JVM IR dump emitted right after `crow-compiler`'s `IrGenerationExtension`
 * (`-Xphases-to-dump-before=JvmUpgradeCallableReferences`) for a `@Ui` function with `LocalGraph`.
 */
public object CounterIrParser {
    private val FIELD_RE = Regex("""FIELD name:([^\s]+)\s+type:([^\s]+)""")
    private val CONST_LONG_RE = Regex("""CONST Long type=kotlin\.Long value=(-?\d+)""")
    private val CONST_INT_RE = Regex("""CONST Int type=kotlin\.Int value=(-?\d+)""")
    private val CONST_STRING_RE = Regex("""CONST String type=kotlin\.String value="((?:\\.|[^"\\])*)"""")
    private val GET_FIELD_RE = Regex("""GET_FIELD 'FIELD name:([^\s]+)\s+type:([^\s]+)""")
    private val APPLY_CALL_RE = Regex("""CALL 'public abstract fun (apply|applyInt) \(""")
    private val GET_LOCAL_RE = Regex("""CALL 'public final fun get\$([^\s(]+) \(""")
    private val APPLIED_VAR_RE = Regex("""value: GET_VAR 'val ([^\s:]+):""")
    private val APPLIER_CALL_RE = Regex("""CALL '[^']*\bfun (\w+) \(""")
    private val CONST_VAL_GETTER_RE = Regex("""GET_FIELD 'FIELD name:([^\s]+)\s+type:([^\s]+)""")

    /** Parses [irDumpText] produced by K2JVMCompiler and returns structured `LocalGraph` metadata. */
    public fun parse(irDumpText: String): ParsedCounterIr {
        val allLines = irDumpText.lines()
        val classIdx =
            allLines.indexOfFirst {
                it.contains("CLASS CLASS name:Local ") && it.contains("superTypes:[crow.signals.LocalGraph]")
            }
        if (classIdx < 0) {
            throw GradleException(
                "Could not find generated `class Local : LocalGraph` in K2 IR dump."
            )
        }
        val classIndent = indentOf(allLines[classIdx])
        val classLines = extractBlock(allLines, classIdx, classIndent)

        // Collect fields declared directly on `Local`.
        val directMemberIndent = classIndent + 2
        val fields = mutableListOf<CounterLocalField>()
        for (line in classLines.drop(1)) {
            if (indentOf(line) != directMemberIndent) continue
            val m = FIELD_RE.find(line) ?: continue
            val name = m.groupValues[1]
            val typeFq = m.groupValues[2]
            fields.add(CounterLocalField(name = name, typeSimple = simpleType(typeFq), typeFq = typeFq))
        }

        // Locate `FUN name:update`.
        val updateRelIdx =
            classLines.indexOfFirst {
                indentOf(it) == directMemberIndent && it.trimStart().startsWith("FUN name:update ")
            }
        if (updateRelIdx < 0) {
            throw GradleException("Could not find generated `FUN name:update` in `class Local`.")
        }
        val updateLines = extractBlock(classLines, updateRelIdx, directMemberIndent)
        val rawIrUpdateLines = dedent(updateLines)

        // Find each top-level `WHEN` directly inside `update`'s `BLOCK_BODY`.
        val bodyIdx = updateLines.indexOfFirst { it.trim() == "BLOCK_BODY" }
        if (bodyIdx < 0) {
            throw GradleException("Could not find `BLOCK_BODY` inside `FUN name:update`.")
        }
        val whenIndent = indentOf(updateLines[bodyIdx]) + 2
        val branches = mutableListOf<CounterUpdateBranch>()
        var i = bodyIdx + 1
        while (i < updateLines.size) {
            val line = updateLines[i]
            if (indentOf(line) == whenIndent && line.trimStart().startsWith("WHEN ")) {
                val block = extractBlock(updateLines, i, whenIndent)
                val endIdx = i + block.size - 1
                branches.add(
                    parseUpdateBranch(block, rawIrStartLine = i, rawIrEndLine = endIdx) { field ->
                        applierOf(allLines, field)
                    }
                )
                i = endIdx + 1
            } else {
                i++
            }
        }

        if (branches.isEmpty()) {
            throw GradleException("No fused `update(mask)` branches found in `FUN name:update`.")
        }

        val rendered = renderKotlinLines(fields, branches)
        return ParsedCounterIr(
            localClassName = "Counter\$Local",
            fields = fields,
            branches = branches,
            renderedKotlinLines = rendered,
            rawIrUpdateLines = rawIrUpdateLines,
        )
    }

    private fun parseUpdateBranch(
        block: List<String>,
        rawIrStartLine: Int,
        rawIrEndLine: Int,
        applierOf: (field: String) -> String?,
    ): CounterUpdateBranch {
        val text = block.joinToString("\n")
        val mask =
            CONST_LONG_RE.find(text)?.groupValues?.get(1)?.toLong()
                ?: throw GradleException("Could not extract dirty bitmask from IR branch:\n$text")

        val targetMatch =
            GET_FIELD_RE.find(text)
                ?: throw GradleException("Could not extract target node field from IR branch:\n$text")
        val targetField = targetMatch.groupValues[1]
        val targetTypeFq = targetMatch.groupValues[2]
        val targetTypeSimple = simpleType(targetTypeFq)

        val applyMatch =
            APPLY_CALL_RE.find(text)
                ?: throw GradleException("Could not extract apply/applyInt call from IR branch:\n$text")
        val applyMethod = applyMatch.groupValues[1]

        val slotLineIdx = block.indexOfFirst { it.trimStart().startsWith("ARG slot:") }
        if (slotLineIdx < 0) {
            throw GradleException("Could not extract slot argument from IR branch:\n$text")
        }
        val slot =
            CONST_INT_RE.find(block[slotLineIdx])?.groupValues?.get(1)?.toInt()
                ?: throw GradleException("Could not parse slot int in `${block[slotLineIdx]}`")

        val valueLineIdx = block.indexOfFirst { it.trimStart().startsWith("ARG value:") }
        if (valueLineIdx < 0) {
            throw GradleException("Could not extract value argument from IR branch:\n$text")
        }
        val valueIndent = indentOf(block[valueLineIdx])
        val valueBlock = extractBlock(block, valueLineIdx, valueIndent)
        val valueExpr = renderIrValue(valueBlock)

        val signalName =
            GET_LOCAL_RE.find(valueBlock.joinToString("\n"))?.groupValues?.get(1)
                ?: throw GradleException("Could not extract local signal name from IR value:\n${valueBlock.joinToString("\n")}")

        val (nodePropertySet, renderPhase, phaseNote) =
            resolveNodeTargetPhase(
                targetTypeFq.removeSuffix("?"),
                applyMethod,
                slot,
                applierOf(targetField),
            )

        return CounterUpdateBranch(
            signalName = signalName,
            mask = mask,
            targetField = targetField,
            targetTypeSimple = targetTypeSimple,
            targetTypeFq = targetTypeFq,
            applyMethod = applyMethod,
            slot = slot,
            valueExpr = valueExpr,
            nodePropertySet = nodePropertySet,
            renderPhase = renderPhase,
            phaseNote = phaseNote,
            rawIrStartLine = rawIrStartLine,
            rawIrEndLine = rawIrEndLine,
        )
    }

    /**
     * The modifier applier whose result is stored in the `Local` field [field], or null when the
     * field holds a node. A background and a border hand back the same type (`IntBindable`), so
     * only the applier says which property the field updates.
     */
    private fun applierOf(lines: List<String>, field: String): String? {
        val store = lines.indexOfFirst { it.trimStart().startsWith("SET_FIELD 'FIELD name:$field ") }
        if (store < 0) return null
        val stored = extractBlock(lines, store, indentOf(lines[store])).joinToString("\n")
        val variable = APPLIED_VAR_RE.find(stored)?.groupValues?.get(1) ?: return null
        // Temporaries in different lambdas can share a name: the nearest one above is in scope.
        val declared = (store downTo 0).firstOrNull { "VAR " in lines[it] && " name:$variable " in lines[it] }
        val call = declared?.let { lines.getOrNull(it + 1) } ?: return null
        return APPLIER_CALL_RE.find(call)?.groupValues?.get(1)
    }

    private fun renderIrValue(lines: List<String>): String {
        val head = lines.first().trimStart().removePrefix("ARG value:").trim()
        val body = lines.drop(1)
        if (head.startsWith("STRING_CONCATENATION")) {
            val childIndent = body.firstOrNull()?.let(::indentOf) ?: return "\"\""
            val parts = mutableListOf<String>()
            var i = 0
            while (i < body.size) {
                if (indentOf(body[i]) == childIndent) {
                    val sub = extractBlock(body, i, childIndent)
                    val trimmed = sub.first().trim()
                    val strMatch = CONST_STRING_RE.find(trimmed)
                    val getLocal = GET_LOCAL_RE.find(trimmed)
                    when {
                        strMatch != null -> parts.add(strMatch.groupValues[1])
                        getLocal != null -> parts.add("\${get\$${getLocal.groupValues[1]}()}")
                        else -> parts.add("\${${renderExprNode(sub)}}")
                    }
                    i += sub.size
                } else {
                    i++
                }
            }
            return "\"${parts.joinToString("")}\""
        }
        if (head.startsWith("WHEN ") && head.contains("origin=IF")) {
            val branchIndent = body.firstOrNull { it.trim() == "BRANCH" }?.let(::indentOf) ?: return "/* if */"
            val branches = mutableListOf<List<String>>()
            var i = 0
            while (i < body.size) {
                if (indentOf(body[i]) == branchIndent && body[i].trim() == "BRANCH") {
                    val sub = extractBlock(body, i, branchIndent)
                    branches.add(sub)
                    i += sub.size
                } else {
                    i++
                }
            }
            if (branches.size == 2) {
                val cond = renderBranchPart(branches[0], "if:")
                val thenExpr = renderBranchPart(branches[0], "then:")
                val elseExpr = renderBranchPart(branches[1], "then:")
                return "if ($cond) $thenExpr else $elseExpr"
            }
        }
        return renderExprNode(listOf(head) + body)
    }

    private fun renderBranchPart(branchLines: List<String>, prefix: String): String {
        val idx = branchLines.indexOfFirst { it.trimStart().startsWith(prefix) }
        if (idx < 0) return "/* ? */"
        val indent = indentOf(branchLines[idx])
        val sub = extractBlock(branchLines, idx, indent)
        val firstCleaned = sub.first().trimStart().removePrefix(prefix).trim()
        return renderExprNode(listOf(firstCleaned) + sub.drop(1))
    }

    private fun renderExprNode(lines: List<String>): String {
        val head = lines.first().trim()
        GET_LOCAL_RE.find(head)?.let { return "get\$${it.groupValues[1]}()" }
        CONST_INT_RE.find(head)?.let {
            val raw = it.groupValues[1].toInt()
            // Render ARGB color ints in unsigned hex when they have an opaque alpha byte.
            return if ((raw ushr 24) == 0xFF) {
                "0x${(raw.toLong() and 0xFFFFFFFFL).toString(16).uppercase()}.toInt()"
            } else {
                raw.toString()
            }
        }
        CONST_LONG_RE.find(head)?.let {
            val raw = it.groupValues[1].toLong()
            return if (raw > Int.MAX_VALUE) {
                "0x${raw.toString(16).uppercase()}.toInt()"
            } else {
                "${raw}L"
            }
        }
        CONST_STRING_RE.find(head)?.let { return "\"${it.groupValues[1]}\"" }
        CONST_VAL_GETTER_RE.find(head)?.let { return it.groupValues[1] }
        if (head.startsWith("CALL 'public open fun toInt ()")) {
            val inner = lines.drop(1).firstOrNull { it.trimStart().startsWith("ARG <this>:") }
            if (inner != null) {
                val cleaned = inner.trimStart().removePrefix("ARG <this>:").trim()
                return renderExprNode(listOf(cleaned))
            }
        }
        return head
    }

    private fun resolveNodeTargetPhase(
        targetFq: String,
        applyMethod: String,
        slot: Int,
        applier: String?,
    ): Triple<String, String, String> =
        when {
            targetFq == "crow.ui.node.TextNode" && applyMethod == "apply" && slot == 0 ->
                Triple(
                    "TextNode.setText(value) -> invalidateLayout()",
                    "Layout",
                    "Only this TextNode reshapes and draws; Counter() never re-runs.",
                )
            // The first background in a chain returns the node itself as its handle.
            targetFq == "crow.signals.IntBindable" && applier == "fuseBackground" && slot == 0 ->
                Triple(
                    "LNode.setBackgroundColor(value) -> invalidateDraw()",
                    "Draw only",
                    "Skips measure and layout completely; only the draw pass runs.",
                )
            else ->
                throw GradleException(
                    "Unmapped target ($targetFq.$applyMethod(slot=$slot), set by $applier) in Counter IR."
                )
        }

    private fun renderKotlinLines(
        fields: List<CounterLocalField>,
        branches: List<CounterUpdateBranch>,
    ): List<RenderedLine> {
        val out = mutableListOf<RenderedLine>()
        out += RenderedLine("class Local : LocalGraph() {")
        for (f in fields) {
            out += RenderedLine("    var ${f.name}: ${f.typeSimple}")
        }
        out += RenderedLine("")
        out += RenderedLine("    override fun update(mask: Long) {")
        for ((idx, b) in branches.withIndex()) {
            if (idx > 0) out += RenderedLine("")
            out += RenderedLine("        if (mask and ${b.mask}L != 0L) {", b.signalName)
            out += RenderedLine(
                "            ${b.targetField}?.${b.applyMethod}(${b.slot}, ${b.valueExpr})",
                b.signalName,
            )
            out += RenderedLine("        }", b.signalName)
        }
        out += RenderedLine("    }")
        out += RenderedLine("}")
        return out
    }

    private fun indentOf(line: String): Int {
        var n = 0
        while (n < line.length && line[n] == ' ') n++
        return n
    }

    private fun extractBlock(lines: List<String>, startIdx: Int, baseIndent: Int): List<String> {
        val out = mutableListOf(lines[startIdx])
        var i = startIdx + 1
        while (i < lines.size) {
            val l = lines[i]
            if (l.isNotBlank() && indentOf(l) <= baseIndent) break
            out.add(l)
            i++
        }
        return out
    }

    private fun dedent(lines: List<String>): List<String> {
        val minIndent = lines.filter { it.isNotBlank() }.minOfOrNull(::indentOf) ?: 0
        return lines.map { if (it.length >= minIndent) it.substring(minIndent) else it.trimStart() }
    }

    private fun simpleType(fq: String): String {
        val nullable = fq.endsWith("?")
        val base = fq.removeSuffix("?").substringAfterLast('.')
        return if (nullable) "$base?" else base
    }
}

/**
 * Gradle task that compiles the landing page's `@Ui fun Counter()` snippet with the real
 * `crow-compiler` K2 plugin, dumps its lowered IR via Kotlin's supported
 * `-Xphases-to-dump-before=JvmUpgradeCallableReferences`, and emits the generated TypeScript
 * artifact consumed by the interactive counter island.
 */
public abstract class GenerateSiteCounterArtifactTask : DefaultTask() {
    @get:Classpath public abstract val compilerClasspath: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val crowCompilerPluginJar: RegularFileProperty

    @get:Classpath public abstract val snippetClasspath: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val snippetSourceFile: RegularFileProperty

    @get:OutputDirectory public abstract val workDir: DirectoryProperty

    @get:OutputFile public abstract val outputFile: RegularFileProperty

    @TaskAction
    public fun generate() {
        val sourceFile = snippetSourceFile.get().asFile
        val snippets = SiteSnippetExtractor.extract(sourceFile, sourceFile.name)
        if (snippets.size != 1) {
            throw GradleException(
                "Expected exactly 1 Kotlin snippet in ${sourceFile.name}, found ${snippets.size}."
            )
        }
        val snippet = snippets.single()
        val visibleSource = SiteSnippetExtractor.stripHiddenLines(snippet.rawCode)

        val baseWork = workDir.get().asFile
        if (baseWork.exists()) baseWork.deleteRecursively()
        val srcDir = File(baseWork, "src").apply { mkdirs() }
        val outDir = File(baseWork, "classes").apply { mkdirs() }
        val irDir = File(baseWork, "ir").apply { mkdirs() }

        val ktFile = File(srcDir, "Counter.kt")
        ktFile.writeText("package crow.site.counter\n${snippet.rawCode}\n")

        val cp =
            snippetClasspath.files
                .filter(File::exists)
                .distinctBy { it.canonicalPath }
                .joinToString(File.pathSeparator) { it.absolutePath }

        val args =
            arrayOf(
                "-no-stdlib",
                "-no-reflect",
                "-jvm-target",
                "17",
                "-module-name",
                "crow_site_counter",
                "-opt-in=crow.signals.GeneratedCodeApi",
                "-classpath",
                cp,
                "-d",
                outDir.absolutePath,
                "-Xplugin=${crowCompilerPluginJar.get().asFile.absolutePath}",
                "-Xphases-to-dump-before=JvmUpgradeCallableReferences",
                "-Xdump-directory=${irDir.absolutePath}",
                ktFile.absolutePath,
            )

        val buffer = ByteArrayOutputStream()
        URLClassLoader(
                compilerClasspath.files.map { it.toURI().toURL() }.toTypedArray(),
                ClassLoader.getPlatformClassLoader(),
            )
            .use { cl ->
                val compilerClass = cl.loadClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
                val execMethod =
                    compilerClass.getMethod("exec", PrintStream::class.java, Array<String>::class.java)
                val instance = compilerClass.getDeclaredConstructor().newInstance()
                val exitCode =
                    PrintStream(buffer, true, Charsets.UTF_8).use { ps ->
                        execMethod.invoke(instance, ps, args)
                    }
                if (exitCode.toString() != "OK") {
                    throw GradleException(
                        "Failed to compile Counter.kt with crow-compiler ($exitCode):\n${buffer.toString(Charsets.UTF_8)}"
                    )
                }
            }

        val irFiles =
            irDir.walkTopDown().filter { it.isFile && it.name.endsWith(".ir") }.sortedBy { it.path }.toList()
        if (irFiles.isEmpty()) {
            throw GradleException("K2JVMCompiler produced no .ir dump files in ${irDir.absolutePath}.")
        }
        val parsed = CounterIrParser.parse(irFiles.first().readText())

        val out = outputFile.get().asFile
        out.parentFile.mkdirs()
        out.writeText(renderTypeScriptArtifact(visibleSource, parsed))
        logger.lifecycle(
            "[generateSiteCounterArtifact] Generated ${out.name} (${parsed.branches.size} fused branches from K2 IR dump)."
        )
    }

    private fun renderTypeScriptArtifact(visibleSource: String, parsed: ParsedCounterIr): String {
        val sb = StringBuilder()
        sb.appendLine(
            "// AUTO-GENERATED by `gradle :generateSiteCounterArtifact`."
        )
        sb.appendLine(
            "// Produced by running K2JVMCompiler + crow-compiler on site/src/components/home/counter-snippet.ts"
        )
        sb.appendLine(
            "// with `-Xphases-to-dump-before=JvmUpgradeCallableReferences`. Do not edit by hand."
        )
        sb.appendLine()
        sb.appendLine("export interface CounterArtifactLine {")
        sb.appendLine("  readonly text: string;")
        sb.appendLine("  readonly branchSignal: string | null;")
        sb.appendLine("}")
        sb.appendLine()
        sb.appendLine("export interface CounterArtifactBranch {")
        sb.appendLine("  readonly signalName: string;")
        sb.appendLine("  readonly mask: number;")
        sb.appendLine("  readonly targetField: string;")
        sb.appendLine("  readonly targetType: string;")
        sb.appendLine("  readonly applyMethod: string;")
        sb.appendLine("  readonly slot: number;")
        sb.appendLine("  readonly valueExpr: string;")
        sb.appendLine("  readonly nodePropertySet: string;")
        sb.appendLine("  readonly renderPhase: string;")
        sb.appendLine("  readonly phaseNote: string;")
        sb.appendLine("  readonly rawIrStartLine: number;")
        sb.appendLine("  readonly rawIrEndLine: number;")
        sb.appendLine("}")
        sb.appendLine()
        sb.appendLine("export const COUNTER_ARTIFACT = {")
        sb.appendLine("  compilerPhase: \"K2 + crow-compiler (before JvmUpgradeCallableReferences)\",")
        sb.appendLine("  localClassName: ${jsonStr(parsed.localClassName)},")
        sb.appendLine("  source: ${jsonStr(visibleSource)},")
        sb.appendLine("  renderedKotlinLines: [")
        for (line in parsed.renderedKotlinLines) {
            val sig = line.branchSignal?.let(::jsonStr) ?: "null"
            sb.appendLine("    { text: ${jsonStr(line.text)}, branchSignal: $sig },")
        }
        sb.appendLine("  ] as readonly CounterArtifactLine[],")
        sb.appendLine("  branches: [")
        for (b in parsed.branches) {
            sb.appendLine("    {")
            sb.appendLine("      signalName: ${jsonStr(b.signalName)},")
            sb.appendLine("      mask: ${b.mask},")
            sb.appendLine("      targetField: ${jsonStr(b.targetField)},")
            sb.appendLine("      targetType: ${jsonStr(b.targetTypeSimple)},")
            sb.appendLine("      applyMethod: ${jsonStr(b.applyMethod)},")
            sb.appendLine("      slot: ${b.slot},")
            sb.appendLine("      valueExpr: ${jsonStr(b.valueExpr)},")
            sb.appendLine("      nodePropertySet: ${jsonStr(b.nodePropertySet)},")
            sb.appendLine("      renderPhase: ${jsonStr(b.renderPhase)},")
            sb.appendLine("      phaseNote: ${jsonStr(b.phaseNote)},")
            sb.appendLine("      rawIrStartLine: ${b.rawIrStartLine},")
            sb.appendLine("      rawIrEndLine: ${b.rawIrEndLine},")
            sb.appendLine("    },")
        }
        sb.appendLine("  ] as readonly CounterArtifactBranch[],")
        sb.appendLine("  rawIrUpdateLines: [")
        for (line in parsed.rawIrUpdateLines) {
            sb.appendLine("    ${jsonStr(line)},")
        }
        sb.appendLine("  ] as readonly string[],")
        sb.appendLine("} as const;")
        return sb.toString()
    }

    private fun jsonStr(s: String): String =
        buildString(s.length + 2) {
            append('"')
            for (ch in s) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
            append('"')
        }
}
