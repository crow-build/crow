package crow.ui.node

import android.content.Context
import android.content.res.AssetManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import crow.image.ImageLoader
import crow.ui.UiEnv
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.ArrayDeque as JavaArrayDeque
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

/**
 * Deterministic test-only reachability walker that computes exact retained heap bytes on 64-bit
 * HotSpot (compressed OOPs: 12-byte object header, 16-byte array header, 4-byte references,
 * 8-byte object alignment) while excluding shared host/framework singletons.
 *
 * Used to measure retained bytes per mounted node type and per lazy item without ART GC noise.
 */
internal object RetainedMemoryWalker {
    private const val OBJECT_HEADER = 12
    private const val ARRAY_HEADER = 16
    private const val REF_SIZE = 4

    data class ClassStat(val className: String, val count: Int, val bytes: Long)

    data class Report(
        val totalBytes: Long,
        val totalObjects: Int,
        val byClass: Map<String, ClassStat>,
    ) {
        fun topClasses(limit: Int = 20): List<ClassStat> =
            byClass.values.sortedByDescending { it.bytes }.take(limit)
    }

    private class ClassLayout(
        val shallowBytes: Int,
        val refFields: List<Field>,
        val inaccessible: Boolean,
    )

    private val layoutCache = ConcurrentHashMap<Class<*>, ClassLayout>()

    /** Walks all objects reachable from [roots], skipping [excluded] instances and shared singletons. */
    fun measure(
        roots: Collection<Any?>,
        excluded: IdentityHashMap<Any, Boolean>? = null,
    ): Report {
        val visited = IdentityHashMap<Any, Boolean>(512)
        val queue = JavaArrayDeque<Any>(256)
        val counts = HashMap<String, Int>()
        val bytesByClass = HashMap<String, Long>()
        var totalBytes = 0L
        var totalObjects = 0

        fun enqueue(obj: Any?) {
            if (obj == null) return
            if (excluded != null && excluded.containsKey(obj)) return
            if (isSharedSingleton(obj)) return
            if (visited.put(obj, java.lang.Boolean.TRUE) == null) {
                queue.addLast(obj)
            }
        }

        for (r in roots) enqueue(r)

        while (queue.isNotEmpty()) {
            val obj = queue.removeFirst()
            val cls = obj.javaClass
            val name = formatClassName(cls)
            val shallow = shallowSizeAndEnqueueChildren(obj, cls, ::enqueue)
            totalBytes += shallow
            totalObjects++
            counts[name] = (counts[name] ?: 0) + 1
            bytesByClass[name] = (bytesByClass[name] ?: 0L) + shallow
        }

        val stats = HashMap<String, ClassStat>(counts.size)
        for ((k, c) in counts) {
            stats[k] = ClassStat(k, c, bytesByClass[k] ?: 0L)
        }
        return Report(totalBytes = totalBytes, totalObjects = totalObjects, byClass = stats)
    }

    /**
     * Computes `(reportN - report1) / (n - 1)` for total bytes and per-class breakdown so any
     * host/root/shared state present once cancels out cleanly.
     */
    fun diffPerItem(report1: Report, reportN: Report, deltaCount: Int): Report {
        val diffByClass = HashMap<String, ClassStat>()
        val allKeys = HashSet<String>(reportN.byClass.keys)
        allKeys.addAll(report1.byClass.keys)
        for (k in allKeys) {
            val s1 = report1.byClass[k]
            val sN = reportN.byClass[k]
            val dCount = ((sN?.count ?: 0) - (s1?.count ?: 0))
            val dBytes = ((sN?.bytes ?: 0L) - (s1?.bytes ?: 0L))
            if (dBytes != 0L || dCount != 0) {
                diffByClass[k] =
                    ClassStat(k, dCount / deltaCount, dBytes / deltaCount)
            }
        }
        return Report(
            totalBytes = (reportN.totalBytes - report1.totalBytes) / deltaCount,
            totalObjects = (reportN.totalObjects - report1.totalObjects) / deltaCount,
            byClass = diffByClass,
        )
    }

    /** Exact shallow size of a single non-array object or array under HotSpot compressed OOPs. */
    fun shallowSizeOf(obj: Any): Int {
        val cls = obj.javaClass
        if (cls.isArray) return arrayShallowSize(obj, cls.componentType!!)
        return layoutOf(cls).shallowBytes
    }

