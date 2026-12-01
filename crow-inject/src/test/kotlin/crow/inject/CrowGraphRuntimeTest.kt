package crow.inject

import crow.runtime.BackStack
import crow.runtime.LocalSavedState
import crow.runtime.NavTransition
import crow.runtime.SavedStateRegistry
import crow.runtime.ScreenChange
import crow.runtime.Ui
import crow.runtime.UiRegion
import crow.runtime.UiScope
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.runtime.savedState
import crow.signals.Owner
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.root
import crow.signals.signal
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlin.time.Duration

private open class TestUiTree : UiScope {
    override fun openRegion(): UiRegion = TestUiNode()
}

private class TestUiNode : TestUiTree(), UiRegion {
    override val scope: UiScope
        get() = this

    override fun clear() {}

    override fun setRevealed(revealed: Boolean) {}

    override fun setDormant(dormant: Boolean) {}

    override fun setInert(inert: Boolean) {}

    override fun openChild(before: UiRegion?): UiRegion = TestUiNode()

    override fun moveChild(child: UiRegion, before: UiRegion?) {}

    override fun removeChild(child: UiRegion) {}
}

private class RecordingHolder(val id: String, val log: MutableList<String>) : StateHolder() {
    override fun onCleared() {
        log += "cleared:$id"
    }
}

@KeyedScope(parent = App::class) private object TestSession

class CrowGraphRuntimeTest {
    @Test
    fun stateHolderImplementsAutoCloseableAndCallsOnCleared() {
        val log = ArrayList<String>()
        val holder = RecordingHolder("details", log)
        val owner = createDetachedGraphOwner()
        closeSlots(owner, holder, UninitializedSlot)
        assertEquals(listOf("cleared:details"), log)
        assertTrue(owner.isDisposed)
    }

    @Test
    fun closeSlotsContinuesAfterFailureAndDisposesOwner() {
        val log = ArrayList<String>()
        val failing =
            object : AutoCloseable {
                override fun close() {
                    log += "close:failing"
                    throw IllegalStateException("boom")
                }
            }
        val downstream = RecordingHolder("downstream", log)
        val owner = createDetachedGraphOwner()
        val err =
            assertFailsWith<IllegalStateException> {
                closeSlots(owner, failing, downstream)
            }
        assertEquals("boom", err.message)
        assertEquals(listOf("close:failing", "cleared:downstream"), log)
        assertTrue(owner.isDisposed)
    }

    @Test
    fun injectLockIsReentrant() {
        val lock = InjectLock()
        val result = lock.withLock {
            lock.withLock { 42 }
        }
        assertEquals(42, result)
    }

    @Test
    fun injectedNavHostDispatchesRoutesThroughRegistryAndDisposesHolders() {
        Reactivity.scheduler = Scheduler.Manual
        val log = ArrayList<String>()
        val stack = BackStack<String>("home")
        val registry = SavedStateRegistry()

        val routeRegistry =
            object : RouteScreenRegistry {
                override fun handles(route: Any): Boolean = route is String

                override fun mount(route: Any, parentGraph: CrowGraph, scope: UiScope) {
                    val r = route as String
                    val holder =
                        initGraphSlot(parentGraph.owner, "di:holder:$r") {
                            val count by savedState("count", 0)
                            log += "mount:$r:count=$count"
                            RecordingHolder(r, log)
                        }
                    val screenGraph = obtainScreenGraph {
                        object : CrowGraph {
                            override val scope: Scope = Screen
                            override val parent: CrowGraph = parentGraph
                            override val owner: Owner = parentGraph.owner

                            override fun resolve(key: String): Any? =
                                if (key == "kotlin.String") r else parentGraph.resolve(key)

                            override fun close() {
                                holder.close()
                            }
                        }
                    }
                    mountInjectedScreen(screenGraph, scope) { ui ->
                        invokeUi(
                            {
                                onCleanup { log += "uiGone:$r" }
                                val injectedRoute = inject<String>()
                                log += "rendered:$injectedRoute"
                            },
                            ui,
                        )
                    }
                }
            }

        val appOwner = createDetachedGraphOwner()
        val appGraph =
            object : CrowGraph {
                override val scope: Scope = App
                override val parent: CrowGraph? = null
                override val owner: Owner = appOwner
                override val routes: RouteScreenRegistry = routeRegistry

                override fun resolve(key: String): Any? =
                    throw IllegalStateException("No binding for $key")

                override fun close() = appOwner.dispose()
            }

        root { dispose ->
            LocalSavedState(registry) {
                invokeUi(
                    {
                        InjectHost(appGraph) {
                            InjectedNavHost(stack)
                        }
                    },
                    TestUiTree(),
                )
            }
            flush()
            stack.push("details")
            flush()
            stack.pop()
            flush()
            dispose()
        }

        assertTrue(routeRegistry.handles("home"))
        assertFalse(routeRegistry.handles(123))
        assertEquals(
            listOf(
                "mount:home:count=0",
                "rendered:home",
                "mount:details:count=0",
                "rendered:details",
                "uiGone:details",
                "cleared:details",
                "uiGone:home",
                "cleared:home",
            ),
            log,
        )
        appGraph.close()
    }

