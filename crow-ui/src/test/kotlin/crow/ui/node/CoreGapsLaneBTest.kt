package crow.ui.node

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import androidx.test.core.app.ApplicationProvider
import crow.signals.contextOf
import crow.signals.getValue
import crow.signals.reaction
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.ui.AnchorRef
import crow.ui.Arrangement
import crow.ui.BalloonBase
import crow.ui.BalloonState
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.CheckboxBase
import crow.ui.Column
import crow.ui.DrawScope
import crow.ui.GlassStyle
import crow.ui.GlassTone
import crow.ui.Indication
import crow.ui.InteractionState
import crow.ui.LocalSurfaceTone
import crow.ui.Modifier
import crow.ui.PopupSide
import crow.ui.RectangleShape
import crow.ui.Row
import crow.ui.SliderBase
import crow.ui.Text
import crow.ui.anchor
import crow.ui.balloonBackground
import crow.ui.clickable
import crow.ui.clip
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.height
import crow.ui.interaction
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.timeoutScaler
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** TDD tests for Lane B core gaps (`docs/proposal/CORE-GAPS.md` §2): CG-02..CG-08. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CoreGapsLaneBTest {

    private fun a11yNodes(provider: AccessibilityNodeProvider): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun walk(virtualId: Int) {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID) out += info
            for (i in 0 until info.childCount) {
                val packed = getChildId.invoke(info, i) as Long
                val childVirtualId = (packed shr 32).toInt()
                if (childVirtualId != AccessibilityNodeProvider.HOST_VIEW_ID) walk(childVirtualId)
            }
        }
        walk(AccessibilityNodeProvider.HOST_VIEW_ID)
        return out
    }

    private fun collectNodes(app: HeadlessApp, predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        app.findAll { node ->
            if (predicate(node)) out += node
            false
        }
        return out
    }

    private fun HeadlessApp.pixels(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(bitmap))
        return bitmap
    }

    // --- CG-04: Modifier.minimumTouchTarget -------------------------------------------------

    @Test
    fun cg04_tapOutside20dpCheckboxVisualBoundsTogglesIt_andA11yBoundsAreExpanded() {
        var checked by signal(false)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize().padding(start = 60.dp, top = 60.dp)) {
                    // Wrapping Row ensures unclipped parent traversal works when tapping outside
                    // Row's 20dp height.
                    Row {
                        CheckboxBase(
                            checked = checked,
                            onCheckedChange = { checked = it },
                            modifier =
                                Modifier.size(20.dp)
                                    .minimumTouchTarget(48.dp)
                                    .contentDescription("Agree"),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                // Layout bounds stay strictly 20x20 at (60, 60)..(80, 80).
                val layoutBounds = app.find("Agree")
                assertEquals(
                    20f,
                    layoutBounds.width,
                    0.5f,
                    "minimumTouchTarget must not change layout width",
                )
                assertEquals(
                    20f,
                    layoutBounds.height,
                    0.5f,
                    "minimumTouchTarget must not change layout height",
                )

                // Accessibility bounds are expanded to 48x48 centered at (46, 46)..(94, 94).
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                val info =
                    a11yNodes(provider).firstOrNull { it.contentDescription?.toString() == "Agree" }
                assertNotNull(info)
                val a11yRect = Rect()
                @Suppress("DEPRECATION") info.getBoundsInParent(a11yRect)
                assertEquals(
                    Rect(46, 46, 94, 94),
                    a11yRect,
                    "Accessibility bounds must be expanded 48x48 rect",
                )

                // Tap 10 dp outside visual bounds on the right (x = 90, y = 70) -> inside [46, 94),
                // toggles!
                app.tap(90f, 70f)
                app.settle()
                assertTrue(checked, "Tap 10 dp outside 20 dp checkbox must toggle it")

                // Tap 10 dp above visual bounds (x = 70, y = 50, outside wrapping Row's 20 dp
                // height!) -> toggles back!
                app.tap(70f, 50f)
                app.settle()
                assertFalse(
                    checked,
                    "Tap 10 dp above 20 dp checkbox (outside unclipped parent Row) must toggle it",
                )

                // Tap 20 dp outside visual bounds (x = 100, y = 70) -> outside 48 dp target [46,
                // 94), no toggle.
                app.tap(100f, 70f)
                app.settle()
                assertFalse(checked, "Tap beyond 48 dp expanded target must not toggle")
            }
    }

    @Test
    fun cg04_adjacentSmallTargets_resolveOverlapToNearestRealBounds() {
        var hitsA = 0
        var hitsB = 0
        headless(widthDp = 240, heightDp = 160, density = 1f) {
                Box(Modifier.fillMaxSize().padding(start = 40.dp, top = 40.dp)) {
                    // Two 20x20 targets separated by 8 dp: A=[40..60), B=[68..88).
                    // Expanded targets: A=[26..74), B=[54..102) — overlap on [54..74)!
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            Modifier.size(20.dp)
                                .minimumTouchTarget(48.dp)
                                .contentDescription("TargetA")
                                .clickable { hitsA++ }
                        )
                        Box(
                            Modifier.size(20.dp)
                                .minimumTouchTarget(48.dp)
                                .contentDescription("TargetB")
                                .clickable { hitsB++ }
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                // Tap in gap at x=61 (1-2 px right of A [40..60), 7 px left of B [68..88)) ->
                // nearest is A!
                app.tap(61f, 50f)
                assertEquals(1, hitsA, "Tap nearer TargetA real bounds must hit A")
                assertEquals(0, hitsB)

                // Tap in gap at x=66 (6-7 px right of A, 2 px left of B) -> nearest is B!
                app.tap(66f, 50f)
                assertEquals(1, hitsA)
                assertEquals(1, hitsB, "Tap nearer TargetB real bounds must hit B")

                // Tap directly inside A's real bounds at x=56 (which is also inside B's expanded
                // [54..102)) -> A!
                app.tap(56f, 50f)
                assertEquals(2, hitsA, "Exact hit on A must beat B's expanded rim")
                assertEquals(1, hitsB)

                // Tap directly inside B's real bounds at x=71 (which is also inside A's expanded
                // [26..74)) -> B!
                app.tap(71f, 50f)
                assertEquals(2, hitsA)
                assertEquals(2, hitsB, "Exact hit on B must beat A's expanded rim")
            }
    }

    @Test
    fun cg04_smallButtonInsideClickableParentAndSmallSlider_respectExpandedTouchTarget() {
        var parentClicks = 0
        var childClicks = 0
        var sliderValue by signal(0f)
        headless(widthDp = 300, heightDp = 240, density = 1f) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(40.dp)) {
                    // Clickable parent card with a small 24x24 child button inside.
                    Box(
                        Modifier.size(200.dp, 60.dp)
                            .clickable { parentClicks++ }
                            .padding(start = 150.dp, top = 18.dp)
                    ) {
                        Box(
                            Modifier.size(24.dp)
                                .minimumTouchTarget(48.dp)
                                .contentDescription("Dismiss")
                                .clickable { childClicks++ }
                        )
                    }
                    // 24dp tall SliderBase with 48dp minimumTouchTarget.
                    SliderBase(
                        value = sliderValue,
                        onValueChange = { sliderValue = it },
                        modifier = Modifier.size(200.dp, 24.dp).minimumTouchTarget(48.dp),
                        track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                        thumb = { Box(Modifier.size(16.dp)) },
                    )
                }
            }
            .use { app ->
                app.settle()
                // Child visual bounds: x=[170..194), y=[38..62). Expanded: x=[158..206),
                // y=[26..74).
                // Tap 6 dp left of child visual bounds (x=164, y=50) — inside parent card, inside
                // child expanded target.
                app.tap(164f, 50f)
                assertEquals(
                    1,
                    childClicks,
                    "Expanded target of child must win over enclosing clickable parent",
                )
                assertEquals(0, parentClicks)

                // Tap far left on parent card (x=40, y=50) -> hits parent.
                app.tap(40f, 50f)
                assertEquals(1, parentClicks)

                // Slider visual bounds: y=[120..144). Tap 8 dp above slider (y=112) at x=120 ->
                // seeks slider!
                app.tap(120f, 112f)
                app.settle()
                assertTrue(
                    sliderValue > 0.3f,
                    "Tap in expanded vertical area of SliderBase must seek slider (value=$sliderValue)",
                )
            }
    }

    @Test
    fun cg04_clippedAncestorClipsExpandedTouchTarget() {
        var clicks = 0
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.padding(start = 60.dp, top = 60.dp).size(20.dp).clip(RectangleShape)) {
                    Box(Modifier.size(20.dp).minimumTouchTarget(48.dp).clickable { clicks++ })
                }
            }
            .use { app ->
                app.settle()
                // Tap outside clipped parent (x=88, y=70) must be blocked by parent clip.
                app.tap(88f, 70f)
                assertEquals(
                    0,
                    clicks,
                    "Clipped ancestor must clip expanded touch targets outside its bounds",
                )
                app.tap(70f, 70f)
                assertEquals(1, clicks)
            }
    }

    @Test
    fun cg04_clippedAncestorClipsExpandedAccessibilityBounds() {
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.padding(start = 60.dp, top = 60.dp).size(20.dp).clip(RectangleShape)) {
                    Box(
                        Modifier.size(20.dp)
                            .minimumTouchTarget(48.dp)
                            .contentDescription("Clipped")
                            .clickable {}
                    )
                }
            }
            .use { app ->
                app.settle()
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                val info =
                    a11yNodes(provider).firstOrNull {
                        it.contentDescription?.toString() == "Clipped"
                    }
                assertNotNull(info)
                val a11yRect = Rect()
                @Suppress("DEPRECATION") info.getBoundsInParent(a11yRect)
                // TalkBack must not announce a target bigger than what the clip lets the user
                // touch.
                assertEquals(
                    Rect(60, 60, 80, 80),
                    a11yRect,
                    "Expanded accessibility bounds must be clipped by a clipping ancestor",
                )
            }
    }

    // --- CG-07: SemanticsScope.hidden -------------------------------------------------------

    @Test
    fun cg07_semanticsHidden_removesSubtreeLiveAndClearsA11yFocus() {
        var hideSubtitle by signal(false)
        headless(widthDp = 240, heightDp = 120, density = 1f) {
                Column {
                    Text("Always")
                    Box(Modifier.semantics { hidden { hideSubtitle } }) {
                        Column {
                            Text("Dynamic Title")
                            Text("Nested Detail")
                        }
                    }
                    Box(Modifier.semantics { hidden = true }) {
                        Text("Static Hidden")
                    }
                }
            }
            .use { app ->
                app.settle()
                val provider = checkNotNull(app.host.accessibilityNodeProvider)

                val initialTexts = a11yNodes(provider).mapNotNull { it.text?.toString() }
                assertTrue("Always" in initialTexts)
                assertTrue("Dynamic Title" in initialTexts)
                assertTrue("Nested Detail" in initialTexts)
                assertFalse(
                    "Static Hidden" in initialTexts,
                    "Static hidden=true must exclude subtree from a11y tree",
                )

                // Hide live -> both Dynamic Title and Nested Detail disappear from a11y tree while
                // staying in LNode tree.
                hideSubtitle = true
                app.settle()
                val hiddenTexts = a11yNodes(provider).mapNotNull { it.text?.toString() }
                assertTrue("Always" in hiddenTexts)
                assertFalse(
                    "Dynamic Title" in hiddenTexts,
                    "Live hidden=true must hide node from a11y tree",
                )
                assertFalse(
                    "Nested Detail" in hiddenTexts,
                    "Live hidden=true must hide descendants from a11y tree",
                )
                assertNotNull(
                    app.findOrNull("Dynamic Title"),
                    "Semantics hidden node must remain laid out and drawn",
                )

                // Reveal live -> returns to a11y tree.
                hideSubtitle = false
                app.settle()
                val restoredTexts = a11yNodes(provider).mapNotNull { it.text?.toString() }
                assertTrue(
                    "Dynamic Title" in restoredTexts,
                    "Live hidden=false must restore node to a11y tree",
                )
                assertTrue("Nested Detail" in restoredTexts)
            }
    }

    @Test
    fun cg07_hiddenChildDoesNotContributeToItsMergedParentsLabel() {
        headless(widthDp = 240, heightDp = 120, density = 1f) {
                ButtonBase(onClick = {}) {
                    Text("Save")
                    Box(Modifier.semantics { hidden = true }) { Text("Secret") }
                }
            }
            .use { app ->
                app.settle()
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                val labels = a11yNodes(provider).map { "${it.text} ${it.contentDescription}" }
                assertTrue(
                    labels.any { "Save" in it },
                    "The button must still be announced: $labels",
                )
                assertTrue(
                    labels.none { "Secret" in it },
                    "A hidden child must not be merged into its parent's label: $labels",
                )
            }
    }

    // --- CG-08: feedInteraction / Interaction.DISABLED --------------------------------------

    @Test
    fun cg08_disabledButton_isUnfocusableAndReportedDisabled_andFlipsBackLive() {
        var enabled by signal(false)
        val interaction = Interaction()
        val nonFocusableInteraction = Interaction()
        headless(widthDp = 240, heightDp = 120, density = 1f) {
                Column(Modifier.padding(16.dp)) {
                    ButtonBase(onClick = {}, enabled = enabled, interaction = interaction) {
                        Text("Action")
                    }
                    // Non-focusable decorative node with .interaction must stay unfocusable even
                    // when enabled!
                    Box(
                        Modifier.size(20.dp)
                            .interaction(nonFocusableInteraction)
                            .contentDescription("Decor")
                    )
                }
            }
            .use { app ->
                app.settle()
                val btn = collectNodes(app) { it.role == LNode.ROLE_BUTTON }.single()
                val decor = collectNodes(app) { it.contentDescription == "Decor" }.single()
                val provider = checkNotNull(app.host.accessibilityNodeProvider)

                // Disabled at mount: unfocusable, skipped by FocusManager, disabled in TalkBack.
                assertFalse(btn.isEnabled, "Disabled button must have isEnabled == false")
                assertFalse(btn.focusable, "Disabled button must not be focusable")
                assertFalse(decor.focusable, "Non-focusable node must stay unfocusable")
                assertFalse(
                    app.host.focus.focusEdge(first = true),
                    "FocusManager must skip disabled button",
                )
                val infoDisabled =
                    a11yNodes(provider).firstOrNull { it.text?.toString() == "Action" }
                assertNotNull(infoDisabled)
                assertFalse(infoDisabled.isEnabled, "TalkBack node must report isEnabled == false")
                assertFalse(
                    infoDisabled.isFocusable,
                    "TalkBack node must report isFocusable == false",
                )

                // Flip enabled = true live -> focusable & enabled in TalkBack.
                enabled = true
                nonFocusableInteraction.set(Interaction.DISABLED, true)
                nonFocusableInteraction.set(Interaction.DISABLED, false)
                app.settle()
                assertTrue(btn.isEnabled, "Re-enabled button must have isEnabled == true")
                assertTrue(btn.focusable, "Re-enabled button must be focusable")
                assertFalse(
                    decor.focusable,
                    "Re-enabling Interaction on non-focusable node must not make it focusable",
                )
                assertTrue(
                    app.host.focus.focusEdge(first = true),
                    "FocusManager must focus re-enabled button",
                )
                assertEquals(btn, app.host.focus.focused)
                val infoEnabled =
                    a11yNodes(provider).firstOrNull { it.text?.toString() == "Action" }
                assertNotNull(infoEnabled)
                assertTrue(infoEnabled.isEnabled)
                assertTrue(infoEnabled.isFocusable)

                // Flip enabled = false live while focused -> releases focus immediately!
                enabled = false
                app.settle()
                assertFalse(btn.focusable, "Re-disabled button must become unfocusable")
                assertEquals(
                    null,
                    app.host.focus.focused,
                    "Disabling a focused control must release focus",
                )
            }
    }

    // --- CG-02: timeoutScaler() -------------------------------------------------------------

    @Test
    fun cg02_timeoutScaler_returnsHostAccessibilityScaler() {
        var scaler: ((Duration, Boolean) -> Duration)? = null
        headless {
            scaler = timeoutScaler()
            Box(Modifier.size(10.dp))
        }
            .use {
                val s = assertNotNull(scaler)
                val context = ApplicationProvider.getApplicationContext<Context>()
                val am =
                    context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
                val expectedPlain =
                    am.getRecommendedTimeoutMillis(
                            4000,
                            AccessibilityManager.FLAG_CONTENT_TEXT or
                                AccessibilityManager.FLAG_CONTENT_ICONS,
                        )
                        .milliseconds
                val expectedControls =
                    am.getRecommendedTimeoutMillis(
                            4000,
                            AccessibilityManager.FLAG_CONTENT_TEXT or
                                AccessibilityManager.FLAG_CONTENT_ICONS or
                                AccessibilityManager.FLAG_CONTENT_CONTROLS,
                        )
                        .milliseconds
                assertEquals(expectedPlain, s(4.seconds, false))
                assertEquals(expectedControls, s(4.seconds, true))
                assertEquals(Duration.INFINITE, s(Duration.INFINITE, true))
            }
    }

    // --- CG-03: Modifier.balloonBackground(() -> Int) ---------------------------------------

    @Test
    fun cg03_balloonBackgroundLambda_redrawsWhenColorChanges() {
        var fill by signal(0xFFFFFFFF.toInt())
        var border by signal(0xFF000000.toInt())
        val anchorRef = AnchorRef()
        val state = BalloonState(visible = true)
        headless(widthDp = 240, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize().padding(top = 120.dp, start = 80.dp)) {
                    Box(Modifier.size(40.dp).anchor(anchorRef))
                    BalloonBase(
                        state = state,
                        anchor = anchorRef,
                        side = PopupSide.Above,
                        surface = { scope ->
                            Modifier.balloonBackground(scope, { fill }, { border })
                        },
                    ) {
                        Box(Modifier.size(60.dp, 24.dp))
                    }
                }
            }
            .use { app ->
                app.settle()
                val lightPixel = app.pixels().getPixel(100, 95)
                assertEquals(
                    0xFFFFFFFF.toInt(),
                    lightPixel,
                    "Balloon body should initially draw white",
                )

                fill = 0xFF18181B.toInt()
                border = 0xFF27272A.toInt()
                app.settle()
                val darkPixel = app.pixels().getPixel(100, 95)
                assertEquals(
                    0xFF18181B.toInt(),
                    darkPixel,
                    "Balloon body must redraw live when color lambda changes",
                )
            }
    }

    // --- CG-05: GlassTone auto-reseed -------------------------------------------------------

    @Test
    fun cg05_glassTone_reseedsOnHostDarkLightSwitch_andRespectsLocalSurfaceTone() {
        val tone = GlassTone(0.9f)
        val pinnedTone = GlassTone(0.9f)
        var styleDark by signal(false)
        val styleTone = GlassTone(0.9f)
        headless(widthDp = 200, heightDp = 180, density = 1f) {
                Column {
                    Box(Modifier.size(120.dp, 48.dp).glass(tone = tone)) { Text("Host") }
                    LocalSurfaceTone(0.95f) {
                        Box(Modifier.size(120.dp, 48.dp).glass(tone = pinnedTone)) {
                            Text("Pinned")
                        }
                    }
                    Box(
                        Modifier.size(120.dp, 48.dp)
                            .glass(
                                style = {
                                    if (styleDark)
                                        GlassStyle.Regular.copy(fallback = 0xEB18181B.toInt())
                                    else GlassStyle.Regular
                                },
                                tone = styleTone,
                            )
                    ) {
                        Text("Styled")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(tone.prefersDarkContent.value)
                assertTrue(pinnedTone.prefersDarkContent.value)
                assertTrue(styleTone.prefersDarkContent.value)

                app.setDarkTheme(true)
                app.settle()
                assertFalse(
                    tone.prefersDarkContent.value,
                    "GlassTone must re-seed to dark on host dark switch",
                )
                assertTrue(
                    pinnedTone.prefersDarkContent.value,
                    "LocalSurfaceTone-pinned GlassTone must not be overridden",
                )

                app.setDarkTheme(false)
                app.settle()
                assertTrue(
                    tone.prefersDarkContent.value,
                    "GlassTone must re-seed to light on host light switch",
                )

                styleDark = true
                app.settle()
                assertFalse(
                    styleTone.prefersDarkContent.value,
                    "GlassTone must re-seed when reactive GlassStyle flips light->dark",
                )
            }
    }

    // --- CG-06: LNode.setIndication captures owner ------------------------------------------

    @Test
    fun cg06_setIndication_capturesOwnerForDirectBackdropReplay() {
        val localTag = contextOf("light")
        var observedDuringReplay: String? = null
        val interaction = Interaction()
        val probe =
            object : Indication {
                override fun draw(scope: DrawScope, state: InteractionState) {
                    if (state.isPressed) {
                        observedDuringReplay = localTag.current
                    }
                }
            }
        headless(widthDp = 120, heightDp = 120, density = 1f) {
                localTag("dark") {
                    Box(
                        Modifier.size(80.dp)
                            .then(
                                object : Modifier(Modifier) {
                                    override fun applySelf(node: LNode, env: crow.ui.UiEnv) {
                                        val state = InteractionState(interaction, node, null)
                                        interaction.attachInteractionState(state)
                                        node.setIndication(probe, state, -1, env.density) {
                                            reaction { node.invalidateDraw() }
                                        }
                                    }
                                }
                            )
                    )
                }
            }
            .use { app ->
                app.settle()
                val targetNode = app.root.child(0)
                assertNotNull(
                    targetNode.extOrNull?.handlerOwner,
                    "LNode.setIndication must capture handlerOwner",
                )

                interaction.set(Interaction.PRESSED, true)
                app.frame(dtMillis = 16L)

                // Direct replay outside drawReaction.track (as GlassEngine.recordBackdrop does)
                // must still resolve owner!
                observedDuringReplay = null
                val bmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                targetNode.drawBeneathChild(canvas, 0f, 0f, LNode(LNode.BOX), FloatArray(2))
                assertEquals(
                    "dark",
                    observedDuringReplay,
                    "Direct backdrop replay of indication must resolve captured owner",
                )
            }
    }
}
