package crow.query

import crow.signals.flush
import crow.signals.loadingBoundary
import crow.signals.renderEffect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred

class InfiniteQueryTest {

    /** A list of `size` items served in pages of 2, answered by the test. */
    private class PagedServer(var size: Int) {
        val requests = ArrayList<Pair<Int, CompletableDeferred<List<String>>>>()
        var generation = 0

        suspend fun page(offset: Int): List<String> {
            val reply = CompletableDeferred<List<String>>()
            requests += offset to reply
            return reply.await()
        }

        fun answer(index: Int) {
            flush() // a page load is a coroutine: it sends its request on the next graph turn
            val (offset, reply) = requests[index]
            reply.complete((offset until minOf(offset + 2, size)).map { "g$generation:$it" })
            flush()
        }
    }

    private fun pages(server: PagedServer) =
        infiniteQuery(
            initialCursor = { _: Unit -> 0 },
            nextCursor = { page, pages -> if (page.size < 2) null else pages.sumOf { it.size } },
            policy = QueryPolicy(retries = 0),
        ) { _, offset ->
            server.page(offset)
        }

    @Test
    fun pagesLoadOneAfterAnotherUntilTheEnd() = queryTest {
        val server = PagedServer(size = 5)
        val list = pages(server)()
        val frames = ArrayList<List<String>>()
        loadingBoundary { renderEffect({ list.value.flatten() }) { v, _ -> frames += v } }
        flush()
        assertFalse(list.hasMore)
        server.answer(0)
        assertEquals(listOf("g0:0", "g0:1"), frames.last())
        assertTrue(list.hasMore)
        assertTrue(list.loadMore())
        assertFalse(list.loadMore()) // one at a time
        assertTrue(list.isLoadingMore)
        server.answer(1)
        assertFalse(list.isLoadingMore)
        list.loadMore()
        server.answer(2) // a short page: the end
        assertEquals(listOf("g0:0", "g0:1", "g0:2", "g0:3", "g0:4"), frames.last())
        assertFalse(list.hasMore)
        assertFalse(list.loadMore())
        assertEquals(listOf(0, 2, 4), server.requests.map { it.first })
    }

    @Test
    fun invalidationRefetchesTheShownPagesInOrderFromFreshCursors() = queryTest {
        val server = PagedServer(size = 10)
        val q = pages(server)
        val list = q()
        val frames = ArrayList<List<String>>()
        loadingBoundary { renderEffect({ list.value.flatten() }) { v, _ -> frames += v } }
        flush()
        server.answer(0)
        list.loadMore()
        server.answer(1)
        server.generation = 1 // the server's data changed
        q.invalidate(Unit)
        flush()
        assertEquals(
            listOf("g0:0", "g0:1", "g0:2", "g0:3"),
            frames.last(),
        ) // old pages stay meanwhile
        server.answer(2) // page 1 again, then page 2 from the cursor page 1 returned
        assertEquals(listOf(0, 2, 0, 2), server.requests.map { it.first })
        assertEquals(
            listOf("g0:0", "g0:1", "g0:2", "g0:3"),
            frames.last(),
        ) // never half old, half new
        server.answer(3)
        assertEquals(
            listOf("g1:0", "g1:1", "g1:2", "g1:3"),
            frames.last(),
        ) // replaced at once, never half old
    }

    @Test
    fun aPageLoadingWhileTheListIsInvalidatedIsDiscarded() = queryTest {
        val server = PagedServer(size = 10)
        val q = pages(server)
        val list = q()
        val frames = ArrayList<List<String>>()
        loadingBoundary { renderEffect({ list.value.flatten() }) { v, _ -> frames += v } }
        flush()
        server.answer(0)
        list.loadMore() // request 1 in flight…
        flush()
        q.invalidate(Unit) // …when the list is invalidated
        flush()
        server.answer(1)
        assertEquals(listOf("g0:0", "g0:1"), frames.last()) // the stale page was not appended
        server.answer(2)
        assertEquals(listOf("g0:0", "g0:1"), frames.last())
        assertTrue(list.loadMore())
    }
}