    @Test
    fun aScreenMountedInlineInsideAnotherGetsItsOwnGraph() {
        Reactivity.scheduler = Scheduler.Manual
        val graphs = LinkedHashMap<String, CrowGraph>()
        val closed = ArrayList<String>()
        val appOwner = createDetachedGraphOwner()
        lateinit var appGraph: CrowGraph
        val registry =
            object : RouteScreenRegistry {
                override fun handles(route: Any): Boolean = route is String

                override fun mount(route: Any, parentGraph: CrowGraph, scope: UiScope) {
                    val r = route as String
                    val graph = obtainScreenGraph {
                        object : CrowGraph {
                            override val scope: Scope = Screen
                            override val parent: CrowGraph = parentGraph
                            override val owner: Owner = parentGraph.owner

                            override fun resolve(key: String): Any? = parentGraph.resolve(key)

                            override fun close() {
                                closed += r
                            }
                        }
                    }
                    graphs[r] = graph
                    mountInjectedScreen(graph, scope) { ui ->
                        // The details screen shows a preview screen inline (not under a navigator).
                        if (r == "details")
                            invokeUi(
                                {
                                    parentGraph.routes.mount(
                                        "preview",
                                        parentGraph,
                                        currentUiScope(),
                                    )
                                },
                                ui,
                            )
                    }
                }
            }
        appGraph =
            object : CrowGraph {
                override val scope: Scope = App
                override val parent: CrowGraph? = null
                override val owner: Owner = appOwner
                override val routes: RouteScreenRegistry = registry

                override fun resolve(key: String): Any? =
                    throw IllegalStateException("No binding for $key")

                override fun close() = appOwner.dispose()
            }
        val stack = BackStack("details")
        root { dispose ->
            invokeUi(
                { InjectHost(appGraph) { InjectedNavHost(stack, hold = Duration.ZERO) } },
                TestUiTree(),
            )
            flush()
            assertNotSame(
                graphs.getValue("details"),
                graphs.getValue("preview"),
                "the inline screen has a graph of its own",
            )
            dispose()
        }
        assertEquals(
            listOf("preview", "details"),
            closed,
            "the inline graph closes with its UI, before the entry's",
        )
        appGraph.close()
    }

    @Test
    fun injectedNavHostPicksATransitionPerChangeAndAPopLeavesTheWayItCame() {
        Reactivity.scheduler = Scheduler.Manual
        val log = ArrayList<String>()
        fun recording(name: String) =
            object : NavTransition {
                override fun animate(
                    region: UiRegion,
                    change: ScreenChange,
                    modal: Boolean,
                    done: () -> Unit,
                ) {
                    log += "$name $change"
                    done()
                }
            }
        val viewer = recording("viewer")
        val stack = BackStack("grid")
        val appOwner = createDetachedGraphOwner()
        val appGraph =
            object : CrowGraph {
                override val scope: Scope = App
                override val parent: CrowGraph? = null
                override val owner: Owner = appOwner
                override val routes: RouteScreenRegistry =
                    object : RouteScreenRegistry {
                        override fun handles(route: Any): Boolean = route is String

                        override fun mount(route: Any, parentGraph: CrowGraph, scope: UiScope) {}
                    }

                override fun resolve(key: String): Any? =
                    throw IllegalStateException("No binding for $key")

                override fun close() = appOwner.dispose()
            }

        root { dispose ->
            invokeUi(
                {
                    InjectHost(appGraph) {
                        InjectedNavHost(
                            stack,
                            hold = Duration.ZERO,
                            transition = recording("plain"),
                            transitionFor = { below, above ->
                                if (below == "grid" && above == "photo") viewer else null
                            },
                        )
                    }
                },
                TestUiTree(),
            )
            flush()
            stack.push("photo")
            flush()
            stack.pop()
            flush()
            stack.push("settings")
            flush()
            dispose()
        }

        assertEquals(
            listOf(
                "viewer Cover",
                "viewer Enter",
                "viewer Exit",
                "viewer Reveal",
                "plain Cover",
                "plain Enter",
            ),
            log,
        )
        appGraph.close()
    }

