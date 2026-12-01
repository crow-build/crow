package crow.store

import crow.signals.effect
import crow.signals.flush
import crow.signals.root
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SecretStoreTest {

    @Test
    fun putGetReplaceRemoveAndEmptyValue() {
        val store: SecretStore = InMemorySecretStore()

        assertNull(store.get("openrouter"))

        store.put("openrouter", "sk-or-v1-first")
        assertEquals("sk-or-v1-first", store.get("openrouter"))

        // put replaces existing value
        store.put("openrouter", "sk-or-v1-second")
        assertEquals("sk-or-v1-second", store.get("openrouter"))

        // Empty string is a valid value distinct from absent (null)
        store.put("empty", "")
        assertEquals("", store.get("empty"))

        // Arbitrary characters (Unicode, newlines, NUL) round-trip verbatim
        val weird = "line1\nline2\u0000🔑"
        store.put("weird", weird)
        assertEquals(weird, store.get("weird"))

        // Independent names do not collide
        assertEquals("sk-or-v1-second", store.get("openrouter"))

        // remove deletes only the target key and is idempotent
        store.remove("openrouter")
        assertNull(store.get("openrouter"))
        assertEquals("", store.get("empty"))
        store.remove("openrouter")
        assertNull(store.get("openrouter"))
    }

    @Test
    fun blankNamesAreRejectedWithoutLeakingValues() {
        val store = InMemorySecretStore()
        val secret = "super-sensitive-api-key-999"

        for (blank in listOf("", " ", "\t\n")) {
            val putError =
                assertFailsWith<IllegalArgumentException> {
                    store.put(blank, secret)
                }
            assertFalse(putError.message.orEmpty().contains(secret))

            assertFailsWith<IllegalArgumentException> {
                store.get(blank)
            }
            assertFailsWith<IllegalArgumentException> {
                store.has(blank)
            }
            assertFailsWith<IllegalArgumentException> {
                store.remove(blank)
            }
        }
    }

    @Test
    fun hasTracksPresenceReactivelyWithoutExposingSecretValues() {
        val store: SecretStore = InMemorySecretStore()
        val hasOpenRouter = store.has("openrouter")
        val hasFal = store.has("fal")
        assertSame(hasOpenRouter, store.has("openrouter"))

        val openRouterEvents = mutableListOf<Boolean>()
        val falEvents = mutableListOf<Boolean>()
        val dispose = root { d ->
            effect({ hasOpenRouter.value }) { v, _ -> openRouterEvents += v }
            effect({ hasFal.value }) { v, _ -> falEvents += v }
            d
        }
        flush()
        assertEquals(listOf(false), openRouterEvents)
        assertEquals(listOf(false), falEvents)

        val secret = "sk-never-exposed-42"
        store.put("openrouter", secret)
        flush()
        assertEquals(listOf(false, true), openRouterEvents)
        assertEquals(listOf(false), falEvents, "unrelated secret presence must not fire")
        assertFalse(hasOpenRouter.toString().contains(secret))

        // Rotating an existing secret's value does not spuriously re-fire presence observers.
        store.put("openrouter", "sk-rotated-99")
        flush()
        assertEquals(listOf(false, true), openRouterEvents)

        // Empty string is a stored value distinct from absent.
        store.put("fal", "")
        flush()
        assertEquals(listOf(false, true), falEvents)

        store.remove("openrouter")
        flush()
        assertEquals(listOf(false, true, false), openRouterEvents)
        assertTrue(hasFal.peek())

        // Removing an already-absent secret is a no-op.
        store.remove("openrouter")
        flush()
        assertEquals(listOf(false, true, false), openRouterEvents)

        dispose()
    }

    @Test
    fun toStringNeverExposesStoredValues() {
        val store = InMemorySecretStore()
        val secret = "sk-live-do-not-log-12345"
        store.put("api_key", secret)
        assertFalse(store.toString().contains(secret))
    }

    @Test
    fun concurrentReadsAndWritesStayConsistent() {
        val store = InMemorySecretStore()
        val threads = 8
        val iterations = 250
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>(null)

        try {
            repeat(threads) { id ->
                pool.execute {
                    try {
                        start.await()
                        val key = "key-$id"
                        repeat(iterations) { step ->
                            val value = "val-$id-$step"
                            store.put(key, value)
                            assertEquals(value, store.get(key))
                        }
                        store.remove(key)
                        assertNull(store.get(key))
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            done.await()
        } finally {
            pool.shutdownNow()
        }

        failure.get()?.let { throw it }
    }

    @Test
    fun aPutFromAnotherThreadReachesPresenceOnTheGraphThreadAtTheNextFlush() {
        val store = InMemorySecretStore()
        val has = store.has("token")
        val seen = mutableListOf<Pair<Boolean, String>>()
        val dispose = root { d ->
            effect({ has.value }) { v, _ -> seen += v to Thread.currentThread().name }
            d
        }
        flush()
        val worker = Thread { store.put("token", "t-1") }.apply { start() }
        worker.join()
        assertFalse(
            has.peek(),
            "a worker thread must not write the signal itself; the graph thread applies it",
        )
        assertEquals(1, seen.size)
        flush()
        assertEquals(
            listOf(false to Thread.currentThread().name, true to Thread.currentThread().name),
            seen,
        )
        dispose()
    }
}
