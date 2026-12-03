package crow.router

import crow.runtime.SavedCodec
import crow.signals.flush
import crow.signals.root
import crow.signals.signal
import crow.signals.untrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

// A table shaped like a real app, written by hand as the generator would write it.
private enum class Sort {
    New,
    Top,
}

private data object Feed : Route {
    override val url = "/feed"
}

private data class Search(val q: String = "", val sort: Sort = Sort.New) : Route {
    override val url
        get() =
            buildUrl(
                "/search",
                query =
                    listOf(
                        "q" to q.takeIf { it.isNotEmpty() },
                        "sort" to RouteCodec.enumText(sort).takeIf { sort != Sort.New },
                    ),
            )
}

private data object Profile : Route {
    override val url = "/profile"
}

private data object ProfileEdit : Route {
    override val url = "/profile/edit"
}

private data class User(val id: Long, val tab: String = "posts") : Route {
    override val url
        get() =
            buildUrl(
                "/users/{id}",
                mapOf("id" to id.toString()),
                query = listOf("tab" to tab.takeIf { it != "posts" }),
            )
}

private data class UserPosts(val id: Long) : Route {
    override val url
        get() = buildUrl("/users/{id}/posts", mapOf("id" to id.toString()))
}

private data object Settings : Route {
    override val url = "/settings"
}

private data object Compose : Route {
    override val url = "/compose"
}

private data class Docs(val path: List<String>) : Route {
    override val url
        get() = buildUrl("/docs/{path...}", rest = path)
}

private data object Admin : Route {
    override val url = "/admin"
}

private data class Login(val next: String? = null) : Route {
    override val url
        get() = buildUrl("/login", query = listOf("next" to next))
}

private val loggedIn = signal(true)

private fun <R : Route> page(
    pattern: String,
    type: kotlin.reflect.KClass<R>,
    chain: List<TabStep> = emptyList(),
    config: RouteConfig<R> = RouteConfig(),
    identity: (R) -> Any = { Unit },
    decode: (Map<String, String>, Map<String, String>, List<String>) -> R?,
): RouteSpec<R> =
    RouteSpec(
        pattern.trimStart('/').ifEmpty { "index" },
        pattern,
        type,
        chain,
        config,
        decode = decode,
        identity = identity,
        render = { _, _ -> },
    )

private val tabs =
    TabsSpec(
        "_group_tabs",
        listOf(TabSpec("feed", Feed), TabSpec("search", Search()), TabSpec("profile", Profile)),
        render = { _, _ -> },
    )

private val table =
    RouteTable(
        pages =
            listOf(
                page(
                    "/feed",
                    Feed::class,
                    listOf(TabStep("_group_tabs", 0)),
                    routeConfig { tab { title = "Feed" } },
                ) { _, _, _ ->
                    Feed
                },
                page("/search", Search::class, listOf(TabStep("_group_tabs", 1))) { _, q, _ ->
                    Search(
                        q["q"] ?: "",
                        if ("sort" in q) RouteCodec.enum<Sort>(q["sort"]) ?: return@page null
                        else Sort.New,
                    )
                },
                page("/profile", Profile::class, listOf(TabStep("_group_tabs", 2))) { _, _, _ ->
                    Profile
                },
                page("/profile/edit", ProfileEdit::class, listOf(TabStep("_group_tabs", 2))) {
                    _,
                    _,
                    _ ->
                    ProfileEdit
                },
                page(
                    "/users/{id}",
                    User::class,
                    config =
                        routeConfig {
                            stack = RouteStack.ActiveTab
                            deepLink = true
                        },
                    identity = { it.id },
                ) { p, q, _ ->
                    User(RouteCodec.long(p["id"]) ?: return@page null, q["tab"] ?: "posts")
                },
                page(
                    "/users/{id}/posts",
                    UserPosts::class,
                    config =
                        routeConfig {
                            stack = RouteStack.ActiveTab
                            deepLink = true
                            parent = { User(it.id) }
                        },
                    identity = { it.id },
                ) { p, _, _ ->
                    UserPosts(RouteCodec.long(p["id"]) ?: return@page null)
                },
                page("/settings", Settings::class) { _, _, _ -> Settings },
                page(
                    "/compose",
                    Compose::class,
                    config = routeConfig { presentation = Presentation.Sheet },
                ) { _, _, _ ->
                    Compose
                },
                page("/docs/{path...}", Docs::class, identity = { it.path }) { _, _, rest ->
                    Docs(rest)
                },
                page(
                    "/admin",
                    Admin::class,
                    config =
                        routeConfig {
                            guard = { loggedIn.value }
                            tags = setOf("auth")
                        },
                ) { _, _, _ ->
                    Admin
                },
                page("/login", Login::class) { _, q, _ -> Login(q["next"]) },
            ),
        tabs = listOf(tabs),
        notFound = listOf(NotFoundSpec("/", render = { _, _ -> })),
        initial = Feed,
    )

