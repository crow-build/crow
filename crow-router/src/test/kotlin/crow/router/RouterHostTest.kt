package crow.router

import crow.runtime.BackDispatcher
import crow.runtime.LocalBack
import crow.runtime.LocalSavedState
import crow.runtime.NavTransition
import crow.runtime.Once
import crow.runtime.SavedStateRegistry
import crow.runtime.ScreenChange
import crow.runtime.Ui
import crow.runtime.UiRegion
import crow.runtime.UiScope
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.runtime.savedState
import crow.signals.Reactivity
import crow.signals.Read
import crow.signals.Scheduler
import crow.signals.Signal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A recording UI: what's drawn is the text of revealed, non-dormant regions. */
private open class Screen : UiScope {
    val children = ArrayList<Any>()

    override fun openRegion(): UiRegion = Region().also { children += it }

    fun render(): String =
        children
            .joinToString(" ") { c ->
                when (c) {
                    is Label -> c.text
                    is Region -> if (c.shown && !c.asleep) c.render() else ""
                    else -> ""
                }
            }
            .trim()
            .replace(Regex(" +"), " ")
}

private class Region : Screen(), UiRegion {
    var shown = true
    var asleep = false
    override val scope: UiScope
        get() = this

    override fun clear() = children.clear()

    override fun setRevealed(revealed: Boolean) {
        shown = revealed
    }

    override fun setDormant(dormant: Boolean) {
        asleep = dormant
    }

    override fun setInert(inert: Boolean) {}

    override fun openChild(before: UiRegion?): UiRegion =
        Region().also {
            children.add(if (before == null) children.size else children.indexOf(before), it)
        }

    override fun moveChild(child: UiRegion, before: UiRegion?) {
        children.remove(child)
        children.add(if (before == null) children.size else children.indexOf(before), child)
    }

    override fun removeChild(child: UiRegion) {
        children.remove(child)
    }
}

private class Label(var text: String)

/** What the pages did, across a test. */
private object Log {
    val mounts = ArrayList<String>()
    val drafts = HashMap<String, Signal<String>>()
    val focused = HashMap<String, Boolean>()
}

private enum class HTab {
    Home,
    Inbox,
}

private data object HHome : Route {
    override val url = "/home"
}

private data object HInbox : Route {
    override val url = "/inbox"
}

private data class HMessage(val id: Int, val view: String = "thread") : Route {
    override val url
        get() =
            buildUrl(
                "/inbox/{id}",
                mapOf("id" to id.toString()),
                query = listOf("view" to view.takeIf { it != "thread" }),
            )
}

private data object HNew : Route {
    override val url = "/new"
}

private data object HVault : Route {
    override val url = "/vault"
}

private data object HLogin : Route {
    override val url = "/login"
}

/** A page: its URL as text (following its live query), a saved draft, and whether it's focused. */
@Ui
private fun HPage(@Once name: String, route: @Once Read<Route>) {
    val label = Label(name)
    (currentUiScope() as Screen).children += label
    Log.mounts += name
    onCleanup { Log.mounts += "-$name" }
    Log.drafts[name] = savedState("draft", "")
    renderEffect({ route.value.url }) { url, _ -> label.text = url }
    renderEffect({ isRouteFocused() }) { f, _ -> Log.focused[name] = f }
}

@Ui
private fun HTabs(@Once tabs: TabsScope) {
    val bar = Label("")
    (currentUiScope() as Screen).children += bar
    renderEffect({ tabs.selected }) { s, _ ->
        bar.text =
            "[" +
                tabs.tabs
                    .mapIndexed { i, t -> if (i == s) t.name.uppercase() else t.name }
                    .joinToString("|") +
                "]"
    }
    SelectedTab(tabs)
}

@Ui
private fun Splash() {
    (currentUiScope() as Screen).children += Label("splash")
}

/** A transition that finishes at once and logs `"<name> <change>"`. */
private class Recording(private val name: String, private val log: MutableList<String>) :
    NavTransition {
    override fun animate(region: UiRegion, change: ScreenChange, modal: Boolean, done: () -> Unit) {
        log += "$name $change"
        done()
    }
}

private val unlocked = signal(true)

