package crow.codegen.routes

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RoutesGeneratorTest {
    private fun page(
        pkg: String,
        fn: String,
        params: String = "",
        extra: String = "",
        annotation: String = "@Page",
    ): String =
        "package $pkg\n\nimport crow.router.*\nimport crow.runtime.Ui\n\n$annotation\n@Ui\nfun $fn($params) {}\n$extra\n"

    @Test
    fun generatesRouteClassesTableAndDecodersWithZeroGradleDependency() {
        val sources =
            listOf(
                RouteSource(
                    "_layout.kt",
                    "package app\n@Layout @Ui fun AppTheme(content: @Ui () -> Unit) { content() }",
                ),
                RouteSource(
                    "_group_tabs/_layout.kt",
                    "package app\n@TabsLayout(\"feed\", \"search\") @Ui fun MainTabs(tabs: TabsScope) {}",
                ),
                RouteSource("_group_tabs/feed.kt", page("app.feed", "FeedScreen")),
                RouteSource(
                    "_group_tabs/search/index.kt",
                    page("app.search", "SearchScreen", "q: String = \"\", page: Int = 1"),
                ),
                RouteSource("users/_id.kt", page("app.users", "UserScreen", "id: Long")),
                RouteSource("docs/__path.kt", page("app.docs", "Docs", "path: List<String>")),
            )
        val code = generateRoutes(sources, "app.routes")
        assertContains(code, "package app.routes")
        assertContains(code, "public data object Feed : crow.router.Route")
        assertContains(code, "public object Search {")
        assertContains(code, "public data class Id(public val id: kotlin.Long) : crow.router.Route")
        assertContains(
            code,
            "public data class Path(public val path: kotlin.collections.List<kotlin.String>) : crow.router.Route",
        )
        assertContains(code, "initial = Routes.Feed,")
        assertEquals(code, generateRoutes(sources.reversed(), "app.routes"))
    }

    @Test
    fun reportsRouteErrorsSortedByFileAndLine() {
        val err =
            assertFailsWith<RoutesException> {
                generateRoutes(
                    listOf(
                        RouteSource("index.kt", page("app", "Home")),
                        RouteSource("users/_id.kt", page("app", "User", "name: String")),
                        RouteSource("bad.kt", page("app", "Bad", "q: String")),
                    ),
                    "app.routes",
                )
            }
        assertEquals(err.errors.sorted(), err.errors)
        assertContains(
            err.message.orEmpty(),
            "users/_id.kt:8: the URL /users/{id} has {id}, but User has no parameter id",
        )
        assertContains(err.message.orEmpty(), "bad.kt:8: query param q needs a default")
    }
}
