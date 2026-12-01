package crow.router

import crow.signals.Reactivity
import crow.signals.Scheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RouterRestoreHardeningTest {

    private data object Home : Route {
        override val url: String = "/"
    }

    private data object Settings : Route {
        override val url: String = "/settings"
    }

    private fun testTable(): RouteTable {
        val homeSpec =
            RouteSpec(
                id = "index",
                pattern = "/",
                type = Home::class,
                decode = { _, _, _ -> Home },
                identity = { Home },
                render = { _, _ -> },
            )
        val settingsSpec =
            RouteSpec(
                id = "settings",
                pattern = "/settings",
                type = Settings::class,
                decode = { _, _, _ -> Settings },
                identity = { Settings },
                render = { _, _ -> },
            )
        return RouteTable(
            pages = listOf(homeSpec, settingsSpec),
            initial = Home,
        )
    }

    @Test
    fun malformedSavedPayloadsNeverThrowAndFallBackCleanly() {
        Reactivity.scheduler = Scheduler.Manual
        val errors = ArrayList<Throwable>()
        val router = Router(testTable(), onRestoreError = { errors += it })

        // Wrong version / non-list payloads
        assertFalse(router.restore("corrupt"))
        assertFalse(router.restore(listOf(999, "test-v1", null)))
        assertEquals(Home, router.current)

        // Truncated 404 and tabs lists inside a v1 save envelope must not throw
        // IndexOutOfBoundsException.
        val truncatedPayload =
            listOf(
                1,
                "test-v1",
                listOf(
                    10L,
                    listOf(1L, 2L, 3L),
                    listOf(listOf("404"), listOf("tabs"), "/settings"),
                ),
            )
        assertTrue(router.restore(truncatedPayload))
        assertEquals(Settings, router.current)
        assertEquals(1, router.root.entries.size)
        assertEquals(3L, router.root.top.id)
    }
}