class RouterTest {
    private fun stackUrls(r: Router): List<Any> = untrack {
        r.root.entries.map { e ->
            when (val n = e.route) {
                is PageNode -> n.route.url
                is NotFoundNode -> "404 ${n.url}"
                is TabsNode ->
                    "tabs[${n.selected}]:" +
                        n.stacks.joinToString("|") { s ->
                            s.entries.joinToString(",") { (it.route as PageNode).route.url }
                        }
            }
        }
    }

    private fun current(r: Router) = untrack { r.current }

    // --- URLs ---

    @Test
    fun urlsMatchTypedRoutesWithStaticBeforeParamsBeforeCatchAlls() {
        assertEquals(User(5), table.match("/users/5"))
        assertEquals(User(5, tab = "likes"), table.match("/users/5?tab=likes"))
        assertNull(table.match("/users/abc"), "a Long id doesn't parse: no match")
        assertEquals(UserPosts(5), table.match("/users/5/posts"))
        assertEquals(ProfileEdit, table.match("/profile/edit"))
        assertEquals(Docs(listOf("a", "b c", "d")), table.match("/docs/a/b%20c/d"))
        assertEquals(
            Search("crow & kotlin", Sort.Top),
            table.match("/search?q=crow+%26+kotlin&sort=TOP"),
        )
        assertNull(table.match("/search?sort=sideways"), "a bad enum value doesn't match")
        assertNull(table.match("/nope"))
    }

    @Test
    fun urlsRoundTripWithStrictPercentEncoding() {
        val tricky = listOf("a/b", "?x=1&y", "100%", "#tag", "ünïcode ✓", "+plus")
        val docs = Docs(tricky)
        assertEquals(docs, table.match(docs.url))
        assertFailsWith<IllegalArgumentException> { Docs(listOf("a", "")).url }
        assertEquals(
            Search(q = " ", sort = Sort.Top),
            table.match(Search(q = " ", sort = Sort.Top).url),
        )
        val search = Search(q = "a&b=c/d?e#f %", sort = Sort.Top)
        assertEquals(search, table.match(search.url))
        assertEquals("/search", Search().url, "defaults stay out of the URL")
    }

    @Test
    fun fullUrisNormalizeForHttpsAndCustomSchemes() {
        assertEquals(User(5), table.match("https://crow.app/users/5"))
        assertEquals(
            User(5),
            table.match("crow://users/5"),
            "a custom scheme's host is the first segment",
        )
        assertEquals(User(5, "likes"), table.match("crow://users/5?tab=likes#ignored"))
        assertEquals(Feed, table.match("https://crow.app/feed"))
    }

    @Test
    fun floatsRejectNaNAndInfinity() {
        assertNull(RouteCodec.float("NaN"))
        assertNull(RouteCodec.double("Infinity"))
        assertEquals(1.5, RouteCodec.double("1.5"))
    }

    @Test
    fun tablesRejectDuplicateUrlsAndMerge() {
        assertFailsWith<IllegalArgumentException> {
            RouteTable(
                listOf(
                    page("/feed", Feed::class) { _, _, _ -> Feed },
                    page("/feed", Profile::class) { _, _, _ -> Profile },
                ),
                initial = Feed,
            )
        }
        val more =
            RouteTable(
                listOf(page("/more", Settings::class) { _, _, _ -> Settings }),
                initial = Settings,
            )
        val merged =
            RouteTable(listOf(page("/feed", Feed::class) { _, _, _ -> Feed }), initial = Feed) +
                more
        assertEquals(Settings, merged.match("/more"))
        assertEquals(Feed, merged.initial)
    }

    // --- Navigation ---

    @Test
    fun startsInTheFirstTabAndEachTabKeepsItsHistory() = root { dispose ->
        val r = Router(table)
        assertEquals(listOf("tabs[0]:/feed|/search|/profile"), stackUrls(r))
        r.push(User(1)) // ActiveTab: onto the feed tab
        r.navigate(Search())
        r.push(User(2)) // onto the search tab
        assertEquals(listOf("tabs[1]:/feed,/users/1|/search,/users/2|/profile"), stackUrls(r))
        r.navigate(Feed) // back to the feed tab's root
        assertEquals(
            listOf("tabs[0]:/feed|/search,/users/2|/profile"),
            stackUrls(r),
            "feed popped to its root; search kept its history",
        )
        dispose()
    }

