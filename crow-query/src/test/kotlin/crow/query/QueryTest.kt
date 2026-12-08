package crow.query

import crow.signals.Action
import crow.signals.LoadingBoundary
import crow.signals.action
import crow.signals.catchErrors
import crow.signals.currentOwner
import crow.signals.flush
import crow.signals.isTransitionPending
import crow.signals.loadingBoundary
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred

/**
 * The decisions of the crow-query design review (docs/proposal/reviews/query-gemini.md), one test
 * each.
 */
class QueryTest {

    private fun QueryEnv.details(policy: QueryPolicy = QueryPolicy(retries = 0)) =
        query(policy) { name: String -> api.get(name) }

    /** Shows [resource] under its own boundary; returns the frames and the boundary. */
    private fun show(read: () -> String): Pair<ArrayList<String>, LoadingBoundary> {
        val frames = ArrayList<String>()
        lateinit var boundary: LoadingBoundary
        loadingBoundary { b ->
            boundary = b
            renderEffect({ read() }) { v, _ -> frames += v }
        }
        return frames to boundary
    }

    @Test
    fun aColdMissWaitsUnderLoadingThenShows() = queryTest {
        val q = details()
        val info = q("ada")
        val (frames, boundary) = show { info.value }
        flush()
        assertTrue(boundary.isLoading.value)
        assertEquals(1, api.calls.size)
        api.answer(0)
        assertEquals(listOf("v(ada)"), frames)
        assertFalse(boundary.isLoading.value)
    }

    @Test
    fun observersOfOneKeyShareOneFetchAndOneObserverLeavingDoesNotCancelIt() = queryTest {
        val q = details()
        val first = root { dispose -> q("ada").also { show { it.value } } to dispose }
        val (frames) = q("ada").let { r -> show { r.value } }
        flush()
        assertEquals(1, api.calls.size) // deduplicated
        first.second() // the first screen goes away mid-load
        flush()
        assertEquals(1, api.open.size) // still wanted by the second
        api.answer(0)
        assertEquals(listOf("v(ada)"), frames)
    }

    @Test
    fun cachedDataShowsAtOnceAndRevalidatesInTheBackgroundWithoutHolding() = queryTest {
        val q = details()
        root { dispose ->
            q("ada").let { r -> show { r.value } }
            flush()
            api.answer(0, "old")
            dispose()
        }
        flush()
        val info = q("ada") // stale (staleTime 0): shown now, refetched quietly
        val (frames, boundary) = show { info.value }
        val fetching = ArrayList<Boolean>()
        renderEffect({ info.isFetching }) { v, _ -> fetching += v }
        flush()
        assertEquals(listOf("old"), frames)
        assertFalse(boundary.isLoading.value)
        assertFalse(info.isPending) // nothing held
        assertFalse(isTransitionPending)
        assertEquals(listOf(true), fetching)
        api.answer(1, "new")
        assertEquals(listOf("old", "new"), frames)
        assertEquals(listOf(true, false), fetching)
    }

    @Test
    fun freshDataIsNotRefetched() = queryTest {
        val q = details(QueryPolicy(staleTime = 1.minutes, retries = 0))
        root { dispose ->
            q("ada").let { r -> show { r.value } }
            flush()
            api.answer(0)
            dispose()
        }
        clock.advance(30_000)
        val (frames) = q("ada").let { r -> show { r.value } }
        flush()
        assertEquals(listOf("v(ada)"), frames)
        assertEquals(1, api.calls.size)
        clock.advance(31_000) // now stale: the next observer revalidates
        q("ada").let { r -> show { r.value } }
        flush()
        assertEquals(2, api.calls.size)
    }

    @Test
    fun switchingToAnUncachedKeyHoldsThePreviousDataAndACachedKeyShowsAtOnce() = queryTest {
        val q = details(QueryPolicy(staleTime = Duration.INFINITE, retries = 0))
        val name = signal("ada")
        val info = q { name.value }
        val (frames) = show { "${name.value}=${info.value}" }
        flush()
        api.answer(0)
        name.value = "grace"
        flush()
        assertTrue(isTransitionPending)
        assertEquals(listOf("ada=v(ada)"), frames) // held: one consistent view
        assertTrue(info.isPending)
        api.answer(1)
        assertFalse(isTransitionPending)
        assertEquals(listOf("ada=v(ada)", "grace=v(grace)"), frames)
        name.value = "ada" // cached and fresh: no fetch, no hold
        flush()
        assertFalse(isTransitionPending)
        assertEquals(2, api.calls.size)
        assertEquals("ada=v(ada)", frames.last())
    }

