package crow.live

import java.security.MessageDigest
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * Metadata extracted from a single JVM `.class` bytecode buffer by [BytecodeDiffer].
 *
 * @property normalizedHash SHA-256 hex digest of the class bytecode with debug attributes
 *   (`LineNumberTable`, `LocalVariableTable`, `SourceFile`, `SourceDebugExtension`) stripped so
 *   comment/whitespace edits produce identical hashes.
 * @property sourceFile Simple source filename recorded in the `SourceFile` attribute, if present.
 * @property hotComponentKeys `@HotComponent(key = ...)` keys discovered on static `$hotBody`
 *   methods.
 * @property referencedClasses Binary names of the other classes this one refers to anywhere in its
 *   constant pool (calls, fields, descriptors, signatures, annotations, Kotlin metadata). Hot
 *   reload uses it to find the code that still links to an edited class; it may include names that
 *   aren't classes, never misses one.
 * @property inlinedFrom Binary names of the classes whose `inline` functions were copied into this
 *   one, from Kotlin's SMAP: an edit to them doesn't reach this class until it's recompiled.
 * @property inlinedFunctions Names of the `inline` functions copied into this class (Kotlin marks
 *   each copy with a `$i$f$<name>` local).
 * @property methodHashes A hash of each method's code without debug info, by name: which methods an
 *   edit changed.
 * @property holdsState Whether objects of this class, or the class itself, carry state: an instance
 *   field, a non-final static field, or a static field holding an object. A reloaded copy of such a
 *   class can't take over from the old one (the running app keeps its objects), so an edit to it
 *   restarts the app. Constants, Kotlin's `INSTANCE` / `Companion`, and compiler fields (`$...`)
 *   don't count.
 * @property constants This class's compile-time constants (`const val`, static final fields with a
 *   `ConstantValue`), by field name. Callers hold copies, so a changed value doesn't reach them
 *   either.
 * @property literalTables Where each component's replaceable literals are in the source, by
 *   component key. Not part of the hashes.
 */
public data class ClassBytecodeInfo(
    public val normalizedHash: String,
    public val sourceFile: String?,
    public val hotComponentKeys: List<String>,
    public val referencedClasses: Set<String> = emptySet(),
    public val inlinedFrom: Set<String> = emptySet(),
    public val inlinedFunctions: Set<String> = emptySet(),
    public val methodHashes: Map<String, String> = emptyMap(),
    public val constants: Map<String, Any> = emptyMap(),
    public val holdsState: Boolean = false,
    public val literalTables: Map<String, LiteralTable> = emptyMap(),
)

/**
 * A component's `@HotLiteralTable`.
 *
 * @property source SHA-256 of the text it was compiled from, in hex.
 * @property entries One per replaceable literal: `<ordinal>:<source offset>:<kind>:<value>`.
 */
public data class LiteralTable(public val source: String, public val entries: List<String>)

/**
 * Pure-JVM ASM bytecode analyzer for Tier-2 incremental hot reload.
 *
 * Normalizes compiled `.class` files by stripping non-semantic debug attributes (line numbers,
 * local variable tables, and source debug extensions) before computing SHA-256 hashes, and extracts
 * `@HotComponent` keys emitted by `crow-compiler` (`hotReload=true`).
 */
public object BytecodeDiffer {
    private const val HOT_COMPONENT_DESCRIPTOR: String = "Lcrow/runtime/HotComponent;"
    private const val LITERAL_TABLE_DESCRIPTOR: String = "Lcrow/runtime/HotLiteralTable;"
    private const val SOURCE_DEBUG_EXTENSION_ANN: String =
        "Lkotlin/jvm/internal/SourceDebugExtension;"

