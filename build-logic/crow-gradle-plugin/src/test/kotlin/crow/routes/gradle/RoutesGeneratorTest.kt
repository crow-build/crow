package crow.routes.gradle

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private fun page(
    pkg: String,
    fn: String,
    params: String = "",
    extra: String = "",
    annotation: String = "@Page",
) =
    "package $pkg\n\nimport crow.router.*\nimport crow.runtime.Ui\n\n$annotation\n@Ui\nfun $fn($params) {}\n$extra\n"

/** A small app laid out like a real one. */
private val app =
    listOf(
        RouteSource(
            "_layout.kt",
            "package app\n@Layout @Ui fun AppTheme(content: @Ui () -> Unit) { content() }",
        ),
        RouteSource(
            "_error.kt",
            "package app\n@Ui fun Oops(error: Throwable, retry: () -> Unit) {}",
        ),
        RouteSource("_not_found.kt", "package app\n@Ui fun Missing(url: String) {}"),
        RouteSource(
            "_group_tabs/_layout.kt",
            "package app\n@TabsLayout(\"feed\", \"search\") @Ui fun MainTabs(tabs: TabsScope) {}",
        ),
        RouteSource(
            "_group_tabs/feed.kt",
            page(
                "app.feed",
                "FeedScreen",
                extra = "val feedConfig = routeConfig<Routes.Feed> { tab { title = \"Feed\" } }",
            ),
        ),
        RouteSource(
            "_group_tabs/search/index.kt",
            page(
                "app.search",
                "SearchScreen",
                "q: String = \"\", sort: Sort = Sort.New, page: Int = 1",
                "enum class Sort { New, Top }",
            ),
        ),
        RouteSource(
            "_group_tabs/search/_layout.kt",
            "package app.search\n@Layout @Ui fun SearchFrame(content: @Ui () -> Unit) {}",
        ),
        RouteSource(
            "users/_id/index.kt",
            page(
                "app.users",
                "UserScreen",
                "id: Long, tab: ProfileTab = ProfileTab.Posts, ref: String? = null",
                "enum class ProfileTab { Posts, Likes }",
            ),
        ),
        RouteSource("users/_id/posts.kt", page("app.users", "UserPosts", "id: Long")),
        RouteSource("user_settings.kt", page("app", "UserSettings")),
        RouteSource("docs/__path.kt", page("app.docs", "Docs", "path: List<String>")),
        RouteSource(
            "short.kt",
            page("app", "Short", "code: String", annotation = "@Page(path = \"/s/{code}\")"),
        ),
        // Plain Kotlin the pages share: named like a type, so not a route.
        RouteSource("users/Styles.kt", "package app.users\nval Title = 1"),
    )

class RoutesGeneratorTest {
    private val code = generateRoutes(app, "app.routes")

    @Test
    fun routeClassesNestByFolderWithTypedFieldsAndDefaults() {
        assertContains(code, "package app.routes")
        assertContains(code, "public data object Feed : crow.router.Route")
        assertContains(code, "public object Search {")
        assertContains(
            code,
            "public data class Index(public val q: kotlin.String = \"\", public val sort: app.search.Sort = app.search.Sort.New, public val page: kotlin.Int = 1)",
        )
        assertContains(code, "public object Users {")
        assertContains(code, "public object Id {")
        assertContains(
            code,
            "public data class Index(public val id: kotlin.Long, public val tab: app.users.ProfileTab = app.users.ProfileTab.Posts, public val ref: kotlin.String? = null)",
        )
        assertContains(code, "public data class Posts(public val id: kotlin.Long)")
        assertContains(code, "public data object UserSettings")
        assertContains(code, "override val url: String get() = \"/user-settings\"")
        assertContains(
            code,
            "public data class Path(public val path: kotlin.collections.List<kotlin.String>)",
        )
        assertContains(code, "public data class Short(public val code: kotlin.String)")
    }

    @Test
    fun urlsLeaveDefaultsOutAndEncodeEnumsInLowercase() {
        assertContains(
            code,
            "crow.router.buildUrl(\"/search\", query = listOf(\"q\" to (if (q == \"\") null else q), \"sort\" to (if (sort == app.search.Sort.New) null else sort.name.lowercase()), \"page\" to (if (page == 1) null else page.toString())))",
        )
        assertContains(
            code,
            "crow.router.buildUrl(\"/users/{id}\", mapOf(\"id\" to id.toString()), query = listOf(\"tab\" to (if (tab == app.users.ProfileTab.Posts) null else tab.name.lowercase()), \"ref\" to (ref?.let { it })))",
        )
        assertContains(code, "crow.router.buildUrl(\"/docs/{path...}\", rest = path)")
        assertContains(code, "buildUrl(\"/s/{code}\"")
    }

