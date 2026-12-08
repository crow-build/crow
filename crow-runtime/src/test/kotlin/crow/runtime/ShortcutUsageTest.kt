package crow.runtime

import crow.signals.Owner
import crow.signals.currentOwner
import crow.signals.detachedRoot
import crow.signals.onCleanup
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShortcutUsageTest {
    private fun fakeProcess(): Pair<ProcessHost, () -> Unit> {
        val owner: Owner = detachedRoot {
            // detachedRoot always executes inside the newly created root Owner.
            currentOwner()!!
        }
        val caps = LinkedHashMap<ProcessKey<*>, Any>()
        val process =
            object : ProcessHost {
                override val isDebug: Boolean = true
                override val isMainProcess: Boolean = true
                override val processName: String = "crow.test"
                override val isForeground = signal(true)
                override val owner: Owner = owner

                override fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit = {}

                @Suppress("UNCHECKED_CAST")
                override fun <T : Any> getOrPut(key: ProcessKey<T>, create: () -> T): T {
                    val existing = caps[key]
                    if (existing != null) return existing as T
                    val created =
                        runWithOwner(owner) {
                            val value = create()
                            if (value is AutoCloseable) onCleanup { value.close() }
                            value
                        }
                    caps[key] = created
                    return created
                }

                @Suppress("UNCHECKED_CAST")
                override fun <T : Any> get(key: ProcessKey<T>): T? = caps[key] as? T
            }
        return process to {
            owner.dispose()
            caps.clear()
        }
    }

    @Test
    fun constantsMatchCodegenContract() {
        assertEquals("crow.system.SHORTCUT_ID", EXTRA_SHORTCUT_ID)
        assertEquals("crow-shortcut", SHORTCUT_URI_SCHEME)
    }

    @Test
    fun shortcutUsageHookDeliversCleansUpOnOwnerAndProcessDispose() {
        val (process, closeProcess) = fakeProcess()

        // No subscriber yet -> returns false without throwing.
        assertFalse(process.reportShortcutUsed("chat:1"))

        val globalSeen = ArrayList<String>()
        val scopedSeen = ArrayList<String>()
        val unsubGlobal = process.onShortcutUsed { globalSeen += it }
        val disposeChild = root { d ->
            process.onShortcutUsed { scopedSeen += it }
            d
        }

        // Blank id is ignored.
        assertFalse(process.reportShortcutUsed(""))
        assertFalse(process.reportShortcutUsed("   "))
        assertTrue(globalSeen.isEmpty())
        assertTrue(scopedSeen.isEmpty())

        assertTrue(process.reportShortcutUsed("chat:1"))
        assertEquals(listOf("chat:1"), globalSeen)
        assertEquals(listOf("chat:1"), scopedSeen)

        // Child owner disposal unsubscribes only the child listener.
        disposeChild()
        assertTrue(process.reportShortcutUsed("chat:2"))
        assertEquals(listOf("chat:1", "chat:2"), globalSeen)
        assertEquals(listOf("chat:1"), scopedSeen)

        // Explicit unsubscribe stops further delivery and flips reportShortcutUsed to false.
        unsubGlobal()
        assertFalse(process.reportShortcutUsed("chat:3"))
        assertEquals(listOf("chat:1", "chat:2"), globalSeen)

        // Process owner disposal clears active hub listeners.
        val afterClose = ArrayList<String>()
        process.onShortcutUsed { afterClose += it }
        closeProcess()
        assertFalse(process.reportShortcutUsed("chat:4"))
        assertTrue(afterClose.isEmpty())
    }
}
