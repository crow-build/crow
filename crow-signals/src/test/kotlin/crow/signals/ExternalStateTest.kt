package crow.signals

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred

/**
 * The three guarantees libraries that bridge outside state (crow-query) build on: external signals
 * aren't transactional, resources answered synchronously don't hold, and actions read the contexts
 * of the place that created them.
 */
class ExternalStateTest {

    @Test
    fun externalWritesInsideAnActionApplyAtOnceAndSurviveItsFailure() = reactiveTest {
        val cache = externalSignal("empty")
        val draft = signal("old")
        val frames = ArrayList<String>()
        val server = CompletableDeferred<Unit>()
        lateinit var save: Action<Unit, Unit>
        root {
            renderEffect({ "${cache.value}/${draft.value}" }) { v, _ -> frames += v }
            save = action {
                cache.value = "filled" // the outside world changed: everyone sees it now
                draft.value = "new" // app state: staged until the action commits
                server.await()
                throw IllegalStateException("rejected")
            }
        }
        save(Unit)
        flush()
        assertEquals("filled", cache.value)
        assertEquals(listOf("empty/old", "filled/old"), frames)
        server.complete(Unit)
        flush()
        assertEquals("filled", cache.value) // a failed action can't un-fill a cache
        assertEquals("old", draft.value)
        assertEquals(listOf("empty/old", "filled/old"), frames)
    }

    @Test
    fun aResourceAnsweredSynchronouslyDoesNotJoinAnotherTransition() = reactiveTest {
        val replies = LinkedHashMap<Int, CompletableDeferred<String>>()
        val page = signal(1)
        val cached = externalSignal("v1", lane = Lane.Immediate)
        val screen = LinkedHashMap<String, String>()
        val pendingSeen = ArrayList<Boolean>()
        root {
            val list =
                resource(key = { page.value }) { p ->
                    replies.getOrPut(p) { CompletableDeferred() }.await()
                }
            // A cache projection: answers without suspending whenever it has the data.
            val detail = resource { cached.value }
            renderEffect({ list.value }) { v, _ -> screen["list"] = v }
            renderEffect({ detail.value }) { v, _ -> screen["detail"] = v }
            renderEffect({ detail.isPending }) { v, _ -> pendingSeen += v }
        }
        replies.getOrPut(1) { CompletableDeferred() }.complete("page 1")
        flush()
        page.value = 2 // the list starts loading: a transition is held
        flush()
        assertTrue(isTransitionPending)

        cached.value = "v2" // fresh data lands in the cache meanwhile
        flush()
        assertEquals("v2", screen["detail"]) // shown at once, not held behind the list
        assertEquals("page 1", screen["list"])
        assertEquals(listOf(false), pendingSeen) // and no pending flash

        replies.getValue(2).complete("page 2")
        flush()
        assertFalse(isTransitionPending)
        assertEquals("page 2", screen["list"])
    }

    @Test
    fun aResourceThatSuspendsStillHoldsAsBefore() = reactiveTest {
        val replies = LinkedHashMap<Int, CompletableDeferred<String>>()
        val id = signal(1)
        val screen = ArrayList<String>()
        root {
            val user =
                resource(key = { id.value }) { k ->
                    replies.getOrPut(k) { CompletableDeferred() }.await()
                }
            renderEffect({ "${id.value}:${user.value}" }) { v, _ -> screen += v }
        }
        replies.getOrPut(1) { CompletableDeferred() }.complete("ada")
        flush()
        id.value = 2
        flush()
        assertTrue(isTransitionPending)
        assertEquals(listOf("1:ada"), screen)
        replies.getValue(2).complete("grace")
        flush()
        assertEquals(listOf("1:ada", "2:grace"), screen)
    }

    @Test
    fun contextsReadInsideAnActionComeFromWhereItWasCreated() = reactiveTest {
        val LocalEndpoint = contextOf<String>()
        val server = CompletableDeferred<Unit>()
        val seen = ArrayList<String>()
        lateinit var send: Action<Unit, Unit>
        root {
            LocalEndpoint("https://api.example") {
                send = action {
                    seen += LocalEndpoint.current
                    server.await()
                    seen += LocalEndpoint.current // still resolves after resuming
                }
            }
        }
        send(Unit)
        flush()
        server.complete(Unit)
        flush()
        assertEquals(listOf("https://api.example", "https://api.example"), seen)
    }
}
