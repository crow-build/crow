package crow.runtime

import crow.signals.Owner
import crow.signals.Read
import crow.signals.detachedRoot
import crow.signals.externalSignal
import crow.signals.runWithOwner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShareHandoffTest {
    private class StubProcessHost : ProcessHost {
        private val caps = LinkedHashMap<ProcessKey<*>, Any>()
        override val isDebug: Boolean = true
        override val processName: String = "crow.test"
        override val isMainProcess: Boolean = true
        override val dataDir: String? = null
        override val isForeground: Read<Boolean> = externalSignal(true)
        override val owner: Owner = detachedRoot { crow.signals.currentOwner()!! }

        override fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit = {}

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> getOrPut(key: ProcessKey<T>, create: () -> T): T {
            val existing = caps[key]
            if (existing != null) return existing as T
            val created =
                runWithOwner(owner) {
                    val v = create()
                    if (v is AutoCloseable) crow.signals.onCleanup { v.close() }
                    v
                }
            caps[key] = created
            return created
        }

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> get(key: ProcessKey<T>): T? = caps[key] as? T
    }

    @Test
    fun deliversTokensToSubscribersAndIgnoresBlankOrEmpty() {
        val host = StubProcessHost()
        assertFalse(host.deliverShareToken("tok-1"))
        assertFalse(host.deliverShareToken("   "))

        val received = ArrayList<String>()
        val unsub = host.onShareToken { received += it }
        assertTrue(host.deliverShareToken("tok-2"))
        assertFalse(host.deliverShareToken(""))
        assertEquals(listOf("tok-2"), received)

        unsub()
        assertFalse(host.deliverShareToken("tok-3"))
        assertEquals(listOf("tok-2"), received)
        host.owner.dispose()
    }

    @Test
    fun autoUnsubscribesOnOwnerCleanupAndClearsOnProcessDispose() {
        val host = StubProcessHost()
        val received = ArrayList<String>()
        val childOwner =
            detachedRoot {
                host.onShareToken { received += it }
                crow.signals.currentOwner()!!
            }
        assertTrue(host.deliverShareToken("tok-a"))
        assertEquals(listOf("tok-a"), received)

        childOwner.dispose()
        assertFalse(host.deliverShareToken("tok-b"))
        assertEquals(listOf("tok-a"), received)

        host.onShareToken { received += it }
        assertTrue(host.deliverShareToken("tok-c"))
        host.owner.dispose()
        assertFalse(host.deliverShareToken("tok-d"))
        assertEquals(listOf("tok-a", "tok-c"), received)
    }
}