private fun hTable(): RouteTable {
    fun <R : Route> spec(
        pattern: String,
        type: kotlin.reflect.KClass<R>,
        chain: List<TabStep> = emptyList(),
        config: RouteConfig<R> = RouteConfig(),
        identity: (R) -> Any = { Unit },
        decode: (Map<String, String>, Map<String, String>, List<String>) -> R?,
    ) =
        RouteSpec(
            pattern,
            pattern,
            type,
            chain,
            config,
            decode = decode,
            identity = identity,
            render = { r, scope -> invokeUi({ HPage(pattern, r) }, scope) },
        )
    val tabs =
        TabsSpec(
            "_group_main",
            listOf(TabSpec("home", HHome), TabSpec("inbox", HInbox)),
            render = { t, scope -> invokeUi({ HTabs(t) }, scope) },
        )
    return RouteTable(
        pages =
            listOf(
                spec("/home", HHome::class, listOf(TabStep("_group_main", 0))) { _, _, _ -> HHome },
                spec("/inbox", HInbox::class, listOf(TabStep("_group_main", 1))) { _, _, _ ->
                    HInbox
                },
                spec(
                    "/inbox/{id}",
                    HMessage::class,
                    listOf(TabStep("_group_main", 1)),
                    routeConfig { deepLink = true },
                    identity = { it.id },
                ) { p, q, _ ->
                    HMessage(RouteCodec.int(p["id"]) ?: return@spec null, q["view"] ?: "thread")
                },
                spec(
                    "/new",
                    HNew::class,
                    config = routeConfig { presentation = Presentation.Sheet },
                ) { _, _, _ ->
                    HNew
                },
                spec(
                    "/vault",
                    HVault::class,
                    config = routeConfig { guard = { unlocked.value } },
                ) { _, _, _ ->
                    HVault
                },
                spec("/login", HLogin::class) { _, _, _ -> HLogin },
            ),
        tabs = listOf(tabs),
        initial = HHome,
    )
}

class RouterHostTest {
    private class Running(
        val router: Router,
        val screen: Screen,
        val back: BackDispatcher,
        val registry: SavedStateRegistry,
        val dispose: () -> Unit,
    )

    private fun host(
        registry: SavedStateRegistry = SavedStateRegistry(),
        ready: () -> Boolean = { true },
        transition: NavTransition? = null,
        transitionFor: ((below: Route?, above: Route) -> NavTransition?)? = null,
        body: (Running) -> Unit,
    ) {
        Reactivity.scheduler = Scheduler.Manual
        Log.mounts.clear()
        Log.drafts.clear()
        Log.focused.clear()
        root { dispose ->
            val router = Router(hTable(), ready = ready, onDenied = { HLogin })
            val screen = Screen()
            val back = BackDispatcher()
            LocalBack(back) {
                LocalSavedState(registry) {
                    invokeUi(
                        {
                            RouterHost(
                                router,
                                transition = transition,
                                transitionFor = transitionFor,
                                splash = { Splash() },
                            )
                        },
                        screen,
                    )
                }
            }
            flush()
            body(Running(router, screen, back, registry, dispose))
            dispose()
        }
    }

    @Test
    fun transitionForSeesTheScreenBeingLeftAndAPopLeavesTheWayItCame() {
        val log = ArrayList<String>()
        val asked = ArrayList<String>()
        val viewer = Recording("viewer", log)
        host(
            transition = Recording("plain", log),
            transitionFor = { below, above ->
                asked += "${below?.url} > ${above.url}"
                if (below == HInbox && above is HMessage) viewer else null
            },
        ) { r ->
            r.router.navigate(HInbox)
            flush()
            log.clear()
            asked.clear()

            r.router.push(HMessage(1))
            flush()
            assertEquals(listOf("/inbox > /inbox/1"), asked)
            assertEquals(
                listOf("viewer Cover", "viewer Enter"),
                log,
                "picked for the screen left as well as the one arriving",
            )

            log.clear()
            asked.clear()
            assertTrue(r.back.dispatch())
            flush()
            assertEquals(listOf("/inbox > /inbox/1"), asked, "a pop asks with the push's pair")
            assertEquals(listOf("viewer Exit", "viewer Reveal"), log)

            log.clear()
            asked.clear()
            r.router.push(HNew)
            flush()
            assertEquals(
                listOf("/inbox > /new"),
                asked,
                "the tabs layout below counts as the page its tab shows",
            )
            assertEquals(
                listOf("plain Enter"),
                log,
                "null falls back to the host's transition (a sheet covers nothing)",
            )
        }
    }

    @Test
    fun tabsStayMountedAndDormantWhileAnotherIsSelected() = host { r ->
        assertEquals("[HOME|inbox] /home", r.screen.render())
        r.router.navigate(HInbox)
        flush()
        assertEquals("[home|INBOX] /inbox", r.screen.render(), "the home tab is dormant: not drawn")
        r.router.navigate(HHome)
        flush()
        assertEquals("[HOME|inbox] /home", r.screen.render())
        assertEquals(listOf("/home", "/inbox"), Log.mounts, "switching back remounts nothing")
    }

    @Test
    fun aQueryChangeUpdatesTheScreenInPlace() = host { r ->
        r.router.push(HMessage(4))
        flush()
        assertEquals("[home|INBOX] /inbox/4", r.screen.render())
        r.router.navigate(HMessage(4, view = "raw"))
        flush()
        assertEquals("[home|INBOX] /inbox/4?view=raw", r.screen.render())
        assertEquals(1, Log.mounts.count { it == "/inbox/{id}" }, "no remount for a query change")
    }