    @Test
    fun aResponseThatLeftBeforeAMutationNeverOverwritesIt() = queryTest {
        val q = details()
        val info = q("ada")
        val (frames) = show { info.value }
        flush()
        api.answer(0, "v1")
        info.reload() // a background revalidation leaves with the pre-mutation state…
        flush()
        q.set("ada", "v2-from-mutation") // …then a mutation's reply is written
        flush()
        api.answer(1, "v1-stale") // and the old response arrives late
        assertEquals(listOf("v1", "v2-from-mutation"), frames)
    }

    @Test
    fun anOptimisticMutationShowsAtOnceAndRevertsWhenItFails() = queryTest {
        val q = details()
        val info = q("ada")
        val (frames) = show { info.value }
        flush()
        api.answer(0, "Ada")
        val server = CompletableDeferred<Unit>()
        val rename: Action<String, Unit> = action { nick ->
            q.optimistic("ada") { nick }
            server.await()
            throw IllegalStateException("rejected")
        }
        rename("Countess")
        flush()
        assertEquals(listOf("Ada", "Countess"), frames)
        server.complete(Unit)
        flush()
        assertEquals(listOf("Ada", "Countess", "Ada"), frames)
    }

    @Test
    fun anAwaitedInvalidationKeepsTheOverlayUntilServerTruthLands() = queryTest {
        val q = details()
        val info = q("ada")
        val (frames) = show { info.value }
        flush()
        api.answer(0, "Ada")
        val server = CompletableDeferred<Unit>()
        val rename: Action<String, Unit> = action { nick ->
            q.optimistic("ada") { nick }
            server.await() // the server applies the rename
            q.invalidate("ada").await()
        }
        val done = rename("Countess")
        flush()
        server.complete(Unit)
        flush()
        assertEquals(listOf("Ada", "Countess"), frames) // no flash back to "Ada" while refetching
        assertFalse(done.isCompleted)
        api.answer(1, "Countess")
        assertTrue(done.isCompleted)
        assertEquals(
            listOf("Ada", "Countess"),
            frames,
        ) // server truth equals the overlay: nothing to repaint
    }

    @Test
    fun failedLoadsRetryWithBackoffThenReachTheErrorBoundary() = queryTest {
        val q =
            query(
                QueryPolicy(retries = 2, retryDelay = { attempt -> (attempt * 100).milliseconds })
            ) { name: String ->
                api.get(name)
            }
        val errors = ArrayList<String>()
        catchErrors({ errors += it.message.orEmpty() }) {
            q("ada").let { r -> show { r.value } }
        }
        flush()
        api.fail(0)
        assertEquals(1, api.calls.size) // waiting 100 ms
        clock.advance(100)
        assertEquals(2, api.calls.size)
        api.fail(1)
        clock.advance(199)
        assertEquals(2, api.calls.size)
        clock.advance(1)
        api.fail(2, "down")
        assertEquals(listOf("down"), errors)
    }

    @Test
    fun aFailedRevalidationKeepsTheDataAndReportsItsError() = queryTest {
        val q = details()
        val info = q("ada")
        val (frames) = show { info.value }
        flush()
        api.answer(0, "Ada")
        info.reload()
        flush()
        api.fail(1, "offline")
        assertEquals(listOf("Ada"), frames)
        assertEquals("offline", info.refreshError?.message)
        info.reload()
        flush()
        api.answer(2, "Ada")
        assertNull(info.refreshError)
    }

    @Test
    fun anErrorWithNoDataIsRetriedByTheNextObserver() = queryTest {
        val q = details()
        root { dispose ->
            catchErrors({}) { q("ada").let { r -> show { r.value } } }
            flush()
            api.fail(0)
            dispose() // an Errored boundary's retry remounts its content: a new observer
        }
        flush()
        val (frames) = q("ada").let { r -> show { r.value } }
        flush()
        assertEquals(2, api.calls.size)
        api.answer(1)
        assertEquals(listOf("v(ada)"), frames)
    }

