package crow.build.android

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/** Parsed entry from `aapt2`'s `R.txt` symbol table. */
public sealed interface RSymbolEntry {
    public val resourceType: String
    public val name: String

    /** Scalar `int <type> <name> <value>` entry. */
    public data class IntScalar(
        override val resourceType: String,
        override val name: String,
        public val value: Int,
    ) : RSymbolEntry

    /** Styleable array `int[] styleable <name> { 0x..., ... }` entry. */
    public data class IntArraySymbol(
        override val resourceType: String,
        override val name: String,
        public val values: IntArray,
    ) : RSymbolEntry {
        override fun equals(other: Any?): Boolean =
            other is IntArraySymbol &&
                resourceType == other.resourceType &&
                name == other.name &&
                values.contentEquals(other.values)

        override fun hashCode(): Int {
            var h = resourceType.hashCode()
            h = 31 * h + name.hashCode()
            h = 31 * h + values.contentHashCode()
            return h
        }
    }
}

/**
 * Emits JVM `R.class` and `R$<type>.class` bytecode directly from `aapt2`'s `R.txt` using ASM
 * (`BUILD.md`), skipping `javac` altogether.
 *
 * Explicitly supports:
 * - Scalar `int` fields (inlined `final` constants for app `R`, or non-inlined `<clinit>` fields
 *   when `nonFinal = true` for unpacked AAR library `R` classes).
 * - `int[]` `styleable` array fields initialized cleanly in `<clinit>`.
 */
