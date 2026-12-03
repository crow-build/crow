package crow.runtime

import crow.signals.Read
import crow.signals.onCleanup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure-JVM navigation flow tests exercising [TestNavRuntime] without Robolectric. */
class TestNavRuntimeTest {

    private sealed interface Screen {
        data class Page(val name: String) : Screen

        data class Sheet(val name: String) : Screen, ModalRoute
    }

    private val stringSaver = Saver<String>(save = { it }, restore = { it as String })

    @Test
    fun routeVisibilityDistinguishesHiddenVisibleUnderModalAndFocused() {
        TestNavRuntime().use { rt ->
            val stack = BackStack<Screen>(Screen.Page("Home"))
            val vis = HashMap<String, Read<RouteVisibility>>()
            rt.mountNavHost(stack, keepAlive = 2) { entry, scope ->
                val name =
                    when (val r = entry.route) {
                        is Screen.Page -> r.name
                        is Screen.Sheet -> r.name
                    }
                (scope as TestNavRuntime.TestStage).label = name
                vis[name] = routeVisibility()
            }
            assertEquals(RouteVisibility.Focused, vis["Home"]!!.value)

            // Push opaque Detail: Home becomes Hidden, Detail is Focused.
            stack.push(Screen.Page("Detail"))
            rt.flush()
            assertEquals(RouteVisibility.Hidden, vis["Home"]!!.value)
            assertEquals(RouteVisibility.Focused, vis["Detail"]!!.value)

            // Push Modal Sheet over Detail: Detail stays Visible (not Focused), Sheet is Focused,
            // Home stays Hidden.
            stack.push(Screen.Sheet("Filter"))
            rt.flush()
            assertEquals(RouteVisibility.Hidden, vis["Home"]!!.value)
            assertEquals(RouteVisibility.Visible, vis["Detail"]!!.value)
            assertEquals(RouteVisibility.Focused, vis["Filter"]!!.value)

            // Pop Sheet: Detail returns to Focused.
            assertTrue(rt.back())
            assertEquals(RouteVisibility.Focused, vis["Detail"]!!.value)
            assertEquals(RouteVisibility.Hidden, vis["Home"]!!.value)
        }
    }

