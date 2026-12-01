// Packs Material Symbols' variable fonts into an app, subset to the symbols it uses.
//
// Apply in an Android app module: `apply(from =
// rootProject.file("gradle/symbol-fonts.gradle.kts"))`.
// For each Android variant, the task runs after Kotlin and Java compilation, scans the compiled
// bytecode of the app and its runtime classpath (project modules, external JARs and AARs'
// classes.jar) with ASM for calls to the generated getters of `Symbols.Rounded`, `Symbols.Outlined`
// and `Symbols.Sharp` as well as `@KeepSymbols` annotations and `symbolFonts { keep(...) }` rules,
// and writes `crow-symbols/<style>.ttf` into the variant's generated assets with every variation
// axis intact (fill, weight, grade, optical size). Without the fonts (see
// :crow-symbols:downloadSymbolFonts) it writes nothing and symbols draw from their vectors.
//
// The subsetter is self-contained (no fontTools): unused glyphs and their variations are emptied
// while glyph IDs stay stable (so cmap, hmtx and HVAR stay valid as they are), the ligature table
// (GSUB) and glyph names (post) are dropped, and the checksums are recomputed.

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

buildscript {
    repositories {
        mavenCentral()
    }
    dependencies {
        classpath("org.ow2.asm:asm:9.11.1")
    }
}

/** Extension for keeping dynamically chosen Material Symbols glyphs in subsetted variable fonts. */
abstract class SymbolFontsExtension {
    /** Entries encoded as `"<style>:<name>"` so the property stays configuration-cache friendly. */
    abstract val keptSymbols: ListProperty<String>

    /**
     * Keeps [names] (Material Symbols snake_case names like `"home"` or generated Kotlin property
     * names like `"Home"`) in [style] (`"rounded"`, `"outlined"`, or `"sharp"`).
     */
    fun keep(style: String, vararg names: String) {
        val normalized = style.lowercase()
        require(normalized == "rounded" || normalized == "outlined" || normalized == "sharp") {
            "Unknown symbol style '$style'; expected rounded, outlined, or sharp"
        }
        for (name in names) {
            keptSymbols.add("$normalized:$name")
        }
    }
}

/**
 * Scans compiled JVM bytecode (`.class` files, directories, JARs, and AARs' `classes.jar`) with ASM
 * to find every Material Symbols getter call and `@KeepSymbols` declaration.
 */
object SymbolBytecodeScanner {
    private const val KEEP_ANNOTATION_DESC = "Lcrow/symbols/KeepSymbols;"
    private const val KEEP_CONTAINER_DESC = "Lcrow/symbols/KeepSymbols\$Container;"
    private const val STYLE_ENUM_DESC = "Lcrow/symbols/Symbols\$Style;"

    private val DESCRIPTOR_TO_STYLE =
        mapOf(
            "(Lcrow/symbols/Symbols\$Rounded;)Lcrow/ui/VectorSymbol;" to "rounded",
            "(Lcrow/symbols/Symbols\$Outlined;)Lcrow/ui/VectorSymbol;" to "outlined",
            "(Lcrow/symbols/Symbols\$Sharp;)Lcrow/ui/VectorSymbol;" to "sharp",
        )

    class CodepointIndex(
        private val byId: Map<String, Int>,
        private val byRaw: Map<String, Int>,
    ) {
        fun resolve(name: String): Int? = byId[name] ?: byRaw[name] ?: byRaw[name.lowercase()]

        companion object {
            fun fromFile(file: File): CodepointIndex {
                val byId = HashMap<String, Int>()
                val byRaw = HashMap<String, Int>()
                file
                    .readLines()
                    .filter { it.isNotBlank() }
                    .forEach { line ->
                        val (raw, hex) = line.trim().split(' ')
                        val cp = hex.toInt(16)
                        byRaw.putIfAbsent(raw, cp)
                        var id =
                            raw.split('_').joinToString("") { p ->
                                p.replaceFirstChar { it.uppercaseChar() }
                            }
                        if (id.first().isDigit()) id = "_$id"
                        byId.putIfAbsent(id, cp)
                    }
                return CodepointIndex(byId, byRaw)
            }
        }
    }

