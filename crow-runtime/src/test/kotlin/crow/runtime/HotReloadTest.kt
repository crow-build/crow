package crow.runtime

import crow.signals.Signal
import crow.signals.SignalInspection
import crow.signals.flush
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.signal
import crow.signals.subscriberCount
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HotReloadTest {

    @AfterTest
    fun tearDown() {
        HotRegistry.reset()
    }

    private class FakeScope(val events: ArrayList<String>) : UiScope {
        override fun openRegion(): UiRegion = FakeRegion(events)
    }

    private class FakeRegion(val events: ArrayList<String>) : UiRegion {
        val items = ArrayList<String>()
        override val scope: UiScope =
            object : UiScope {
                override fun openRegion(): UiRegion = FakeRegion(events)
            }

        override fun clear() {
            items.clear()
            events += "clear"
        }
    }

    private class TrackedResource(val name: String) : AutoCloseable {
        var closedCount: Int = 0

        override fun close() {
            closedCount++
        }
    }

    @Test
    fun preservesModifiedSignalsAndAdoptsUpdatedDefaults() {
        val events = ArrayList<String>()
        val scope = FakeScope(events)
        lateinit var countSig: Signal<Int>
        lateinit var titleSig: Signal<String>

        val dispose = root { dispose ->
            HotRegistry.mount("Counter()", scope, emptyArray()) { _, _ ->
                countSig = HotRegistry.hotSignal("count") { 0 }
                titleSig = HotRegistry.hotSignal("title") { "v1" }
                events += "v1:${countSig.value}:${titleSig.value}"
            }
            dispose
        }
        assertEquals(listOf("v1:0:v1"), events)

        // Mutate count, leave title at its default "v1".
        countSig.value = 42
        flush()

        val report =
            HotRegistry.reload(
                mapOf(
                    "Counter()" to
                        HotBody { _, _ ->
                            countSig = HotRegistry.hotSignal("count") { 0 }
                            titleSig = HotRegistry.hotSignal("title") { "v2" }
                            events += "v2:${countSig.value}:${titleSig.value}"
                        }
                )
            )

        assertTrue(report.succeeded)
        assertEquals(1, report.remountedSlots)
        assertEquals(1, report.preservedStates) // count preserved; title adopted new default "v2"
        assertEquals(42, countSig.value)
        assertEquals("v2", titleSig.value)
        assertEquals("v2:42:v2", events.last())

        // Now user modifies title; subsequent default edit must preserve user's custom title.
        titleSig.value = "custom"
        flush()
        val report2 =
            HotRegistry.reload(
                mapOf(
                    "Counter()" to
                        HotBody { _, _ ->
                            countSig = HotRegistry.hotSignal("count") { 0 }
                            titleSig = HotRegistry.hotSignal("title") { "v3" }
                            events += "v3:${countSig.value}:${titleSig.value}"
                        }
                )
            )
        assertTrue(report2.succeeded)
        assertEquals(2, report2.preservedStates)
        assertEquals("custom", titleSig.value)

        dispose()
        assertEquals(0, HotRegistry.activeSlotCount)
    }

    @Test
    fun handlesNullableSignalsAndTypeChangesSafelyWithoutExceptions() {
        val events = ArrayList<String>()
        val scope = FakeScope(events)
        lateinit var noteSig: Signal<String?>
        lateinit var clearedSig: Signal<String?>
        lateinit var switchedSig: Signal<Int>
        lateinit var listSig: Signal<List<String>>

        val dispose = root { dispose ->
            HotRegistry.mount("Types()", scope, emptyArray()) { _, _ ->
                noteSig = HotRegistry.hotSignal<String?>("note") { null }
                clearedSig = HotRegistry.hotSignal<String?>("cleared") { "initial" }
                switchedSig = HotRegistry.hotSignal<Int>("switched") { 10 }
                listSig = HotRegistry.hotSignal<List<String>>("items") { emptyList() }
            }
            dispose
        }

        noteSig.value = "edited"
        clearedSig.value = null
        switchedSig.value = 99
        listSig.value = listOf("alpha", "beta")
        flush()

        lateinit var noteAfter: Signal<String?>
        lateinit var clearedAfter: Signal<String?>
        lateinit var clearedNonNullAfter: Signal<String>
        lateinit var switchedAfter: Signal<String>
        lateinit var listAfter: Signal<List<String>>
        lateinit var listTypeChangedAfter: Signal<List<Int>>

        // Reload 1: nullable preserved (both null->non-null and non-null->null), Int->String
        // rejected, List subtype preserved.
        val report =
            HotRegistry.reload(
                mapOf(
                    "Types()" to
                        HotBody { _, _ ->
                            noteAfter = HotRegistry.hotSignal<String?>("note") { null }
                            clearedAfter = HotRegistry.hotSignal<String?>("cleared") { "initial" }
                            switchedAfter = HotRegistry.hotSignal<String>("switched") { "fallback" }
                            listAfter = HotRegistry.hotSignal<List<String>>("items") { emptyList() }
                        }
                )
            )
        assertTrue(report.succeeded)
        assertEquals("edited", noteAfter.value)
        assertNull(clearedAfter.value)
        assertEquals("fallback", switchedAfter.value)
        assertEquals(listOf("alpha", "beta"), listAfter.value)

        // Reload 2: cleared (currently null) changed to non-nullable String -> must NOT throw NPE,
        // must adopt default!
        // Also test generic signature mismatch List<String> -> List<Int>.
        val report2 =
            HotRegistry.reload(
                mapOf(
                    "Types()" to
                        HotBody { _, _ ->
                            clearedNonNullAfter =
                                HotRegistry.hotSignal<String>("cleared") { "non-null-default" }
                            listTypeChangedAfter =
                                HotRegistry.hotSignal(
                                    key = "items",
                                    type = List::class,
                                    nullable = false,
                                    typeSignature = "kotlin.collections.List<kotlin.Int>",
                                ) {
                                    listOf(1, 2)
                                }
                        }
                )
            )
        assertTrue(report2.succeeded)
        assertEquals("non-null-default", clearedNonNullAfter.value)
        // First mount didn't have typeSignature so check signature mismatch across two typed
        // reloads:
        val report3 =
            HotRegistry.reload(
                mapOf(
                    "Types()" to
                        HotBody { _, _ ->
                            listAfter =
                                HotRegistry.hotSignal(
                                    key = "items",
                                    type = List::class,
                                    nullable = false,
                                    typeSignature = "kotlin.collections.List<kotlin.String>",
                                ) {
                                    listOf("fresh")
                                }
                        }
                )
            )
        assertTrue(report3.succeeded)
        assertEquals(listOf("fresh"), listAfter.value)

        dispose()
    }

    @Test
    fun retainsObjectsAcrossReloadsAndClosesOrphanedAutoCloseables() {
        val scope = FakeScope(ArrayList())
        lateinit var textState: TextState
        lateinit var keptResource: TrackedResource
        lateinit var droppedResource: TrackedResource

        val dispose = root { dispose ->
            HotRegistry.mount("Editor()", scope, emptyArray()) { _, _ ->
                textState = HotRegistry.hotRetain("field") { TextState("initial") }
                keptResource = HotRegistry.hotRetain("kept") { TrackedResource("kept") }
                droppedResource = HotRegistry.hotRetain("dropped") { TrackedResource("dropped") }
            }
            dispose
        }

        textState.commitText(" + edited", 1)
        assertEquals(0, keptResource.closedCount)
        assertEquals(0, droppedResource.closedCount)

        lateinit var textStateAfter: TextState
        lateinit var keptAfter: TrackedResource

        // Reload removes "dropped" and keeps "field" and "kept".
        val report =
            HotRegistry.reload(
                mapOf(
                    "Editor()" to
                        HotBody { _, _ ->
                            textStateAfter = HotRegistry.hotRetain("field") { TextState("fresh") }
                            keptAfter =
                                HotRegistry.hotRetain("kept") { TrackedResource("new-kept") }
                        }
                )
            )

        assertTrue(report.succeeded)
        assertEquals(2, report.retainedInstances)
        assertSame(textState, textStateAfter)
        assertEquals("initial + edited", textStateAfter.text)
        assertSame(keptResource, keptAfter)
        assertEquals(
            0,
            keptResource.closedCount,
            "Retained AutoCloseable must NOT close during hot reload transfer",
        )
        assertEquals(
            1,
            droppedResource.closedCount,
            "Orphaned AutoCloseable must close cleanly after reload",
        )

        // Changing retained object's type rejects incompatible cached instance and closes old
        // AutoCloseable.
        lateinit var replacedTextState: TextState
        val report2 =
            HotRegistry.reload(
                mapOf(
                    "Editor()" to
                        HotBody { _, _ ->
                            textStateAfter = HotRegistry.hotRetain("field") { TextState("fresh") }
                            replacedTextState =
                                HotRegistry.hotRetain("kept") { TextState("replaced") }
                        }
                )
            )
        assertTrue(report2.succeeded)
        assertEquals("replaced", replacedTextState.text)
        assertEquals(
            1,
            keptResource.closedCount,
            "Type-incompatible old AutoCloseable must close cleanly",
        )

        // Normal unmount closes remaining AutoCloseables.
        lateinit var finalResource: TrackedResource
        HotRegistry.reload(
            mapOf(
                "Editor()" to
                    HotBody { _, _ ->
                        finalResource = HotRegistry.hotRetain("final") { TrackedResource("final") }
                    }
            )
        )
        assertEquals(0, finalResource.closedCount)
        dispose()
        assertEquals(
            1,
            finalResource.closedCount,
            "Normal unmount must close retained AutoCloseable",
        )
        assertEquals(0, HotRegistry.activeSlotCount)
    }

    @Test
    fun deduplicatesParentAndChildReloadsTopDown() {
        val events = ArrayList<String>()
        val scope = FakeScope(events)
        var parentMounts = 0
        var childMounts = 0

        val dispose = root { dispose ->
            HotRegistry.mount("Parent()", scope, emptyArray()) { _, s ->
                parentMounts++
                HotRegistry.mount("Child()", s, emptyArray()) { _, _ ->
                    childMounts++
                }
            }
            dispose
        }
        assertEquals(1, parentMounts)
        assertEquals(1, childMounts)

        val report =
            HotRegistry.reload(
                mapOf(
                    "Parent()" to
                        HotBody { _, s ->
                            parentMounts++
                            HotRegistry.mount("Child()", s, emptyArray()) { _, _ ->
                                childMounts++
                            }
                        },
                    "Child()" to
                        HotBody { _, _ ->
                            childMounts++
                        },
                )
            )

        assertTrue(report.succeeded)
        assertEquals(1, report.remountedSlots, "Parent+Child reload must only remount Parent once")
        assertEquals(2, parentMounts)
        assertEquals(2, childMounts)
        dispose()
    }

    @Test
    fun isolatesSiblingInstancesAtRootAndInsideParent() {
        val scope = FakeScope(ArrayList())
        val parentCounters = ArrayList<Signal<Int>>()
        val rootCounters = ArrayList<Signal<Int>>()

        val dispose = root { dispose ->
            // Two sibling top-level counters (parentSlot == null)
            HotRegistry.mount("RootCounter()", scope, emptyArray()) { _, _ ->
                rootCounters += HotRegistry.hotSignal("c") { 0 }
            }
            HotRegistry.mount("RootCounter()", scope, emptyArray()) { _, _ ->
                rootCounters += HotRegistry.hotSignal("c") { 0 }
            }
            // Two sibling nested counters inside Parent
            HotRegistry.mount("Parent()", scope, emptyArray()) { _, s ->
                HotRegistry.mount("NestedCounter()", s, emptyArray()) { _, _ ->
                    parentCounters += HotRegistry.hotSignal("c") { 0 }
                }
                HotRegistry.mount("NestedCounter()", s, emptyArray()) { _, _ ->
                    parentCounters += HotRegistry.hotSignal("c") { 0 }
                }
            }
            dispose
        }

        rootCounters[0].value = 11
        rootCounters[1].value = 22
        parentCounters[0].value = 101
        parentCounters[1].value = 202
        flush()

        val rootAfter = ArrayList<Signal<Int>>()
        val nestedAfter = ArrayList<Signal<Int>>()
        val report =
            HotRegistry.reload(
                mapOf(
                    "RootCounter()" to
                        HotBody { _, _ ->
                            rootAfter += HotRegistry.hotSignal("c") { 0 }
                        },
                    "NestedCounter()" to
                        HotBody { _, _ ->
                            nestedAfter += HotRegistry.hotSignal("c") { 0 }
                        },
                )
            )

        assertTrue(report.succeeded)
        assertEquals(4, report.remountedSlots)
        assertEquals(listOf(11, 22), rootAfter.map { it.value })
        assertEquals(listOf(101, 202), nestedAfter.map { it.value })
        dispose()
    }

    @Test
    fun inheritsEnclosingContextAcrossInitialMountAndHotReloads() {
        val themeCtx = HotRegistry.hotContext("test.LocalTheme") { "light" }
        val scope = FakeScope(ArrayList())
        var observedTheme = ""

        val dispose = root { dispose ->
            themeCtx("dark") {
                HotRegistry.mount("Themed()", scope, emptyArray()) { _, _ ->
                    observedTheme = themeCtx.current
                }
            }
            dispose
        }
        assertEquals("dark", observedTheme)

        HotRegistry.reload(
            mapOf(
                "Themed()" to
                    HotBody { _, _ ->
                        observedTheme = "reloaded:${themeCtx.current}"
                    }
            )
        )
        assertEquals("reloaded:dark", observedTheme)
        dispose()
    }

    @Test
    fun transactionallyRollsBackOnMidMountCrashPreservingStateAndResources() {
        val events = ArrayList<String>()
        val scope = FakeScope(events)
        lateinit var countSig: Signal<Int>
        lateinit var retainedRes: TrackedResource
        var siblingVersion = 0

        val dispose = root { dispose ->
            HotRegistry.mount("Sibling()", scope, emptyArray()) { _, _ ->
                siblingVersion = 1
                events += "sibling:v1"
            }
            HotRegistry.mount("Screen()", scope, emptyArray()) { _, s ->
                countSig = HotRegistry.hotSignal("count") { 0 }
                retainedRes = HotRegistry.hotRetain("res") { TrackedResource("res") }
                HotRegistry.mount("Child()", s, emptyArray()) { _, _ ->
                    events += "screen:v1:${countSig.value}"
                }
            }
            dispose
        }

        countSig.value = 77
        flush()
        val originalRes = retainedRes

        // Broken reload: Sibling succeeds first, then Screen creates partial state/child and
        // CRASHES!
        val badReport =
            HotRegistry.reload(
                mapOf(
                    "Sibling()" to
                        HotBody { _, _ ->
                            siblingVersion = 2
                            events += "sibling:v2"
                        },
                    "Screen()" to
                        HotBody { _, s ->
                            HotRegistry.hotSignal("count") { 0 }
                            HotRegistry.hotRetain("partial") { TrackedResource("partial") }
                            HotRegistry.mount("Child()", s, emptyArray()) { _, _ ->
                                error("simulated runtime crash in child")
                            }
                        },
                )
            )

        assertFalse(badReport.succeeded)
        assertNotNull(badReport.error)
        assertEquals(listOf("Sibling()", "Screen()"), badReport.rolledBackKeys)
        assertEquals(0, badReport.remountedSlots)
        // Both Sibling and Screen must have rolled back to v1 with user state & retained resource
        // intact!
        assertEquals(1, siblingVersion)
        assertEquals(77, countSig.value)
        assertSame(originalRes, retainedRes)
        assertEquals(0, originalRes.closedCount, "Rolled-back retained resource must remain open")
        assertEquals(3, HotRegistry.activeSlotCount, "No leaked slots from failed mount")

        // Subsequent fixed reload must succeed cleanly and still preserve count == 77!
        val goodReport =
            HotRegistry.reload(
                mapOf(
                    "Screen()" to
                        HotBody { _, _ ->
                            countSig = HotRegistry.hotSignal("count") { 0 }
                            retainedRes = HotRegistry.hotRetain("res") { TrackedResource("res") }
                            events += "screen:v3:${countSig.value}"
                        }
                )
            )
        assertTrue(goodReport.succeeded)
        assertEquals(77, countSig.value)
        assertSame(originalRes, retainedRes)
        assertEquals("screen:v3:77", events.last())

        dispose()
        assertEquals(1, originalRes.closedCount)
        assertEquals(0, HotRegistry.activeSlotCount)
    }

    @OptIn(SignalInspection::class)
    @Test
    fun zeroReactiveLeaksAfterTenConsecutiveReloadsAndDispose() {
        val external = signal(1)
        val scope = FakeScope(ArrayList())
        var observed = 0
        lateinit var localSig: Signal<Int>

        val dispose = root { dispose ->
            HotRegistry.mount("Live()", scope, emptyArray()) { _, _ ->
                localSig = HotRegistry.hotSignal("n") { 0 }
                renderEffect({ external.value + localSig.value }) { v, _ ->
                    observed = v
                }
            }
            dispose
        }
        assertEquals(1, observed)
        assertEquals(1, subscriberCount(external))

        localSig.value = 5
        flush()
        assertEquals(6, observed)

        for (gen in 1..10) {
            val report =
                HotRegistry.reload(
                    mapOf(
                        "Live()" to
                            HotBody { _, _ ->
                                localSig = HotRegistry.hotSignal("n") { 0 }
                                renderEffect({ external.value + localSig.value + gen }) { v, _ ->
                                    observed = v
                                }
                            }
                    )
                )
            assertTrue(report.succeeded)
            assertEquals(
                1,
                subscriberCount(external),
                "Old renderEffect must dispose on reload gen $gen",
            )
            assertEquals(1 + 5 + gen, observed)
        }

        // Unmounting a conditional hot slot also unregisters cleanly.
        val showChild = signal(true)
        val condDispose = root { d ->
            uiSwitch(scope, { if (showChild.value) 1 else 0 }) { branch, s ->
                if (branch == 1) {
                    HotRegistry.mount("Conditional()", s, emptyArray()) { _, _ ->
                        renderEffect({ external.value }) { _, _ -> }
                    }
                }
            }
            d
        }
        assertEquals(2, HotRegistry.activeSlotCount)
        assertEquals(2, subscriberCount(external))

        showChild.value = false
        flush()
        assertEquals(
            1,
            HotRegistry.activeSlotCount,
            "Conditional branch unmount must unregister HotSlot",
        )
        assertEquals(1, subscriberCount(external))

        condDispose()
        dispose()
        flush()
        assertEquals(0, HotRegistry.activeSlotCount)
        assertEquals(
            0,
            subscriberCount(external),
            "External signal must have 0 subscribers after dispose",
        )
        assertEquals(
            0,
            subscriberCount(localSig),
            "Local signal must have 0 subscribers after dispose",
        )
    }
}
