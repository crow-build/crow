package crow.signals

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred

/**
 * RFC §5.9: actions are transactions; optimistic overlays; until { } reads the authoritative view.
 */
class ActionTest {

    @Test
    fun writesCommitTogetherWhenTheActionCompletes() = reactiveTest {
        val first = signal("Ada")
        val last = signal("Byron")
        val frames = ArrayList<String>()
        val server = CompletableDeferred<Unit>()
        lateinit var rename: Action<Unit, Unit>
        var seenInside = ""
        root {
            renderEffect({ "${first.value} ${last.value}" }) { v, _ -> frames += v }
            rename = action {
                first.value = "Grace"
                seenInside = "${first.value} ${last.value}" // the action reads its own writes
                server.await()
                last.value = "Hopper"
            }
        }
        rename(Unit)
        flush()
        assertEquals("Grace Byron", seenInside)
        assertEquals(listOf("Ada Byron"), frames) // nobody else sees staged writes
        assertEquals("Ada", first.value)
        assertTrue(rename.isPending)
        server.complete(Unit)
        flush()
        assertEquals(listOf("Ada Byron", "Grace Hopper"), frames) // one frame, both writes
        assertFalse(rename.isPending)
    }

    @Test
    fun aFailedActionDiscardsItsWritesAndOverlays() = reactiveTest {
        val title = signal("draft")
        val shown = optimistic(title)
        val frames = ArrayList<String>()
        val server = CompletableDeferred<Unit>()
        lateinit var save: Action<String, Unit>
        root {
            renderEffect({ shown.value }) { v, _ -> frames += v }
            save = action { text ->
                shown.set(text)
                title.value = text
                server.await()
                error("409 conflict")
            }
        }
        val run = save("final")
        flush()
        assertEquals(listOf("draft", "final"), frames) // the overlay shows at once
        server.complete(Unit)
        flush()
        assertEquals(listOf("draft", "final", "draft"), frames) // reverted
        assertEquals("draft", title.value)
        assertEquals("409 conflict", save.error?.message)
        assertTrue(run.isCompleted) // failed: awaiting it throws the error
    }

    @Test
    fun aSuccessfulOptimisticUpdateNeverFlickersBack() = reactiveTest {
        val likes = signal(10)
        val shown = optimistic(likes)
        val frames = ArrayList<Int>()
        val server = CompletableDeferred<Int>()
        lateinit var like: Action<Unit, Unit>
        root {
            renderEffect({ shown.value }) { v, _ -> frames += v }
            like = action {
                shown.set(likes.value + 1)
                likes.value = server.await() // the server's count
            }
        }
        like(Unit)
        flush()
        server.complete(11)
        flush()
        // Never back to 10 in between (the commit may re-run the binding with the same value:
        // effects don't compare values).
        assertEquals(10, frames.first())
        assertTrue(frames.drop(1).all { it == 11 }, "$frames")
    }

    @Test
    fun untilWaitsForTheAuthoritativeSourceNotTheActionsOwnOverlay() = reactiveTest {
        // Solid 2.0 pitfall: an optimistic write must not acknowledge itself.
        val messages = signal(listOf("hi"))
        val shown = optimistic(messages)
        var confirmedBy = ""
        lateinit var send: Action<String, Unit>
        root {
            send = action { text ->
                shown.set(messages.value + text)
                confirmedBy = until { messages.value.lastOrNull()?.takeIf { it == text } }
            }
        }
        send("yo")
        flush()
        assertEquals(listOf("hi", "yo"), shown.value) // overlay visible
        assertEquals("", confirmedBy)
        assertTrue(send.isPending)
        messages.value = listOf("hi", "yo") // the socket echoes it back
        flush()
        assertEquals("yo", confirmedBy)
        assertFalse(send.isPending)
        assertEquals(listOf("hi", "yo"), shown.value)
    }

    @Test
    fun disposingTheOwnerCancelsRunsAndRevertsOverlays() = reactiveTest {
        val n = signal(1)
        val shown = optimistic(n)
        val never = CompletableDeferred<Unit>()
        lateinit var act: Action<Unit, Unit>
        val dispose = root { d ->
            act = action {
                shown.set(99)
                n.value = 2
                never.await()
            }
            d
        }
        act(Unit)
        flush()
        assertEquals(99, shown.value)
        dispose()
        flush()
        assertEquals(1, shown.value)
        assertEquals(1, n.value)
        assertNull(act.error) // cancellation is not an error
    }

    @Test
    fun readModifyWritesInsideAnActionBuildOnItsOwnWrites() = reactiveTest {
        val count = signal(0)
        lateinit var bump: Action<Unit, Unit>
        root {
            bump = action {
                count.update { it + 1 }
                count.update { it + 1 }
            }
        }
        bump(Unit)
        flush()
        assertEquals(2, count.value)
    }

    @Test
    fun derivedValuesInsideAnActionSeeItsWrites() = reactiveTest {
        val price = signal(10)
        val qty = signal(1)
        var totalInside = 0
        lateinit var buy: Action<Unit, Unit>
        root {
            val total = derived { price.value * qty.value }
            buy = action {
                qty.value = 3
                totalInside = total.value
            }
        }
        buy(Unit)
        flush()
        assertEquals(30, totalInside)
    }
}