    @Test
    fun panelsHostNeverRemountsPanelsWhenSwitchingModesAndHonorsModeAwareBack() {
        TestNavRuntime().use { rt ->
            val state =
                PanelState<String, String, String>(
                    main = "Inbox",
                    detail = "Thread-42",
                    extra = "Contact-Info",
                    mode = PanelMode.Single,
                )
            var mainMounts = 0
            var detailMounts = 0
            var extraMounts = 0
            var disposes = 0
            val vis = HashMap<PanelSlot, Read<RouteVisibility>>()

            rt.mountPanelsHost(
                state = state,
                mountMain = { entry, scope ->
                    mainMounts++
                    (scope as TestNavRuntime.TestStage).label = entry.route
                    vis[PanelSlot.Main] = routeVisibility()
                    onCleanup { disposes++ }
                },
                mountDetail = { entry, scope ->
                    detailMounts++
                    (scope as TestNavRuntime.TestStage).label = entry.route
                    vis[PanelSlot.Detail] = routeVisibility()
                    onCleanup { disposes++ }
                },
                mountExtra = { entry, scope ->
                    extraMounts++
                    (scope as TestNavRuntime.TestStage).label = entry.route
                    vis[PanelSlot.Extra] = routeVisibility()
                    onCleanup { disposes++ }
                },
            )

            // Single mode: only Extra is visible & Focused; Main & Detail are Hidden.
            assertEquals(listOf("Contact-Info"), rt.stage.visibleLabels())
            assertEquals(RouteVisibility.Hidden, vis[PanelSlot.Main]!!.value)
            assertEquals(RouteVisibility.Hidden, vis[PanelSlot.Detail]!!.value)
            assertEquals(RouteVisibility.Focused, vis[PanelSlot.Extra]!!.value)

            // Resize to Dual: Detail + Extra visible, zero remounts, zero disposes!
            state.mode = PanelMode.Dual
            rt.flush()
            assertEquals(listOf("Thread-42", "Contact-Info"), rt.stage.visibleLabels())
            assertEquals(RouteVisibility.Hidden, vis[PanelSlot.Main]!!.value)
            assertEquals(RouteVisibility.Visible, vis[PanelSlot.Detail]!!.value)
            assertEquals(RouteVisibility.Focused, vis[PanelSlot.Extra]!!.value)

            // Resize to Triple: all 3 visible simultaneously, zero remounts, zero disposes!
            state.mode = PanelMode.Triple
            rt.flush()
            assertEquals(listOf("Inbox", "Thread-42", "Contact-Info"), rt.stage.visibleLabels())
            assertEquals(RouteVisibility.Visible, vis[PanelSlot.Main]!!.value)
            assertEquals(RouteVisibility.Visible, vis[PanelSlot.Detail]!!.value)
            assertEquals(RouteVisibility.Focused, vis[PanelSlot.Extra]!!.value)
            assertEquals(1, mainMounts)
            assertEquals(1, detailMounts)
            assertEquals(1, extraMounts)
            assertEquals(0, disposes)

            // In Triple mode (popExtraInTripleMode = false), back does not dismiss Extra.
            assertFalse(rt.back())
            assertEquals("Contact-Info", state.extra)

            // Switch to Dual: back pops Extra, leaving Main + Detail side by side.
            state.mode = PanelMode.Dual
            rt.flush()
            assertTrue(rt.back())
            assertNull(state.extra)
            assertEquals(listOf("Inbox", "Thread-42"), rt.stage.visibleLabels())
            // Back in Dual (popDetailInDualMode = false) keeps Detail open.
            assertFalse(rt.back())
            assertEquals("Thread-42", state.detail)

            // Switch to Single: back pops Detail, returning to Main.
            state.mode = PanelMode.Single
            rt.flush()
            assertEquals(listOf("Thread-42"), rt.stage.visibleLabels())
            assertTrue(rt.back())
            assertNull(state.detail)
            assertEquals(listOf("Inbox"), rt.stage.visibleLabels())
            assertEquals(1, mainMounts)
            assertEquals(1, detailMounts)
        }
    }

    @Test
    fun tabSetHostPreservesOwnersOnMoveEvictsLruAndRestoresDefensively() {
        TestNavRuntime().use { rt ->
            val tabs =
                TabSet(
                    initial = listOf("a" to "FileA.kt", "b" to "FileB.kt"),
                    activeKey = "a",
                    maxAlive = 2,
                )
            val mounts = HashMap<String, Int>()
            val disposes = ArrayList<String>()
            val vis = HashMap<String, Read<RouteVisibility>>()

            rt.mountTabSetHost(tabs) { entry, scope ->
                mounts[entry.key] = (mounts[entry.key] ?: 0) + 1
                (scope as TestNavRuntime.TestStage).label = entry.route
                vis[entry.key] = routeVisibility()
                onCleanup { disposes += entry.key }
            }
            assertEquals(listOf("FileA.kt"), rt.stage.visibleLabels())
            assertEquals(RouteVisibility.Focused, vis["a"]!!.value)

            // Activate B -> A becomes dormant Hidden, B mounts Focused.
            assertTrue(tabs.activate("b"))
            rt.flush()
            assertEquals(listOf("FileB.kt"), rt.stage.visibleLabels())
            assertEquals(RouteVisibility.Hidden, vis["a"]!!.value)
            assertEquals(RouteVisibility.Focused, vis["b"]!!.value)

            // Reorder tabs (move B before A): zero remounts and zero disposes!
            tabs.move(1, 0)
            rt.flush()
            assertEquals(listOf("b", "a"), tabs.entries.map { it.key })
            assertEquals(1, mounts["a"])
            assertEquals(1, mounts["b"])
            assertTrue(disposes.isEmpty())

            // Open C -> exceeds maxAlive=2, so LRU dormant tab ("a") is evicted cleanly while
            // staying in tabs.entries.
            tabs.open("c", "FileC.kt")
            rt.flush()
            assertEquals(listOf("FileC.kt"), rt.stage.visibleLabels())
            assertEquals(listOf("a"), disposes)
            assertEquals(3, tabs.entries.size)

            // Close C -> activates adjacent tab ("a"), remounting it on demand.
            assertTrue(tabs.close("c"))
            rt.flush()
            assertEquals("a", tabs.activeKey)
            assertEquals(2, mounts["a"])

            // Save & restore defensively with a corrupt entry skipped.
            val raw = tabs.saveState(stringSaver, stringSaver) as List<*>
            val routes = (raw[3] as List<*>).toMutableList()
            routes[0] = 999 // wrong type for stringSaver
            val tampered = listOf(raw[0], raw[1], raw[2], routes, raw[4])
            val errors = ArrayList<Throwable>()
            val restored = TabSet<String, String>()
            assertTrue(restored.restoreState(tampered, stringSaver, stringSaver) { errors += it })
            assertEquals(1, errors.size)
            assertEquals(1, restored.entries.size)
        }
    }

