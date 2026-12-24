package crow.compiler

import crow.compiler.inject.reverseTopologicalDisposalOrder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end K2 compiler + JVM runtime tests for `crow-inject` (`docs/proposal/INJECT.md`).
 *
 * Compiles real Kotlin sources through `K2JVMCompiler` with the Crow plugin, loads the generated
 * bytecode, and executes graph instantiation, scoping, disposal, async resources, keyed scopes,
 * injected `@Ui` screens with `InjectedNavHost`, and multi-module hint aggregation.
 */
class InjectLoweringTest {

    @Test
    fun constructorProvidesContributesBindingQualifiersAndDefaults() {
        val result =
            TestCompiler.compile(
                    "inject-basic",
                    mapOf(
                        "App.kt" to
                            """
                            package test.basic
                            import crow.inject.*

                            @Qualifier annotation class BaseUrl
                            @Qualifier annotation class ApiKey

                            interface Api { fun fetch(): String }

                            @Provides(App::class) @BaseUrl fun baseUrl(): String = "https://crow.dev"
                            @Provides(App::class) @ApiKey fun apiKey(): String = "secret"

                            object NetModule {
                                @Provides(App::class) fun client(@BaseUrl url: String, @ApiKey key: String): HttpClient =
                                    HttpClient(url, key)
                            }

                            class HttpClient(val url: String, val key: String)

                            @ContributesBinding(App::class)
                            @Inject
                            class RealApi(val client: HttpClient, val retries: Int = 3) : Api {
                                override fun fetch(): String = "${'$'}{client.url}?k=${'$'}{client.key}&r=${'$'}retries"
                            }

                            @Inject
                            class Repo(val api: Api)

                            @AppGraph interface Graph {
                                val api: Api
                                fun repo(): Repo
                                @BaseUrl fun url(): String
                            }

                            fun run(): List<Any> {
                                val g = createGraph<Graph>()
                                val a1 = g.api
                                val a2 = g.api
                                val r1 = g.repo()
                                val r2 = g.repo()
                                val fetched = r1.api.fetch()
                                val url = g.url()
                                g.close()
                                return listOf(a1 === a2, r1 !== r2, r1.api === a1, fetched, url)
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST") val out = result.call("test.basic.AppKt", "run") as List<Any>
        assertEquals(
            listOf(true, true, true, "https://crow.dev?k=secret&r=3", "https://crow.dev"),
            out,
        )
    }

    @Test
    fun lazyAndProviderBreakCyclesAndDisposeInReverseTopologicalOrder() {
        val result =
            TestCompiler.compile(
                    "inject-lazy-dispose",
                    mapOf(
                        "App.kt" to
                            """
                            package test.lazy
                            import crow.inject.*

                            val log = ArrayList<String>()

                            @Inject @Scoped(App::class)
                            class Database : AutoCloseable {
                                init { log += "init:db" }
                                override fun close() { log += "close:db" }
                            }

                            // Cache is created BEFORE Database (via Lazy<Database>), yet Database MUST close AFTER Cache!
                            @Inject @Scoped(App::class)
                            class Cache(val db: Lazy<Database>) : AutoCloseable {
                                init { log += "init:cache" }
                                fun warm() { db.value }
                                override fun close() { log += "close:cache" }
                            }

                            @Inject class Token {
                                val id = nextId++
                                companion object { var nextId = 1 }
                            }

                            @Inject @Scoped(App::class)
                            class Service(val cache: Cache, val tokenProvider: () -> Token) : AutoCloseable {
                                init { log += "init:service" }
                                override fun close() { log += "close:service" }
                            }

                            @AppGraph interface Graph {
                                val service: Service
                            }

                            fun run(): List<String> {
                                log.clear()
                                Token.nextId = 1
                                val g = createGraph<Graph>()
                                val svc = g.service
                                val t1 = svc.tokenProvider().id
                                val t2 = svc.tokenProvider().id
                                svc.cache.warm() // initializes Database AFTER Cache & Service
                                g.close()
                                return log + listOf("tokens=${'$'}t1,${'$'}t2")
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST") val out = result.call("test.lazy.AppKt", "run") as List<String>
        assertEquals(
            listOf(
                "init:cache",
                "init:service",
                "init:db",
                "close:service",
                "close:cache",
                "close:db",
                "tokens=1,2",
            ),
            out,
        )
    }

    @Test
    fun graphInputsAndTestReplacementsReachDependents() {
        val result =
            TestCompiler.compile(
                    "inject-inputs-replace",
                    mapOf(
                        "App.kt" to
                            """
                            package test.inputs
                            import crow.inject.*

                            class AppConfig(val env: String)
                            interface Api { fun label(): String }

                            @ContributesBinding(App::class)
                            @Inject
                            class ProdApi(val config: AppConfig) : Api {
                                override fun label(): String = "prod:${'$'}{config.env}"
                            }

                            @Inject @Scoped(App::class)
                            class Repo(val api: Api)

                            @AppGraph interface Graph {
                                val repo: Repo
                            }

                            fun run(): List<String> {
                                val real = createGraph<Graph>(AppConfig("us-east"))
                                val realLabel = real.repo.api.label()
                                real.close()

                                val fakeApi = object : Api { override fun label(): String = "fake-api" }
                                val test = createGraph<Graph>(AppConfig("test")) {
                                    replace<Api>(fakeApi)
                                }
                                val testLabel = test.repo.api.label()
                                test.close()

                                return listOf(realLabel, testLabel)
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = result.call("test.inputs.AppKt", "run") as List<String>
        assertEquals(listOf("prod:us-east", "fake-api"), out)
    }

    @Test
    fun asyncBindingAwaitsAndCancelsWithGraphOwner() {
        val result =
            TestCompiler.compile(
                    "inject-async",
                    mapOf(
                        "App.kt" to
                            """
                            package test.asyncdep
                            import crow.inject.*
                            import crow.signals.*
                            import kotlinx.coroutines.runBlocking

                            class Db(val name: String)

                            @Provides(App::class)
                            fun database(): Async<Db> = async { Db("pokedex.db") }

                            @Inject @Scoped(App::class)
                            class Repo(val db: Async<Db>)

                            @AppGraph interface Graph {
                                val repo: Repo
                            }

                            fun run(): List<Any> {
                                Reactivity.scheduler = Scheduler.Manual
                                val g = createGraph<Graph>()
                                val name = runBlocking { g.repo.db.await().name }
                                val disposedBefore = g.owner.isDisposed
                                g.close()
                                val disposedAfter = g.owner.isDisposed
                                return listOf(name, disposedBefore, disposedAfter)
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST") val out = result.call("test.asyncdep.AppKt", "run") as List<Any>
        assertEquals(listOf("pokedex.db", false, true), out)
    }

    @Test
    fun injectedScreensWithNavHostStateHolderSavedStateAndDisposal() {
        val result =
            TestCompiler.compile(
                    "inject-screens",
                    mapOf(
                        "App.kt" to
                            """
                            package test.screens
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            val log = ArrayList<String>()

                            sealed interface Route
                            data object HomeRoute : Route
                            data class DetailsRoute(val id: Int) : Route

                            @Inject @Scoped(App::class)
                            class PokemonRepo {
                                fun title(id: Int): String = "Pokemon #${'$'}id"
                            }

                            @Inject @Scoped(Screen::class)
                            class DetailsModel(val repo: PokemonRepo, val route: DetailsRoute) : StateHolder() {
                                var shiny by saved(false)
                                fun markShiny() { shiny = true }
                                override fun onCleared() {
                                    log += "cleared:details:${'$'}{route.id}"
                                }
                            }

                            @Inject @Ui
                            fun HomeScreen(route: HomeRoute, repo: PokemonRepo) {
                                onCleanup { log += "uiGone:home" }
                                log += "home:${'$'}{repo.title(0)}"
                            }

                            @Inject @Ui
                            fun DetailsScreen(route: DetailsRoute, model: DetailsModel) {
                                onCleanup { log += "uiGone:details:${'$'}{route.id}" }
                                log += "details:${'$'}{model.repo.title(route.id)}:shiny=${'$'}{untrack { model.shiny }}"
                                model.markShiny()
                            }

                            @AppGraph interface Graph

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<String> {
                                log.clear()
                                Reactivity.scheduler = Scheduler.Manual
                                val g = createGraph<Graph>()
                                val registry = SavedStateRegistry()
                                val routeSaver = Saver<Route>(
                                    save = { r -> if (r is DetailsRoute) listOf("d", r.id) else "h" },
                                    restore = { s -> if (s is List<*>) DetailsRoute(s[1] as Int) else HomeRoute },
                                )

                                lateinit var vault: Map<String, ByteArray>
                                root { dispose ->
                                    LocalSavedState(registry) {
                                        val stack = savedBackStack("main", HomeRoute, routeSaver)
                                        invokeUi({
                                            InjectHost(g) { InjectedNavHost(stack) }
                                        }, FakeTree())
                                        flush()
                                        stack.push(DetailsRoute(25))
                                        flush()
                                        vault = registry.save()
                                        stack.pop()
                                        flush()
                                    }
                                    dispose()
                                }

                                // Restore after simulated process death: DetailsRoute(25) must restore shiny=true!
                                val restoredReg = SavedStateRegistry(vault)
                                root { dispose ->
                                    LocalSavedState(restoredReg) {
                                        val stack = savedBackStack("main", HomeRoute, routeSaver)
                                        invokeUi({
                                            InjectHost(g) { InjectedNavHost(stack) }
                                        }, FakeTree())
                                        flush()
                                    }
                                    dispose()
                                }
                                g.close()
                                return log
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = result.call("test.screens.AppKt", "run") as List<String>
        assertEquals(
            listOf(
                "home:Pokemon #0",
                "details:Pokemon #25:shiny=false",
                "uiGone:details:25",
                "cleared:details:25",
                "uiGone:home",
                "details:Pokemon #25:shiny=true",
                "uiGone:details:25",
                "cleared:details:25",
            ),
            out,
        )
    }

    @Test
    fun keyedScopeRemountsUiBeforeClosingOldSessionGraph() {
        val result =
            TestCompiler.compile(
                    "inject-keyed",
                    mapOf(
                        "App.kt" to
                            """
                            package test.keyed
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            val log = ArrayList<String>()

                            @Inject @Scoped(App::class)
                            class AuthState {
                                val user = signal("ada")
                            }

                            @KeyedScope(parent = App::class)
                            object Session

                            @ScopeKey(Session::class)
                            fun sessionKey(auth: AuthState): String = auth.user.value

                            @Inject @Scoped(Session::class)
                            class SessionRepo(val auth: AuthState) : StateHolder() {
                                val ownerUser: String = untrack { auth.user.value }
                                init { log += "init:session:${'$'}ownerUser" }
                                override fun onCleared() { log += "cleared:session:${'$'}ownerUser" }
                            }

                            data object ProfileRoute

                            @InScope(Session::class)
                            @Inject @Ui
                            fun ProfileScreen(route: ProfileRoute, repo: SessionRepo) {
                                log += "mount:${'$'}{repo.ownerUser}"
                                onCleanup { log += "uiGone:${'$'}{repo.ownerUser}" }
                            }

                            @AppGraph interface Graph {
                                val auth: AuthState
                            }

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<String> {
                                log.clear()
                                Reactivity.scheduler = Scheduler.Manual
                                val g = createGraph<Graph>()
                                root { dispose ->
                                    val stack = BackStack<Any>(ProfileRoute)
                                    invokeUi({
                                        InjectHost(g) {
                                            ScopeHost(Session::class) {
                                                InjectedNavHost(stack)
                                            }
                                        }
                                    }, FakeTree())
                                    flush()
                                    g.auth.user.value = "grace"
                                    flush()
                                    dispose()
                                }
                                g.close()
                                return log
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST") val out = result.call("test.keyed.AppKt", "run") as List<String>
        assertEquals(
            listOf(
                "init:session:ada",
                "mount:ada",
                "uiGone:ada",
                "cleared:session:ada",
                "init:session:grace",
                "mount:grace",
                "uiGone:grace",
                "cleared:session:grace",
            ),
            out,
        )
    }

    @Test
    fun crossModuleHintsAggregateBindingsAndScreensIntoAppGraph() {
        val coreMod =
            TestCompiler.compile(
                    "inject-mod-core",
                    mapOf(
                        "Core.kt" to
                            """
                            package test.multi.core
                            import crow.inject.*

                            interface Greeter { fun greet(name: String): String }

                            @Provides(App::class)
                            fun prefix(): String = "Hello"

                            @ContributesBinding(App::class)
                            @Inject
                            class FriendlyGreeter(val prefix: String) : Greeter {
                                override fun greet(name: String): String = "${'$'}prefix, ${'$'}name!"
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        val featureMod =
            TestCompiler.compile(
                    "inject-mod-feature",
                    mapOf(
                        "Feature.kt" to
                            """
                            package test.multi.feature
                            import crow.inject.*
                            import crow.runtime.*
                            import test.multi.core.Greeter

                            data class WelcomeRoute(val user: String)

                            val rendered = ArrayList<String>()

                            @Inject @Ui
                            fun WelcomeScreen(route: WelcomeRoute, greeter: Greeter) {
                                rendered += greeter.greet(route.user)
                            }
                            """
                                .trimIndent()
                    ),
                    dependencies = listOf(coreMod),
                )
                .assertOk()

        val appMod =
            TestCompiler.compile(
                    "inject-mod-app",
                    mapOf(
                        "App.kt" to
                            """
                            package test.multi.app
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*
                            import test.multi.core.Greeter
                            import test.multi.feature.WelcomeRoute
                            import test.multi.feature.rendered

                            @AppGraph interface AppRoot {
                                val greeter: Greeter
                            }

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<String> {
                                rendered.clear()
                                Reactivity.scheduler = Scheduler.Manual
                                val g = createGraph<AppRoot>()
                                val direct = g.greeter.greet("World")
                                root { dispose ->
                                    val stack = BackStack<Any>(WelcomeRoute("Crow"))
                                    invokeUi({
                                        InjectHost(g) { InjectedNavHost(stack) }
                                    }, FakeTree())
                                    flush()
                                    dispose()
                                }
                                g.close()
                                return listOf(direct) + rendered
                            }
                            """
                                .trimIndent()
                    ),
                    dependencies = listOf(coreMod, featureMod),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = appMod.call("test.multi.app.AppKt", "run") as List<String>
        assertEquals(listOf("Hello, World!", "Hello, Crow!"), out)
    }

    @Test
    fun escapeHatchInjectAndSubtreeOverridesWorkWithGenerics() {
        val result =
            TestCompiler.compile(
                    "inject-escape-overrides",
                    mapOf(
                        "App.kt" to
                            """
                            package test.escape
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            @Qualifier annotation class TagA
                            @Qualifier annotation class TagB

                            @Provides(App::class) @TagA fun listA(): List<String> = listOf("a")
                            @Provides(App::class) @TagB fun listB(): List<String> = listOf("b")
                            @Provides fun draft(): String = "real-draft"

                            @AppGraph interface Graph

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                            }

                            fun run(): List<Any> {
                                Reactivity.scheduler = Scheduler.Manual
                                val g = createGraph<Graph>()
                                val out = ArrayList<Any>()
                                root { dispose ->
                                    invokeUi({
                                        InjectHost(g) {
                                            out.add(injectQualified<List<String>, TagA>())
                                            out.add(injectQualified<List<String>, TagB>())
                                            out.add(inject<String>())
                                            Overrides({ replace<String>("fake-draft") }) {
                                                out.add(inject<String>())
                                            }
                                        }
                                    }, FakeTree())
                                    dispose()
                                }
                                g.close()
                                return out
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST") val out = result.call("test.escape.AppKt", "run") as List<Any>
        assertEquals(listOf(listOf("a"), listOf("b"), "real-draft", "fake-draft"), out)
    }

    @Test
    fun concurrentScopedReadsBuildSingletonOnceAndJavaxInjectInteropWorks() {
        val result =
            TestCompiler.compile(
                    "inject-threads-javax",
                    mapOf(
                        "JavaxStubs.kt" to
                            """
                            package javax.inject
                            @Target(AnnotationTarget.CLASS, AnnotationTarget.CONSTRUCTOR)
                            @Retention(AnnotationRetention.BINARY)
                            annotation class Inject
                            """
                                .trimIndent(),
                        "App.kt" to
                            """
                            package test.threads
                            import crow.inject.*
                            import java.util.concurrent.CountDownLatch
                            import java.util.concurrent.atomic.AtomicInteger

                            val creations = AtomicInteger(0)

                            @Scoped(App::class)
                            class HeavyService @javax.inject.Inject constructor() {
                                val id = creations.incrementAndGet()
                                init { Thread.sleep(20) }
                            }

                            @AppGraph interface Graph {
                                val service: HeavyService
                            }

                            fun run(): List<Int> {
                                creations.set(0)
                                val g = createGraph<Graph>()
                                val n = 8
                                val ready = CountDownLatch(n)
                                val start = CountDownLatch(1)
                                val done = CountDownLatch(n)
                                val seenIds = IntArray(n)
                                for (i in 0 until n) {
                                    Thread {
                                        ready.countDown()
                                        start.await()
                                        seenIds[i] = g.service.id
                                        done.countDown()
                                    }.start()
                                }
                                ready.await()
                                start.countDown()
                                done.await()
                                g.close()
                                return listOf(creations.get()) + seenIds.toList()
                            }
                            """
                                .trimIndent(),
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST") val out = result.call("test.threads.AppKt", "run") as List<Int>
        assertEquals(listOf(1, 1, 1, 1, 1, 1, 1, 1, 1), out)
    }

    @Test
    fun closedGraphThrowsOnPostCloseReadHotPathSkipsEqualsAndScreenHolderDefaultsWork() {
        val result =
            TestCompiler.compile(
                    "inject-review-regressions",
                    mapOf(
                        "App.kt" to
                            """
                            package test.regressions
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            @Inject @Scoped(App::class)
                            class NoEqualsService : AutoCloseable {
                                var closed = false
                                override fun equals(other: Any?): Boolean =
                                    throw AssertionError("Hot path must use pointer identity !==, never equals()")
                                override fun hashCode(): Int = 1
                                override fun close() { closed = true }
                            }

                            data class ItemRoute(val id: Int)

                            @Inject @Scoped(Screen::class)
                            class ItemModel(val route: ItemRoute, val retries: Int = 7) : StateHolder()

                            val observed = ArrayList<String>()

                            @Inject @Ui
                            fun ItemScreen(route: ItemRoute, model: ItemModel) {
                                observed += "id=${'$'}{route.id},retries=${'$'}{model.retries}"
                            }

                            @AppGraph interface Graph {
                                val service: NoEqualsService
                            }

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<Any> {
                                observed.clear()
                                Reactivity.scheduler = Scheduler.Manual
                                val g = createGraph<Graph>()
                                // Two reads verify hot path never invokes NoEqualsService.equals().
                                val s1 = g.service
                                val s2 = g.service

                                root { dispose ->
                                    val stack = BackStack<Any>(ItemRoute(42))
                                    invokeUi({
                                        InjectHost(g) { InjectedNavHost(stack) }
                                    }, FakeTree())
                                    flush()
                                    dispose()
                                }

                                g.close()
                                val threwAfterClose = try {
                                    g.service
                                    false
                                } catch (e: IllegalStateException) {
                                    e.message?.contains("closed") == true
                                }
                                return listOf(s1 === s2, s1.closed, threwAfterClose, observed.single())
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = result.call("test.regressions.AppKt", "run") as List<Any>
        assertEquals(listOf(true, true, true, "id=42,retries=7"), out)
    }

    // A preview or test wrapping a navigator in Overrides: the screens and keyed-scope holders
    // built
    // below the boundary get the replacement (they were built with the real binding before).
    @Test
    fun overridesReachScreensAndKeyedScopesMountedBelowThem() {
        val result =
            TestCompiler.compile(
                    "inject-overrides-below",
                    mapOf(
                        "App.kt" to
                            """
                            package test.overbelow
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            @Provides fun label(): String = "real"
                            @Provides fun retries(): Int = 1

                            @KeyedScope(parent = App::class) object Session
                            @ScopeKey(Session::class) fun sessionKey(): String = "ada"
                            @Inject @Scoped(Session::class) class SessionRepo(val label: String)

                            data object Home
                            data object Profile
                            val seen = ArrayList<String>()

                            @Inject @Ui fun HomeScreen(route: Home, label: String) {
                                seen += "home:${'$'}label/${'$'}{inject<String>()}"
                            }

                            @InScope(Session::class) @Inject @Ui
                            fun ProfileScreen(route: Profile, repo: SessionRepo) {
                                seen += "profile:${'$'}{repo.label}/${'$'}{inject<String>()}/${'$'}{inject<Int>()}"
                            }

                            @AppGraph interface Graph

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<String> {
                                Reactivity.scheduler = Scheduler.Manual
                                seen.clear()
                                val g = createGraph<Graph>()
                                root { dispose ->
                                    invokeUi({
                                        InjectHost(g) {
                                            Overrides({ replace<String>("fake"); replace<Int>(2) }) {
                                                InjectedNavHost(BackStack<Any>(Home))
                                                ScopeHost(Session::class) { InjectedNavHost(BackStack<Any>(Profile)) }
                                            }
                                            InjectedNavHost(BackStack<Any>(Home))
                                        }
                                    }, FakeTree())
                                    flush()
                                    dispose()
                                }
                                g.close()
                                return seen
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = result.call("test.overbelow.AppKt", "run") as List<String>
        assertEquals(listOf("home:fake/fake", "profile:fake/fake/2", "home:real/real"), out)
    }

    // An unscoped class over a screen or keyed-scope holder (a presenter over its model) is built
    // by
    // the graph that has the holder: it used to fail with a bogus CR2001 (screens) or crash the
    // compiler (keyed scopes).
    @Test
    fun unscopedBindingsOverScreenAndKeyedHoldersAreBuiltInTheirGraph() {
        val result =
            TestCompiler.compile(
                    "inject-unscoped-between",
                    mapOf(
                        "App.kt" to
                            """
                            package test.between
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            data class Details(val id: Int)
                            @Inject @Scoped(Screen::class) class DetailsModel(val route: Details) : StateHolder()
                            @Inject class DetailsPresenter(val model: DetailsModel)

                            @KeyedScope(parent = App::class) object Session
                            @ScopeKey(Session::class) fun sessionKey(): String = "ada"
                            @Inject @Scoped(Session::class) class Token
                            @Inject class Client(val token: Token)
                            @Inject @Scoped(Session::class) class SessionRepo(val client: Client)

                            val seen = ArrayList<Any>()

                            @InScope(Session::class) @Inject @Ui
                            fun DetailsScreen(route: Details, presenter: DetailsPresenter, model: DetailsModel, repo: SessionRepo, token: Token) {
                                seen += (presenter.model === model)
                                seen += (inject<DetailsModel>() === model)
                                seen += model.route.id
                                seen += (repo.client.token === token)
                            }

                            @AppGraph interface Graph

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<Any> {
                                Reactivity.scheduler = Scheduler.Manual
                                seen.clear()
                                val g = createGraph<Graph>()
                                root { dispose ->
                                    invokeUi({
                                        InjectHost(g) { ScopeHost(Session::class) { InjectedNavHost(BackStack<Any>(Details(7))) } }
                                    }, FakeTree())
                                    flush()
                                    dispose()
                                }
                                g.close()
                                return seen
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST") val out = result.call("test.between.AppKt", "run") as List<Any>
        assertEquals(listOf(true, true, 7, true), out)
    }

    // SCREEN-SCOPE §2: under InjectHost, every plain NavHost screen gets its own Screen graph, kept
    // with its entry like an injected screen's, below ScopeHost and Overrides; a holder whose route
    // doesn't match the screen fails with a message naming both.
    @Test
    fun navHostScreensUnderInjectHostGetEntryScopedScreenGraphs() {
        val result =
            TestCompiler.compile(
                    "inject-navhost-screens",
                    mapOf(
                        "App.kt" to
                            """
                            package test.navscreen
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            val log = ArrayList<String>()
                            var nextModel = 1

                            data object Home
                            data class Details(val id: Int)

                            @Provides fun label(): String = "real"
                            @Inject @Scoped(App::class) class Repo
                            @Inject @Scoped(Screen::class)
                            class DetailsModel(val route: Details, val repo: Repo, val label: String) : StateHolder() {
                                val n = nextModel++
                                var draft by saved("")
                                fun edit(text: String) { draft = text }
                                override fun onCleared() { log += "cleared:${'$'}{route.id}#${'$'}n" }
                            }
                            @Inject class Presenter(val model: DetailsModel)

                            @KeyedScope(parent = App::class) object Session
                            @ScopeKey(Session::class) fun sessionKey(): String = "ada"
                            @Inject @Scoped(Session::class) class Token
                            @InScope(Session::class) @Inject @Scoped(Screen::class) class Feed(val token: Token) : StateHolder()

                            @Ui fun DetailsScreen(@Once id: Int) {
                                val model = inject<DetailsModel>()
                                val wired = inject<Presenter>().model === model &&
                                    inject<Details>().id == id &&
                                    inject<Feed>().token === inject<Token>()
                                log += "mount:${'$'}id#${'$'}{model.n}:${'$'}{untrack { model.draft }}:${'$'}wired:${'$'}{model.label}"
                                if (untrack { model.draft }.isEmpty()) model.edit("d${'$'}id")
                                onCleanup { log += "uiGone:${'$'}id" }
                            }

                            @Ui fun HomeScreen() {
                                val error = runCatching { inject<DetailsModel>() }.exceptionOrNull()?.message.orEmpty()
                                log += "home:" + error.startsWith(
                                    "test.navscreen.DetailsModel takes the route test.navscreen.Details, " +
                                        "but this screen's route is test.navscreen.Home"
                                )
                            }

                            @AppGraph interface Graph

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<String> {
                                Reactivity.scheduler = Scheduler.Manual
                                log.clear()
                                nextModel = 1
                                val g = createGraph<Graph>()
                                val registry = SavedStateRegistry()
                                root { dispose ->
                                    LocalSavedState(registry) {
                                        val stack = BackStack<Any>(Home, maxForwardHistory = 1)
                                        invokeUi({
                                            InjectHost(g) {
                                                Overrides({ replace<String>("fake") }) {
                                                    ScopeHost(Session::class) {
                                                        NavHost(stack, keepAlive = 0, hold = kotlin.time.Duration.ZERO) { route ->
                                                            when (route) {
                                                                is Details -> DetailsScreen(route.id)
                                                                else -> HomeScreen()
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }, FakeTree())
                                        flush()
                                        stack.push(Details(1)); flush()
                                        stack.push(Details(2)); flush() // Details(1) unmounted below keepAlive
                                        stack.pop(); flush()            // Details(2) into forward history
                                        stack.goForward(); flush()
                                        stack.pop(); flush()
                                        stack.push(Details(3)); flush() // forward history cleared
                                        stack.set(listOf(Home)); flush()
                                    }
                                    dispose()
                                }
                                log += "disposed"
                                g.close()
                                return log
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = result.call("test.navscreen.AppKt", "run") as List<String>
        assertEquals(
            listOf(
                "home:true",
                "mount:1#1::true:fake",
                "mount:2#2::true:fake",
                "uiGone:1",
                "uiGone:2",
                "mount:1#1:d1:true:fake",
                "mount:2#2:d2:true:fake",
                "uiGone:1",
                "uiGone:2",
                "mount:1#1:d1:true:fake",
                "cleared:2#2",
                "mount:3#3::true:fake",
                "uiGone:1",
                "cleared:1#1",
                "uiGone:3",
                "cleared:3#3",
                "home:true",
                "disposed",
            ),
            out,
        )
    }

    // SCREEN-SCOPE slice 3: file-route pages under RouterHost + InjectHost hold Screen holders for
    // their entry (across tabs, keepAlive and query updates), share them with their _error page,
    // and RouterHost without InjectHost wraps nothing.
    @Test
    fun routerHostPagesUnderInjectHostHoldScreenHoldersForTheirEntry() {
        val result =
            TestCompiler.compile(
                    "inject-router-pages",
                    mapOf(
                        "App.kt" to
                            """
                            package test.routerscreen
                            import crow.inject.*
                            import crow.router.*
                            import crow.runtime.*
                            import crow.signals.*

                            val log = ArrayList<String>()
                            var nextN = 1

                            data object Home : Route { override val url = "/home" }
                            data object Inbox : Route { override val url = "/inbox" }
                            data class Msg(val id: Int, val view: String = "thread") : Route {
                                override val url get() = "/inbox/${'$'}Did" + if (view == "thread") "" else "?view=${'$'}Dview"
                            }
                            data object Boom : Route { override val url = "/boom" }

                            @Inject @Scoped(Screen::class)
                            class MsgState(val route: Msg) : StateHolder() {
                                val n = nextN++
                                override fun onCleared() { log += "cleared:msg${'$'}D{route.id}#${'$'}Dn" }
                            }
                            @Inject @Scoped(Screen::class)
                            class PageState : StateHolder() {
                                val n = nextN++
                                override fun onCleared() { log += "cleared:page#${'$'}Dn" }
                            }

                            @Ui fun HomePage() {
                                val n = if (LocalCrowGraph.current == null) null else inject<PageState>().n
                                log += "home#${'$'}Dn"
                            }
                            @Ui fun InboxPage() { log += "inbox" }
                            @Ui fun MsgPage() {
                                val s = inject<MsgState>()
                                log += "msg${'$'}D{s.route.id}#${'$'}D{s.n}:${'$'}D{s.route.view}"
                                onCleanup { log += "-msg${'$'}D{s.route.id}" }
                            }
                            @Ui fun BoomPage() {
                                log += "boom#${'$'}D{inject<PageState>().n}"
                                throw IllegalStateException("boom")
                            }
                            @Ui fun BoomError() { log += "error#${'$'}D{inject<PageState>().n}" }

                            @AppGraph interface Graph

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun table(): RouteTable {
                                fun <R : Route> page(
                                    pattern: String,
                                    type: kotlin.reflect.KClass<R>,
                                    chain: List<TabStep> = emptyList(),
                                    identity: (R) -> Any = { Unit },
                                    error: ((Throwable, () -> Unit, UiScope) -> Unit)? = null,
                                    body: @Ui () -> Unit,
                                    decode: (Map<String, String>, Map<String, String>, List<String>) -> R?,
                                ) = RouteSpec(pattern, pattern, type, chain, error = error, decode = decode, identity = identity,
                                    render = { _, scope -> invokeUi(body, scope) })
                                val tabs = TabsSpec("_group_main", listOf(TabSpec("home", Home), TabSpec("inbox", Inbox)),
                                    render = { t, scope -> invokeUi({ SelectedTab(t) }, scope) })
                                return RouteTable(
                                    pages = listOf(
                                        page("/home", Home::class, listOf(TabStep("_group_main", 0)), body = { HomePage() }) { _, _, _ -> Home },
                                        page("/inbox", Inbox::class, listOf(TabStep("_group_main", 1)), body = { InboxPage() }) { _, _, _ -> Inbox },
                                        page("/inbox/{id}", Msg::class, listOf(TabStep("_group_main", 1)), identity = { it.id }, body = { MsgPage() }) { p, q, _ ->
                                            Msg(RouteCodec.int(p["id"]) ?: return@page null, q["view"] ?: "thread")
                                        },
                                        page("/boom", Boom::class, error = { _, _, scope -> invokeUi({ BoomError() }, scope) }, body = { BoomPage() }) { _, _, _ -> Boom },
                                    ),
                                    tabs = listOf(tabs),
                                    initial = Home,
                                )
                            }

                            fun run(withGraph: Boolean): List<String> {
                                Reactivity.scheduler = Scheduler.Manual
                                log.clear()
                                nextN = 1
                                val g = createGraph<Graph>()
                                root { dispose ->
                                    LocalBack(BackDispatcher()) { LocalSavedState(SavedStateRegistry()) {
                                        val router = Router(table())
                                        invokeUi({
                                            if (withGraph) InjectHost(g) { RouterHost(router) } else RouterHost(router)
                                        }, FakeTree())
                                        flush()
                                        if (withGraph) {
                                            router.navigate(Msg(7)); flush()               // the inbox tab, then Msg(7)
                                            router.navigate(Msg(7, "raw")); flush()        // same page: query in place
                                            log += "pushing"
                                            router.push(Msg(8)); flush()
                                            router.push(Msg(9)); flush()
                                            router.push(Msg(10)); flush()                  // Msg(7) unmounted below keepAlive
                                            log += "tabs"
                                            router.navigate(Home); flush()                 // home tab: dormant, not remounted
                                            router.navigate(Msg(10)); flush()              // back to the inbox tab, in place
                                            log += "popping"
                                            router.back(); flush()                         // Msg(7) remounts: same holder
                                            router.back(); flush()
                                            router.back(); flush()
                                            router.back(); flush()                         // Msg(7) leaves
                                            log += "boom"
                                            router.navigate(Boom); flush()
                                        }
                                    } }
                                    dispose()
                                }
                                log += "disposed"
                                g.close()
                                return ArrayList(log)
                            }
                            fun withGraph() = run(true)
                            fun withoutGraph() = run(false)
                            """
                                .replace("${'$'}D", "${'$'}")
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = result.call("test.routerscreen.AppKt", "withGraph") as List<String>
        assertEquals(
            listOf(
                "home#1",
                // The query update in place keeps Msg(7)'s holder and the route it opened with.
                "msg7#2:thread",
                "pushing",
                "msg8#3:thread",
                "msg9#4:thread",
                "msg10#5:thread",
                "-msg7", // unmounted below keepAlive: its holder stays
                // The home tab goes dormant and comes back without remounting or a new holder.
                "tabs",
                "popping",
                "-msg10",
                "cleared:msg10#5",
                "-msg9",
                "cleared:msg9#4",
                "-msg8",
                "cleared:msg8#3",
                "msg7#2:thread", // remounted: the same holder
                "-msg7",
                "cleared:msg7#2",
                "inbox",
                // The _error page shares the failed page's Screen graph; the tabs layout has none.
                "boom",
                "boom#6",
                "error#6",
                "cleared:page#1",
                "cleared:page#6",
                "disposed",
            ),
            out,
        )
        @Suppress("UNCHECKED_CAST")
        val without = result.call("test.routerscreen.AppKt", "withoutGraph") as List<String>
        assertEquals(listOf("home#null", "disposed"), without)
    }

    // ScreenScope (previews, tests, custom navigators): a Screen graph for a route outside any
    // navigator, closed with its UI; inside a screen that already has one, a graph of its own.
    @Test
    fun screenScopeGivesARouteItsOwnScreenGraph() {
        val result =
            TestCompiler.compile(
                    "inject-screen-scope",
                    mapOf(
                        "App.kt" to
                            """
                            package test.screenscope
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            val log = ArrayList<String>()
                            var nextN = 1

                            data class Details(val id: Int)
                            @Inject @Scoped(Screen::class)
                            class Model(val route: Details) : StateHolder() {
                                val n = nextN++
                                override fun onCleared() { log += "cleared:${'$'}{route.id}#${'$'}n" }
                            }

                            @Ui fun Show() {
                                val m = inject<Model>()
                                log += "show:${'$'}{m.route.id}#${'$'}{m.n}"
                            }

                            @AppGraph interface Graph

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<String> {
                                Reactivity.scheduler = Scheduler.Manual
                                log.clear()
                                nextN = 1
                                val g = createGraph<Graph>()
                                root { dispose ->
                                    val stack = BackStack<Any>(Details(1))
                                    invokeUi({
                                        InjectHost(g) {
                                            ScreenScope(Details(9)) { Show() }
                                            NavHost(stack) { _ ->
                                                Show()
                                                ScreenScope(Details(2)) { Show() }
                                            }
                                        }
                                    }, FakeTree())
                                    flush()
                                    log += "unmount"
                                    dispose()
                                }
                                g.close()
                                return log
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = result.call("test.screenscope.AppKt", "run") as List<String>
        assertEquals(
            listOf("show:9#1", "show:1#2", "show:2#3", "unmount", "cleared:2#3", "cleared:1#2", "cleared:9#1"),
            out,
        )
    }

    // A navigator nested in a screen: its entries get Screen graphs of their own, but a holder
    // that takes the outer screen's route still comes from the outer screen's graph (it used to
    // resolve through the parent chain before every NavHost entry had a graph).
    @Test
    fun aNestedNavigatorsScreensReadTheEnclosingScreensHolders() {
        val result =
            TestCompiler.compile(
                    "inject-nested-navigators",
                    mapOf(
                        "App.kt" to
                            """
                            package test.nested
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            val log = ArrayList<String>()
                            var nextN = 1

                            data class Details(val id: Int)
                            data class Tab(val name: String)

                            @Inject @Scoped(Screen::class)
                            class DetailsModel(val route: Details) : StateHolder() { val n = nextN++ }
                            @Inject class Presenter(val model: DetailsModel)
                            @Inject @Scoped(Screen::class)
                            class TabModel(val route: Tab) : StateHolder() { val n = nextN++ }

                            @Ui fun TabScreen(@Once name: String) {
                                val outer = inject<DetailsModel>()
                                val tab = inject<TabModel>()
                                log += "tab:${'$'}name#${'$'}{tab.n} in details:${'$'}{outer.route.id}#${'$'}{outer.n}:" +
                                    (inject<Presenter>().model === outer)
                            }

                            @Ui fun DetailsScreen() {
                                val model = inject<DetailsModel>()
                                log += "details:${'$'}{model.route.id}#${'$'}{model.n}"
                                NavHost(BackStack<Any>(Tab("posts"))) { route -> TabScreen((route as Tab).name) }
                            }

                            @AppGraph interface Graph

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<String> {
                                Reactivity.scheduler = Scheduler.Manual
                                log.clear()
                                nextN = 1
                                val g = createGraph<Graph>()
                                root { dispose ->
                                    invokeUi({
                                        InjectHost(g) { NavHost(BackStack<Any>(Details(4))) { _ -> DetailsScreen() } }
                                    }, FakeTree())
                                    flush()
                                    dispose()
                                }
                                g.close()
                                return log
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = result.call("test.nested.AppKt", "run") as List<String>
        assertEquals(listOf("details:4#1", "tab:posts#2 in details:4#1:true"), out)
    }

    // A screen holder lives as long as its back-stack entry (docs/proposal/INJECT.md §3), not as
    // long as the screen is mounted: navHost unmounts entries below keepAlive, and coming back must
    // find the same holder. It closes once the entry has left the stack and its UI is gone.
    @Test
    fun screenHoldersLiveAsLongAsTheirEntryNotTheirMount() {
        val result =
            TestCompiler.compile(
                    "inject-holder-lifetime",
                    mapOf(
                        "App.kt" to
                            """
                            package test.holderlife
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            val log = ArrayList<String>()
                            var nextModel = 1

                            data object Home
                            data class Details(val id: Int)

                            @Inject @Scoped(Screen::class)
                            class DetailsModel(val route: Details) : StateHolder() {
                                val n = nextModel++
                                var draft by saved("")
                                fun edit(text: String) { draft = text }
                                override fun onCleared() { log += "cleared:${'$'}{route.id}#${'$'}n" }
                            }

                            @Inject @Ui fun HomeScreen(route: Home) {}

                            @Inject @Ui fun DetailsScreen(route: Details, model: DetailsModel) {
                                log += "mount:${'$'}{route.id}#${'$'}{model.n}:${'$'}{untrack { model.draft }}"
                                if (untrack { model.draft }.isEmpty()) model.edit("d${'$'}{route.id}")
                                onCleanup { log += "uiGone:${'$'}{route.id}" }
                            }

                            @AppGraph interface Graph

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<String> {
                                Reactivity.scheduler = Scheduler.Manual
                                log.clear()
                                nextModel = 1
                                val g = createGraph<Graph>()
                                val registry = SavedStateRegistry()
                                root { dispose ->
                                    LocalSavedState(registry) {
                                        val stack = BackStack<Any>(Home, maxForwardHistory = 1)
                                        invokeUi({
                                            InjectHost(g) { InjectedNavHost(stack, keepAlive = 0, hold = kotlin.time.Duration.ZERO) }
                                        }, FakeTree())
                                        flush()
                                        stack.push(Details(1)); flush()
                                        stack.push(Details(2)); flush() // Details(1) unmounted below keepAlive
                                        stack.pop(); flush()            // Details(2) into forward history; Details(1): same holder
                                        stack.goForward(); flush()      // Details(2) back: same holder
                                        stack.pop(); flush()
                                        stack.push(Details(3)); flush() // forward history cleared; Details(1) unmounted again
                                        stack.set(listOf(Home)); flush() // Details(1) leaves while unmounted
                                        log += "reset"
                                        stack.push(Details(4)); flush()
                                    }
                                    dispose()
                                }
                                log += "disposed"
                                g.close()
                                return log
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = result.call("test.holderlife.AppKt", "run") as List<String>
        assertEquals(
            listOf(
                // Details(1) is unmounted below keepAlive but keeps its holder (no cleared:1).
                "mount:1#1:",
                "mount:2#2:",
                "uiGone:1",
                // Details(2) pops into forward history (holder kept); Details(1) gets #1 back.
                "uiGone:2",
                "mount:1#1:d1",
                // goForward brings Details(2) back with #2; pop again.
                "mount:2#2:d2",
                "uiGone:1",
                "uiGone:2",
                "mount:1#1:d1",
                // Pushing Details(3) drops the forward history: #2 closes now.
                "cleared:2#2",
                "mount:3#3:",
                "uiGone:1",
                // Details(1) leaves while unmounted: its holder closes with the stack change.
                "cleared:1#1",
                "uiGone:3",
                "cleared:3#3",
                "reset",
                "mount:4#4:",
                "uiGone:4",
                "cleared:4#4",
                "disposed",
            ),
            out,
        )
    }

    @Test
    fun scopedCloseableClosesOnceIdempotentlyAndUnscopedCloseableIsNotClosed() {
        val result =
            TestCompiler.compile(
                    "inject-close-semantics",
                    mapOf(
                        "App.kt" to
                            """
                            package test.closesem
                            import crow.inject.*

                            val log = ArrayList<String>()

                            @Inject @Scoped(App::class)
                            class ScopedCloser : AutoCloseable {
                                init { log += "init:scoped" }
                                override fun close() { log += "close:scoped" }
                            }

                            @Inject
                            class UnscopedCloser : AutoCloseable {
                                val id = ++nextId
                                init { log += "init:unscoped:${'$'}id" }
                                override fun close() { log += "close:unscoped:${'$'}id" }
                                companion object { var nextId = 0 }
                            }

                            @AppGraph interface Graph {
                                val scoped: ScopedCloser
                                fun unscoped(): UnscopedCloser
                            }

                            fun run(): List<Any> {
                                log.clear()
                                UnscopedCloser.nextId = 0
                                val g = createGraph<Graph>()
                                val s1 = g.scoped
                                val s2 = g.scoped
                                val u1 = g.unscoped()
                                val u2 = g.unscoped()
                                g.close()
                                g.close() // idempotent: must not close scoped twice
                                return listOf(s1 === s2, u1 !== u2, log.toList())
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST") val out = result.call("test.closesem.AppKt", "run") as List<Any>
        assertEquals(
            listOf(
                true,
                true,
                listOf("init:scoped", "init:unscoped:1", "init:unscoped:2", "close:scoped"),
            ),
            out,
        )
    }

    @Test
    fun replacementsReachScreenAndKeyedScopeDependentsAndQualifiedBindings() {
        val result =
            TestCompiler.compile(
                    "inject-replace-all-scopes",
                    mapOf(
                        "App.kt" to
                            """
                            package test.repall
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            @Qualifier annotation class Endpoint
                            interface Api { fun tag(): String }
                            @ContributesBinding(App::class) @Inject class RealApi : Api { override fun tag() = "real-api" }
                            @Provides(App::class) @Endpoint fun realEndpoint(): String = "https://prod"

                            @KeyedScope(parent = App::class) object Session
                            @ScopeKey(Session::class) fun sessionKey(): String = "u1"
                            @Inject @Scoped(Session::class) class SessionClient(val api: Api, @Endpoint val url: String)

                            data class ItemRoute(val id: Int)
                            @InScope(Session::class) @Inject @Scoped(Screen::class) class ItemModel(val route: ItemRoute, val client: SessionClient) : StateHolder()

                            val seen = ArrayList<String>()
                            @InScope(Session::class) @Inject @Ui
                            fun ItemScreen(route: ItemRoute, model: ItemModel) {
                                seen += "${'$'}{route.id}:${'$'}{model.client.api.tag()}@${'$'}{model.client.url}"
                            }

                            @AppGraph interface Graph

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<String> {
                                Reactivity.scheduler = Scheduler.Manual
                                seen.clear()
                                val fakeApi = object : Api { override fun tag() = "fake-api" }
                                val g = createGraph<Graph> {
                                    replace<Api>(fakeApi)
                                    replaceQualified<String, Endpoint>("http://test")
                                }
                                root { dispose ->
                                    invokeUi({
                                        InjectHost(g) {
                                            ScopeHost(Session::class) {
                                                InjectedNavHost(BackStack<Any>(ItemRoute(9)))
                                            }
                                        }
                                    }, FakeTree())
                                    flush()
                                    dispose()
                                }
                                g.close()
                                return seen
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = result.call("test.repall.AppKt", "run") as List<String>
        assertEquals(listOf("9:fake-api@http://test"), out)
    }

    @Test
    fun twoScreenHoldersWithIdenticalSavedPropertyNamesDoNotCollide() {
        val result =
            TestCompiler.compile(
                    "inject-saved-keys-isolated",
                    mapOf(
                        "App.kt" to
                            """
                            package test.savediso
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            data class PageRoute(val id: Int)

                            @Inject @Scoped(Screen::class)
                            class HolderA(val route: PageRoute) : StateHolder() {
                                var count by saved(0)
                                fun record(n: Int) { count = n }
                            }

                            @Inject @Scoped(Screen::class)
                            class HolderB(val route: PageRoute) : StateHolder() {
                                var count by saved(0)
                                fun record(n: Int) { count = n }
                            }

                            val observed = ArrayList<String>()

                            @Inject @Ui
                            fun PageScreen(route: PageRoute, a: HolderA, b: HolderB) {
                                observed += "a=${'$'}{untrack { a.count }},b=${'$'}{untrack { b.count }}"
                                a.record(11)
                                b.record(99)
                            }

                            @AppGraph interface Graph

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<String> {
                                Reactivity.scheduler = Scheduler.Manual
                                observed.clear()
                                val g = createGraph<Graph>()
                                val routeSaver = Saver<PageRoute>(
                                    save = { it.id },
                                    restore = { PageRoute(it as Int) },
                                )
                                val reg1 = SavedStateRegistry()
                                lateinit var vault: Map<String, ByteArray>
                                root { dispose ->
                                    LocalSavedState(reg1) {
                                        val stack = savedBackStack("nav", PageRoute(1), routeSaver)
                                        invokeUi({ InjectHost(g) { InjectedNavHost(stack) } }, FakeTree())
                                        flush()
                                        vault = reg1.save()
                                    }
                                    dispose()
                                }
                                val reg2 = SavedStateRegistry(vault)
                                root { dispose ->
                                    LocalSavedState(reg2) {
                                        val stack = savedBackStack("nav", PageRoute(1), routeSaver)
                                        invokeUi({ InjectHost(g) { InjectedNavHost(stack) } }, FakeTree())
                                        flush()
                                    }
                                    dispose()
                                }
                                g.close()
                                return observed
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = result.call("test.savediso.AppKt", "run") as List<String>
        assertEquals(listOf("a=0,b=0", "a=11,b=99"), out)
    }

    @Test
    fun overridesAtRuntimeRejectScreenAndKeyedScopeBindings() {
        val result =
            TestCompiler.compile(
                    "inject-overrides-runtime-reject",
                    mapOf(
                        "App.kt" to
                            """
                            package test.overrt
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*

                            @KeyedScope(parent = App::class) object Session
                            @ScopeKey(Session::class) fun sessionKey(): String = "ada"
                            @Inject @Scoped(Session::class) class SessionHolder : StateHolder()

                            data class DetailRoute(val id: Int)
                            @Inject @Scoped(Screen::class) class ScreenHolder(val route: DetailRoute) : StateHolder()

                            val errors = ArrayList<String>()

                            // Plain @Ui child (not @Inject @Ui) bypasses the screen-specific FIR check;
                            // runtime canOverrideInSubtree() must still reject Screen and Session bindings!
                            @Ui fun ChildAttempt(@Once route: DetailRoute) {
                                try {
                                    Overrides({ replace<ScreenHolder>(ScreenHolder(route)) }) {}
                                    errors += "screen:allowed"
                                } catch (e: IllegalArgumentException) {
                                    errors += "screen:rejected"
                                }
                                try {
                                    Overrides({ replaceByKey("test.overrt.SessionHolder", SessionHolder()) }) {}
                                    errors += "session:allowed"
                                } catch (e: IllegalArgumentException) {
                                    errors += "session:rejected"
                                }
                            }

                            @InScope(Session::class) @Inject @Ui
                            fun DetailScreen(route: DetailRoute, holder: ScreenHolder, session: SessionHolder) {
                                ChildAttempt(route)
                            }

                            @AppGraph interface Graph

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): List<String> {
                                Reactivity.scheduler = Scheduler.Manual
                                errors.clear()
                                val g = createGraph<Graph>()
                                root { dispose ->
                                    invokeUi({
                                        InjectHost(g) {
                                            ScopeHost(Session::class) {
                                                InjectedNavHost(BackStack<Any>(DetailRoute(1)))
                                            }
                                        }
                                    }, FakeTree())
                                    flush()
                                    dispose()
                                }
                                g.close()
                                return errors
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        @Suppress("UNCHECKED_CAST")
        val out = result.call("test.overrt.AppKt", "run") as List<String>
        assertEquals(listOf("screen:rejected", "session:rejected"), out)
    }

    /**
     * Property test (INJECT.md §7):
     * 1. 200-seed property test on `reverseTopologicalDisposalOrder` across random DAGs (including
     *    transitive unscoped intermediaries and cyclic Lazy edges).
     * 2. 25 real K2-compiled random DAGs (direct, `Lazy<T>`, `() -> T`, and unscoped
     *    intermediaries), executed on generated `CrowGraph` bytecode: verifies every scoped binding
     *    is constructed at most once, uninitialized bindings never close, every initialized binding
     *    closes once, every dependent closes strictly before its dependencies (even when lazy
     *    dependencies are warmed after their dependents), and post-close reads throw.
     */
    @Test
    fun reverseTopologicalDisposalProperty200SeedsAlgorithmAndCompiledRandomDags() {
        // Part 1: 200-seed random DAG property test on the compiler's exact ordering algorithm.
        repeat(200) { seed ->
            val random = Random(seed)
            val n = 2 + random.nextInt(14)
            val nodes = (0 until n).toList()
            val edges = HashMap<Int, List<Int>>()
            for (i in 0 until n) {
                // Edges point strictly to lower indices -> guaranteed DAG.
                edges[i] = (0 until i).filter { random.nextInt(3) == 0 }
            }
            // Shuffle input declaration order so ordering cannot accidentally rely on declaration
            // order.
            val shuffled = nodes.shuffled(random)
            val order = reverseTopologicalDisposalOrder(shuffled) { edges[it].orEmpty() }
            assertEquals(n, order.size, "seed $seed: every node appears once")
            assertEquals(nodes.toSet(), order.toSet(), "seed $seed: exact node set")
            for ((dependent, deps) in edges) {
                for (dep in deps) {
                    assertTrue(
                        order.indexOf(dependent) < order.indexOf(dep),
                        "seed $seed: $dependent must close before $dep, got $order",
                    )
                }
            }
        }

        // Part 2: 25 real K2-compiled random DAGs with direct, Lazy<T>, () -> T, and unscoped
        // bridges.
        val compiledSeeds = 25
        val sb = StringBuilder()
        sb.appendLine("package test.propdag")
        sb.appendLine("import crow.inject.*")
        sb.appendLine()
        sb.appendLine("val initCounts = HashMap<String, Int>()")
        sb.appendLine("val closeLog = ArrayList<String>()")
        sb.appendLine("val pendingLazy = ArrayList<() -> Unit>()")
        sb.appendLine()
        sb.appendLine("open class NodeCloser(val tag: String) : AutoCloseable {")
        sb.appendLine("    init { initCounts[tag] = (initCounts[tag] ?: 0) + 1 }")
        sb.appendLine("    override fun close() { closeLog += tag }")
        sb.appendLine("}")
        sb.appendLine()

        val graphAccessors = StringBuilder()
        val runChecks = StringBuilder()

        for (seed in 0 until compiledSeeds) {
            val random = Random(seed + 1000)
            val n = 2 + random.nextInt(8) // 2..9 scoped nodes per seed
            // Edge kinds: 0 = direct, 1 = Lazy<T>, 2 = () -> T, 3 = via unscoped intermediary
            val edges = ArrayList<Triple<Int, Int, Int>>() // (dependent, dependency, kind)
            val depsByNode = Array(n) { ArrayList<Pair<Int, Int>>() }
            for (i in 0 until n) {
                for (d in 0 until i) {
                    if (random.nextInt(3) == 0) {
                        val kind = random.nextInt(4)
                        edges += Triple(i, d, kind)
                        depsByNode[i] += d to kind
                    }
                }
            }
            // Declare nodes in shuffled order to ensure compiler topo-sort (not decl order) orders
            // closes.
            val declOrder = (0 until n).shuffled(random)
            for (i in declOrder) {
                val params = ArrayList<String>()
                val lazyWarms = ArrayList<String>()
                for ((idx, pair) in depsByNode[i].withIndex()) {
                    val (d, kind) = pair
                    val depCls = "S${seed}_N$d"
                    when (kind) {
                        0 -> params += "val d$idx: $depCls"
                        1 -> {
                            params += "val d$idx: Lazy<$depCls>"
                            lazyWarms += "pendingLazy += { d$idx.value; Unit }"
                        }
                        2 -> {
                            params += "val d$idx: () -> $depCls"
                            lazyWarms += "pendingLazy += { d$idx(); Unit }"
                        }
                        3 -> {
                            val bridge = "S${seed}_B${i}_$d"
                            sb.appendLine("@Inject class $bridge(val target: $depCls)")
                            params += "val d$idx: $bridge"
                        }
                    }
                }
                val cls = "S${seed}_N$i"
                sb.appendLine(
                    "@Inject @Scoped(App::class) class $cls(${params.joinToString(", ")}) : NodeCloser(\"$cls\") {"
                )
                if (lazyWarms.isNotEmpty()) {
                    sb.appendLine("    init { ${lazyWarms.joinToString("; ")} }")
                }
                sb.appendLine("}")
                graphAccessors.appendLine("    val s${seed}_n$i: $cls")
            }

            val requested = (0 until n).filter { random.nextBoolean() }.ifEmpty { listOf(n - 1) }
            runChecks.appendLine("    run {")
            runChecks.appendLine(
                "        initCounts.clear(); closeLog.clear(); pendingLazy.clear()"
            )
            runChecks.appendLine("        val g = createGraph<PropGraph>()")
            for (r in requested) {
                runChecks.appendLine("        val r$r = g.s${seed}_n$r")
                runChecks.appendLine(
                    "        check(g.s${seed}_n$r === r$r) { \"seed $seed: S${seed}_N$r built twice\" }"
                )
            }
            // Warm lazy/provider deps AFTER initial creation so lazy deps are constructed AFTER
            // dependents.
            runChecks.appendLine("        var idx = 0")
            runChecks.appendLine("        while (idx < pendingLazy.size) { pendingLazy[idx++]() }")
            runChecks.appendLine(
                "        for ((k, c) in initCounts) check(c == 1) { \"seed $seed: \$k initialized \$c times\" }"
            )
            runChecks.appendLine("        val expectedClosed = initCounts.keys.toSet()")
            runChecks.appendLine("        g.close()")
            runChecks.appendLine(
                "        check(closeLog.size == expectedClosed.size && closeLog.toSet() == expectedClosed) {"
            )
            runChecks.appendLine(
                "            \"seed $seed: closed=\$closeLog expected=\$expectedClosed\""
            )
            runChecks.appendLine("        }")
            for ((depnt, depcy, _) in edges) {
                runChecks.appendLine(
                    "        run { val a = closeLog.indexOf(\"S${seed}_N$depnt\"); val b = closeLog.indexOf(\"S${seed}_N$depcy\"); " +
                        "if (a >= 0 && b >= 0) check(a < b) { \"seed $seed: S${seed}_N$depnt must close before S${seed}_N$depcy, got \$closeLog\" } }"
                )
            }
            val probe = requested.first()
            runChecks.appendLine(
                "        val threw = try { g.s${seed}_n$probe; false } catch (e: IllegalStateException) { e.message?.contains(\"closed\") == true }"
            )
            runChecks.appendLine(
                "        check(threw) { \"seed $seed: post-close read must throw\" }"
            )
            runChecks.appendLine("    }")
        }

        sb.appendLine("@AppGraph interface PropGraph {")
        sb.append(graphAccessors)
        sb.appendLine("}")
        sb.appendLine()
        sb.appendLine("fun run(): Int {")
        sb.append(runChecks)
        sb.appendLine("    return $compiledSeeds")
        sb.appendLine("}")

        val result =
            TestCompiler.compile("inject-prop-dag", mapOf("App.kt" to sb.toString())).assertOk()
        assertEquals(compiledSeeds, result.call("test.propdag.AppKt", "run"))
    }

    /**
     * Property test (INJECT.md §7): random keyed-scope key changes and back-stack navigation
     * (`push`, `pop`, `goForward`, `replace`, `set`, key switches, `null` key) over 100 seeds × 40
     * steps against real compiler-generated `@AppGraph`, `@KeyedScope`, and `@Inject @Ui` screens.
     *
     * Verifies:
     * - No mounted UI ever observes a closed holder (`App`, `Session`, or `Screen`).
     * - Every scoped holder is built at most once per scope instance / back-stack entry.
     * - Teardown order is strictly UI cleanup < Screen holders < Session holders < App holders.
     * - Within each scope, dependents close before their lazy dependencies.
     * - Zero leaked holders after disposal and `graph.close()`.
     */
    @Test
    fun randomKeyedScopeAndNavigationPropertyTest() {
        val result =
            TestCompiler.compile(
                    "inject-prop-nav-keyed",
                    mapOf(
                        "App.kt" to
                            """
                            package test.propnav
                            import crow.inject.*
                            import crow.runtime.*
                            import crow.signals.*
                            import kotlin.random.Random
                            import kotlin.time.Duration

                            object Tracker {
                                var sessionGen = 0
                                var screenCounter = 0
                                val events = ArrayList<String>()
                                val liveIds = LinkedHashSet<String>()
                                val closedIds = LinkedHashSet<String>()
                                val closedAt = HashMap<String, Int>()
                                var nextEventSeq = 0

                                fun reset() {
                                    sessionGen = 0
                                    screenCounter = 0
                                    events.clear()
                                    liveIds.clear()
                                    closedIds.clear()
                                    closedAt.clear()
                                    nextEventSeq = 0
                                }

                                fun recordOpen(id: String) {
                                    check(liveIds.add(id)) { "Duplicate live instance: ${'$'}id" }
                                    events += "open:${'$'}id"
                                }

                                fun recordClose(id: String) {
                                    check(liveIds.remove(id)) { "Closing non-live instance: ${'$'}id" }
                                    check(closedIds.add(id)) { "Closed twice: ${'$'}id" }
                                    closedAt[id] = nextEventSeq++
                                    events += "close:${'$'}id"
                                }

                                fun recordUiEvent(tag: String): Int {
                                    val seq = nextEventSeq++
                                    events += tag
                                    return seq
                                }
                            }

                            @Inject @Scoped(App::class)
                            class AuthState {
                                val user = signal<String?>("u0")
                            }

                            @Inject @Scoped(App::class)
                            class AppService : AutoCloseable {
                                val id = "app:service"
                                var closed = false
                                init { Tracker.recordOpen(id) }
                                override fun close() {
                                    closed = true
                                    Tracker.recordClose(id)
                                }
                            }

                            @KeyedScope(parent = App::class)
                            object Session

                            @ScopeKey(Session::class)
                            fun sessionKey(auth: AuthState): String? = auth.user.value

                            @Inject @Scoped(Session::class)
                            class SessionDb(val app: AppService) : StateHolder() {
                                val gen = ++Tracker.sessionGen
                                val id = "session:${'$'}gen:db"
                                var closed = false
                                init {
                                    check(!app.closed) { "AppService already closed when building SessionDb" }
                                    Tracker.recordOpen(id)
                                }
                                override fun onCleared() {
                                    check(!app.closed) { "AppService closed before SessionDb" }
                                    closed = true
                                    Tracker.recordClose(id)
                                }
                            }

                            @Inject @Scoped(Session::class)
                            class SessionRepo(val db: Lazy<SessionDb>, val app: AppService) : StateHolder() {
                                // Force SessionDb creation via Lazy after SessionRepo is constructed (on first use).
                                val id = "session:repo:${'$'}{++Tracker.screenCounter}"
                                var closed = false
                                var resolvedDb: SessionDb? = null
                                init {
                                    check(!app.closed) { "AppService already closed when building SessionRepo" }
                                    Tracker.recordOpen(id)
                                }
                                fun warm(): SessionDb {
                                    val d = db.value
                                    resolvedDb = d
                                    check(!d.closed) { "SessionDb closed while SessionRepo active" }
                                    return d
                                }
                                override fun onCleared() {
                                    val d = resolvedDb
                                    if (d != null) check(!d.closed) { "SessionDb closed before dependent SessionRepo" }
                                    closed = true
                                    Tracker.recordClose(id)
                                }
                            }

                            sealed interface Route
                            data object HomeRoute : Route
                            data class DetailRoute(val itemId: Int) : Route

                            @Inject @Scoped(Screen::class)
                            class ScreenCache : StateHolder() {
                                val id = "screen:cache:${'$'}{++Tracker.screenCounter}"
                                var closed = false
                                init { Tracker.recordOpen(id) }
                                override fun onCleared() {
                                    closed = true
                                    Tracker.recordClose(id)
                                }
                            }

                            @InScope(Session::class) @Inject @Scoped(Screen::class)
                            class ScreenModel(
                                val route: DetailRoute,
                                val repo: SessionRepo,
                                val cache: Lazy<ScreenCache>,
                            ) : StateHolder() {
                                val id = "screen:model:${'$'}{route.itemId}:${'$'}{++Tracker.screenCounter}"
                                var closed = false
                                var resolvedCache: ScreenCache? = null
                                init {
                                    check(!repo.closed) { "SessionRepo already closed when building ScreenModel" }
                                    Tracker.recordOpen(id)
                                }
                                fun warm(): ScreenCache {
                                    val c = cache.value
                                    resolvedCache = c
                                    check(!c.closed) { "ScreenCache closed while ScreenModel active" }
                                    return c
                                }
                                override fun onCleared() {
                                    val c = resolvedCache
                                    if (c != null) check(!c.closed) { "ScreenCache closed before dependent ScreenModel" }
                                    check(!repo.closed) { "SessionRepo closed before ScreenModel" }
                                    closed = true
                                    Tracker.recordClose(id)
                                }
                            }

                            val screenModelByEntry = HashMap<Pair<String, Long>, String>()
                            val uiCleanupSeqByModel = HashMap<String, Int>()

                            @InScope(Session::class) @Inject @Ui
                            fun HomeScreen(route: HomeRoute, repo: SessionRepo) {
                                val db = repo.warm()
                                check(!repo.closed && !db.closed) { "Mounted HomeScreen observed closed session" }
                                onCleanup {
                                    check(!repo.closed && !db.closed) { "HomeScreen UI cleanup ran after session closed" }
                                    Tracker.recordUiEvent("uiGone:home")
                                }
                            }

                            @InScope(Session::class) @Inject @Ui
                            fun DetailScreen(route: DetailRoute, model: ScreenModel) {
                                val db = model.repo.warm()
                                val cache = model.warm()
                                check(!model.closed && !cache.closed && !model.repo.closed && !db.closed) {
                                    "Mounted DetailScreen observed closed holder"
                                }
                                val entryId = untrack { CurrentEntry.current?.id ?: -1L }
                                val key = model.repo.id to entryId
                                val prev = screenModelByEntry.putIfAbsent(key, model.id)
                                if (prev != null) {
                                    check(prev == model.id) {
                                        "Back-stack entry ${'$'}entryId built ScreenModel twice in same session: ${'$'}prev vs ${'$'}{model.id}"
                                    }
                                }
                                onCleanup {
                                    check(!model.closed && !cache.closed && !model.repo.closed && !db.closed) {
                                        "DetailScreen UI cleanup ran after ScreenModel or SessionRepo closed"
                                    }
                                    uiCleanupSeqByModel[model.id] = Tracker.recordUiEvent("uiGone:${'$'}{model.id}")
                                }
                            }

                            @AppGraph interface Graph {
                                val auth: AuthState
                                val app: AppService
                            }

                            private open class FakeTree : UiScope {
                                override fun openRegion(): UiRegion = FakeNode()
                            }
                            private class FakeNode : FakeTree(), UiRegion {
                                override val scope: UiScope get() = this
                                override fun clear() {}
                                override fun setRevealed(revealed: Boolean) {}
                                override fun setDormant(dormant: Boolean) {}
                                override fun setInert(inert: Boolean) {}
                                override fun openChild(before: UiRegion?): UiRegion = FakeNode()
                                override fun moveChild(child: UiRegion, before: UiRegion?) {}
                                override fun removeChild(child: UiRegion) {}
                            }

                            fun run(): Int {
                                Reactivity.scheduler = Scheduler.Manual
                                val seeds = 100
                                val users = listOf("ada", "grace", "alan", null)
                                for (seed in 0 until seeds) {
                                    val random = Random(seed)
                                    Tracker.reset()
                                    screenModelByEntry.clear()
                                    uiCleanupSeqByModel.clear()
                                    val keepAlive = random.nextInt(3) // 0, 1, 2
                                    val maxForward = random.nextInt(3) // 0, 1, 2
                                    val g = createGraph<Graph>()
                                    g.app // touch app service so it's live
                                    root { dispose ->
                                        val stack = BackStack<Route>(HomeRoute, maxForwardHistory = maxForward)
                                        invokeUi({
                                            InjectHost(g) {
                                                ScopeHost(Session::class) {
                                                    InjectedNavHost(stack, keepAlive = keepAlive, hold = Duration.ZERO)
                                                }
                                            }
                                        }, FakeTree())
                                        flush()
                                        repeat(40) { step ->
                                            when (random.nextInt(7)) {
                                                0, 1 -> stack.push(DetailRoute(random.nextInt(6)))
                                                2 -> stack.push(HomeRoute)
                                                3 -> if (stack.canPop) stack.pop()
                                                4 -> if (stack.canGoForward) stack.goForward()
                                                5 -> stack.set(listOf(HomeRoute, DetailRoute(random.nextInt(6))))
                                                6 -> g.auth.user.value = users[random.nextInt(users.size)]
                                            }
                                            flush()
                                        }
                                        dispose()
                                    }
                                    g.close()
                                    check(Tracker.liveIds.isEmpty()) {
                                        "seed ${'$'}seed: leaked live instances after teardown: ${'$'}{Tracker.liveIds}"
                                    }
                                    for ((modelId, uiSeq) in uiCleanupSeqByModel) {
                                        val modelCloseSeq = Tracker.closedAt[modelId]
                                            ?: error("seed ${'$'}seed: ${'$'}modelId was never closed")
                                        check(uiSeq < modelCloseSeq) {
                                            "seed ${'$'}seed: ${'$'}modelId closed (${'$'}modelCloseSeq) before UI cleanup (${'$'}uiSeq)"
                                        }
                                    }
                                }
                                return seeds
                            }
                            """
                                .trimIndent()
                    ),
                )
                .assertOk()

        assertEquals(100, result.call("test.propnav.AppKt", "run"))
    }
}