    /**
     * Scans [inputs] and [extraKeeps] (encoded as `"<style>:<name>"`), returning a map from
     * lowercase style name (`"rounded"`, `"outlined"`, `"sharp"`) to the sorted set of codepoints
     * to retain in that style's variable font.
     */
    fun scan(
        inputs: Iterable<File>,
        index: CodepointIndex,
        extraKeeps: List<String> = emptyList(),
        warn: (String) -> Unit = {},
    ): Map<String, Set<Int>> {
        val used = LinkedHashMap<String, MutableSet<Int>>()
        fun addSymbol(style: String, name: String, source: String) {
            val cp = index.resolve(name)
            if (cp == null) {
                warn("crow-symbols: unknown symbol '$name' for style '$style' ($source)")
                return
            }
            used.getOrPut(style) { java.util.TreeSet() } += cp
        }

        val collector = Collector { style, name, source -> addSymbol(style, name, source) }
        for (input in inputs) {
            if (!input.exists()) continue
            when {
                input.isDirectory -> {
                    input
                        .walkTopDown()
                        .filter { it.isFile && it.extension == "class" }
                        .forEach { file -> collector.scanClassBytes(file.readBytes()) }
                }
                input.extension == "class" -> collector.scanClassBytes(input.readBytes())
                input.extension == "jar" || input.extension == "zip" -> scanJar(input, collector)
                input.extension == "aar" -> scanAar(input, collector)
            }
        }

        for (entry in extraKeeps) {
            val colon = entry.indexOf(':')
            if (colon <= 0 || colon == entry.lastIndex) {
                warn("crow-symbols: ignoring malformed keep entry '$entry'")
                continue
            }
            val style = entry.substring(0, colon).lowercase()
            val name = entry.substring(colon + 1)
            addSymbol(style, name, "symbolFonts.keep")
        }
        return used
    }

