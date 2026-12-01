package crow.signals

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred

/** Answers requests by key, in any order. */
private class Backend {
    private val replies = LinkedHashMap<Any?, CompletableDeferred<String>>()
    val requested: List<Any?>
        get() = replies.keys.toList()

    suspend fun get(key: Any?): String = replies.getOrPut(key) { CompletableDeferred() }.await()

    fun answer(key: Any?, value: String = "data($key)") {
        replies.getValue(key).complete(value)
    }
}

/** RFC §5.4: two consistent views, the immediate lane, one binding one view. */
class TransitionTest {

    @Test
    fun aSearchFieldUpdatesAtOnceWhileTheResultsHoldTheirView() = reactiveTest {
        val backend = Backend()
        val query = signal("apple", lane = Lane.Immediate)
        val screen = LinkedHashMap<String, String>()
        root {
            val results = resource(key = { query.value }) { q -> backend.get(q) }
            renderEffect({ query.value }) { v, _ -> screen["field"] = v }
            renderEffect({ "${results.value} for '${query.value}'" }) { v, _ ->
                screen["summary"] = v
            }
            renderEffect({ results.isPending }) { v, _ -> screen["spinner"] = "$v" }
        }
        backend.answer("apple")
        flush()
        assertEquals("data(apple) for 'apple'", screen["summary"])

        query.value = "banana"
        flush()
        assertTrue(isTransitionPending)
        assertEquals("banana", screen["field"]) // immediate lane: on screen at once
        assertEquals(
            "data(apple) for 'apple'",
            screen["summary"],
        ) // one binding, one view: no mixing
        assertEquals("true", screen["spinner"]) // pending state is never held

        backend.answer("banana")
        flush()
        assertFalse(isTransitionPending)
        assertEquals("data(banana) for 'banana'", screen["summary"])
        assertEquals("false", screen["spinner"])
    }

    @Test
    fun theWriteThatStartedTheLoadIsHeldButUnrelatedWritesAreNot() = reactiveTest {
        val backend = Backend()
        val page = signal(1)
        val counter = signal(0)
        val screen = LinkedHashMap<String, String>()
        root {
            val items = resource(key = { page.value }) { p -> backend.get(p) }
            renderEffect({ items.value }) { v, _ -> screen["items"] = v }
            renderEffect({ "page ${page.value}" }) { v, _ -> screen["title"] = v }
            renderEffect({ counter.value }) { v, _ -> screen["counter"] = "$v" }
        }
        backend.answer(1)
        flush()
        page.value = 2
        flush()
        assertEquals("page 1", screen["title"]) // the page number waits for its data
        counter.value = 5
        flush()
        assertEquals("5", screen["counter"]) // unrelated state is not held
        // Code that isn't the screen reads the latest view; committed { } reads what's on screen.
        assertEquals(2, page.value)
        assertEquals(1, committed { page.value })
        backend.answer(2)
        flush()
        assertEquals("page 2", screen["title"])
        assertEquals("data(2)", screen["items"])
    }

    @Test
    fun aChainOfResourcesCommitsOnceWithNoIntermediateFrame() = reactiveTest {
        // Solid 2.0 pitfall: A lands and immediately starts B; the screen must not show new A with
        // old B.
        val backend = Backend()
        val id = signal(1)
        val frames = ArrayList<String>()
        root {
            val user = resource(key = { id.value }) { k -> backend.get("user$k") }
            val posts = resource(key = { user.value }) { u -> backend.get("posts of $u") }
            renderEffect({ "${user.value} / ${posts.value}" }) { v, _ -> frames += v }
        }
        backend.answer("user1", "ada")
        flush()
        backend.answer("posts of ada")
        flush()
        id.value = 2
        flush()
        backend.answer("user2", "grace")
        flush()
        assertTrue(isTransitionPending)
        assertEquals(listOf("ada / data(posts of ada)"), frames)
        backend.answer("posts of grace")
        flush()
        assertEquals(listOf("ada / data(posts of ada)", "grace / data(posts of grace)"), frames)
    }

