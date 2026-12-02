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
 */
public data class ClassBytecodeInfo(
    public val normalizedHash: String,
    public val sourceFile: String?,
    public val hotComponentKeys: List<String>,
    public val referencedClasses: Set<String> = emptySet(),
)

/**
 * Pure-JVM ASM bytecode analyzer for Tier-2 incremental hot reload.
 *
 * Normalizes compiled `.class` files by stripping non-semantic debug attributes (line numbers,
 * local variable tables, and source debug extensions) before computing SHA-256 hashes, and extracts
 * `@HotComponent` keys emitted by `crow-compiler` (`hotReload=true`).
 */
public object BytecodeDiffer {
    private const val HOT_COMPONENT_DESCRIPTOR: String = "Lcrow/runtime/HotComponent;"
    private const val SOURCE_DEBUG_EXTENSION_ANN: String =
        "Lkotlin/jvm/internal/SourceDebugExtension;"

    /**
     * Inspects [bytecode] in a single ASM pass, returning its normalized SHA-256 hash, original
     * `SourceFile` name, and any `@HotComponent` keys declared on its methods.
     */
    public fun inspect(bytecode: ByteArray): ClassBytecodeInfo {
        var sourceFile: String? = null
        val hotKeys = ArrayList<String>()

        // Pass 1: capture SourceFile and @HotComponent keys without expanding code frames.
        val metaReader = ClassReader(bytecode)
        metaReader.accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitSource(source: String?, debug: String?) {
                    sourceFile = source
                }

                override fun visitMethod(
                    access: Int,
                    name: String?,
                    descriptor: String?,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor =
                    object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitAnnotation(
                            desc: String?,
                            visible: Boolean,
                        ): AnnotationVisitor? {
                            if (desc != HOT_COMPONENT_DESCRIPTOR) return null
                            return object : AnnotationVisitor(Opcodes.ASM9) {
                                override fun visit(attrName: String?, value: Any?) {
                                    if (attrName == "key" && value is String) {
                                        hotKeys.add(value)
                                    }
                                }
                            }
                        }
                    }
            },
            ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES,
        )

        // Pass 2: strip debug attributes (line numbers, local variable tables, SourceFile,
        // SourceDebugExtension) and Kotlin's @SourceDebugExtension SMAP annotation so
        // whitespace and comment-only edits hash identically.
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
            }
        metaReader.accept(stripDebugVisitor, ClassReader.SKIP_DEBUG)
        val normalizedBytes = writer.toByteArray()

        return ClassBytecodeInfo(
            normalizedHash = sha256Hex(normalizedBytes),
            sourceFile = sourceFile,
            hotComponentKeys = hotKeys,
            referencedClasses =
                referencedClasses(bytecode) - metaReader.className.replace('/', '.'),
        )
    }

    /**
     * Every class name in [bytecode]'s constant pool: `CONSTANT_Class` entries, and each `L...;`
     * inside a UTF-8 entry, which covers descriptors, generic signatures, annotation values and the
     * type names in Kotlin's `@Metadata`. Read directly from the pool, so a reference the code
     * reaches only through `invokedynamic` or an annotation isn't missed.
     */
    internal fun referencedClasses(bytecode: ByteArray): Set<String> {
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
        for (text in utf8) {
            if (text == null || ';' !in text) continue
            DESCRIPTOR_CLASS.findAll(text).forEach { names += it.groupValues[1] }
        }
        return names.mapTo(HashSet()) { it.replace('/', '.') }
    }

    private val DESCRIPTOR_CLASS = Regex("""L([\w/$]+);""")

    /** Computes the normalized SHA-256 bytecode hash of [bytecode] (ignoring debug line info). */
    public fun normalizeAndHash(bytecode: ByteArray): String = inspect(bytecode).normalizedHash

    /** Extracts all `@HotComponent(key = ...)` keys declared in [bytecode]. */
    public fun extractHotComponentKeys(bytecode: ByteArray): List<String> =
        inspect(bytecode).hotComponentKeys

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4])
            sb.append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX: CharArray = "0123456789abcdef".toCharArray()
}