    @Test
    fun pushIgnoresADoubleTapButNotAnotherScreen() = root { dispose ->
        val r = Router(table)
        r.push(User(1))
        r.push(User(1))
        r.push(User(2))
        r.push(User(1)) // A → B → A is forward browsing: pushed, never popped back
        assertEquals(
            listOf("tabs[0]:/feed,/users/1,/users/2,/users/1|/search|/profile"),
            stackUrls(r),
        )
        dispose()
    }

    @Test
    fun navigateUpdatesTheSameScreenInPlaceAndUpdateQueryChangesOnlyTheQuery() = root { dispose ->
        val r = Router(table)
        r.push(User(1))
        val node = untrack { r.currentNode } as PageNode
        r.navigate(User(1, tab = "likes"))
        assertEquals(node, untrack { r.currentNode }, "same screen")
        assertEquals(User(1, "likes"), current(r))
        assertTrue(r.updateQuery<User> { it.copy(tab = "media") })
        assertEquals(User(1, "media"), current(r))
        assertFailsWith<IllegalArgumentException> { r.updateQuery<User> { it.copy(id = 9) } }
        assertFalse(r.updateQuery<Search> { it.copy(q = "x") }, "the focused page isn't a Search")
        dispose()
    }

    @Test
    fun pagesOutsideTheTabsCoverThemAndGoingHomePopsThem() = root { dispose ->
        val r = Router(table)
        r.navigate(Search())
        r.push(Settings)
        assertEquals(listOf("tabs[1]:/feed|/search|/profile", "/settings"), stackUrls(r))
        r.navigate(Profile)
        assertEquals(listOf("tabs[2]:/feed|/search|/profile"), stackUrls(r))
        dispose()
    }

    @Test
    fun sheetsGoOnTheRootStackOverTheTabBarAndDismissClosesAFlow() = root { dispose ->
        val r = Router(table)
        r.push(User(3))
        r.push(Compose)
        r.push(Compose) // a second step of the flow? No: equal to the top, ignored
        assertEquals(listOf("tabs[0]:/feed,/users/3|/search|/profile", "/compose"), stackUrls(r))
        assertIs<crow.runtime.ModalRoute>(untrack { r.root.top.route })
        assertTrue(r.dismiss())
        assertEquals(listOf("tabs[0]:/feed,/users/3|/search|/profile"), stackUrls(r))
        dispose()
    }

    @Test
    fun backPopsTheDeepestStackThenGoesToTheFirstTabThenStops() = root { dispose ->
        val r = Router(table)
        r.navigate(Profile)
        r.push(ProfileEdit)
        r.push(Settings)
        assertTrue(r.back()) // settings
        assertTrue(r.back()) // profile/edit
        assertEquals(Profile, current(r))
        assertTrue(untrack { r.canGoBack })
        assertTrue(r.back()) // to the first tab
        assertEquals(Feed, current(r))
        assertFalse(untrack { r.canGoBack })
        assertFalse(r.back())
        val ios = Router(table, tabsBack = TabsBack.None)
        ios.navigate(Profile)
        assertFalse(ios.back(), "iOS: a tab's root doesn't go back to another tab")
        dispose()
    }

    @Test
    fun reselectingATabPopsItToItsRootThenCountsReselections() = root { dispose ->
        val r = Router(table)
        r.push(User(1))
        val tabsNode = untrack { r.root.top.route } as TabsNode
        tabsNode.select(0)
        assertEquals(Feed, current(r))
        assertEquals(0, untrack { tabsNode.reselections })
        tabsNode.select(0)
        assertEquals(1, untrack { tabsNode.reselections })
        dispose()
    }

    @Test
    fun unmatchedUrlsShowNotFoundAndInternalUrlsNavigate() = root { dispose ->
        val r = Router(table)
        assertTrue(r.navigate("/users/7?tab=media"))
        assertEquals(User(7, "media"), current(r))
        assertTrue(r.navigate("/nowhere"))
        assertIs<NotFoundNode>(untrack { r.currentNode })
        assertNull(current(r))
        dispose()
    }

    // --- Guards ---

    @Test
    fun beforeEnterRedirectsWithTypedRoutesAndStopsLoops() = root { dispose ->
        val r =
            Router(
                table,
                beforeEnter = { to, _ ->
                    if ("auth" in table.specOf(to).config.tags && !untrack { loggedIn.value })
                        NavDecision.Redirect(Login(next = to.url))
                    else NavDecision.Allow
                },
            )
        loggedIn.value = false
        r.push(Admin)
        assertEquals(Login(next = "/admin"), current(r))
        loggedIn.value = true
        val looping =
            Router(
                table,
                beforeEnter = { to, _ ->
                    NavDecision.Redirect(if (to == Settings) Login() else Settings)
                },
            )
        assertFailsWith<IllegalStateException> { looping.push(Settings) }
        val cancelling = Router(table, beforeEnter = { _, _ -> NavDecision.Cancel })
        assertFalse(cancelling.push(Settings))
        dispose()
    }

