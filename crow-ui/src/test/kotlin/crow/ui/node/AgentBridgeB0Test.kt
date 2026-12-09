package crow.ui.node

import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import crow.motion.FrameClock
import crow.motion.Motion
import crow.runtime.InputTransformation
import crow.runtime.TextState
import crow.runtime.onBack
import crow.signals.flush
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.ChangeOrigin
import crow.ui.Column
import crow.ui.CrowSemanticsSpi
import crow.ui.DialogBase
import crow.ui.DisclosureBase
import crow.ui.DisclosureState
import crow.ui.HorizontalPager
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.Modifier
import crow.ui.PagerState
import crow.ui.PaneKind
import crow.ui.PopupBase
import crow.ui.RangeSliderBase
import crow.ui.Role
import crow.ui.SemanticAction
import crow.ui.SemanticNode
import crow.ui.SemanticWindow
import crow.ui.SemanticWindowWatchers
import crow.ui.SheetBase
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.SliderBase
import crow.ui.SplashHold
import crow.ui.Text
import crow.ui.TextField
import crow.ui.anchor
import crow.ui.changeOrigin
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.semanticWindow
import crow.ui.semantics
import crow.ui.setContent
import crow.ui.size
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(CrowSemanticsSpi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentBridgeB0Test {

    private fun mount(
        width: Int = 400,
        height: Int = 800,
        appHost: crow.runtime.AppHost? = null,
        content: @crow.runtime.Ui () -> Unit,
    ): Pair<CrowView, crow.signals.Owner> {
        val view = CrowView(RuntimeEnvironment.getApplication())
        val owner = view.setContent(null, appHost, content)
        layout(view, width, height)
        return view to owner
    }

    private fun layout(view: CrowView, width: Int = 400, height: Int = 800) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
    }

    private fun SemanticNode.findFirst(predicate: (SemanticNode) -> Boolean): SemanticNode? {
        if (predicate(this)) return this
        for (c in children) {
            c.findFirst(predicate)?.let { return it }
        }
        return null
    }

    @Test
    fun overlayBasesExposePaneKindsAndDismissAndSheetReleasesInertnessEarly() {
        var dialogOpen by signal(true)
        var dialogDismissed = 0
        val sheetState = SheetState(detents = listOf(SheetDetent.Medium, SheetDetent.Large))
        var sheetDismissed = 0
        var popupOpen by signal(false)
        val anchorRef = AnchorRef()
        lateinit var win: SemanticWindow

        val prevClock = Motion.clock
        val frames = ArrayList<(Long) -> Unit>()
        Motion.clock = FrameClock { cb -> frames += cb }
        try {
            val (view, owner) =
                mount {
                    win = semanticWindow()
                    Column(Modifier.fillMaxSize()) {
                        ButtonBase(
                            onClick = { popupOpen = !popupOpen },
                            modifier = Modifier.anchor(anchorRef).size(120.dp, 48.dp),
                        ) {
                            Text("Menu trigger")
                        }
                        DialogBase(
                            open = dialogOpen,
                            onDismissRequest = {
                                dialogDismissed++
                                dialogOpen = false
                            },
                        ) {
                            Text("Dialog body")
                        }
                        SheetBase(
                            state = sheetState,
                            onDismissRequest = {
                                sheetDismissed++
                                sheetState.hide()
                            },
                        ) {
                            Text("Sheet body")
                        }
                        PopupBase(
                            open = popupOpen,
                            anchor = anchorRef,
                            onDismissRequest = { popupOpen = false },
                        ) {
                            Text("Popup item")
                        }
                    }
                }
            try {
                // Dialog pane kind + dismiss action
                val dialogNode = win.root().findFirst { it.paneKind == PaneKind.Dialog }
                assertNotNull(dialogNode)
                assertTrue(win.perform(dialogNode!!.id, SemanticAction.Dismiss))
                assertEquals(1, dialogDismissed)
                assertFalse(dialogOpen)

                // Popup trigger hasPopup + live expanded
                val triggerClosed = win.root().findFirst { it.text == "Menu trigger" }
                assertNotNull(triggerClosed)
                assertTrue(triggerClosed!!.hasPopup)
                assertEquals(false, triggerClosed.expanded)

                popupOpen = true
                flush()
                layout(view)
                val triggerOpen = win.root().findFirst { it.text == "Menu trigger" }!!
                assertEquals(true, triggerOpen.expanded)
                val popupNode = win.root().findFirst { it.paneKind == PaneKind.Popup }
                assertNotNull(popupNode)
                assertTrue(win.perform(popupNode!!.id, SemanticAction.Dismiss))
                assertFalse(popupOpen)

                // Sheet pane kind + expand/collapse + immediate inertness release on hide()
                sheetState.show(SheetDetent.Medium)
                flush()
                layout(view)
                // Step a few frames so sheet settles at Medium
                var t = 0L
                repeat(120) {
                    val pending = frames.toList()
                    frames.clear()
                    t += 16_666_666L
                    for (cb in pending) cb(t)
                }
                layout(view)
                val sheetNode = win.root().findFirst { it.paneKind == PaneKind.Sheet }
                assertNotNull(sheetNode)
                // While sheet is open, trigger beneath is inert.
                val triggerUnderSheet = win.root().findFirst { it.text == "Menu trigger" }!!
                assertTrue(triggerUnderSheet.isInert)

                // Expand action moves to Large
                assertTrue(win.perform(sheetNode!!.id, SemanticAction.Expand))
                repeat(120) {
                    val pending = frames.toList()
                    frames.clear()
                    t += 16_666_666L
                    for (cb in pending) cb(t)
                }
                assertTrue(sheetState.isExpanded)

                // Start hiding — sheet is still animating out, yet screen beneath releases
                // inertness IMMEDIATELY!
                sheetState.hide()
                flush()
                assertTrue(sheetState.isVisible)
                val triggerWhileHiding = win.root().findFirst { it.text == "Menu trigger" }!!
                assertFalse(
                    "Screen under a hiding SheetBase must release inertness immediately",
                    triggerWhileHiding.isInert,
                )
            } finally {
                owner.dispose()
            }
        } finally {
            Motion.clock = prevClock
        }
    }

    @Test
    fun sliderContinuousStepZeroDiscreteSnapAndRangeSliderAtomicSet() {
        var continuous by signal(0.25f)
        var discrete by signal(0f)
        var range by signal(10f..40f)
        val rangeEmissions = ArrayList<ClosedFloatingPointRange<Float>>()
        lateinit var win: SemanticWindow

        val (view, owner) =
            mount {
                win = semanticWindow()
                Column(Modifier.fillMaxSize()) {
                    SliderBase(
                        value = continuous,
                        onValueChange = { continuous = it },
                        valueRange = 0f..100f,
                        steps = 0,
                        modifier =
                            Modifier.fillMaxWidth().height(48.dp).semantics {
                                contentDescription = "Continuous"
                            },
                        track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                        thumb = { Box(Modifier.size(20.dp, 20.dp)) },
                    )
                    SliderBase(
                        value = discrete,
                        onValueChange = { discrete = it },
                        valueRange = 0f..100f,
                        steps = 3, // stops: 0, 25, 50, 75, 100
                        modifier =
                            Modifier.fillMaxWidth().height(48.dp).semantics {
                                contentDescription = "Discrete"
                            },
                        track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                        thumb = { Box(Modifier.size(20.dp, 20.dp)) },
                    )
                    RangeSliderBase(
                        value = range,
                        onValueChange = {
                            rangeEmissions += it
                            range = it
                        },
                        valueRange = 0f..100f,
                        steps = 9, // stops every 10
                        modifier =
                            Modifier.fillMaxWidth().height(48.dp).semantics {
                                contentDescription = "Price range"
                            },
                        track = { _, _ -> Box(Modifier.fillMaxWidth().height(4.dp)) },
                        startThumb = { Box(Modifier.size(20.dp, 20.dp)) },
                        endThumb = { Box(Modifier.size(20.dp, 20.dp)) },
                    )
                }
            }
        try {
            val contNode = win.root().findFirst { it.contentDescription == "Continuous" }!!
            assertEquals(Role.Slider, contNode.role)
            assertEquals(0f, contNode.rangeStep!!, 1e-6f)

            val discNode = win.root().findFirst { it.contentDescription == "Discrete" }!!
            assertEquals(25f, discNode.rangeStep!!, 1e-4f)
            // ACTION_SET_PROGRESS snaps to nearest discrete stop (36 -> 25, 38 -> 50)
            val provider = view.accessibilityNodeProvider as NodeAccessibilityProvider
            val args =
                Bundle().apply {
                    putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 38f)
                }
            assertTrue(
                provider.performAction(
                    discNode.id,
                    android.R.id.accessibilityActionSetProgress,
                    args,
                )
            )
            assertEquals(50f, discrete, 1e-4f)

            // RangeSliderBase exposes Role.RangeSlider + atomic SetRange
            val rangeNode = win.root().findFirst { it.role == Role.RangeSlider }!!
            assertEquals(10f, rangeNode.rangeBoundsStart!!, 1e-4f)
            assertEquals(40f, rangeNode.rangeBoundsEnd!!, 1e-4f)
            assertEquals(10f, rangeNode.rangeBoundsStep!!, 1e-4f)
            assertTrue(rangeNode.isRangeBoundsAdjustable)

            // Rejects start > end
            assertFalse(win.perform(rangeNode.id, SemanticAction.SetRange(80f, 20f)))
            assertEquals(0, rangeEmissions.size)

            // Atomic set fires onValueChange ONCE with snapped endpoints (22 -> 20, 78 -> 80)
            assertTrue(win.perform(rangeNode.id, SemanticAction.SetRange(22f, 78f)))
            assertEquals(1, rangeEmissions.size)
            assertTrue(abs(rangeEmissions[0].start - 20f) < 1e-4f)
            assertTrue(abs(rangeEmissions[0].endInclusive - 80f) < 1e-4f)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun pagerAndDisclosureExposeSemanticsAndActions() {
        val pagerState = PagerState(initialPage = 0, pageCount = 3)
        val disclosureState = DisclosureState(initialExpanded = false)
        lateinit var win: SemanticWindow
        val prevClock = Motion.clock
        Motion.clock = null // snap animations immediately
        try {
            val (_, owner) =
                mount {
                    win = semanticWindow()
                    Column(Modifier.fillMaxSize()) {
                        HorizontalPager(
                            state = pagerState,
                            modifier = Modifier.fillMaxWidth().height(120.dp),
                            pageLabels = { i -> listOf("Intro", "Setup", "Done")[i] },
                        ) { page ->
                            Text("Page $page")
                        }
                        DisclosureBase(
                            state = disclosureState,
                            trigger = { Text("Advanced options") },
                            content = { Text("Hidden details") },
                        )
                    }
                }
            try {
                val pagerNode = win.root().findFirst { it.role == Role.Pager }!!
                assertEquals(3, pagerNode.pagerCount)
                assertEquals(0, pagerNode.pagerCurrentPage)
                assertEquals(listOf("Intro", "Setup", "Done"), pagerNode.pagerLabels)
                assertTrue(pagerNode.canSelectPage)
                assertTrue(win.perform(pagerNode.id, SemanticAction.SelectPage(2)))
                assertEquals(2, pagerState.currentPage)

                val discNode = win.root().findFirst { it.text == "Advanced options" }!!
                assertEquals(false, discNode.expanded)
                assertTrue(win.perform(discNode.id, SemanticAction.Expand))
                assertTrue(disclosureState.isExpanded)
                assertEquals(true, win.root().findFirst { it.text == "Advanced options" }!!.expanded)
                assertTrue(win.perform(discNode.id, SemanticAction.Collapse))
                assertFalse(disclosureState.isExpanded)
            } finally {
                owner.dispose()
            }
        } finally {
            Motion.clock = prevClock
        }
    }

    @Test
    fun marksInheritAcrossSubtreeAndNeverLeakToTalkBack() {
        val passwordState = TextState("hunter2")
        val secretState = TextState("sk-live-123").apply {
            inputTransformation = InputTransformation { edit, _ ->
                if (edit.toString() == "bad") edit.revertAllChanges()
            }
        }
        lateinit var win: SemanticWindow

        val (view, owner) =
            mount {
                win = semanticWindow()
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.semantics { agentConfirm("Deletes all projects") }) {
                        ButtonBase(onClick = {}, modifier = Modifier.size(120.dp, 48.dp)) {
                            Text("Delete forever")
                        }
                    }
                    Box(Modifier.semantics { agentSecret() }) {
                        TextField(
                            state = secretState,
                            modifier = Modifier.fillMaxWidth().height(48.dp).semantics {
                                label = "API Key"
                            },
                        )
                    }
                    TextField(
                        state = passwordState,
                        keyboardOptions = KeyboardOptions(type = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth().height(48.dp).semantics {
                            label = "Password"
                        },
                    )
                    Box(Modifier.semantics { agentHidden() }) {
                        Text("Recovery code 9999")
                    }
                }
            }
        try {
            val root = win.root()
            val deleteBtn = root.findFirst { it.text == "Delete forever" }!!
            assertEquals("Deletes all projects", deleteBtn.agentConfirmReason)
            assertFalse(deleteBtn.isAgentSecret)
            assertFalse(deleteBtn.isAgentHidden)

            val secretField = root.findFirst { it.fieldLabel == "API Key" }!!
            assertTrue(secretField.isAgentSecret)
            // Secret field reverted flag tracked without exposing or comparing text
            assertTrue(win.perform(secretField.id, SemanticAction.SetText("bad")))
            assertTrue(win.lastSetTextReverted)
            assertTrue(win.perform(secretField.id, SemanticAction.SetText("sk-new-456")))
            assertFalse(win.lastSetTextReverted)

            val passwordField = root.findFirst { it.fieldLabel == "Password" }!!
            assertTrue(passwordField.isPassword)
            assertTrue(passwordField.isAgentSecret)

            val hiddenText = root.findFirst { it.text == "Recovery code 9999" }!!
            assertTrue(hiddenText.isAgentHidden)

            // TalkBack still sees normal AccessibilityNodeInfo with NO agent marks leaked
            val provider = view.accessibilityNodeProvider as NodeAccessibilityProvider
            val deleteInfo = provider.createAccessibilityNodeInfo(deleteBtn.id)!!
            assertFalse(deleteInfo.extras.containsKey("agentConfirm"))
            val hiddenInfo = provider.createAccessibilityNodeInfo(hiddenText.id)!!
            assertEquals("Recovery code 9999", hiddenInfo.text.toString())
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun changeOriginDistinguishesPersonAgentAndAppAndNeverLeaksIntoEffects() {
        val clickOrigins = ArrayList<ChangeOrigin>()
        val effectOrigins = ArrayList<ChangeOrigin>()
        val backOrigins = ArrayList<ChangeOrigin>()
        val textOrigins = ArrayList<ChangeOrigin>()
        var count by signal(0)
        val fieldState = TextState("")
        fieldState.addChangeListener { textOrigins += changeOrigin() }
        lateinit var win: SemanticWindow

        val (view, owner) =
            mount {
                win = semanticWindow()
                renderEffect({ count }) { _, prev ->
                    if (prev != null) effectOrigins += changeOrigin()
                }
                onBack { backOrigins += changeOrigin() }
                Column(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.size(200.dp, 80.dp).clickable {
                            clickOrigins += changeOrigin()
                            count++
                        }
                    ) {
                        Text("Tap me")
                    }
                    TextField(state = fieldState, modifier = Modifier.fillMaxWidth().height(48.dp))
                }
            }
        try {
            // 1. Touch tap -> Person inside click handler, App inside renderEffect!
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 40f, 40f, 0)
            val up = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, 40f, 40f, 0)
            view.dispatchTouchEvent(down)
            assertEquals(1, win.activePointers)
            val tapNode = win.root().findFirst { it.text == "Tap me" }!!
            assertTrue(win.isNodeTouched(tapNode.id))
            view.dispatchTouchEvent(up)
            assertEquals(0, win.activePointers)
            down.recycle()
            up.recycle()

            assertEquals(listOf(ChangeOrigin.Person), clickOrigins)
            assertEquals(listOf(ChangeOrigin.App), effectOrigins)

            // 2. SemanticWindow.perform(Click) -> Agent inside handler, App inside renderEffect!
            assertTrue(win.perform(tapNode.id, SemanticAction.Click))
            assertEquals(listOf(ChangeOrigin.Person, ChangeOrigin.Agent), clickOrigins)
            assertEquals(listOf(ChangeOrigin.App, ChangeOrigin.App), effectOrigins)

            // 3. TalkBack performAction -> Person!
            val provider = view.accessibilityNodeProvider as NodeAccessibilityProvider
            assertTrue(provider.performAction(tapNode.id, AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(
                listOf(ChangeOrigin.Person, ChangeOrigin.Agent, ChangeOrigin.Person),
                clickOrigins,
            )

            // 4. CrowView.handleBack() -> App; SemanticWindow.perform(Back) -> Agent;
            //    dispatchBackWithOrigin(Person) -> Person!
            assertTrue(view.handleBack())
            assertTrue(win.perform(-1, SemanticAction.Back))
            assertTrue(view.dispatchBackWithOrigin(ChangeOrigin.Person))
            assertEquals(
                listOf(ChangeOrigin.App, ChangeOrigin.Agent, ChangeOrigin.Person),
                backOrigins,
            )

            // 5. IME batch edit -> Person; Agent SetText -> Agent!
            val fieldNode = win.root().findFirst { it.nodeKind == crow.ui.SemanticNodeKind.TextField }!!
            assertTrue(win.perform(fieldNode.id, SemanticAction.SetText("hi")))
            assertEquals(ChangeOrigin.Agent, textOrigins.last())

            val fieldLNode = view.root!!.findTextField()!!
            val ic = CrowInputConnection(view, fieldLNode, fieldState)
            ic.beginBatchEdit()
            ic.commitText("!", 1)
            ic.endBatchEdit()
            assertEquals(ChangeOrigin.Person, textOrigins.last())
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun inputBlockedCoversSplashHoldAndWatchHasZeroCostWhenUnused() {
        val testHost = crow.runtime.TestAppHost()
        var hold by signal(true)
        lateinit var win: SemanticWindow

        val (_, owner) =
            mount(appHost = testHost) {
                win = semanticWindow()
                SplashHold(until = { !hold })
                Text("Hello")
            }
        try {
            // API 31+ SplashHold blocks input even without a SplashOverlayController attached
            assertTrue(win.inputBlocked)
            assertFalse(win.perform(-1, SemanticAction.Back))
            assertTrue(win.root().children.isEmpty())

            hold = false
            flush()
            assertFalse(win.inputBlocked)
            assertTrue(win.root().children.isNotEmpty())

            // Zero-listener guarantee when no watchers exist
            assertFalse(SemanticWindowWatchers.anyActive)
            val d = win.watch { _ -> }
            assertTrue(SemanticWindowWatchers.anyActive)
            d.dispose()
            assertFalse(SemanticWindowWatchers.anyActive)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun semanticWindowOfReturnsSameInstanceAndOriginTrackingRunsOnlyWhileWatched() {
        var clicks = 0
        lateinit var win: SemanticWindow

        val (view, owner) =
            mount {
                win = semanticWindow()
                ButtonBase(onClick = { clicks++ }) { Text("Ping") }
            }
        try {
            assertEquals(win, crow.ui.semanticWindowOf(view))

            val buttonId = win.root().findFirst { it.text == "Ping" }!!.id

            // With no watchers active, originSeq does not advance.
            val seqBeforeIdle = win.originSeq
            assertTrue(win.perform(buttonId, SemanticAction.Click))
            assertEquals(1, clicks)
            assertEquals(seqBeforeIdle, win.originSeq)

            // With an active watcher, Agent and Person origins advance originSeq and record origin,
            // and post-draw frames set isPostDraw = true.
            val postDrawFlags = ArrayList<Boolean>()
            val d = win.watch { frame -> postDrawFlags += frame.isPostDraw }
            try {
                val seq1 = win.originSeq
                assertTrue(win.perform(buttonId, SemanticAction.Click))
                assertTrue(win.originSeq > seq1)
                assertEquals(ChangeOrigin.Agent, win.lastNonAppOrigin)

                val seq2 = win.originSeq
                crow.ui.withChangeOrigin(ChangeOrigin.Person) { clicks++ }
                assertTrue(win.originSeq > seq2)
                assertEquals(ChangeOrigin.Person, win.lastNonAppOrigin)

                val canvas = android.graphics.Canvas(
                    android.graphics.Bitmap.createBitmap(10, 10, android.graphics.Bitmap.Config.ARGB_8888)
                )
                view.draw(canvas)
                assertTrue("Expected isPostDraw=true after view.draw", postDrawFlags.contains(true))
            } finally {
                d.dispose()
            }
            assertFalse(SemanticWindowWatchers.anyActive)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun dslLazyColumnForwardsSemanticsToScrollableNode() {
        val entries = (1..12).map { "Preset $it" }
        val (view, owner) =
            mount {
                crow.ui.LazyColumn(
                    modifier =
                        Modifier.fillMaxWidth()
                            .height(120.dp)
                            .semantics { contentDescription = "Preset List" },
                ) {
                    items(entries, key = { it }) { item ->
                        Box(Modifier.fillMaxWidth().height(40.dp)) { Text(item) }
                    }
                }
            }
        try {
            val win = crow.ui.semanticWindowOf(view)
            val matches = ArrayList<SemanticNode>()
            fun walk(n: SemanticNode) {
                if (n.contentDescription == "Preset List") matches += n
                for (c in n.children) walk(c)
            }
            walk(win.root())
            assertEquals(
                "Expected semantics only on LazyListNode, not duplicated on wrapper",
                1,
                matches.size,
            )
            assertEquals(crow.ui.SemanticNodeKind.LazyList, matches.single().nodeKind)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun nodeByIdTracksUpdatesInertnessSecretInheritanceAndDetachment() {
        var sliderVal by signal(0.2f)
        var modalOpen by signal(false)
        var showSlider by signal(true)

        val (view, owner) =
            mount {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize()) {
                        if (showSlider) {
                            SliderBase(
                                value = sliderVal,
                                onValueChange = { sliderVal = it },
                                valueRange = 0f..1f,
                                modifier =
                                    Modifier.fillMaxWidth().height(40.dp).semantics {
                                        contentDescription = "Crossfader"
                                    },
                                track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                                thumb = { Box(Modifier.size(16.dp, 16.dp)) },
                            )
                        }
                        Box(Modifier.semantics { agentSecret() }) {
                            ButtonBase(onClick = {}) { Text("Secret Button") }
                        }
                    }
                    DialogBase(open = modalOpen, onDismissRequest = { modalOpen = false }) {
                        Text("Modal")
                    }
                }
            }
        try {
            val win = crow.ui.semanticWindowOf(view)
            fun findByDesc(node: SemanticNode, desc: String): SemanticNode? {
                if (node.contentDescription == desc || node.text == desc) return node
                for (c in node.children) findByDesc(c, desc)?.let { return it }
                return null
            }
            val root = win.root()
            val sliderId = checkNotNull(findByDesc(root, "Crossfader")).id
            val secretBtnId = checkNotNull(findByDesc(root, "Secret Button")).id

            // Ancestor agentSecret() is inherited by nodeById without walking the full tree.
            val secretNode = checkNotNull(win.nodeById(secretBtnId))
            assertTrue("Expected ancestor agentSecret() to inherit", secretNode.isAgentSecret)

            // Live value update without full root() re-walk; version stays static when unwatched.
            val vIdle = win.currentSemanticsVersion
            sliderVal = 0.6f
            flush()
            assertEquals(vIdle, win.currentSemanticsVersion)
            val updated = checkNotNull(win.nodeById(sliderId))
            assertEquals(0.6f, updated.rangeValue ?: -1f, 0.001f)
            assertFalse(updated.isInert)
            assertFalse(updated.isAgentSecret)

            // Under a modal, nodeById still returns the node with isInert = true (distinct from detached).
            val watch = win.watch { _ -> }
            try {
                val v0 = win.currentSemanticsVersion
                modalOpen = true
                flush()
                view.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(400, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, 400, 800)
                assertTrue(win.currentSemanticsVersion > v0)
                val underModal = checkNotNull(win.nodeById(sliderId))
                assertTrue("Expected isInert=true under modal", underModal.isInert)

                modalOpen = false
                flush()
                view.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(400, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, 400, 800)
                val activeAgain = checkNotNull(win.nodeById(sliderId))
                assertFalse("Expected isInert=false after modal closes", activeAgain.isInert)

                // Detachment returns null immediately.
                showSlider = false
                flush()
                assertNull(win.nodeById(sliderId))
            } finally {
                watch.dispose()
            }
            assertFalse(SemanticWindowWatchers.anyActive)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun nodeByIdReportsTheSameBoundsAsAFullWalk() {
        val (view, owner) =
            mount {
                Box(Modifier.fillMaxSize().padding(24.dp)) {
                    Column(Modifier.fillMaxWidth()) {
                        Box(Modifier.fillMaxWidth().height(100.dp))
                        Box(Modifier.padding(16.dp)) {
                            ButtonBase(onClick = {}) { Text("Deep") }
                        }
                    }
                }
            }
        try {
            val win = crow.ui.semanticWindowOf(view)
            fun find(node: SemanticNode): SemanticNode? {
                if (node.text == "Deep") return node
                for (c in node.children) find(c)?.let { return it }
                return null
            }
            val walked = checkNotNull(find(win.root()))
            assertTrue("Expected an offset node", walked.boundsTop > 0 && walked.boundsLeft > 0)
            val single = checkNotNull(win.nodeById(walked.id))
            assertEquals(walked.boundsLeft, single.boundsLeft)
            assertEquals(walked.boundsTop, single.boundsTop)
            assertEquals(walked.boundsRight, single.boundsRight)
            assertEquals(walked.boundsBottom, single.boundsBottom)
        } finally {
            owner.dispose()
        }
    }

    private fun LNode.findTextField(): TextFieldNode? {
        if (this is TextFieldNode) return this
        for (i in 0 until childCount) {
            child(i).findTextField()?.let { return it }
        }
        return null
    }
}