    @Test
    fun scopeHostByKClassRemountsBeforeClosingOldKeyedGraph() {
        Reactivity.scheduler = Scheduler.Manual
        val log = ArrayList<String>()
        val user = signal("ada")
        val seen = ArrayList<RecordingHolder>()
        val sessionScope = Scope("TestSession", App)
        val appOwner = createDetachedGraphOwner()

        val appGraph =
            object : CrowGraph {
                override val scope: Scope = App
                override val parent: CrowGraph? = null
                override val owner: Owner = appOwner

                override fun resolve(key: String): Any? =
                    throw IllegalStateException("No binding for $key")

                override fun readScopeKey(scopeId: String): Any? = user.value

                override fun createKeyedScope(
                    scopeId: String,
                    owner: Owner,
                    uiParent: CrowGraph,
                ): CrowGraph {
                    val u = user.peek()
                    val holder = RecordingHolder("session-$u", log)
                    return object : CrowGraph {
                        override val scope: Scope = sessionScope
                        override val parent: CrowGraph = uiParent
                        override val owner: Owner = owner

                        override fun resolve(key: String): Any? =
                            if (key == RecordingHolder::class.qualifiedName) holder
                            else parent.resolve(key)

                        override fun close() {
                            holder.close()
                        }
                    }
                }

                override fun close() = appOwner.dispose()
            }

        root { dispose ->
            invokeUi(
                {
                    InjectHost(appGraph) {
                        ScopeHost(TestSession::class) {
                            KeyedChild(seen, log)
                        }
                    }
                },
                TestUiTree(),
            )
            flush()
            user.value = "grace"
            flush()
            dispose()
        }

        assertEquals(2, seen.size)
        assertNotSame(seen[0], seen[1])
        assertEquals(
            listOf(
                "uiGone:session-ada",
                "cleared:session-ada",
                "uiGone:session-grace",
                "cleared:session-grace",
            ),
            log,
        )
        appGraph.close()
    }

    @Test
    fun overridesWithCrowGraphEnforcesSubtreeBoundary() = root { dispose ->
        Reactivity.scheduler = Scheduler.Manual
        val appOwner = createDetachedGraphOwner()
        val appGraph =
            object : CrowGraph {
                override val scope: Scope = App
                override val parent: CrowGraph? = null
                override val owner: Owner = appOwner

                override fun resolve(key: String): Any? =
                    when (key) {
                        "kotlin.String" -> "real-unscoped"
                        "kotlin.Int" -> 1
                        else -> throw IllegalStateException("Missing $key")
                    }

                override fun canOverrideInSubtree(key: String): Boolean = key != "kotlin.Int"

                override fun close() = appOwner.dispose()
            }

        var got = ""
        invokeUi(
            {
                InjectHost(appGraph) {
                    Overrides({ replace<String>("fake-unscoped") }) {
                        got = inject<String>()
                    }
                }
            },
            TestUiTree(),
        )
        assertEquals("fake-unscoped", got)

        assertFailsWith<IllegalArgumentException> {
            invokeUi(
                {
                    InjectHost(appGraph) {
                        Overrides({ replace<Int>(99) }) {}
                    }
                },
                TestUiTree(),
            )
        }
        dispose()
        appGraph.close()
    }