    @Test
    fun unobservedEntriesExpireAfterGcTimeUnlessObservedAgain() = queryTest {
        val q = details(QueryPolicy(gcTime = 1.minutes, retries = 0))
        root { dispose ->
            q("ada").let { r -> show { r.value } }
            flush()
            api.answer(0)
            dispose()
        }
        flush()
        clock.advance(59_000)
        assertEquals(1, client.size)
        root { dispose ->
            q("ada").let { r -> show { r.value } } // back before expiry: the timer is cancelled
            flush()
            clock.advance(120_000)
            assertEquals(1, client.size)
            dispose()
        }
        flush()
        clock.advance(60_000)
        assertEquals(0, client.size)
    }

    @Test
    fun theEntryCapDropsTheLeastRecentlyUsedUnobservedEntries() =
        queryTest(maxEntries = 2) {
            val q = details()
            val shown = q("shown") // observed: never dropped
            show { shown.value }
            flush()
            api.answer(0)
            q.prefetch("a")
            flush()
            api.answer(1)
            q.prefetch("b") // over the cap: "a" (unobserved, least recently used) goes
            flush()
            assertEquals(2, client.size)
            assertNull(q.peek("a"))
            assertEquals("v(shown)", q.peek("shown"))
        }

    @Test
    fun trimDropsWhatIsNotShownAndClearReloadsWhatIs() = queryTest {
        val q = details()
        val info = q("shown")
        val (frames) = show { info.value }
        flush()
        api.answer(0)
        q.prefetch("hidden")
        flush()
        api.answer(1)
        assertEquals(2, client.size)
        client.trim()
        assertEquals(1, client.size)
        client.clear() // signing out: the next user must not see this data
        flush()
        assertEquals(3, api.calls.size)
        api.answer(2, "other user")
        assertEquals("other user", frames.last())
    }

    @Test
    fun foregroundRevalidatesOnlyStaleDataOnActiveScreens() = queryTest {
        val q = details(QueryPolicy(staleTime = 1.minutes, retries = 0))
        lateinit var hiddenScreen: crow.signals.Owner
        q("active").let { r -> show { r.value } }
        root {
            hiddenScreen = currentOwner()!!
            q("covered").let { r -> show { r.value } }
        }
        flush()
        api.answer(0)
        api.answer(1)
        client.onForeground()
        flush()
        assertEquals(2, api.calls.size) // still fresh
        clock.advance(61_000)
        hiddenScreen.setActive(false) // a screen covered by another one
        client.onForeground()
        flush()
        assertEquals(listOf<Any?>("active", "covered", "active"), api.calls.map { it.key })
    }

    @Test
    fun aFirstLoadNobodyWaitsForIsCancelled() = queryTest {
        val q = details()
        root { dispose ->
            q("ada").let { r -> show { r.value } }
            flush()
            dispose()
        }
        flush()
        assertTrue(api.calls[0].cancelled)
    }

    @Test
    fun aPrefetchedKeyRendersWithoutWaiting() = queryTest {
        val q = details(QueryPolicy(staleTime = 1.minutes, retries = 0))
        val ready = q.prefetch("ada") // on tap, before navigating
        flush()
        api.answer(0)
        assertTrue(ready.isCompleted)
        val (frames, boundary) = q("ada").let { r -> show { r.value } }
        flush()
        assertFalse(boundary.isLoading.value)
        assertEquals(listOf("v(ada)"), frames)
        assertEquals(1, api.calls.size)
    }

    @Test
    fun aPrefetchAwaitedAcrossAnUnobservedInvalidateStillCompletes() = queryTest {
        // Found by Gemini's audit: the invalidate superseded the prefetch's fetch and, with no
        // observers, started none, so whoever awaited the prefetch waited forever.
        val q = details(QueryPolicy(staleTime = 1.minutes, retries = 0))
        val ready = q.prefetch("ada")
        flush()
        q.invalidate("ada")
        flush()
        api.answer(0) // the superseded response: discarded
        flush()
        assertFalse(ready.isCompleted)
        assertEquals(2, api.calls.size, "the invalidate refetches for the waiting prefetch")
        api.answer(1)
        flush()
        assertTrue(ready.isCompleted)
    }