    @Test
    fun testNavRuntimeSimulatesProcessDeathAndRestoresSavedStackAndScreenState() {
        TestNavRuntime().use { rt ->
            var latestCounter = 0
            lateinit var stackRef: BackStack<String>

            fun mountApp(runtime: TestNavRuntime) {
                runtime.mount { scope ->
                    val stack = savedBackStack("nav", "Home", stringSaver)
                    stackRef = stack
                    navHost(scope, stack, keepAlive = 2) { entry, childScope ->
                        (childScope as TestNavRuntime.TestStage).label = entry.route
                        val counter = savedState("count", 0)
                        if (entry.route == "Editor") {
                            if (counter.value == 0) counter.value = 42
                            latestCounter = counter.value
                        }
                    }
                }
            }

            mountApp(rt)
            stackRef.push("Editor")
            rt.flush()
            assertEquals(42, latestCounter)
            assertEquals(listOf("Editor"), rt.stage.visibleLabels())

            // Full OS process death: dispose everything, rebuild purely from encoded bytes!
            latestCounter = 0
            rt.simulateProcessDeath { reborn -> mountApp(reborn) }
            assertEquals(listOf("Home", "Editor"), stackRef.entries.map { it.route })
            assertEquals(42, latestCounter)
            assertEquals(listOf("Editor"), rt.stage.visibleLabels())

            // Predictive back sequence pops Editor cleanly via scrubBack.
            assertTrue(rt.scrubBack(BackEvent(0.3f), BackEvent(0.8f), commit = true))
            assertEquals(listOf("Home"), stackRef.entries.map { it.route })
        }
    }

    @Test
    fun testNavRuntimeWiresDisplayCorners() {
        TestNavRuntime(initialDisplayCorners = DisplayCorners.uniform(32f)).use { rt ->
            var observedCorners = DisplayCorners.Zero
            rt.mount {
                observedCorners =
                    LocalAppHost.current?.config?.displayCorners?.value ?: DisplayCorners.Zero
            }
            assertEquals(DisplayCorners.uniform(32f), observedCorners)

            rt.displayCorners.value = DisplayCorners.uniform(48f)
            rt.flush()
            var updatedCorners = DisplayCorners.Zero
            rt.mount {
                updatedCorners =
                    LocalAppHost.current?.config?.displayCorners?.value ?: DisplayCorners.Zero
            }
            assertEquals(DisplayCorners.uniform(48f), updatedCorners)
        }
    }
}