    @Test
    fun randomKeyChangesAndNavigationPreserveLifetimeAndUniquenessInvariants() {
        Reactivity.scheduler = Scheduler.Manual
        val sessionScope = Scope("TestSession", App)
        val keys = listOf("ada", "grace", "linus", null)

        repeat(100) { seed ->
            val random = Random(seed)
            val keepAlive = random.nextInt(3)
            val maxForward = random.nextInt(3)
            val user = signal<String?>("ada")
            var sessionCreates = 0
            var screenCreates = 0
            val liveSessions = LinkedHashSet<Int>()
            val liveScreens = LinkedHashSet<Int>()
            val closedSessions = LinkedHashSet<Int>()
            val closedScreens = LinkedHashSet<Int>()
            val appOwner = createDetachedGraphOwner()

            val routeRegistry =
                object : RouteScreenRegistry {
                    override fun handles(route: Any): Boolean = route is Int

                    override fun mount(route: Any, parentGraph: CrowGraph, scope: UiScope) {
                        val sessionId = parentGraph.resolve("sessionId") as Int
                        val screenGraph = obtainScreenGraph {
                            val sid = ++screenCreates
                            assertTrue(
                                sessionId in liveSessions,
                                "seed $seed: session $sessionId closed before screen $sid created",
                            )
                            assertTrue(liveScreens.add(sid), "seed $seed: duplicate screen $sid")
                            val screenOwner = createDetachedGraphOwner()
                            object : CrowGraph {
                                override val scope: Scope = Screen
                                override val parent: CrowGraph = parentGraph
                                override val owner: Owner = screenOwner

                                override fun resolve(key: String): Any? =
                                    when (key) {
                                        "screenId" -> sid
                                        else -> parentGraph.resolve(key)
                                    }

                                override fun close() {
                                    assertTrue(
                                        sessionId in liveSessions,
                                        "seed $seed: session $sessionId closed before screen $sid",
                                    )
                                    assertTrue(
                                        liveScreens.remove(sid),
                                        "seed $seed: screen $sid closed when not live",
                                    )
                                    assertTrue(
                                        closedScreens.add(sid),
                                        "seed $seed: screen $sid closed twice",
                                    )
                                    screenOwner.dispose()
                                }
                            }
                        }
                        val sid = screenGraph.resolve("screenId") as Int
                        mountInjectedScreen(screenGraph, scope) { ui ->
                            invokeUi(
                                {
                                    assertTrue(
                                        sid in liveScreens,
                                        "seed $seed: screen $sid already closed at mount",
                                    )
                                    assertTrue(
                                        sessionId in liveSessions,
                                        "seed $seed: session $sessionId already closed at mount",
                                    )
                                    onCleanup {
                                        assertTrue(
                                            sid in liveScreens,
                                            "seed $seed: screen $sid closed before UI cleanup",
                                        )
                                        assertTrue(
                                            sessionId in liveSessions,
                                            "seed $seed: session $sessionId closed before UI cleanup",
                                        )
                                    }
                                },
                                ui,
                            )
                        }
                    }
                }

            val appGraph =
                object : CrowGraph {
                    override val scope: Scope = App
                    override val parent: CrowGraph? = null
                    override val owner: Owner = appOwner
                    override val routes: RouteScreenRegistry = routeRegistry

                    override fun resolve(key: String): Any? =
                        throw IllegalStateException("No binding for $key")

                    override fun readScopeKey(scopeId: String): Any? = user.value

                    override fun createKeyedScope(
                        scopeId: String,
                        owner: Owner,
                        uiParent: CrowGraph,
                    ): CrowGraph {
                        val id = ++sessionCreates
                        assertTrue(liveSessions.add(id), "seed $seed: duplicate session $id")
                        return object : CrowGraph {
                            override val scope: Scope = sessionScope
                            override val parent: CrowGraph = uiParent
                            override val owner: Owner = owner

                            override fun resolve(key: String): Any? =
                                if (key == "sessionId") id else parent.resolve(key)

                            override fun close() {
                                assertTrue(
                                    liveSessions.remove(id),
                                    "seed $seed: session $id closed when not live",
                                )
                                assertTrue(
                                    closedSessions.add(id),
                                    "seed $seed: session $id closed twice",
                                )
                            }
                        }
                    }

                    override fun close() = appOwner.dispose()
                }

            root { dispose ->
                val stack = BackStack<Int>(0, maxForwardHistory = maxForward)
                invokeUi(
                    {
                        InjectHost(appGraph) {
                            ScopeHost(TestSession::class) {
                                InjectedNavHost(stack, keepAlive = keepAlive, hold = Duration.ZERO)
                            }
                        }
                    },
                    TestUiTree(),
                )
                flush()
                assertEquals(1, sessionCreates)
                val initialUser = user.peek()
                // Setting the same key must NOT rebuild the keyed scope.
                user.value = initialUser
                flush()
                assertEquals(1, sessionCreates)

                repeat(30) {
                    when (random.nextInt(6)) {
                        0,
                        1 -> stack.push(random.nextInt(8))
                        2 -> if (stack.canPop) stack.pop()
                        3 -> if (stack.canGoForward) stack.goForward()
                        4 -> stack.set(listOf(random.nextInt(8)))
                        5 -> user.value = keys[random.nextInt(keys.size)]
                    }
                    flush()
                }
                dispose()
            }
            appGraph.close()
            assertTrue(liveSessions.isEmpty(), "seed $seed: leaked sessions $liveSessions")
            assertTrue(liveScreens.isEmpty(), "seed $seed: leaked screens $liveScreens")
            assertEquals(
                sessionCreates,
                closedSessions.size,
                "seed $seed: every created session must close once",
            )
            assertEquals(
                screenCreates,
                closedScreens.size,
                "seed $seed: every created screen must close once",
            )
        }
    }
}

@Ui
private fun KeyedChild(seen: MutableList<RecordingHolder>, log: MutableList<String>) {
    val holder = inject<RecordingHolder>()
    seen += holder
    onCleanup { log += "uiGone:${holder.id}" }
}