    @Test
    fun theTableWiresTabsLayoutsBoundariesAndPages() {
        assertContains(code, "id = \"_group_tabs\"")
        assertContains(code, "crow.router.TabSpec(\"feed\", Routes.Feed, wrap = null)")
        assertContains(
            code,
            "crow.router.TabSpec(\"search\", Routes.Search.Index(), wrap = { content, scope -> crow.runtime.invokeUi({ app.search.SearchFrame { content(crow.runtime.currentUiScope()) } }, scope) })",
        )
        assertContains(
            code,
            "render = { tabs, scope -> crow.runtime.invokeUi({ app.MainTabs(tabs) }, scope) }",
        )
        assertContains(code, "chain = listOf(crow.router.TabStep(\"_group_tabs\", 1))")
        assertContains(code, "config = app.feed.feedConfig")
        assertContains(
            code,
            "error = { error, retry, scope -> crow.runtime.invokeUi({ app.Oops(error, retry) }, scope) }",
        )
        assertContains(
            code,
            "crow.router.NotFoundSpec(\"/\") { url, scope -> crow.runtime.invokeUi({ app.Missing(url) }, scope) }",
        )
        assertContains(code, "initial = Routes.Feed,")
        assertContains(
            code,
            "wrap = { content, scope -> crow.runtime.invokeUi({ app.AppTheme { content(crow.runtime.currentUiScope()) } }, scope) },",
        )
        // Query params reach the page as live props: a query change updates it in place.
        assertContains(
            code,
            "render = { route, scope -> crow.runtime.invokeUi({ app.users.UserScreen(id = route.value.id, tab = route.value.tab, ref = route.value.ref) }, scope) }",
        )
        assertContains(code, "identity = { it.id }")
        assertContains(code, "identity = { it.path }")
    }

    @Test
    fun decodersRejectWhatDoesntParse() {
        assertContains(code, "val id_ = crow.router.RouteCodec.long(path[\"id\"]) ?: return null")
        assertContains(
            code,
            "val tab_ = if (\"tab\" in query) crow.router.RouteCodec.enum<app.users.ProfileTab>(query[\"tab\"]) ?: return null else app.users.ProfileTab.Posts",
        )
        assertContains(
            code,
            "val ref_ = if (\"ref\" in query) query[\"ref\"] ?: return null else null",
        )
        assertContains(code, "val path_ = rest")
    }

    @Test
    fun theOutputIsStable() {
        assertEquals(code, generateRoutes(app.reversed(), "app.routes"))
    }

    private fun errorsOf(vararg sources: RouteSource): List<String> =
        assertFailsWith<RoutesException> {
                generateRoutes(
                    listOf(RouteSource("index.kt", page("app", "Home"))) + sources,
                    "app.routes",
                )
            }
            .errors

    @Test
    fun mistakesAreReportedAtTheirFileAndLine() {
        val errors =
            errorsOf(
                RouteSource("a/_id.kt", page("app", "A", "name: String")),
                RouteSource("b.kt", page("app", "B", "q: String")),
                RouteSource("c.kt", page("app", "C", "n: Int = compute()")),
                RouteSource("d.kt", page("app", "D", "x: String? = \"x\"")),
                RouteSource("e.kt", "package app\n@Ui fun E() {}"),
                RouteSource("users.kt", page("app", "Users")),
                RouteSource("users/_id.kt", page("app", "User", "id: Long")),
                RouteSource(
                    "f/_layout.kt",
                    "package app\n@Layout @Ui fun F(content: @Ui () -> Unit) {}",
                ),
                RouteSource("_Bad.kt", page("app", "Bad")),
                RouteSource(
                    "g.kt",
                    "package app\n@Page @Ui fun G(id: Long) {}\n@Page @Ui fun G2() {}",
                ),
            )
        val text = errors.joinToString("\n")
        assertContains(text, "a/_id.kt:8: the URL /a/{id} has {id}, but A has no parameter id")
        assertContains(text, "b.kt:8: query param q needs a default")
        assertContains(
            text,
            "c.kt:8: the default of n must be a literal, a constant or an enum entry",
        )
        assertContains(text, "d.kt:8: nullable query param x defaults to null")
        assertContains(text, "e.kt:1: no @Page function")
        assertContains(
            text,
            "users.kt:8: users.kt and the folder of users/_id.kt both name Routes.Users: move it to users/index.kt",
        )
        assertContains(text, "f/_layout.kt:2: a @Layout wraps the whole app")
        assertContains(text, "_Bad.kt:1: _Bad: route names are lowercase")
        assertContains(text, "g.kt:1: more than one @Page function")
        assertEquals(errors.sorted(), errors)
    }

    @Test
    fun tabsNeedTheirPagesAndAStartPageIsRequired() {
        val missing =
            assertFailsWith<RoutesException> {
                    generateRoutes(
                        listOf(
                            RouteSource(
                                "_group_t/_layout.kt",
                                "package app\n@TabsLayout(\"a\", \"b\") @Ui fun T(tabs: TabsScope) {}",
                            ),
                            RouteSource("_group_t/a.kt", page("app", "A")),
                        ),
                        "x",
                    )
                }
                .errors
        assertTrue(
            missing.any { "tab b has no page: add _group_t/b.kt or _group_t/b/index.kt" in it },
            missing.toString(),
        )
        val none =
            assertFailsWith<RoutesException> {
                    generateRoutes(listOf(RouteSource("about.kt", page("app", "About"))), "x")
                }
                .errors
        assertTrue(none.single().contains("no start page"), none.toString())
    }
}
