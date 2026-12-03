package crow.runtime

import crow.signals.Owner
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.detachedRoot
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.root
import crow.signals.runWithOwner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ProcessHostTest {

    private class FakeProcessHost : ProcessHost, AutoCloseable {
        override val isDebug: Boolean = true
        override val isMainProcess: Boolean = true
        override val processName: String = "crow.test"
        private val fg = externalSignal(false)
        override val isForeground: Read<Boolean>
            get() = fg

        override val owner: Owner = detachedRoot { currentOwner()!! }
        private val memoryListeners = ArrayList<(MemoryPressure) -> Unit>()
        private val capabilities = LinkedHashMap<ProcessKey<*>, Any>()

        override fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit {
            memoryListeners += handler
            val remove: () -> Unit = { memoryListeners.remove(handler) }
            if (currentOwner() != null) onCleanup(remove)
            return remove
        }

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> getOrPut(key: ProcessKey<T>, create: () -> T): T {
            val existing = capabilities[key]
            if (existing != null) return existing as T
            val created =
                runWithOwner(owner) {
                    val value = create()
                    if (value is AutoCloseable) onCleanup { value.close() }
                    value
                }
            capabilities[key] = created
            return created
        }

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> get(key: ProcessKey<T>): T? = capabilities[key] as? T

        fun emitMemory(pressure: MemoryPressure) {
            for (listener in memoryListeners.toList()) listener(pressure)
        }

        override fun close() {
            owner.dispose()
            capabilities.clear()
            memoryListeners.clear()
        }
    }

    @Test
    fun processKeyUsesIdentityAndFormatsName() {
        val k1 = ProcessKey<String>("crow.notifications")
        val k2 = ProcessKey<String>("crow.notifications")
        assertNotEquals(k1, k2)
        assertEquals("ProcessKey(crow.notifications)", k1.toString())
    }

    @Test
    fun localProcessHostDefaultsToNullAndScopesCleanly() {
        assertNull(LocalProcessHost.current)
        val process = FakeProcessHost()
        try {
            root {
                LocalProcessHost(process) {
                    assertSame(process, LocalProcessHost.current)
                }
            }
            assertNull(LocalProcessHost.current)
        } finally {
            process.close()
        }
    }

    @Test
    fun capabilitiesCachePerKeyAndCloseAutoCloseablesWithOwner() {
        val process = FakeProcessHost()
        val key = ProcessKey<AutoCloseable>("demo.service")
        var createdCount = 0
        var closed = false

        assertNull(process.get(key))
        val first =
            process.getOrPut(key) {
                createdCount++
                AutoCloseable { closed = true }
            }
        val second =
            process.getOrPut(key) {
                createdCount++
                AutoCloseable {}
            }
        assertSame(first, second)
        assertSame(first, process.get(key))
        assertEquals(1, createdCount)

        val seen = mutableListOf<MemoryPressure>()
        val childDispose = root { dispose ->
            process.onMemoryPressure { seen += it }
            dispose
        }
        process.emitMemory(MemoryPressure.Moderate)
        assertEquals(listOf(MemoryPressure.Moderate), seen)

        childDispose()
        process.emitMemory(MemoryPressure.Critical)
        assertEquals(listOf(MemoryPressure.Moderate), seen)

        process.close()
        assertTrue(closed)
    }

    @Test
    fun processHostReturnsInstalledHostUntrackedAndThrowsWhenAbsent() {
        val error =
            kotlin.test.assertFailsWith<IllegalStateException> {
                processHost()
            }
        assertTrue(error.message.orEmpty().contains("ProcessHost"))

        val process = FakeProcessHost()
        try {
            root {
                LocalProcessHost(process) {
                    assertSame(process, processHost())
                }
            }
        } finally {
            process.close()
        }
    }
}