    /**
     * Inspects [bytecode] in a single ASM pass, returning its normalized SHA-256 hash, original
     * `SourceFile` name, and any `@HotComponent` keys declared on its methods.
     */
    public fun inspect(bytecode: ByteArray): ClassBytecodeInfo {
        var sourceFile: String? = null
        val hotKeys = ArrayList<String>()
        val literalTables = LinkedHashMap<String, LiteralTable>()
        val constants = LinkedHashMap<String, Any>()
        var holdsState = false

        // Pass 1: capture SourceFile and @HotComponent keys without expanding code frames.
        val metaReader = ClassReader(bytecode)
        metaReader.accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitSource(source: String?, debug: String?) {
                    sourceFile = source
                }

                override fun visitField(
                    access: Int,
                    name: String,
                    descriptor: String?,
                    signature: String?,
                    value: Any?,
                ): org.objectweb.asm.FieldVisitor? {
                    val static = access and Opcodes.ACC_STATIC != 0
                    // A private constant is only read by its own file, which is recompiled with it.
                    val shared = access and Opcodes.ACC_PRIVATE == 0
                    if (value != null && shared && static) constants[name] = value
                    val compilerField =
                        access and Opcodes.ACC_SYNTHETIC != 0 ||
                            name.startsWith('$') ||
                            (static && (name == "INSTANCE" || name == "Companion"))
                    val constant = static && access and Opcodes.ACC_FINAL != 0 && value != null
                    if (!compilerField && !constant) holdsState = true
                    return null
                }

                override fun visitMethod(
                    access: Int,
                    name: String?,
                    descriptor: String?,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor =
                    object : MethodVisitor(Opcodes.ASM9) {
                        private var key: String? = null
                        private var source = ""
                        private val entries = ArrayList<String>()

                        override fun visitAnnotation(
                            desc: String?,
                            visible: Boolean,
                        ): AnnotationVisitor? =
                            when (desc) {
                                HOT_COMPONENT_DESCRIPTOR ->
                                    object : AnnotationVisitor(Opcodes.ASM9) {
                                        override fun visit(attrName: String?, value: Any?) {
                                            if (attrName == "key" && value is String) {
                                                hotKeys.add(value)
                                                key = value
                                            }
                                        }
                                    }
                                LITERAL_TABLE_DESCRIPTOR ->
                                    object : AnnotationVisitor(Opcodes.ASM9) {
                                        override fun visitArray(name: String?) = this

                                        // An array's elements have no name.
                                        override fun visit(attrName: String?, value: Any?) {
                                            if (value !is String) return
                                            if (attrName == "source") source = value
                                            else entries.add(value)
                                        }
                                    }
                                else -> null
                            }

                        override fun visitEnd() {
                            val component = key
                            if (component != null && entries.isNotEmpty()) {
                                literalTables[component] = LiteralTable(source, entries)
                            }
                        }
                    }
            },
            ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES,
        )

        // Pass 2: strip debug attributes (line numbers, local variable tables, SourceFile,
        // SourceDebugExtension), Kotlin's @SourceDebugExtension SMAP annotation and the literal
        // tables (source offsets) so whitespace and comment-only edits hash identically.
        val writer = ClassWriter(0)
        val stripDebugVisitor =
            object : ClassVisitor(Opcodes.ASM9, writer) {
                override fun visitAnnotation(
                    descriptor: String?,
                    visible: Boolean,
                ): AnnotationVisitor? {
                    if (descriptor == SOURCE_DEBUG_EXTENSION_ANN) return null
                    return super.visitAnnotation(descriptor, visible)
                }

                override fun visitMethod(
                    access: Int,
                    name: String?,
                    descriptor: String?,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor =
                    WithoutLiteralTable(
                        super.visitMethod(access, name, descriptor, signature, exceptions)
                    )
            }
        metaReader.accept(stripDebugVisitor, ClassReader.SKIP_DEBUG)
        val normalizedBytes = writer.toByteArray()

