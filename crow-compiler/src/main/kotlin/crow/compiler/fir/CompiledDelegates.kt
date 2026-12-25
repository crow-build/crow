package crow.compiler.fir

import org.jetbrains.kotlin.descriptors.SourceElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.containingClassLookupTag
import org.jetbrains.kotlin.fir.declarations.utils.isCompanion
import org.jetbrains.kotlin.fir.declarations.utils.sourceElement
import org.jetbrains.kotlin.fir.extensions.FirExtensionSessionComponent
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.resolve.toRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.load.kotlin.JvmPackagePartSource
import org.jetbrains.kotlin.load.kotlin.KotlinJvmBinaryClass
import org.jetbrains.kotlin.load.kotlin.KotlinJvmBinarySourceElement
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Finds the delegate class of a property that was read back from a class file: one in another
 * module, or in an unchanged file of this module during an incremental build.
 *
 * Kotlin metadata says such a property is delegated but not to what. The class file does: the
 * delegate lives in a private `<name>$delegate` field whose JVM type is the delegate's class.
 *
 * Some properties have no such field, and are reported as unknown (null) rather than guessed at:
 * Kotlin leaves it out when the delegate is itself a stable property (`val count by _count`), and
 * ABI-only jars drop private members.
 */
internal class CompiledDelegates(session: FirSession) : FirExtensionSessionComponent(session) {
    /** Delegate field types by class file, so a class is read once however often it is used. */
    private val fieldsByClass = HashMap<String, Map<Name, String>>()

    /** The class of [property]'s delegate, or null if it can't be known from the class file. */
    fun delegateClass(property: FirPropertySymbol): FirRegularClassSymbol? {
        val field = Name.identifier("${property.name.asString()}$DELEGATE_SUFFIX")
        val descriptor =
            property.containerSource?.binaryClass()?.let(::fieldsOf)?.get(field)
                ?: outerClassOfCompanion(property)?.let(::fieldsOf)?.get(field)
        return descriptor?.let(::classOf)
    }

    /** A companion object's fields are static fields of the class around it. */
    private fun outerClassOfCompanion(property: FirPropertySymbol): KotlinJvmBinaryClass? {
        val companion =
            property.containingClassLookupTag()?.toRegularClassSymbol(session) ?: return null
        if (!companion.isCompanion) return null
        val outer = companion.classId.outerClassId ?: return null
        return session.symbolProvider
            .getClassLikeSymbolByClassId(outer)
            ?.sourceElement
            ?.binaryClass()
    }

    private fun SourceElement.binaryClass(): KotlinJvmBinaryClass? =
        when (this) {
            is KotlinJvmBinarySourceElement -> binaryClass
            is JvmPackagePartSource -> knownJvmBinaryClass
            else -> null
        }

    private fun fieldsOf(binaryClass: KotlinJvmBinaryClass): Map<Name, String> =
        synchronized(fieldsByClass) {
            fieldsByClass.getOrPut(binaryClass.location) { binaryClass.delegateFields() }
        }

    private fun KotlinJvmBinaryClass.delegateFields(): Map<Name, String> {
        val fields = HashMap<Name, String>()
        visitMembers(
            object : KotlinJvmBinaryClass.MemberVisitor {
                override fun visitMethod(
                    name: Name,
                    desc: String,
                    exceptions: List<ClassId>,
                ): KotlinJvmBinaryClass.MethodAnnotationVisitor? = null

                override fun visitField(
                    name: Name,
                    desc: String,
                    initializer: Any?,
                ): KotlinJvmBinaryClass.AnnotationVisitor? {
                    if (name.asString().endsWith(DELEGATE_SUFFIX)) fields[name] = desc
                    return null
                }
            },
            null,
        )
        return fields
    }

    /** `Lcrow/signals/Signal;` → its class symbol. A `$` separates nested classes. */
    private fun classOf(descriptor: String): FirRegularClassSymbol? {
        if (!descriptor.startsWith("L")) return null
        val internalName = descriptor.substring(1, descriptor.length - 1)
        val packageName = FqName(internalName.substringBeforeLast('/', "").replace('/', '.'))
        val className = FqName(internalName.substringAfterLast('/').replace('$', '.'))
        return session.symbolProvider.getClassLikeSymbolByClassId(
            ClassId(packageName, className, isLocal = false)
        ) as? FirRegularClassSymbol
    }

    private companion object {
        const val DELEGATE_SUFFIX = "\$delegate"
    }
}

/** The [CompiledDelegates] of the module being compiled. */
internal val FirSession.compiledDelegates: CompiledDelegates by
    FirSession.sessionComponentAccessor()
