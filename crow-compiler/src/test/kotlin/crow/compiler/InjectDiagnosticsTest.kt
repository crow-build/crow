package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Verifies compile-time FIR diagnostics CR2001–CR2007 for `crow-inject`. */
class InjectDiagnosticsTest {

    private fun codes(result: TestCompiler.Result): List<String> =
        Regex("""\[(CR2\d{3})]""").findAll(result.messages).map { it.groupValues[1] }.toList()

    @Test
    fun cr2001MissingBindingReportsFullDependencyChain() {
        val result =
            TestCompiler.compile(
                "diag-cr2001",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2001
                        import crow.inject.*

                        interface MissingApi
                        @Inject class Repo(val api: MissingApi)
                        @AppGraph interface Graph {
                            val repo: Repo
                        }
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok, result.messages)
        assertTrue("CR2001" in codes(result), result.messages)
        assertTrue("test.cr2001.Repo -> test.cr2001.MissingApi" in result.messages, result.messages)
    }

    @Test
    fun cr2002DuplicateBindingReportsBothProviders() {
        val result =
            TestCompiler.compile(
                "diag-cr2002",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2002
                        import crow.inject.*

                        interface Api
                        @ContributesBinding(App::class) @Inject class ApiA : Api
                        @ContributesBinding(App::class) @Inject class ApiB : Api
                        @AppGraph interface Graph {
                            val api: Api
                        }
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok, result.messages)
        assertTrue("CR2002" in codes(result), result.messages)
        assertTrue("ApiA" in result.messages && "ApiB" in result.messages, result.messages)
    }