    private fun scanJar(jar: File, collector: Collector) {
        ZipFile(jar).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory || !entry.name.endsWith(".class")) continue
                if (isSkippedClassPath(entry.name)) continue
                zip.getInputStream(entry).use { stream ->
                    collector.scanClassBytes(stream.readBytes())
                }
            }
        }
    }

    private fun scanAar(aar: File, collector: Collector) {
        ZipFile(aar).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                if (
                    entry.name == "classes.jar" ||
                        (entry.name.startsWith("libs/") && entry.name.endsWith(".jar"))
                ) {
                    zip.getInputStream(entry).use { raw ->
                        ZipInputStream(raw).use { inner ->
                            var innerEntry = inner.nextEntry
                            while (innerEntry != null) {
                                if (
                                    !innerEntry.isDirectory &&
                                        innerEntry.name.endsWith(".class") &&
                                        !isSkippedClassPath(innerEntry.name)
                                ) {
                                    collector.scanClassBytes(inner.readBytes())
                                }
                                innerEntry = inner.nextEntry
                            }
                        }
                    }
                }
            }
        }
    }

    private fun isSkippedClassPath(entryName: String): Boolean =
        entryName.startsWith("META-INF/") ||
            entryName.startsWith("crow/symbols/rounded/") ||
            entryName.startsWith("crow/symbols/outlined/") ||
            entryName.startsWith("crow/symbols/sharp/")

    private class Collector(
        private val onFound: (style: String, name: String, source: String) -> Unit
    ) {
        fun scanClassBytes(bytes: ByteArray) {
            val reader = ClassReader(bytes)
            val className = reader.className
            val skipBodies = isSkippedClassPath(className)
            reader.accept(
                object : ClassVisitor(Opcodes.ASM9) {
                    override fun visitAnnotation(
                        descriptor: String?,
                        visible: Boolean,
                    ): AnnotationVisitor? =
                        when (descriptor) {
                            KEEP_ANNOTATION_DESC -> keepAnnotationVisitor(className)
                            KEEP_CONTAINER_DESC ->
                                object : AnnotationVisitor(Opcodes.ASM9) {
                                    override fun visitArray(name: String?): AnnotationVisitor? {
                                        if (name != "value") return null
                                        return object : AnnotationVisitor(Opcodes.ASM9) {
                                            override fun visitAnnotation(
                                                name: String?,
                                                descriptor: String?,
                                            ): AnnotationVisitor? =
                                                if (descriptor == KEEP_ANNOTATION_DESC)
                                                    keepAnnotationVisitor(className)
                                                else null
                                        }
                                    }
                                }
                            else -> null
                        }

                    override fun visitMethod(
                        access: Int,
                        name: String?,
                        descriptor: String?,
                        signature: String?,
                        exceptions: Array<out String>?,
                    ): MethodVisitor? {
                        if (skipBodies) return null
                        return object : MethodVisitor(Opcodes.ASM9) {
                            override fun visitMethodInsn(
                                opcode: Int,
                                owner: String,
                                name: String,
                                descriptor: String,
                                isInterface: Boolean,
                            ) {
                                if (opcode == Opcodes.INVOKESTATIC) {
                                    recordCall(owner, name, descriptor, className)
                                }
                            }

                            override fun visitInvokeDynamicInsn(
                                name: String?,
                                descriptor: String?,
                                bootstrapMethodHandle: Handle?,
                                vararg bootstrapMethodArguments: Any?,
                            ) {
                                for (arg in bootstrapMethodArguments) {
                                    if (arg is Handle && arg.tag == Opcodes.H_INVOKESTATIC) {
                                        recordCall(arg.owner, arg.name, arg.desc, className)
                                    }
                                }
                            }
                        }
                    }
                },
                ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
            )
        }

        private fun keepAnnotationVisitor(className: String): AnnotationVisitor {
            var style: String? = null
            val names = ArrayList<String>()
            return object : AnnotationVisitor(Opcodes.ASM9) {
                override fun visitEnum(name: String?, descriptor: String?, value: String?) {
                    if (name == "style" && descriptor == STYLE_ENUM_DESC && value != null) {
                        style = value.lowercase()
                    }
                }

                override fun visitArray(name: String?): AnnotationVisitor? {
                    if (name != "names") return null
                    return object : AnnotationVisitor(Opcodes.ASM9) {
                        override fun visit(name: String?, value: Any?) {
                            if (value is String) names += value
                        }
                    }
                }

                override fun visitEnd() {
                    val s = style ?: return
                    for (n in names) onFound(s, n, "@KeepSymbols on $className")
                }
            }
        }

        private fun recordCall(owner: String, name: String, descriptor: String, caller: String) {
            if (!name.startsWith("get") || name.length <= 3) return
            val style = DESCRIPTOR_TO_STYLE[descriptor] ?: return
            if (!owner.startsWith("crow/symbols/$style/")) return
            onFound(style, name.substring(3), caller)
        }
    }
}

abstract class SubsetSymbolFonts : DefaultTask() {
    @get:InputFiles @get:Classpath abstract val classpath: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val fonts: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val codepoints: RegularFileProperty