        // Pass 3: each method's code alone, written into a class of its own, so equal code hashes
        // equally and a changed method is told apart from its unchanged neighbours.
        val methodHashes = LinkedHashMap<String, String>()
        metaReader.accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor {
                    val holder = ClassWriter(0)
                    holder.visit(Opcodes.V1_8, 0, "M", null, "java/lang/Object", null)
                    val writer = holder.visitMethod(access, name, descriptor, signature, exceptions)
                    return object : WithoutLiteralTable(writer) {
                        override fun visitEnd() {
                            super.visitEnd()
                            holder.visitEnd()
                            val hash = sha256Hex(holder.toByteArray())
                            // Overloads share a name: combine them, order-independently.
                            methodHashes.merge(name, hash) { a, b -> if (a < b) a + b else b + a }
                        }
                    }
                }
            },
            ClassReader.SKIP_DEBUG,
        )

        val self = metaReader.className.replace('/', '.')
        val pool = constantPoolNames(bytecode)
        return ClassBytecodeInfo(
            normalizedHash = sha256Hex(normalizedBytes),
            sourceFile = sourceFile,
            hotComponentKeys = hotKeys,
            referencedClasses = pool.referenced - self,
            inlinedFrom = pool.inlinedFrom - self,
            inlinedFunctions = pool.inlinedFunctions,
            methodHashes = methodHashes,
            constants = constants,
            holdsState = holdsState,
            literalTables = literalTables,
        )
    }

    /** Copies a method without its `@HotLiteralTable`. */
    private open class WithoutLiteralTable(to: MethodVisitor) : MethodVisitor(Opcodes.ASM9, to) {
        override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor? =
            if (descriptor == LITERAL_TABLE_DESCRIPTOR) null
            else super.visitAnnotation(descriptor, visible)
    }

    /** The class names in a constant pool: all of them, and those named by an inlining SMAP. */
    internal class PoolNames(
        val referenced: Set<String>,
        val inlinedFrom: Set<String>,
        val inlinedFunctions: Set<String>,
    )

    /**
     * Every class name in [bytecode]'s constant pool: `CONSTANT_Class` entries, and each `L...;`
     * inside a UTF-8 entry, which covers descriptors, generic signatures, annotation values and the
     * type names in Kotlin's `@Metadata`. Read directly from the pool, so a reference the code
     * reaches only through `invokedynamic` or an annotation isn't missed.
     */
    internal fun referencedClasses(bytecode: ByteArray): Set<String> =
        constantPoolNames(bytecode).referenced

    private fun constantPoolNames(bytecode: ByteArray): PoolNames {
        val buf = java.nio.ByteBuffer.wrap(bytecode)
        val count = buf.getShort(8).toInt() and 0xFFFF
        val utf8 = arrayOfNulls<String>(count)
        val classNameIndexes = ArrayList<Int>()
        var pos = 10
        var i = 1
        while (i < count) {
            when (val tag = bytecode[pos].toInt()) {
                1 -> {
                    val len = buf.getShort(pos + 1).toInt() and 0xFFFF
                    utf8[i] = String(bytecode, pos + 3, len, Charsets.UTF_8)
                    pos += 3 + len
                }
                7 -> {
                    classNameIndexes += buf.getShort(pos + 1).toInt() and 0xFFFF
                    pos += 3
                }
                8,
                16,
                19,
                20 -> pos += 3
                15 -> pos += 4
                3,
                4,
                9,
                10,
                11,
                12,
                17,
                18 -> pos += 5
                5,
                6 -> {
                    pos += 9
                    i++ // Longs and doubles take two slots.
                }
                else -> error("Unknown constant pool tag $tag at $pos")
            }
            i++
        }
        val names = HashSet<String>()
        for (idx in classNameIndexes) {
            val raw = utf8.getOrNull(idx) ?: continue
            // An array class is named by its descriptor (`[Lcom/x/Y;`), a plain one by its name.
            if (raw.startsWith('[')) {
                DESCRIPTOR_CLASS.findAll(raw).forEach { names += it.groupValues[1] }
            } else {
                names += raw
            }
        }
        val inlined = HashSet<String>()
        val inlinedFunctions = HashSet<String>()
        for (text in utf8) {
            if (text == null) continue
            if (text.startsWith("SMAP")) inlined += smapClasses(text)
            if (text.startsWith(INLINED_FUNCTION_MARKER)) {
                inlinedFunctions += text.removePrefix(INLINED_FUNCTION_MARKER)
            }
            if (';' !in text) continue
            DESCRIPTOR_CLASS.findAll(text).forEach { names += it.groupValues[1] }
        }
        return PoolNames(
            referenced = names.mapTo(HashSet()) { it.replace('/', '.') },
            inlinedFrom = inlined.mapTo(HashSet()) { it.replace('/', '.') },
            inlinedFunctions = inlinedFunctions,
        )
    }

    /**
     * The classes a Kotlin SMAP (`SourceDebugExtension`) maps code from. Its file section lists `+
     * <id> <File.kt>` followed by the declaring class's internal name, for the class itself and for
     * every class whose inline functions were copied in.
     */
    private fun smapClasses(smap: String): Set<String> {
        val lines = smap.lines()
        val out = HashSet<String>()
        for (i in 0 until lines.size - 1) {
            if (SMAP_FILE_LINE.matches(lines[i])) out += lines[i + 1].trim()
        }
        return out
    }

    private val SMAP_FILE_LINE = Regex("""\+ \d+ .+""")

    private const val INLINED_FUNCTION_MARKER = "\$i\$f\$"

    /**
     * A class named in a descriptor or a generic signature: `Lcom/x/Y;`, or `Lcom/x/Y<` before its
     * type arguments.
     */
    private val DESCRIPTOR_CLASS = Regex("""L([^;<>()\[\]\s:.]+)[;<]""")

    /** Computes the normalized SHA-256 bytecode hash of [bytecode] (ignoring debug line info). */
    public fun normalizeAndHash(bytecode: ByteArray): String = inspect(bytecode).normalizedHash

    /** Extracts all `@HotComponent(key = ...)` keys declared in [bytecode]. */
    public fun extractHotComponentKeys(bytecode: ByteArray): List<String> =
        inspect(bytecode).hotComponentKeys
}

/** SHA-256 of [bytes], in lowercase hex. */
internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
