package crow.ui

import java.lang.reflect.Field
import java.lang.reflect.Modifier as JModifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Semantics blocks on the main thread share one [SemanticsScope], so [SemanticsScope.reset] must
 * return every field to a fresh scope's value, or one node's semantics leak into the next. This
 * sets every field, including ones added later, to something else and checks reset undoes it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SemanticsScopeResetTest {
    @Test
    fun resetRestoresEveryFieldToAFreshScope() {
        val fields =
            SemanticsScope::class.java.declaredFields.filter {
                !JModifier.isStatic(it.modifiers) && !it.isSynthetic
            }
        assertTrue(fields.size > 30, "expected SemanticsScope's fields, found ${fields.size}")
        val fresh = SemanticsScope()
        val used = SemanticsScope()
        for (f in fields) {
            f.isAccessible = true
            f.set(used, differentFrom(f, f.get(fresh)))
            assertTrue(f.get(used) != f.get(fresh), "could not change ${f.name}")
        }
        used.reset()
        for (f in fields) assertEquals(normal(f.get(fresh)), normal(f.get(used)), f.name)
    }

    /** An empty action list after reset counts as no list (reset keeps the list to reuse it). */
    private fun normal(v: Any?): Any? = if (v is ArrayList<*> && v.isEmpty()) null else v

    private fun differentFrom(f: Field, current: Any?): Any? {
        val t = f.type
        return when {
            t == Boolean::class.javaPrimitiveType -> !(current as Boolean)
            t == java.lang.Boolean::class.java -> if (current == true) false else true
            t == Int::class.javaPrimitiveType || t == Integer::class.java ->
                ((current as Int?) ?: 0) + 1
            t == String::class.java -> "changed"
            t.isEnum -> t.enumConstants.first { it != current }
            t == ArrayList::class.java -> arrayListOf<Any>("action")
            Function0::class.java.isAssignableFrom(t) -> { -> null }
            else -> allocate(t)
        }
    }

    // Any other reference type (an anchor): a bare instance, which is enough to differ from null.
    private fun allocate(t: Class<*>): Any {
        val unsafe =
            Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply {
                isAccessible = true
            }.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, t)
    }
}