    private fun shallowSizeAndEnqueueChildren(
        obj: Any,
        cls: Class<*>,
        enqueue: (Any?) -> Unit,
    ): Int {
        if (cls.isArray) {
            val comp = cls.componentType!!
            if (!comp.isPrimitive) {
                @Suppress("UNCHECKED_CAST")
                val arr = obj as Array<Any?>
                for (el in arr) enqueue(el)
            }
            return arrayShallowSize(obj, comp)
        }

        // Handle common java.base types explicitly so JDK 17+ strong encapsulation never drops
        // backing arrays or collection entries.
        when (obj) {
            is String -> {
                // String object (24 B) + backing byte[] (compact strings: 1 byte/char for Latin1,
                // 2 bytes/char otherwise). Count backing array right here so String isn't opaque.
                var latin1 = true
                for (i in 0 until obj.length) {
                    if (obj[i].code > 0xFF) {
                        latin1 = false
                        break
                    }
                }
                val backingBytes = align8(ARRAY_HEADER + obj.length * if (latin1) 1 else 2)
                return 24 + backingBytes
            }
            is ArrayList<*> -> {
                val cap = tryArrayListCapacity(obj)
                val backingBytes = if (cap > 0) align8(ARRAY_HEADER + cap * REF_SIZE) else 0
                for (i in 0 until obj.size) enqueue(obj[i])
                return 24 + backingBytes
            }
            is LinkedHashMap<*, *> -> {
                val cap = tableCapacityFor(obj.size)
                val tableBytes = if (cap > 0) align8(ARRAY_HEADER + cap * REF_SIZE) else 0
                // LinkedHashMap shallow (56 B) + table + 40 B per LinkedHashMap$Entry.
                for ((k, v) in obj) {
                    enqueue(k)
                    enqueue(v)
                }
                return 56 + tableBytes + obj.size * 40
            }
            is HashMap<*, *> -> {
                val cap = tableCapacityFor(obj.size)
                val tableBytes = if (cap > 0) align8(ARRAY_HEADER + cap * REF_SIZE) else 0
                // HashMap shallow (48 B) + table + 32 B per HashMap$Node.
                for ((k, v) in obj) {
                    enqueue(k)
                    enqueue(v)
                }
                return 48 + tableBytes + obj.size * 32
            }
            is LinkedHashSet<*> -> {
                val cap = tableCapacityFor(obj.size)
                val tableBytes = if (cap > 0) align8(ARRAY_HEADER + cap * REF_SIZE) else 0
                for (el in obj) enqueue(el)
                return 16 + 56 + tableBytes + obj.size * 40
            }
            is HashSet<*> -> {
                val cap = tableCapacityFor(obj.size)
                val tableBytes = if (cap > 0) align8(ARRAY_HEADER + cap * REF_SIZE) else 0
                for (el in obj) enqueue(el)
                return 16 + 48 + tableBytes + obj.size * 32
            }
            is kotlin.collections.ArrayDeque<*> -> {
                // Kotlin ArrayDeque holds head (4), elementData (4), size (4) -> 24 B + Object[].
                val layout = layoutOf(cls)
                for (f in layout.refFields) {
                    enqueue(runCatching { f.get(obj) }.getOrNull())
                }
                return layout.shallowBytes
            }
            is JavaArrayDeque<*> -> {
                val cap = maxOf(16, Integer.highestOneBit(obj.size) shl 1)
                val backingBytes = align8(ARRAY_HEADER + cap * REF_SIZE)
                for (el in obj) enqueue(el)
                return 24 + backingBytes
            }
        }

        val layout = layoutOf(cls)
        for (f in layout.refFields) {
            val value = runCatching { f.get(obj) }.getOrNull()
            enqueue(value)
        }
        return layout.shallowBytes
    }

    private fun tryArrayListCapacity(list: ArrayList<*>): Int {
        // Prefer reading elementData.length when accessible; otherwise use exact size or 10.
        try {
            val field = ArrayList::class.java.getDeclaredField("elementData")
            field.isAccessible = true
            val arr = field.get(list) as? Array<*>
            if (arr != null) return arr.size
        } catch (_: Throwable) {}
        return if (list.isEmpty()) 0 else maxOf(list.size, 1)
    }

    private fun tableCapacityFor(size: Int): Int {
        if (size <= 0) return 0
        var cap = 16
        while (cap * 3 / 4 < size && cap < (1 shl 30)) cap = cap shl 1
        return cap
    }

    private fun arrayShallowSize(arr: Any, comp: Class<*>): Int {
        val len = java.lang.reflect.Array.getLength(arr)
        val elemSize =
            if (!comp.isPrimitive) REF_SIZE
            else
                when (comp) {
                    java.lang.Boolean.TYPE,
                    java.lang.Byte.TYPE -> 1
                    java.lang.Short.TYPE,
                    java.lang.Character.TYPE -> 2
                    java.lang.Integer.TYPE,
                    java.lang.Float.TYPE -> 4
                    java.lang.Long.TYPE,
                    java.lang.Double.TYPE -> 8
                    else -> REF_SIZE
                }
        return align8(ARRAY_HEADER + len * elemSize)
    }