    @Test
    fun cr2003DependencyCycleFailsUnlessBrokenByLazyOrProvider() {
        val cycleResult =
            TestCompiler.compile(
                "diag-cr2003",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2003
                        import crow.inject.*

                        @Inject class A(val b: B)
                        @Inject class B(val a: A)
                        @AppGraph interface Graph {
                            val a: A
                        }
                        """
                            .trimIndent()
                ),
            )
        assertFalse(cycleResult.ok, cycleResult.messages)
        assertTrue("CR2003" in codes(cycleResult), cycleResult.messages)

        // Broken with Lazy<A>: must NOT report CR2003!
        val lazyResult =
            TestCompiler.compile(
                "diag-cr2003-lazy",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2003.ok
                        import crow.inject.*

                        @Inject @Scoped(App::class) class A(val b: B)
                        @Inject @Scoped(App::class) class B(val a: Lazy<A>)
                        @AppGraph interface Graph {
                            val a: A
                        }
                        """
                            .trimIndent()
                ),
            )
        assertEquals(emptyList(), codes(lazyResult), lazyResult.messages)
    }

    @Test
    fun cr2004ScopeViolationRejectsLongerLivedDependingOnShorterLived() {
        val result =
            TestCompiler.compile(
                "diag-cr2004",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2004
                        import crow.inject.*

                        @Inject @Scoped(Screen::class) class ScreenHolder
                        @Inject @Scoped(App::class) class AppService(val holder: ScreenHolder)
                        @AppGraph interface Graph {
                            val service: AppService
                        }
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok, result.messages)
        assertTrue("CR2004" in codes(result), result.messages)
        assertTrue("App" in result.messages && "Screen" in result.messages, result.messages)
    }

    @Test
    fun cr2004ScreenDependingOnKeyedScopeWithoutInScopeFails() {
        val result =
            TestCompiler.compile(
                "diag-cr2004-keyed",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2004.keyed
                        import crow.inject.*
                        import crow.runtime.*

                        @KeyedScope(parent = App::class) object Session
                        @ScopeKey(Session::class) fun sessionKey(): String = "ada"
                        @Inject @Scoped(Session::class) class UserRepo
                        data class ProfileRoute(val id: Int)

                        @Inject @Ui fun ProfileScreen(route: ProfileRoute, repo: UserRepo) {}

                        @AppGraph interface Graph
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok, result.messages)
        assertTrue("CR2004" in codes(result), result.messages)
    }

    @Test
    fun cr2005InvalidContributesBindingReportsSupertypeMismatchAndAmbiguity() {
        val result =
            TestCompiler.compile(
                "diag-cr2005",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2005
                        import crow.inject.*

                        interface A
                        interface B
                        interface Unrelated

                        @ContributesBinding(App::class) @Inject class Ambiguous : A, B
                        @ContributesBinding(App::class, boundType = Unrelated::class) @Inject class WrongTarget : A
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok, result.messages)
        assertEquals(listOf("CR2005", "CR2005"), codes(result), result.messages)
    }

    @Test
    fun cr2006InvalidOverridesRejectsAncestorScopedBinding() {
        val result =
            TestCompiler.compile(
                "diag-cr2006",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2006
                        import crow.inject.*
                        import crow.runtime.*

                        @Inject @Scoped(App::class) class AppSingleton

                        @Ui fun BadPreview() {
                            Overrides({ replace<AppSingleton>(AppSingleton()) }) {}
                        }
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok, result.messages)
        assertTrue("CR2006" in codes(result), result.messages)
    }

    @Test
    fun cr2007InvalidInjectReportsMultipleConstructorsAndNonInterfaceGraph() {
        val result =
            TestCompiler.compile(
                "diag-cr2007",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2007
                        import crow.inject.*

                        class MultiCtor {
                            @Inject constructor()
                            @Inject constructor(x: Int)
                        }

                        @AppGraph class NotAnInterface

                        @Inject fun NotAScreen() {}
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok, result.messages)
        assertEquals(listOf("CR2007", "CR2007", "CR2007"), codes(result), result.messages)
    }

    @Test
    fun cr2001AppScopedBindingCannotDependOnScreenRoute() {
        val result =
            TestCompiler.compile(
                "diag-cr2001-route",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2001.route
                        import crow.inject.*
                        import crow.runtime.*

                        data class DetailsRoute(val id: Int)
                        @Inject @Scoped(App::class) class Repo(val route: DetailsRoute)
                        @Inject @Ui fun DetailsScreen(route: DetailsRoute, repo: Repo) {}
                        @AppGraph interface Graph
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok, result.messages)
        assertTrue("CR2001" in codes(result), result.messages)
        assertTrue("DetailsRoute" in result.messages, result.messages)
    }

    // SCREEN-SCOPE §3: any NavHost screen or page can hold a Screen binding, so an unbound
    // dependency is taken as the screen's route only when it looks like one; a forgotten binding
    // is still CR2001, with a hint.
    @Test
    fun cr2001ScreenBindingDependenciesAreARouteOnlyWhenTheyLookLikeOne() {
        fun compile(name: String, holder: String) =
            TestCompiler.compile(
                "diag-cr2001-$name",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2001.${name.replace("-", "")}
                        import crow.inject.*
                        import crow.router.Route

                        data class UserRoute(val id: Long) : Route { override val url = "/users/${'$'}id" }
                        data class PlainRoute(val id: Long)
                        interface Api
                        $holder
                        @AppGraph interface Graph
                        """
                            .trimIndent()
                ),
            )
        // A crow.router.Route type, or any type in a parameter named `route`: the route.
        compile("route-type", "@Inject @Scoped(Screen::class) class M(val user: UserRoute) : StateHolder()")
            .assertOk()
        compile("route-name", "@Inject @Scoped(Screen::class) class M(val route: PlainRoute) : StateHolder()")
            .assertOk()
        // Anything else is a forgotten binding.
        val forgot =
            compile("forgot", "@Inject @Scoped(Screen::class) class M(val api: Api) : StateHolder()")
        assertFalse(forgot.ok, forgot.messages)
        assertEquals(listOf("CR2001"), codes(forgot), forgot.messages)
        assertTrue("test.cr2001.forgot.M -> test.cr2001.forgot.Api" in forgot.messages, forgot.messages)
        assertTrue("name the parameter `route`" in forgot.messages, forgot.messages)
        // So is a type that's neither, under another name, through an unscoped binding.
        val deep =
            compile(
                "deep",
                "@Inject class P(val plain: PlainRoute)\n" +
                    "@Inject @Scoped(Screen::class) class M(val p: P) : StateHolder()",
            )
        assertFalse(deep.ok, deep.messages)
        assertTrue("CR2001" in codes(deep), deep.messages)
        // A screen shows one route.
        val two =
            compile(
                "two",
                "@Inject @Scoped(Screen::class) class M(val user: UserRoute, val route: PlainRoute) : StateHolder()",
            )
        assertFalse(two.ok, two.messages)
        assertTrue("takes 2 routes" in two.messages, two.messages)
    }

    @Test
    fun cr2006InvalidOverridesRejectsScreenScopedBindingInsideAFileRoutePage() {
        val result =
            TestCompiler.compile(
                "diag-cr2006-page",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2006.page
                        import crow.inject.*
                        import crow.router.Page
                        import crow.runtime.*

                        @Inject @Scoped(Screen::class) class Model : StateHolder()

                        @Page @Ui fun UsersPage() {
                            Overrides({ replace<Model>(Model()) }) {}
                        }

                        @AppGraph interface Graph
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok, result.messages)
        assertTrue("CR2006" in codes(result), result.messages)
    }

    @Test
    fun cr2006InvalidOverridesRejectsScreenScopedBindingInsideInjectedScreen() {
        val result =
            TestCompiler.compile(
                "diag-cr2006-screen",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2006.screen
                        import crow.inject.*
                        import crow.runtime.*

                        data class DetailsRoute(val id: Int)
                        @Inject @Scoped(Screen::class) class DetailsModel(val route: DetailsRoute) : StateHolder()

                        @Inject @Ui fun DetailsScreen(route: DetailsRoute, model: DetailsModel) {
                            Overrides({ replace<DetailsModel>(DetailsModel(route)) }) {}
                        }

                        @AppGraph interface Graph
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok, result.messages)
        assertTrue("CR2006" in codes(result), result.messages)
    }

    @Test
    fun cr2004ScreenWithoutInScopeCannotInjectHolderRequiringKeyedScope() {
        val result =
            TestCompiler.compile(
                "diag-cr2004-inscope-holder",
                mapOf(
                    "App.kt" to
                        """
                        package test.cr2004.holder
                        import crow.inject.*
                        import crow.runtime.*

                        @KeyedScope(parent = App::class) object Session
                        @ScopeKey(Session::class) fun sessionKey(): String = "ada"
                        @Inject @Scoped(Session::class) class SessionRepo
                        data class DetailRoute(val id: Int)

                        @InScope(Session::class) @Inject @Scoped(Screen::class)
                        class DetailModel(val route: DetailRoute, val repo: SessionRepo) : StateHolder()

                        // Missing @InScope(Session::class) on screen!
                        @Inject @Ui fun DetailScreen(route: DetailRoute, model: DetailModel) {}

                        @AppGraph interface Graph
                        """
                            .trimIndent()
                ),
            )
        assertFalse(result.ok, result.messages)
        assertTrue("CR2004" in codes(result), result.messages)
    }
}
