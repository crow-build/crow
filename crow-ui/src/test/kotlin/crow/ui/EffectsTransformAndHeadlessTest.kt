@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui

import android.os.SystemClock
import android.view.MotionEvent
import crow.motion.Spring
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.style.Interaction
import crow.ui.node.layerBlurRadiusPx
import crow.ui.node.stateDescription
import crow.ui.test.headless
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit and headless tests for:
 * - [Modifier.blur]
 * - [Modifier.animateBounds]
 * - [Modifier.transformable] / [TransformableState]
 * - [PullToRefreshBase] / [PullToRefreshState]
 * - [SwipeToDismissBase] / [SwipeToDismissState]
 * - [SelectionGroupState] / [SelectableItemBase]
 * - [DisclosureState] / [DisclosureBase]
 * - [copyToClipboard] / [readClipboard] / [HapticType] / [isNetworkConnected]
 */
@RunWith(RobolectricTestRunner::class)
class EffectsTransformAndHeadlessTest {

    private fun twoFingerEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
    ): MotionEvent {
        val props =
            arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                },
                MotionEvent.PointerProperties().apply {
                    id = 1
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                },
            )
        val coords =
            arrayOf(
                MotionEvent.PointerCoords().apply {
                    x = x0
                    y = y0
                    pressure = 1f
                    size = 1f
                },
                MotionEvent.PointerCoords().apply {
                    x = x1
                    y = y1
                    pressure = 1f
                    size = 1f
                },
            )
        return MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            2,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            0,
            0,
        )
    }

    @Test
    fun blurModifierUpdatesLayerBlurRadiusReactivelyWithoutRelayout() {
        val radiusSig = signal(12.dp)

        headless(widthDp = 200, heightDp = 200, density = 2f) {
                Box(Modifier.size(100.dp).blur { radiusSig.value }) {
                    Text("Blurred")
                }
            }
            .use { app ->
                app.settle()
                val box = app.root.children!!.single()
                assertEquals(24f, box.layerBlurRadiusPx, 1e-3f)

                radiusSig.value = 0.dp
                app.frame(dtMillis = 0L)
                assertEquals(0f, box.layerBlurRadiusPx, 1e-3f)
                assertFalse(
                    app.host.isLayoutRequested,
                    "Changing blur radius must stay in the layer phase",
                )
            }

        assertEquals(
            0,
            subscriberCount(radiusSig),
            "Modifier.blur must not leak subscribers on unmount",
        )
    }

    @Test
    fun animateBoundsSpringsPositionInLayerPhaseAndSettlesToZero() {
        val showHeader = signal(false)

        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    if (showHeader.value) {
                        Box(Modifier.fillMaxWidth().height(100.dp)) {
                            Text("Header")
                        }
                    }
                    Box(
                        Modifier.fillMaxWidth()
                            .height(50.dp)
                            .graphicsLayer {
                                alpha = 0.5f
                                scaleX = 0.8f
                            }
                            .animateBounds(Spring.Default)
                    ) {
                        Text("Target")
                    }
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.children!!.single()
                val targetNode = col.children!!.last()
                assertEquals(0, targetNode.y)
                assertEquals(0.5f, targetNode.layerProperties()[0], 1e-3f)
                assertEquals(0.8f, targetNode.layerProperties()[3], 1e-3f)
                assertEquals(0f, targetNode.layerProperties()[2], 1e-3f)

                // Insert header above target: target moves from y=0 to y=100; animateBounds offsets
                // translationY by -100
                // WITHOUT clobbering alpha or scaleX from Modifier.graphicsLayer!
                showHeader.value = true
                app.frame(dtMillis = 0L)
                assertEquals(100, targetNode.y)
                val props = targetNode.layerProperties()
                assertEquals(
                    0.5f,
                    props[0],
                    1e-3f,
                    "animateBounds must preserve graphicsLayer alpha",
                )
                assertEquals(
                    0.8f,
                    props[3],
                    1e-3f,
                    "animateBounds must preserve graphicsLayer scaleX",
                )
                assertTrue(
                    props[2] < -50f,
                    "Expected negative layer translationY immediately after shift, got ${props[2]}",
                )

                app.settle()
                assertEquals(0.5f, targetNode.layerProperties()[0], 1e-3f)
                assertEquals(0.8f, targetNode.layerProperties()[3], 1e-3f)
                assertEquals(0f, targetNode.layerProperties()[2], 0.5f)
            }

        assertEquals(0, subscriberCount(showHeader))
    }

    @Test
    fun transformableModifierRecognizesPinchPanRotateAndLockRotation() {
        var totalZoom = 1f
        var totalPanX = 0f
        var totalPanY = 0f
        var totalRotation = 0f
        val state = TransformableState { zoom, pan, rot ->
            totalZoom *= zoom
            totalPanX += pan.x
            totalPanY += pan.y
            totalRotation += rot
        }

        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize().transformable(state))
            }
            .use { app ->
                app.settle()
                val t0 = SystemClock.uptimeMillis()

                // Pointer 0 down at (150, 200)
                val down0 = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 150f, 200f, 0)
                app.host.dispatchTouchEvent(down0)
                down0.recycle()

                // Pointer 1 down at (250, 200) -> centroid (200, 200), span 100, angle 0 deg
                val down1 =
                    twoFingerEvent(
                        t0,
                        t0 + 10,
                        MotionEvent.ACTION_POINTER_DOWN or
                            (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        150f,
                        200f,
                        250f,
                        200f,
                    )
                app.host.dispatchTouchEvent(down1)
                down1.recycle()

                // Move to (210, 120) and (210, 320) -> centroid (210, 220) (+10, +20), span 200 (2x
                // zoom), angle +90 deg
                val move =
                    twoFingerEvent(t0, t0 + 26, MotionEvent.ACTION_MOVE, 210f, 120f, 210f, 320f)
                app.host.dispatchTouchEvent(move)
                move.recycle()

                // Lift pointer 1 then pointer 0
                val up1 =
                    twoFingerEvent(
                        t0,
                        t0 + 40,
                        MotionEvent.ACTION_POINTER_UP or
                            (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        210f,
                        120f,
                        210f,
                        320f,
                    )
                app.host.dispatchTouchEvent(up1)
                up1.recycle()
                val up0 = MotionEvent.obtain(t0, t0 + 50, MotionEvent.ACTION_UP, 210f, 120f, 0)
                app.host.dispatchTouchEvent(up0)
                up0.recycle()

                assertEquals(2f, totalZoom, 0.02f)
                assertEquals(10f, totalPanX, 0.5f)
                assertEquals(20f, totalPanY, 0.5f)
                assertEquals(90f, totalRotation, 1f)
            }

        // Verify lockRotationOnZoomPan suppresses rotation deltas.
        var lockedRot = 0f
        var lockedZoom = 1f
        val lockedState = TransformableState { zoom, _, rot ->
            lockedZoom *= zoom
            lockedRot += rot
        }
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize().transformable(lockedState, lockRotationOnZoomPan = true))
            }
            .use { app ->
                app.settle()
                val t0 = SystemClock.uptimeMillis()
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 150f, 200f, 0)
                )
                app.host.dispatchTouchEvent(
                    twoFingerEvent(
                        t0,
                        t0 + 10,
                        MotionEvent.ACTION_POINTER_DOWN or
                            (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        150f,
                        200f,
                        250f,
                        200f,
                    )
                )
                app.host.dispatchTouchEvent(
                    twoFingerEvent(t0, t0 + 26, MotionEvent.ACTION_MOVE, 200f, 100f, 200f, 300f)
                )
                assertEquals(2f, lockedZoom, 0.02f)
                assertEquals(0f, lockedRot, 1e-4f)
            }
    }

    @Test
    fun headlessPullToRefreshTriggersAndSpringsBackWithoutLeaks() {
        val refreshingSig = signal(false)
        var refreshCalls = 0
        val state = PullToRefreshState()

        headless(widthDp = 320, heightDp = 480, density = 1f) {
                PullToRefreshBase(
                    isRefreshing = refreshingSig.value,
                    onRefresh = {
                        refreshCalls++
                        refreshingSig.value = true
                    },
                    modifier = Modifier.fillMaxSize(),
                    state = state,
                    indicator = { s ->
                        Box(
                            Modifier.size(20.dp).graphicsLayer {
                                alpha = s.distanceFraction.coerceIn(0f, 1f)
                            }
                        )
                    },
                ) {
                    VerticalScroll(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().height(900.dp))
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(0f, state.distanceFraction, 1e-3f)

                // Drag past threshold (> 160dp for 80dp threshold at 0.5x multiplier).
                app.drag(fromXDp = 160f, fromYDp = 80f, toXDp = 160f, toYDp = 300f)
                app.settle()
                assertEquals(1, refreshCalls)
                assertEquals(1f, state.distanceFraction, 0.02f)

                refreshingSig.value = false
                app.settle()
                assertEquals(0f, state.distanceFraction, 1e-3f)
            }

        assertEquals(0, subscriberCount(refreshingSig))
    }

    @Test
    fun swipeToDismissProgrammaticConfirmAndTalkBackAction() {
        var allowDismiss = false
        val dismissedDirs = ArrayList<SwipeToDismissValue>()
        val state = SwipeToDismissState(confirmValueChange = { allowDismiss })

        headless(widthDp = 320, heightDp = 120, density = 1f) {
                SwipeToDismissBase(
                    state = state,
                    modifier = Modifier.fillMaxWidth(),
                    dismissLabel = "Archive",
                    onDismissed = { dismissedDirs += it },
                    backgroundContent = { s -> Text("BG ${s.progress}") },
                ) {
                    Box(Modifier.fillMaxWidth().height(72.dp)) {
                        Text("Message Row")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(SwipeToDismissValue.Settled, state.currentValue)
                val swipeBox = app.root.children!!.single()
                val bgBox = swipeBox.children!![0]
                val fgBox = swipeBox.children!![1]
                assertEquals(72, fgBox.measuredHeight)
                assertEquals(
                    72,
                    bgBox.measuredHeight,
                    "SwipeToDismissBase background must reactively match content height",
                )

                // Programmatic dismiss with veto enabled: returns false, stays settled, never fires
                // onDismissed.
                assertFalse(state.dismiss(SwipeToDismissValue.EndToStart))
                app.settle()
                assertEquals(SwipeToDismissValue.Settled, state.currentValue)
                assertTrue(dismissedDirs.isEmpty(), "Vetoed dismiss must not fire onDismissed")

                allowDismiss = true
                assertTrue(state.dismiss(SwipeToDismissValue.EndToStart))
                app.settle()
                assertEquals(SwipeToDismissValue.EndToStart, state.currentValue)
                assertTrue(abs(state.offset) > 200f)
                assertEquals(1f, state.progress, 0.02f)
                assertEquals(listOf(SwipeToDismissValue.EndToStart), dismissedDirs)

                state.reset()
                app.settle()
                assertEquals(SwipeToDismissValue.Settled, state.currentValue)
            }
    }

    @Test
    fun selectionGroupAndSelectableItemBaseSupportSingleAndMultiSelect() {
        val single = SelectionGroupState.single("A", allowEmpty = false)
        assertTrue(single.isSelected("A"))
        assertEquals("A", single.selectedItem.value)

        // Tapping "A" when allowEmpty = false keeps "A" selected.
        single.toggle("A")
        assertTrue(single.isSelected("A"))

        val multi = SelectionGroupState<String>(multiSelect = true, allowEmpty = true)
        val interactionA = Interaction()
        val interactionB = Interaction()

        headless(widthDp = 320, heightDp = 160, density = 1f) {
                Row(Modifier.fillMaxWidth()) {
                    SelectableItemBase(
                        "A",
                        multi,
                        Modifier.size(100.dp, 48.dp),
                        interaction = interactionA,
                    ) {
                        Text("Tab A")
                    }
                    SelectableItemBase(
                        "B",
                        multi,
                        Modifier.size(100.dp, 48.dp),
                        interaction = interactionB,
                    ) {
                        Text("Tab B")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertFalse(multi.isSelected("A"))
                assertFalse(interactionA.has(Interaction.SELECTED))

                app.tap(50f, 24f)
                assertTrue(multi.isSelected("A"))
                assertTrue(interactionA.has(Interaction.SELECTED))

                app.tap(150f, 24f)
                assertEquals(setOf("A", "B"), multi.selected.value)
                assertTrue(interactionB.has(Interaction.SELECTED))

                // Tapping "A" again deselects it in multi-select mode.
                app.tap(50f, 24f)
                assertEquals(setOf("B"), multi.selected.value)
                assertFalse(interactionA.has(Interaction.SELECTED))
            }
    }

    @Test
    fun disclosureBaseTogglesContentAndTalkBackStateDescription() {
        val state = DisclosureState(initialExpanded = false)

        headless(widthDp = 320, heightDp = 240, density = 1f) {
                DisclosureBase(
                    state = state,
                    modifier = Modifier.fillMaxWidth(),
                    trigger = { expanded ->
                        Box(Modifier.fillMaxWidth().height(48.dp)) {
                            Text(if (expanded) "Hide details" else "Show details")
                        }
                    },
                ) {
                    Box(Modifier.fillMaxWidth().height(60.dp)) {
                        Text("Secret body")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertFalse(state.isExpanded)
                val triggerBox = app.root.children!!.single().children!!.first()
                assertEquals("Collapsed", triggerBox.stateDescription)
                assertTrue("Show details" in app.dump())
                assertFalse("Secret body" in app.dump())

                // Tap the trigger row to expand.
                app.tap(100f, 24f)
                app.settle()
                assertTrue(state.isExpanded)
                assertEquals("Expanded", triggerBox.stateDescription)
                val expandedDump = app.dump()
                assertTrue(
                    "Hide details" in expandedDump,
                    "Trigger text must flip to 'Hide details':\n$expandedDump",
                )
                assertTrue("Secret body" in expandedDump)

                // Tap again to collapse.
                app.tap(100f, 24f)
                app.settle()
                assertFalse(state.isExpanded)
                assertEquals("Collapsed", triggerBox.stateDescription)
                val collapsedDump = app.dump()
                assertTrue("Show details" in collapsedDump)
                assertFalse("Secret body" in collapsedDump)
            }
    }

    @Test
    fun platformUtilsClipboardHapticsAndNetworkMonitorWorkHeadlessly() {
        var hapticInvoked = false

        headless(widthDp = 200, heightDp = 120, density = 1f) {
                val haptics = hapticFeedback()
                val connected = isNetworkConnected()
                Box(
                    Modifier.fillMaxSize().clickable {
                        haptics.perform(HapticType.Light)
                        hapticInvoked = true
                    }
                ) {
                    Text("Online=${connected.value}")
                }
            }
            .use { app ->
                app.settle()
                val ctx = app.host.context
                ctx.copyToClipboard("Crow native clipboard", label = "test")
                assertEquals("Crow native clipboard", ctx.readClipboard())

                // Verify hapticFeedback() handle can be called cleanly inside an onClick callback.
                app.tap(100f, 60f)
                assertTrue(hapticInvoked)

                // Exercise all HapticType variants on host View without throwing.
                for (haptic in HapticType.entries) {
                    app.host.performHaptic(haptic)
                }

                // NetworkMonitor updates reactively and ignores updates posted after close().
                val monitor = NetworkMonitor(ctx)
                monitor.postConnected(false)
                assertFalse(monitor.isConnected.value)
                monitor.postConnected(true)
                assertTrue(monitor.isConnected.value)
                monitor.close()
                monitor.postConnected(false)
                assertTrue(
                    monitor.isConnected.value,
                    "Closed NetworkMonitor must ignore subsequent updates",
                )
            }
    }

    @Test
    fun openUrlStartsABrowsableViewAndRefusesPrivateSchemes() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val shadow = org.robolectric.Shadows.shadowOf(app)

        assertTrue(app.openUrl(" HTTPS://crow.build/docs "))
        val started = checkNotNull(shadow.nextStartedActivity)
        assertEquals(android.content.Intent.ACTION_VIEW, started.action)
        assertEquals("https://crow.build/docs", started.dataString)
        assertTrue(started.hasCategory(android.content.Intent.CATEGORY_BROWSABLE))
        assertTrue(app.openUrl("mailto:someone@example.com"))
        checkNotNull(shadow.nextStartedActivity)

        for (refused in
            listOf(
                "crow.build",
                "",
                "intent://x#Intent;component=a/.Private;end",
                "file:///data/secret",
                "content://provider/1",
                "JavaScript:alert(1)",
            )) {
            assertFalse(app.openUrl(refused), refused)
            assertEquals(null, shadow.nextStartedActivity, refused)
        }
    }
}