    @Test
    fun optimisticWritesBelongInActions() = queryTest {
        val q = details()
        q("ada").let { r -> show { r.value } }
        flush()
        api.answer(0)
        assertFailsWith<IllegalStateException> { q.optimistic("ada") { "x" } }
    }

    @Test
    fun queriesNeedAProvidedClient() {
        root { dispose ->
            val q = query { name: String -> name }
            val error = assertFailsWith<crow.signals.ContextNotFoundException> { q("ada") }
            assertTrue(error.message!!.contains("LocalQueryClient"))
            dispose()
        }
    }

    @Test
    fun staleQueryRevalidatesWhenCoveredOwnerBecomesActiveAgain() = queryTest {
        val q = details(QueryPolicy(staleTime = 1.minutes, retries = 0))
        lateinit var screenOwner: crow.signals.Owner
        lateinit var shown: QueryResource<String>
        root {
            screenOwner = currentOwner()!!
            shown = q("ada")
            show { shown.value }
        }
        flush()
        api.answer(0, "v1")
        flush()
        assertEquals("v1", shown.peek())
        assertEquals(1, api.calls.size)

        // Cover the screen; time passes past staleTime while dormant — no fetch yet.
        screenOwner.setActive(false)
        flush()
        clock.advance(2.minutes.inWholeMilliseconds)
        flush()
        assertEquals(1, api.calls.size)

        // Reveal the screen: owner.active flips false -> true and triggers background revalidation.
        screenOwner.setActive(true)
        flush()
        assertEquals(2, api.calls.size)
        api.answer(1, "v2")
        flush()
        assertEquals("v2", shown.peek())

        // Covering and revealing again while still fresh must NOT refetch.
        screenOwner.setActive(false)
        flush()
        clock.advance(10L)
        screenOwner.setActive(true)
        flush()
        assertEquals(2, api.calls.size)
    }

    @Test
    fun revalidateOnForegroundFalseSkipsOwnerActiveResumeAndRootReactivation() = queryTest {
        val noForegroundQuery =
            details(QueryPolicy(staleTime = 1.minutes, retries = 0, revalidateOnForeground = false))
        val foregroundQuery =
            details(QueryPolicy(staleTime = 1.minutes, retries = 0, revalidateOnForeground = true))
        lateinit var appRootOwner: crow.signals.Owner
        lateinit var screenOwner: crow.signals.Owner
        lateinit var staticRes: QueryResource<String>
        lateinit var liveRes: QueryResource<String>
        root {
            appRootOwner = currentOwner()!!
            root {
                screenOwner = currentOwner()!!
                staticRes = noForegroundQuery("ada")
                liveRes = foregroundQuery("grace")
                show { "${staticRes.value}|${liveRes.value}" }
            }
        }
        flush()
        api.answer(0, "ada-v1")
        api.answer(1, "grace-v1")
        flush()
        assertEquals("ada-v1", staticRes.peek())
        assertEquals("grace-v1", liveRes.peek())
        assertEquals(2, api.calls.size)

        // Simulate app backgrounding (root owner deactivated) past staleTime, then foregrounding.
        appRootOwner.setActive(false)
        flush()
        clock.advance(2.minutes.inWholeMilliseconds)
        flush()
        appRootOwner.setActive(true)
        flush()

        // Only the revalidateOnForeground=true query refetches; the false one stays untouched.
        assertEquals(3, api.calls.size)
        assertEquals("grace", api.calls[2].key)
        api.answer(2, "grace-v2")
        flush()
        assertEquals("grace-v2", liveRes.peek())
        assertEquals("ada-v1", staticRes.peek())

        // Screen-level cover/reveal also honors revalidateOnForeground=false.
        screenOwner.setActive(false)
        flush()
        clock.advance(2.minutes.inWholeMilliseconds)
        screenOwner.setActive(true)
        flush()
        assertEquals(4, api.calls.size)
        assertEquals("grace", api.calls[3].key)
        api.answer(3, "grace-v3")
        flush()
        assertEquals("ada-v1", staticRes.peek())
        assertEquals("grace-v3", liveRes.peek())
    }
}