    @get:Input abstract val keptSymbols: ListProperty<String>

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val dir = File(out, "crow-symbols").apply { mkdirs() }
        val index = SymbolBytecodeScanner.CodepointIndex.fromFile(codepoints.get().asFile)
        val used =
            SymbolBytecodeScanner.scan(
                inputs = classpath.files,
                index = index,
                extraKeeps = keptSymbols.getOrElse(emptyList()),
                warn = { msg -> logger.warn(msg) },
            )
        for ((style, cps) in used) {
            val font = fonts.files.firstOrNull { it.name == "$style.ttf" && it.isFile }
            if (font == null) {
                logger.warn(
                    "crow-symbols: $style.ttf is missing (run :crow-symbols:downloadSymbolFonts); ${cps.size} symbols will draw from vectors"
                )
                continue
            }
            val bytes = FontSubsetter.subset(font.readBytes(), cps)
            File(dir, "$style.ttf").writeBytes(bytes)
            logger.lifecycle(
                "crow-symbols: $style.ttf subset to ${cps.size} symbols, ${bytes.size / 1024} KB (from ${font.length() / 1024} KB)"
            )
        }
    }
}

/** Subsets a TrueType variable font to the glyphs of some codepoints, keeping glyph IDs. */
object FontSubsetter {
    private class Table(val tag: String, var data: ByteArray)

    fun subset(font: ByteArray, codepoints: Set<Int>): ByteArray {
        val bb = ByteBuffer.wrap(font)
        val numTables = bb.getShort(4).toInt() and 0xFFFF
        val dir = LinkedHashMap<String, Pair<Int, Int>>()
        for (i in 0 until numTables) {
            val p = 12 + 16 * i
            val tag = String(font, p, 4, Charsets.US_ASCII)
            dir[tag] = bb.getInt(p + 8) to bb.getInt(p + 12)
        }
        fun table(tag: String): ByteArray {
            val (off, len) = dir[tag] ?: error("The font has no '$tag' table")
            return font.copyOfRange(off, off + len)
        }
        val head = table("head")
        val maxp = ByteBuffer.wrap(table("maxp"))
        val numGlyphs = maxp.getShort(4).toInt() and 0xFFFF
        val longLoca = ByteBuffer.wrap(head).getShort(50).toInt() == 1
        val loca = ByteBuffer.wrap(table("loca"))
        fun glyphOffset(g: Int): Int =
            if (longLoca) loca.getInt(4 * g) else (loca.getShort(2 * g).toInt() and 0xFFFF) * 2
        val glyf = table("glyf")

        // The glyphs to keep: .notdef, each codepoint's glyph, and their components.
        val keep = java.util.TreeSet<Int>()
        keep += 0
        val cmap = cmapLookup(table("cmap"))
        for (cp in codepoints) cmap(cp)?.let { keep += it }
        val pending = ArrayDeque(keep)
        val gb = ByteBuffer.wrap(glyf)
        while (pending.isNotEmpty()) {
            val g = pending.removeFirst()
            val start = glyphOffset(g)
            if (glyphOffset(g + 1) <= start || gb.getShort(start) >= 0) continue
            var p = start + 10
            while (true) {
                val flags = gb.getShort(p).toInt() and 0xFFFF
                val component = gb.getShort(p + 2).toInt() and 0xFFFF
                if (keep.add(component)) pending += component
                p +=
                    4 +
                        (if (flags and 0x1 != 0) 4 else 2) +
                        when {
                            flags and 0x8 != 0 -> 2
                            flags and 0x40 != 0 -> 4
                            flags and 0x80 != 0 -> 8
                            else -> 0
                        }
                if (flags and 0x20 == 0) break
            }
        }

        // glyf and loca: kept glyphs as they are, the rest empty; long offsets.
        val newGlyf = ByteArrayOutputStream()
        val newLoca = ByteBuffer.allocate(4 * (numGlyphs + 1))
        for (g in 0 until numGlyphs) {
            newLoca.putInt(newGlyf.size())
            if (g in keep) {
                val s = glyphOffset(g)
                val e = glyphOffset(g + 1)
                newGlyf.write(glyf, s, e - s)
                while (newGlyf.size() % 4 != 0) newGlyf.write(0)
            }
        }
        newLoca.putInt(newGlyf.size())
        ByteBuffer.wrap(head).putShort(50, 1) // indexToLocFormat: long

        // gvar: the kept glyphs' variation data, long offsets.
        val gvar = table("gvar")
        val gv = ByteBuffer.wrap(gvar)
        val axisCount = gv.getShort(4).toInt() and 0xFFFF
        val sharedTupleCount = gv.getShort(6).toInt() and 0xFFFF
        val sharedTuplesOffset = gv.getInt(8)
        val glyphCount = gv.getShort(12).toInt() and 0xFFFF
        val gvFlags = gv.getShort(14).toInt() and 0xFFFF
        val dataOffset = gv.getInt(16)
        fun varOffset(g: Int): Int =
            if (gvFlags and 1 != 0) gv.getInt(20 + 4 * g)
            else (gv.getShort(20 + 2 * g).toInt() and 0xFFFF) * 2
        val shared =
            gvar.copyOfRange(
                sharedTuplesOffset,
                sharedTuplesOffset + sharedTupleCount * axisCount * 2,
            )
        val varData = ByteArrayOutputStream()
        val newOffsets = IntArray(glyphCount + 1)
        for (g in 0 until glyphCount) {
            newOffsets[g] = varData.size()
            if (g in keep) {
                val s = dataOffset + varOffset(g)
                val e = dataOffset + varOffset(g + 1)
                varData.write(gvar, s, e - s)
                while (varData.size() % 2 != 0) varData.write(0)
            }
        }
        newOffsets[glyphCount] = varData.size()
        val newSharedOffset = 20 + 4 * (glyphCount + 1)
        val newDataOffset = (newSharedOffset + shared.size + 3) / 4 * 4
        val newGvar = ByteBuffer.allocate(newDataOffset + varData.size())
        newGvar.put(gvar, 0, 20)
        newGvar.putInt(8, newSharedOffset)
        newGvar.putShort(14, (gvFlags or 1).toShort())
        newGvar.putInt(16, newDataOffset)
        newGvar.position(20)
        for (o in newOffsets) newGvar.putInt(o)
        newGvar.put(shared)
        newGvar.position(newDataOffset)
        newGvar.put(varData.toByteArray())

        // post: version 3, no glyph names.
        val post = table("post").copyOf(32)
        ByteBuffer.wrap(post).putInt(0, 0x00030000)

        val tables = ArrayList<Table>()
        for (tag in dir.keys.sorted()) {
            when (tag) {
                "GSUB",
                "DSIG" ->
                    continue // ligatures (we address glyphs by codepoint); a signature the subset
                             // would break
                "glyf" -> tables += Table(tag, newGlyf.toByteArray())
                "loca" -> tables += Table(tag, newLoca.array())
                "gvar" -> tables += Table(tag, newGvar.array())
                "post" -> tables += Table(tag, post)
                "head" -> tables += Table(tag, head)
                else -> tables += Table(tag, table(tag))
            }
        }
        return assemble(ByteBuffer.wrap(font).getInt(0), tables)
    }