    @Test
    fun systemBackPopsTheTabThenGoesToTheFirstTabThenLetsTheSystemHaveIt() = host { r ->
        r.router.push(HMessage(1))
        flush()
        assertTrue(r.back.dispatch())
        flush()
        assertEquals("[home|INBOX] /inbox", r.screen.render())
        assertTrue(r.back.dispatch())
        flush()
        assertEquals("[HOME|inbox] /home", r.screen.render())
        assertFalse(
            r.back.hasHandler,
            "at the first tab's root, back goes to the system (back-to-home previews)",
        )
        assertFalse(r.back.dispatch())
    }

    @Test
    fun backClosesASheetBeforeTheTabUnderIt() = host { r ->
        r.router.push(HMessage(2))
        r.router.push(HNew)
        flush()
        assertEquals(
            "[home|INBOX] /inbox/2 /new",
            r.screen.render(),
            "the sheet is over the tab bar, the page under it still showing",
        )
        assertTrue(r.back.dispatch())
        flush()
        assertEquals(
            "[home|INBOX] /inbox/2",
            r.screen.render(),
            "the sheet closed; the tab's page is still there",
        )
    }

    @Test
    fun aDormantTabsBackHandlersAreSkipped() = host { r ->
        r.router.push(HMessage(3))
        r.router.navigate(HHome)
        flush()
        // The inbox tab's stack can pop, but it isn't showing: back must not pop it.
        assertFalse(r.back.dispatch())
        assertEquals("[HOME|inbox] /home", r.screen.render())
        // Tapping the tab (not navigate, which shows a tab's root) finds its history kept.
        (r.router.root.top.route as TabsNode).select(1)
        flush()
        assertEquals("[home|INBOX] /inbox/3", r.screen.render(), "its history was kept")
    }

    @Test
    fun isRouteFocusedFollowsTabsAndCoveringPages() = host { r ->
        assertEquals(true, Log.focused["/home"])
        r.router.navigate(HInbox)
        flush()
        assertEquals(false, Log.focused["/home"])
        assertEquals(true, Log.focused["/inbox"])
        r.router.push(HMessage(1))
        flush()
        assertEquals(true, Log.focused["/inbox/{id}"])
    }

    @Test
    fun everyStackAndEachScreensSavedValuesSurviveProcessDeath() {
        val first = SavedStateRegistry()
        var vault: Map<String, ByteArray> = emptyMap()
        var priority: Set<String> = emptySet()
        host(first) { r ->
            r.router.push(HMessage(8, view = "raw"))
            flush()
            Log.drafts.getValue("/inbox/{id}").value = "half a reply"
            r.router.navigate(HHome)
            r.router.push(HLogin)
            flush()
            vault = first.save()
            priority = first.priorityKeys
        }
        assertTrue("router" in priority, "the stacks are a priority key")
        host(SavedStateRegistry(vault, priority)) { r ->
            assertEquals("/login", r.screen.render(), "the login page covers the tabs")
            r.router.back()
            flush()
            assertEquals("[HOME|inbox] /home", r.screen.render())
            (r.router.root.top.route as TabsNode).select(1)
            flush()
            assertEquals(
                "[home|INBOX] /inbox/8?view=raw",
                r.screen.render(),
                "the inbox tab's history and query came back",
            )
            assertEquals(
                "half a reply",
                Log.drafts.getValue("/inbox/{id}").value,
                "and the screen's own saved value",
            )
        }
    }

    @Test
    fun aGuardTurningFalseClosesItsPageWhileItsShowing() = host { r ->
        unlocked.value = true
        r.router.push(HVault)
        flush()
        assertTrue(r.screen.render().endsWith("/vault"), r.screen.render())
        unlocked.value = false
        flush()
        assertTrue(
            r.screen.render().endsWith("/login"),
            "went to onDenied's route: ${r.screen.render()}",
        )
        assertFalse("/vault" in r.screen.render())
        unlocked.value = true
    }

    @Test
    fun theSplashShowsUntilReadyAndDeepLinksWaitForIt() {
        val ready = signal(false)
        host(ready = { ready.value }) { r ->
            assertEquals("splash", r.screen.render())
            // A deep link that arrives during the splash waits.
            assertTrue(r.router.open("https://example.app/inbox/5", cold = true))
            ready.value = true
            flush()
            assertEquals("[home|INBOX] /inbox/5", r.screen.render())
            assertTrue(r.back.dispatch(), "the tab's root was synthesized under the link")
            flush()
            assertEquals("[home|INBOX] /inbox", r.screen.render())
        }
    }
}