    @Test
    fun aGuardTurningFalseRemovesItsPagesFromEveryStack() = root { dispose ->
        loggedIn.value = true
        val r = Router(table, onDenied = { Login(next = it.url) })
        r.push(Admin)
        r.push(Settings)
        assertEquals(listOf("tabs[0]:/feed|/search|/profile", "/admin", "/settings"), stackUrls(r))
        loggedIn.value = false
        assertTrue(untrack { r.anyDenied() })
        r.enforceGuards()
        assertEquals(
            listOf("tabs[0]:/feed|/search|/profile", "/settings"),
            stackUrls(r),
            "the admin page left; settings wasn't showing it",
        )
        r.push(Admin)
        assertEquals(Login(next = "/admin"), current(r), "a denied page redirects")
        loggedIn.value = true
        dispose()
    }

    // --- Deep links ---

    @Test
    fun coldDeepLinksSynthesizeHomeAndTheParentChain() = root { dispose ->
        val r = Router(table)
        assertTrue(r.open("crow://users/5/posts", cold = true))
        assertEquals(listOf("tabs[0]:/feed,/users/5,/users/5/posts|/search|/profile"), stackUrls(r))
        assertTrue(r.back())
        assertEquals(User(5), current(r))
        dispose()
    }

    @Test
    fun onlyDeepLinkPagesOpenFromOutsideAndLinksWaitForReady() = root { dispose ->
        val ready = signal(false)
        val r = Router(table, ready = { ready.value })
        assertFalse(
            Router(table).open("https://crow.app/settings"),
            "settings isn't a deep link page",
        )
        assertTrue(r.open("https://crow.app/users/9"))
        assertEquals(Feed, current(r), "held while not ready")
        ready.value = true
        flush()
        r.flushPending()
        assertEquals(User(9), current(r))
        dispose()
    }

    // --- Process death ---

    @Test
    fun theWholeTreeRoundTripsThroughTheSavedStateCodecWithEntryIds() = root { dispose ->
        val r = Router(table)
        r.push(User(1, "likes"))
        r.navigate(Search("crow"))
        r.push(User(2))
        r.push(Settings)
        val before = stackUrls(r)
        val ids = untrack { r.root.entries.map { it.id } }
        val bytes = SavedCodec.encode(r.save())
        val restored = Router(table)
        assertTrue(restored.restore(SavedCodec.decode(bytes)))
        assertEquals(before, stackUrls(restored))
        assertEquals(
            ids,
            untrack { restored.root.entries.map { it.id } },
            "entry ids survive, so screens find their saved values",
        )
        assertEquals(Settings, current(restored))
        dispose()
    }

    @Test
    fun restoredPagesThatNoLongerExistAreDroppedNotShownMidStack() = root { dispose ->
        val r = Router(table)
        r.push(Settings)
        r.push(Login())
        val saved = r.save()
        // An update removed /settings: the restored stack keeps the tabs and the login page.
        val smaller =
            RouteTable(
                table.pages.filter { it.pattern != "/settings" },
                listOf(tabs),
                initial = Feed,
            )
        val restored = Router(smaller)
        assertTrue(restored.restore(saved))
        assertEquals(listOf("tabs[0]:/feed|/search|/profile", "/login"), stackUrls(restored))
        assertFalse(Router(table).restore(listOf(99, "x", null)), "another format is ignored")
        dispose()
    }

    @Test
    fun tabSpecTitleUsesConfiguredTitleOrFallsBackToSegmentName() {
        val configuredTab = TabSpec("feed", Feed)
        val defaultTab = TabSpec("search", Search())
        val configuredTable =
            RouteTable(
                pages =
                    listOf(
                        RouteSpec(
                            id = "feed",
                            pattern = "/feed",
                            type = Feed::class,
                            config = routeConfig { tab { title = "Home Feed" } },
                            decode = { _, _, _ -> Feed },
                            identity = { it },
                            render = { _, _ -> },
                        ),
                        RouteSpec(
                            id = "search",
                            pattern = "/search",
                            type = Search::class,
                            decode = { _, _, _ -> Search() },
                            identity = { it },
                            render = { _, _ -> },
                        ),
                    ),
                tabs = listOf(TabsSpec("main", listOf(configuredTab, defaultTab)) { _, _ -> }),
                initial = Feed,
            )
        val specs = configuredTable.tabs.getValue("main").tabs
        assertEquals("Home Feed", specs[0].title)
        assertEquals("search", specs[1].title)
        // Explicit empty string (icon-only tab) is preserved rather than replaced by segment name.
        val iconOnly = TabSpec("inbox", Feed)
        iconOnly.item = TabItem().apply { title = "" }
        assertEquals("", iconOnly.title)
    }
}