    /** A codepoint -> glyph lookup from the font's Unicode cmap (format 12, or format 4). */
    private fun cmapLookup(cmap: ByteArray): (Int) -> Int? {
        val bb = ByteBuffer.wrap(cmap)
        val count = bb.getShort(2).toInt() and 0xFFFF
        var f4 = -1
        for (i in 0 until count) {
            val platform = bb.getShort(4 + 8 * i).toInt()
            val encoding = bb.getShort(6 + 8 * i).toInt()
            val off = bb.getInt(8 + 8 * i)
            val format = bb.getShort(off).toInt() and 0xFFFF
            if (format == 12 && (platform == 3 && encoding == 10 || platform == 0)) {
                val groups = bb.getInt(off + 12)
                return { cp ->
                    var found: Int? = null
                    for (g in 0 until groups) {
                        val p = off + 16 + 12 * g
                        val start = bb.getInt(p)
                        val end = bb.getInt(p + 4)
                        if (cp in start..end) {
                            found = bb.getInt(p + 8) + (cp - start)
                            break
                        }
                    }
                    found
                }
            }
            if (format == 4 && f4 < 0) f4 = off
        }
        require(f4 >= 0) { "No Unicode cmap in the font" }
        val segX2 = bb.getShort(f4 + 6).toInt() and 0xFFFF
        val ends = f4 + 14
        val starts = ends + segX2 + 2
        val deltas = starts + segX2
        val ranges = deltas + segX2
        return { cp ->
            var found: Int? = null
            if (cp <= 0xFFFF)
                for (s in 0 until segX2 / 2) {
                    val end = bb.getShort(ends + 2 * s).toInt() and 0xFFFF
                    if (cp > end) continue
                    val start = bb.getShort(starts + 2 * s).toInt() and 0xFFFF
                    if (cp < start) break
                    val delta = bb.getShort(deltas + 2 * s).toInt()
                    val rangeOffset = bb.getShort(ranges + 2 * s).toInt() and 0xFFFF
                    found =
                        if (rangeOffset == 0) (cp + delta) and 0xFFFF
                        else {
                            val g =
                                bb.getShort(ranges + 2 * s + rangeOffset + 2 * (cp - start))
                                    .toInt() and 0xFFFF
                            if (g == 0) 0 else (g + delta) and 0xFFFF
                        }
                    break
                }
            found?.takeIf { it != 0 }
        }
    }

