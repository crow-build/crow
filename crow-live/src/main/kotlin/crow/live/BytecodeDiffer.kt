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
 */
public data class ClassBytecodeInfo(
    public val normalizedHash: String,
    public val sourceFile: String?,
    public val hotComponentKeys: List<String>,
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
        )
    }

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