    private fun layoutOf(cls: Class<*>): ClassLayout =
        layoutCache.computeIfAbsent(cls) { c -> computeLayout(c) }

    private fun computeLayout(cls: Class<*>): ClassLayout {
        val hierarchy = ArrayList<Class<*>>()
        var cur: Class<*>? = cls
        while (cur != null && cur != Any::class.java) {
            hierarchy.add(cur)
            cur = cur.superclass
        }
        hierarchy.reverse()

        // HotSpot compressed-oops layout: start at 12 bytes, pack each class's fields greedily
        // into gaps/tail (8-byte aligned for long/double, 4-byte for int/float/ref, 2-byte for
        // short/char, 1-byte for byte/boolean), then align total object size to 8 bytes.
        var offset = OBJECT_HEADER
        val refFields = ArrayList<Field>()
        var inaccessible = false

        for (c in hierarchy) {
            val fields = c.declaredFields
            var n8 = 0
            var n4 = 0
            var n2 = 0
            var n1 = 0
            for (f in fields) {
                if (Modifier.isStatic(f.modifiers)) continue
                val type = f.type
                if (!type.isPrimitive) {
                    n4++
                    if (runCatching { f.isAccessible = true }.isSuccess) {
                        refFields.add(f)
                    } else {
                        inaccessible = true
                    }
                } else {
                    when (type) {
                        java.lang.Long.TYPE,
                        java.lang.Double.TYPE -> n8++
                        java.lang.Integer.TYPE,
                        java.lang.Float.TYPE -> n4++
                        java.lang.Short.TYPE,
                        java.lang.Character.TYPE -> n2++
                        java.lang.Boolean.TYPE,
                        java.lang.Byte.TYPE -> n1++
                    }
                }
            }
            // Subclass fields start at a 4-byte boundary (HotSpot packs smaller fields into the
            // 4-byte gap after the 12-byte header on the first class, or before 8-byte fields).
            if (n8 > 0 && offset % 8 != 0) {
                // Fill the 4-byte alignment gap before 8-byte fields with smaller fields if any.
                var gap = 8 - (offset % 8)
                while (gap >= 4 && n4 > 0) {
                    offset += 4
                    gap -= 4
                    n4--
                }
                while (gap >= 2 && n2 > 0) {
                    offset += 2
                    gap -= 2
                    n2--
                }
                while (gap >= 1 && n1 > 0) {
                    offset += 1
                    gap -= 1
                    n1--
                }
                offset = align8(offset)
            }
            offset += n8 * 8
            if (n4 > 0) offset = align4(offset) + n4 * 4
            if (n2 > 0) offset = align2(offset) + n2 * 2
            offset += n1
            offset = align4(offset)
        }

        return ClassLayout(
            shallowBytes = align8(offset),
            refFields = refFields,
            inaccessible = inaccessible,
        )
    }

    private fun isSharedSingleton(obj: Any): Boolean {
        val cls = obj.javaClass
        if (
            obj is Class<*> ||
                obj is ClassLoader ||
                obj is Enum<*> ||
                obj is Thread ||
                obj is Context ||
                obj is Resources ||
                obj is AssetManager ||
                obj is DisplayMetrics ||
                obj is Looper ||
                obj is Handler ||
                obj is UiEnv ||
                obj is CrowView ||
                obj is TextNodeStyle ||
                obj is ImageLoader ||
                obj is Paint ||
                obj is Typeface ||
                obj is Bitmap ||
                obj is Drawable ||
                obj is CoroutineDispatcher ||
                obj is CoroutineScope
        ) {
            return true
        }
        val name = cls.name
        if (
            name.startsWith("org.robolectric.") ||
                name.startsWith("sun.") ||
                name.startsWith("jdk.") ||
                name.startsWith("java.lang.reflect.") ||
                name.startsWith("java.lang.invoke.") ||
                name.startsWith("android.view.View")
        ) {
            return true
        }
        // Kotlin `object` singletons have a public static final INSTANCE field pointing to self.
        try {
            val inst = cls.getDeclaredField("INSTANCE")
            if (
                Modifier.isStatic(inst.modifiers) &&
                    runCatching { inst.isAccessible = true }.isSuccess &&
                    inst.get(null) === obj
            ) {
                return true
            }
        } catch (_: NoSuchFieldException) {} catch (_: Throwable) {}
        return false
    }

    private fun formatClassName(cls: Class<*>): String =
        if (cls.isArray) "${cls.componentType!!.simpleName}[]"
        else cls.name.removePrefix("crow.ui.node.").removePrefix("crow.ui.").removePrefix("crow.signals.")

    private fun align2(n: Int): Int = (n + 1) and 1.inv()

    private fun align4(n: Int): Int = (n + 3) and 3.inv()

    private fun align8(n: Int): Int = (n + 7) and 7.inv()
}