    /** Writes an sfnt from [tables] (sorted by tag), with table checksums and head's adjustment. */
    private fun assemble(sfntVersion: Int, tables: List<Table>): ByteArray {
        val n = tables.size
        var pow = 1
        var log = 0
        while (pow * 2 <= n) {
            pow *= 2
            log++
        }
        val headerSize = 12 + 16 * n
        val offsets = IntArray(n)
        var pos = headerSize
        for (i in 0 until n) {
            offsets[i] = pos
            pos += (tables[i].data.size + 3) / 4 * 4
        }
        val out = ByteBuffer.allocate(pos)
        out.putInt(sfntVersion)
        out.putShort(n.toShort())
        out.putShort((pow * 16).toShort())
        out.putShort(log.toShort())
        out.putShort((n * 16 - pow * 16).toShort())
        val headIndex = tables.indexOfFirst { it.tag == "head" }
        if (headIndex >= 0)
            ByteBuffer.wrap(tables[headIndex].data).putInt(8, 0) // checkSumAdjustment, set below
        for (i in 0 until n) {
            val t = tables[i]
            out.put(t.tag.toByteArray(Charsets.US_ASCII))
            out.putInt(checksum(t.data))
            out.putInt(offsets[i])
            out.putInt(t.data.size)
        }
        for (i in 0 until n) {
            out.position(offsets[i])
            out.put(tables[i].data)
        }
        val bytes = out.array()
        if (headIndex >= 0) {
            val adjustment = (0xB1B0AFBAL - (checksum(bytes).toLong() and 0xFFFFFFFFL)).toInt()
            ByteBuffer.wrap(bytes).putInt(offsets[headIndex] + 8, adjustment)
        }
        return bytes
    }

    private fun checksum(data: ByteArray): Int {
        var sum = 0L
        val padded = if (data.size % 4 == 0) data else data.copyOf((data.size + 3) / 4 * 4)
        val bb = ByteBuffer.wrap(padded)
        while (bb.hasRemaining()) sum += bb.getInt().toLong() and 0xFFFFFFFFL
        return sum.toInt()
    }
}

/**
 * Scans compiled bytecode with [SymbolBytecodeScanner] and writes one `<style> <hex>` line per
 * discovered codepoint to [outputFile]. Used by `:crow-symbols` tests to verify the scanner without
 * requiring the downloaded `.ttf` fonts or adding ASM to module classpaths.
 */
abstract class ScanSymbolBytecode : DefaultTask() {
    @get:InputFiles @get:Classpath abstract val classpath: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val codepoints: RegularFileProperty