public object RClassEmitter {
    /** Parses `aapt2`'s `R.txt` text into typed [RSymbolEntry] items. */
    public fun parseRTxt(text: String): List<RSymbolEntry> {
        val entries = ArrayList<RSymbolEntry>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("int[] ") -> {
                    val rest = line.removePrefix("int[] ").trim()
                    val braceStart = rest.indexOf('{')
                    val braceEnd = rest.lastIndexOf('}')
                    if (braceStart < 0 || braceEnd < braceStart) continue
                    val header = rest.substring(0, braceStart).trim().split(Regex("\\s+"))
                    if (header.size < 2) continue
                    val type = header[0]
                    val name = header[1]
                    val body = rest.substring(braceStart + 1, braceEnd).trim()
                    val ints =
                        if (body.isEmpty()) {
                            IntArray(0)
                        } else {
                            body
                                .split(',')
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                                .map(::parseIntLiteral)
                                .toIntArray()
                        }
                    entries += RSymbolEntry.IntArraySymbol(type, name, ints)
                }
                line.startsWith("int ") -> {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size < 4) continue
                    val type = parts[1]
                    val name = parts[2]
                    val value = parseIntLiteral(parts[3])
                    entries += RSymbolEntry.IntScalar(type, name, value)
                }
            }
        }
        return entries
    }

    /**
     * Generates bytecode for `R.class` and every `R$<type>.class` for [packageName] from [entries].
     * Returns a deterministic map of JVM class entry path (`pkg/R$string.class`) -> `.class` bytes.
     */
    public fun emitClasses(
        packageName: String,
        entries: List<RSymbolEntry>,
        nonFinal: Boolean = false,
    ): Map<String, ByteArray> {
        val pkgInternal = packageName.replace('.', '/')
        val outerInternal = if (pkgInternal.isEmpty()) "R" else "$pkgInternal/R"
        val byType = entries.groupBy { it.resourceType }.toSortedMap()

        val out = LinkedHashMap<String, ByteArray>()

        // 1. Emit outer `R.class`
        val outerCw = ClassWriter(0)
        outerCw.visit(
            Opcodes.V1_8,
            Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER,
            outerInternal,
            null,
            "java/lang/Object",
            null,
        )
        for (typeName in byType.keys) {
            outerCw.visitInnerClass(
                "$outerInternal\$$typeName",
                outerInternal,
                typeName,
                Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
            )
        }
        emitPrivateConstructor(outerCw)
        outerCw.visitEnd()
        out["$outerInternal.class"] = outerCw.toByteArray()

        // 2. Emit each nested `R$<type>.class`
        for ((typeName, symbols) in byType) {
            val innerInternal = "$outerInternal\$$typeName"
            val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
            cw.visit(
                Opcodes.V1_8,
                Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER,
                innerInternal,
                null,
                "java/lang/Object",
                null,
            )
            cw.visitInnerClass(
                innerInternal,
                outerInternal,
                typeName,
                Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
            )
            emitPrivateConstructor(cw)

            val clinitInits = ArrayList<RSymbolEntry>()
            val fieldFlags =
                if (nonFinal) {
                    Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC
                } else {
                    Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL
                }

            // Deduplicate by field name deterministically
            val deduped = LinkedHashMap<String, RSymbolEntry>()
            for (sym in symbols) deduped[sym.name] = sym

            for (sym in deduped.values) {
                when (sym) {
                    is RSymbolEntry.IntScalar -> {
                        if (nonFinal) {
                            cw.visitField(fieldFlags, sym.name, "I", null, null).visitEnd()
                            clinitInits += sym
                        } else {
                            cw.visitField(fieldFlags, sym.name, "I", null, sym.value).visitEnd()
                        }
                    }
                    is RSymbolEntry.IntArraySymbol -> {
                        cw.visitField(fieldFlags, sym.name, "[I", null, null).visitEnd()
                        clinitInits += sym
                    }
                }
            }

            if (clinitInits.isNotEmpty()) {
                val mv = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
                mv.visitCode()
                for (sym in clinitInits) {
                    when (sym) {
                        is RSymbolEntry.IntScalar -> {
                            pushInt(mv, sym.value)
                            mv.visitFieldInsn(Opcodes.PUTSTATIC, innerInternal, sym.name, "I")
                        }
                        is RSymbolEntry.IntArraySymbol -> {
                            pushInt(mv, sym.values.size)
                            mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT)
                            for ((idx, v) in sym.values.withIndex()) {
                                mv.visitInsn(Opcodes.DUP)
                                pushInt(mv, idx)
                                pushInt(mv, v)
                                mv.visitInsn(Opcodes.IASTORE)
                            }
                            mv.visitFieldInsn(Opcodes.PUTSTATIC, innerInternal, sym.name, "[I")
                        }
                    }
                }
                mv.visitInsn(Opcodes.RETURN)
                mv.visitMaxs(0, 0)
                mv.visitEnd()
            }

            cw.visitEnd()
            out["$innerInternal.class"] = cw.toByteArray()
        }

        return out
    }

    /**
     * Packages app `R` classes (and optional non-final library `R` classes from unpacked AARs) into
     * [outputJar].
     */
    public fun emitJar(
        appPackage: String,
        appRTxt: File,
        outputJar: File,
        libraryPackagesAndRTxt: List<Pair<String, File>> = emptyList(),
    ): File {
        val appEntries = if (appRTxt.isFile) parseRTxt(appRTxt.readText()) else emptyList()
        val appSymbolByKey = appEntries.associateBy { "${it.resourceType}:${it.name}" }
        val allClasses = LinkedHashMap<String, ByteArray>()

        allClasses.putAll(emitClasses(appPackage, appEntries, nonFinal = false))

        // Merge entries per library package before emitting so multiple AARs sharing a package
        // never overwrite each other's R / R$<type> classes.
        val entriesByLibPkg = LinkedHashMap<String, MutableList<RSymbolEntry>>()
        for ((libPkg, libRTxt) in libraryPackagesAndRTxt) {
            if (libPkg.isBlank() || libPkg == appPackage || !libRTxt.isFile) continue
            val bucket = entriesByLibPkg.getOrPut(libPkg) { ArrayList() }
            for (entry in parseRTxt(libRTxt.readText())) {
                // Rebind library R symbol IDs to final linked values from the app's R.txt when
                // present.
                bucket += appSymbolByKey["${entry.resourceType}:${entry.name}"] ?: entry
            }
        }
        for ((libPkg, mergedEntries) in entriesByLibPkg) {
            allClasses.putAll(emitClasses(libPkg, mergedEntries, nonFinal = true))
        }

        outputJar.parentFile?.mkdirs()
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputJar))).use { zos ->
            for (path in allClasses.keys.sorted()) {
                val entry = ZipEntry(path).apply { time = 0L }
                zos.putNextEntry(entry)
                zos.write(allClasses.getValue(path))
                zos.closeEntry()
            }
        }
        return outputJar
    }

    private fun emitPrivateConstructor(cw: ClassWriter) {
        val mv = cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null)
        mv.visitCode()
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(1, 1)
        mv.visitEnd()
    }

    private fun pushInt(mv: org.objectweb.asm.MethodVisitor, value: Int) {
        when (value) {
            -1 -> mv.visitInsn(Opcodes.ICONST_M1)
            0 -> mv.visitInsn(Opcodes.ICONST_0)
            1 -> mv.visitInsn(Opcodes.ICONST_1)
            2 -> mv.visitInsn(Opcodes.ICONST_2)
            3 -> mv.visitInsn(Opcodes.ICONST_3)
            4 -> mv.visitInsn(Opcodes.ICONST_4)
            5 -> mv.visitInsn(Opcodes.ICONST_5)
            in Byte.MIN_VALUE..Byte.MAX_VALUE -> mv.visitIntInsn(Opcodes.BIPUSH, value)
            in Short.MIN_VALUE..Short.MAX_VALUE -> mv.visitIntInsn(Opcodes.SIPUSH, value)
            else -> mv.visitLdcInsn(value)
        }
    }

    private fun parseIntLiteral(raw: String): Int {
        val clean = raw.trim()
        return if (clean.startsWith("0x") || clean.startsWith("0X")) {
            java.lang.Long.parseUnsignedLong(clean.substring(2), 16).toInt()
        } else {
            clean.toLong().toInt()
        }
    }
}