    @Test
    fun aBindingCreatedDuringTheHoldShowsTheCommittedView() = reactiveTest {
        val backend = Backend()
        val page = signal(1)
        val log = ArrayList<String>()
        lateinit var owner: Owner
        lateinit var items: Resource<String>
        root {
            owner = currentOwner()!!
            items = resource(key = { page.value }) { p -> backend.get(p) }
        }
        backend.answer(1)
        flush()
        page.value = 2
        flush()
        assertTrue(isTransitionPending)
        // Mounted mid-transition (say, a branch that just opened): it matches the rest of the
        // screen.
        runWithOwner(owner) {
            renderEffect({ "page ${page.value}: ${items.value}" }) { v, _ -> log += v }
        }
        assertEquals(listOf("page 1: data(1)"), log)
        backend.answer(2)
        flush()
        assertEquals(listOf("page 1: data(1)", "page 2: data(2)"), log)
    }

    @Test
    fun effectsDependingOnHeldDataWaitForTheCommit() = reactiveTest {
        val backend = Backend()
        val page = signal(1)
        val log = ArrayList<String>()
        root {
            val items = resource(key = { page.value }) { p -> backend.get(p) }
            effect({ items.value }) { v, _ -> log += v }
        }
        backend.answer(1)
        flush()
        page.value = 2
        flush()
        assertEquals(listOf("data(1)"), log)
        backend.answer(2)
        flush()
        assertEquals(listOf("data(1)", "data(2)"), log)
    }

    @Test
    fun disposingAPendingResourceReleasesTheTransition() = reactiveTest {
        // Solid 2.0 pitfall: a transition must never wait for a resource that no longer exists.
        val backend = Backend()
        val page = signal(1)
        val log = ArrayList<String>()
        lateinit var disposeInner: () -> Unit
        root {
            renderEffect({ "page ${page.value}" }) { v, _ -> log += v }
            root { d ->
                disposeInner = d
                resource(key = { page.value }) { p -> backend.get(p) }
            }
        }
        backend.answer(1)
        flush()
        page.value = 2
        flush()
        assertTrue(isTransitionPending)
        assertEquals(listOf("page 1"), log)
        disposeInner()
        flush()
        assertFalse(isTransitionPending)
        assertEquals(listOf("page 1", "page 2"), log)
    }

    @Test
    fun handlersActOnTheViewTheUserSaw() = reactiveTest {
        val backend = Backend()
        val tab = signal("inbox")
        val archived = signal(emptyList<String>())
        root {
            val mail = resource(key = { tab.value }) { t -> backend.get(t) }
            renderEffect({ mail.value }) { _, _ -> }
        }
        backend.answer("inbox")
        flush()
        tab.value = "trash" // the trash hasn't loaded: the screen still shows the inbox
        flush()
        var readBack = ""
        handlerView {
            // "Archive all" on what is on screen
            archived.value = archived.value + tab.value
            readBack = archived.value.joinToString() // the handler reads its own write
        }
        assertEquals(listOf("inbox"), archived.value)
        assertEquals("inbox", readBack)
        assertEquals("trash", tab.value) // outside the handler: the latest view
    }

    @Test
    fun isTransitionPendingIsReactive() = reactiveTest {
        val backend = Backend()
        val tab = signal(1)
        val pendingLog = ArrayList<Boolean>()
        root {
            val data = resource(key = { tab.value }) { t -> backend.get(t) }
            renderEffect({ data.value }) { _, _ -> }
            renderEffect({ isTransitionPending }) { v, _ -> pendingLog += v }
        }
        backend.answer(1)
        flush()
        assertEquals(listOf(false), pendingLog)

        tab.value = 2
        flush()
        assertEquals(listOf(false, true), pendingLog)

        backend.answer(2)
        flush()
        assertEquals(listOf(false, true, false), pendingLog)
    }
}