    @get:Input abstract val keptSymbols: ListProperty<String>

    @get:OutputFile abstract val outputFile: RegularFileProperty

    @TaskAction
    fun run() {
        val index = SymbolBytecodeScanner.CodepointIndex.fromFile(codepoints.get().asFile)
        val used =
            SymbolBytecodeScanner.scan(
                inputs = classpath.files,
                index = index,
                extraKeeps = keptSymbols.getOrElse(emptyList()),
                warn = { msg -> logger.warn(msg) },
            )
        val out = outputFile.get().asFile
        out.parentFile.mkdirs()
        val lines = buildList {
            for ((style, cps) in used.toSortedMap()) {
                for (cp in cps.sorted()) {
                    add("$style ${cp.toString(16)}")
                }
            }
        }
        out.writeText(lines.joinToString("\n") + if (lines.isEmpty()) "" else "\n")
    }
}

// Expose the task class so `:crow-symbols` can register a scanner verification task without
// leaking ASM onto any module's compile or test classpath.
extensions.extraProperties["scanSymbolBytecodeTaskClass"] = ScanSymbolBytecode::class.java

plugins.withId("com.android.application") {
    val symbolFontsExt = extensions.create("symbolFonts", SymbolFontsExtension::class.java)
    // Script plugins don't see AGP's types: wire per-variant subset tasks through androidComponents
    // reflectively so every variant scans its own compiled classes + runtime classpath and feeds
    // its generated assets directory into merge<Variant>Assets cleanly under configuration cache.
    val androidComponents = extensions.getByName("androidComponents")
    val selector = androidComponents.javaClass.getMethod("selector").invoke(androidComponents)
    val allSelector = selector.javaClass.getMethod("all").invoke(selector)
    val onVariants =
        androidComponents.javaClass.methods.first {
            it.name == "onVariants" &&
                it.parameterCount == 2 &&
                it.parameterTypes[1] == Action::class.java
        }
    val fontsDir = rootProject.file("crow-symbols/fonts")
    val codepointsFile = rootProject.file("crow-symbols/data/codepoints.txt")
    onVariants.invoke(
        androidComponents,
        allSelector,
        Action<Any> {
            val variant = this
            val variantName = variant.javaClass.getMethod("getName").invoke(variant) as String
            val cap = variantName.replaceFirstChar { it.uppercaseChar() }
            val taskProvider =
                tasks.register<SubsetSymbolFonts>("subset${cap}SymbolFonts") {
                    group = "build"
                    description =
                        "Packs Material Symbols' variable fonts subset to the symbols used by $variantName"
                    val runtimeClasses =
                        configurations.named("${variantName}RuntimeClasspath").map { conf ->
                            conf.incoming
                                .artifactView {
                                    attributes.attribute(
                                        Attribute.of("artifactType", String::class.java),
                                        "android-classes-jar",
                                    )
                                }
                                .files
                        }
                    classpath.from(runtimeClasses)
                    classpath.from(
                        tasks.matching {
                            it.name == "compile${cap}Kotlin" ||
                                it.name == "compile${cap}JavaWithJavac"
                        }
                    )
                    fonts.from(fileTree(fontsDir) { include("*.ttf") })
                    codepoints.set(codepointsFile)
                    keptSymbols.set(symbolFontsExt.keptSymbols)
                    outputDir.set(layout.buildDirectory.dir("generated/symbolFonts/$variantName"))
                }
            val sources = variant.javaClass.getMethod("getSources").invoke(variant)
            val assets = sources.javaClass.getMethod("getAssets").invoke(sources)
            if (assets != null) {
                val addGenerated =
                    assets.javaClass.methods.first {
                        it.name == "addGeneratedSourceDirectory" && it.parameterCount == 2
                    }
                addGenerated.invoke(assets, taskProvider, { t: SubsetSymbolFonts -> t.outputDir })
            }
        },
    )
}
