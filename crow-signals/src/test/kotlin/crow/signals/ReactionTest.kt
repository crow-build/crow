package crow.signals

import kotlin.test.Test
import kotlin.test.assertEquals

/** [reaction]: tracking reads made outside the flush (what draw blocks are built on). */
class ReactionTest {

    @Test
    fun aChangeToSomethingReadInvalidatesOnceThenTrackingStopsUntilTheNextTrack() = reactiveTest {
        val radius = signal(1)
        val unrelated = signal(0)
        var invalidations = 0
        val r = reaction { invalidations++ }
        assertEquals(1, r.track { radius.value })

        unrelated.value = 1
        flush()
        assertEquals(0, invalidations) // not read

        radius.value = 2
        radius.value = 3
        flush()
        assertEquals(1, invalidations) // once per change burst

        radius.value = 4
        flush()
        assertEquals(1, invalidations) // no longer tracking: nobody has drawn since

        assertEquals(4, r.track { radius.value }) // the next draw tracks again
        radius.value = 5
        flush()
        assertEquals(2, invalidations)
    }

    @Test
    fun eachTrackReplacesWhatTheLastOneRead() = reactiveTest {
        val showBadge = signal(true)
        val badge = signal("1")
        val title = signal("a")
        var invalidations = 0
        val r = reaction { invalidations++ }
        r.track { if (showBadge.value) badge.value else title.value }
        showBadge.value = false
        flush()
        assertEquals(1, invalidations)
        r.track { if (showBadge.value) badge.value else title.value } // now reads title, not badge
        badge.value = "2"
        flush()
        assertEquals(1, invalidations)
        title.value = "b"
        flush()
        assertEquals(2, invalidations)
    }

    @Test
    fun aDerivedValueRecomputingToAnEqualValueDoesNotInvalidate() = reactiveTest {
        val n = signal(2)
        val even = derived { n.value % 2 == 0 }
        var invalidations = 0
        val r = reaction { invalidations++ }
        r.track { even.value }
        n.value = 4
        flush()
        assertEquals(0, invalidations)
        n.value = 5
        flush()
        assertEquals(1, invalidations)
    }

    @Test
    fun aDrawThatAlreadySawTheChangeIsNotInvalidatedAgain() = reactiveTest {
        val color = signal(0)
        var invalidations = 0
        val r = reaction { invalidations++ }
        r.track { color.value }
        color.value = 1 // queued for the next flush...
        assertEquals(1, r.track { color.value }) // ...but a draw ran first and read the new value
        flush()
        assertEquals(0, invalidations)
    }

    @Test
    fun readsInsideUntrackAreNotRecordedAndDisposingStopsTracking() = reactiveTest {
        val a = signal(0)
        val b = signal(0)
        var invalidations = 0
        lateinit var r: Reaction
        val disposeChild = root { dispose ->
            r = reaction { invalidations++ }
            dispose
        }
        r.track { a.value + untrack { b.value } }
        b.value = 1
        flush()
        assertEquals(0, invalidations)
        disposeChild() // its owner went away (a node unmounted)
        a.value = 1
        flush()
        assertEquals(0, invalidations)
        assertEquals(0, subscribers(a))
    }

    @Test
    fun aDrawDuringATransitionShowsTheCommittedViewAndHearsTheCommit() = reactiveTest {
        val replies = LinkedHashMap<Int, kotlinx.coroutines.CompletableDeferred<String>>()
        val page = signal(1)
        var invalidations = 0
        lateinit var r: Reaction
        root {
            val items =
                resource(key = { page.value }) { p ->
                    replies.getOrPut(p) { kotlinx.coroutines.CompletableDeferred() }.await()
                }
            renderEffect({ items.value }) { _, _ -> }
            r = reaction { invalidations++ }
        }
        replies.getValue(1).complete("one")
        flush()
        page.value = 2
        flush() // a transition now holds page until page 2's data lands
        // A draw during the transition (the write's own invalidation long gone): it shows the
        // committed view, like every binding, and must still hear the commit.
        assertEquals(1, r.track { page.value })
        flush()
        assertEquals(0, invalidations)
        replies.getValue(2).complete("two")
        flush() // commits
        assertEquals(1, invalidations)
        assertEquals(2, r.track { page.value })
    }

    @Test
    fun aBlockThatThrowsKeepsListeningToWhatItReadBefore() = reactiveTest {
        val ready = signal(false)
        val data = signal(0)
        var invalidations = 0
        val r = reaction { invalidations++ }
        r.track {
            data.value
            ready.value
        } // a good draw read both
        kotlin.runCatching {
            r.track {
                if (!ready.value) error("not yet")
                data.value
            }
        } // throws before reading data
        data.value = 1
        flush()
        assertEquals(1, invalidations) // still subscribed to data
    }

    @Test
    fun writesAroundADrawReportOnceAndADisposedReactionDrawsUntracked() = reactiveTest {
        val color = signal(0)
        var invalidations = 0
        lateinit var r: Reaction
        val disposeChild = root { dispose ->
            r = reaction { invalidations++ }
            dispose
        }
        r.track { color.value }
        color.value = 1
        r.track { color.value }
        color.value = 2
        flush()
        assertEquals(1, invalidations)
        disposeChild()
        assertEquals(2, r.track { color.value }) // an exit ghost still draws
        color.value = 3
        flush()
        assertEquals(1, invalidations)
    }

    @Test
    fun ownerActiveIsReactiveAcrossParentAndChildOwners() = reactiveTest {
        lateinit var parentOwner: Owner
        lateinit var childOwner: Owner
        val parentLog = ArrayList<Boolean>()
        val childLog = ArrayList<Boolean>()

        root {
            parentOwner = currentOwner()!!
            root {
                childOwner = currentOwner()!!
            }
        }
        renderEffect({ parentOwner.active.value }) { v, _ -> parentLog += v }
        renderEffect({ childOwner.active.value }) { v, _ -> childLog += v }
        flush()
        assertEquals(listOf(true), parentLog)
        assertEquals(listOf(true), childLog)

        // Deactivating parent propagates reactively to child.
        parentOwner.setActive(false)
        flush()
        assertEquals(listOf(true, false), parentLog)
        assertEquals(listOf(true, false), childLog)

        // Deactivating child while parent is already inactive keeps child false on parent resume.
        childOwner.setActive(false)
        parentOwner.setActive(true)
        flush()
        assertEquals(listOf(true, false, true), parentLog)
        assertEquals(listOf(true, false), childLog)

        childOwner.setActive(true)
        flush()
        assertEquals(listOf(true, false, true), childLog)
    }

    @Test
    fun reactionTrackResolvesContextsFromItsOwningScope() = reactiveTest {
        val localTint = contextOf(0x000000)
        lateinit var r: Reaction
        localTint(0x112233) {
            r = reaction {}
        }
        // Outside the provider, tracking inside r must still see the provider's value.
        assertEquals(0x000000, localTint.current)
        assertEquals(0x112233, r.track { localTint.current })
    }

    @Test
    fun ownersCreatedInATrackAreDisposedByTheNextTrackAndOnDispose() = reactiveTest {
        // track() runs with the reaction as owner (context reads in draw blocks); what a draw
        // creates must not pile up frame after frame.
        val r = reaction {}
        var cleanups = 0
        repeat(100) {
            r.track {
                derived { 1 }.value
                onCleanup { cleanups++ }
            }
        }
        assertEquals(99, cleanups) // each track cleans up the previous one
        r.dispose()
        assertEquals(100, cleanups)
    }
}
