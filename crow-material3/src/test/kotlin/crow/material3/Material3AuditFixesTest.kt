@file:OptIn(crow.signals.SignalInspection::class)

package crow.material3

import android.graphics.BitmapFactory
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.runtime.TextState
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.indication
import crow.ui.interaction
import crow.ui.node.LNode
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNode
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TDD regression tests for local bugs and risks discovered in `crow-material3` during the design
 * system audit. Every test failed on the unmodified code and was verified via manual mutation check
 * after fixing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Material3AuditFixesTest {

    private fun collectNodes(app: HeadlessApp, predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        app.findAll { node ->
            if (predicate(node)) out += node
            false
        }
        return out
    }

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

    private fun textColorOf(node: LNode): Int {
        val target = if (node is TextFieldNode) node.textNode else node
        val f = TextNode::class.java.getDeclaredField("contentColor")
        f.isAccessible = true
        return f.getInt(target)
    }

    private fun fontSizePxOf(node: TextNode): Float {
        val styleField = TextNode::class.java.getDeclaredField("style")
        styleField.isAccessible = true
        val textNodeStyle = styleField.get(node)!!
        val paintField = textNodeStyle.javaClass.getDeclaredField("paint")
        paintField.isAccessible = true
        val paint = paintField.get(textNodeStyle) as android.text.TextPaint
        return paint.textSize
    }

    @Test
    fun b14_listItem_respectsCustomContainerColorViaContentColorFor() {
        val scheme = lightColorScheme()
        headless(widthDp = 360, heightDp = 120, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    ListItem(
                        headlineContent = { Text("Primary Row") },
                        supportingContent = { Text("Subtext") },
                        containerColor = scheme.primary,
                    )
                }
            }
            .use { app ->
                app.settle()
                val headline =
                    collectNodes(app) { it is TextNode && it.text.toString() == "Primary Row" }
                        .single()
                assertEquals(
                    scheme.onPrimary,
                    textColorOf(headline),
                    "ListItem with containerColor=primary must inherit onPrimary, not hardcoded onSurface",
                )
            }
    }

    @Test
    fun b15_snackbarData_actionOnNewLineWithoutActionOmitsEmptyActionRow() {
        val dataNoAction =
            object : SnackbarData {
                override val visuals: SnackbarVisuals =
                    object : SnackbarVisuals {
                        override val message: String = "Saved"
                        override val actionLabel: String? = null
                        override val withDismissAction: Boolean = false
                        override val duration: SnackbarDuration = SnackbarDuration.Short
                    }

                override fun performAction() {}

                override fun dismiss() {}
            }

        headless(widthDp = 360, heightDp = 160, density = 1f) {
                MaterialTheme {
                    Column {
                        Snackbar(snackbarData = dataNoAction, actionOnNewLine = true)
                    }
                }
            }
            .use { app ->
                app.settle()
                val surface =
                    collectNodes(app) { n ->
                            n.background == MaterialTheme.colorScheme.inverseSurface
                        }
                        .single()
                fun isDescendant(node: LNode, ancestor: LNode): Boolean {
                    var cur = node.parent
                    while (cur != null) {
                        if (cur === ancestor) return true
                        cur = cur.parent
                    }
                    return false
                }
                val columnsInsideSurface =
                    collectNodes(app) { isDescendant(it, surface) && it.kind == LNode.COLUMN }
                assertTrue(
                    columnsInsideSurface.isEmpty(),
                    "Snackbar(snackbarData, actionOnNewLine=true) with actionLabel=null must not mount the two-line COLUMN layout (found ${columnsInsideSurface.size})",
                )
                val surfaceBounds = app.findAll { it === surface }.single()
                assertTrue(
                    surfaceBounds.height < 60f,
                    "Snackbar without action must not inflate to 68dp two-line height (got ${surfaceBounds.height}dp)",
                )
            }
    }

    @Test
    fun b16_badgedBox_doesNotMisclassify16dpNumberedBadgeOn48dpAnchorAsSmallDot() {
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                MaterialTheme {
                    Box(Modifier.padding(40.dp)) {
                        BadgedBox(badge = { Badge { Text("1") } }) {
                            Box(Modifier.size(48.dp))
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val badgeText = app.find("1")
                // Anchor sits at top = 40dp, height = 48dp. A large 16x16 numbered badge rises
                // 4dp above anchor top (badge box top = 36dp); a misclassified small dot sits flush
                // at top = 40dp (so badgeText.top >= 40dp).
                val badgeContainer =
                    collectNodes(app) { it.background == MaterialTheme.colorScheme.error }.single()
                val ty = badgeContainer.parent!!.layerProperties()[2]
                assertTrue(
                    ty < -1f,
                    "16x16 dp numbered badge on 48dp anchor must rise above anchor top (ty=$ty, expected ~-4f; badgeText=$badgeText)",
                )
            }
    }

    @Test
    fun b17a_largeTopAppBar_usesThemeTypographyHeadlineMedium() {
        val customTypography = Typography(headlineMedium = TextStyle(fontSizeSp = 36f))
        headless(widthDp = 360, heightDp = 240, density = 1f) {
                MaterialTheme(typography = customTypography) {
                    LargeTopAppBar(title = { Text("Inbox") })
                }
            }
            .use { app ->
                app.settle()
                val titles = collectNodes(app) { it is TextNode && it.text.toString() == "Inbox" }
                assertEquals(2, titles.size, "TwoRowsTopAppBar mounts collapsed + expanded title")
                val expandedTitle = titles[1] as TextNode
                assertEquals(
                    36f,
                    fontSizePxOf(expandedTitle),
                    0.5f,
                    "LargeTopAppBar expanded title must use MaterialTheme.typography.headlineMedium (36sp), not static 28sp",
                )
            }
    }

    @Test
    fun b17b_slider_showsValueLabelOnPressAndFocusVisible() {
        var value by signal(0.5f)
        val interaction = Interaction()
        headless(widthDp = 320, heightDp = 200, density = 1f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize().padding(top = 80.dp, start = 24.dp, end = 24.dp)) {
                        Slider(
                            value = value,
                            onValueChange = { value = it },
                            interaction = interaction,
                            valueLabel = { v -> "VAL-${(v * 100).toInt()}" },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(null, app.findOrNull("VAL-50"), "Value label hidden at rest")

                interaction.set(Interaction.PRESSED, true)
                app.settle()
                assertNotNull(
                    app.findOrNull("VAL-50"),
                    "Slider valueLabel must show on Interaction.PRESSED",
                )

                interaction.set(Interaction.PRESSED, false)
                app.settle()
                assertEquals(null, app.findOrNull("VAL-50"))

                interaction.set(Interaction.FOCUSED, true)
                interaction.set(Interaction.FOCUS_VISIBLE, true)
                app.settle()
                assertNotNull(
                    app.findOrNull("VAL-50"),
                    "Slider valueLabel must show on Interaction.FOCUS_VISIBLE",
                )
            }
    }

    @Test
    fun b18_bannerDismissButton_meets48dpMinimumTouchTarget() {
        var dismissed = false
        val data =
            object : NotificationBannerData {
                override val id: Long = 1L
                override val visuals: NotificationBannerVisuals =
                    object : NotificationBannerVisuals {
                        override val title: String = "Update ready"
                        override val message: String? = null
                        override val detail: String? = null
                        override val actionLabel: String? = null
                        override val duration: NotificationBannerDuration =
                            NotificationBannerDuration.Indefinite
                    }

                override fun performAction() {}

                override fun dismiss() {
                    dismissed = true
                }
            }
        headless(widthDp = 360, heightDp = 200, density = 1f) {
                MaterialTheme {
                    Box(Modifier.padding(16.dp)) {
                        NotificationBanner(bannerData = data)
                    }
                }
            }
            .use { app ->
                app.settle()
                val visualBounds = app.find("Dismiss notification")
                assertEquals(
                    36f,
                    visualBounds.width,
                    0.5f,
                    "BannerDismissButton visual width stays compact 36dp",
                )
                assertEquals(
                    36f,
                    visualBounds.height,
                    0.5f,
                    "BannerDismissButton visual height stays compact 36dp",
                )

                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
                val dismissA11y =
                    a11yNodes(provider).firstOrNull {
                        it.contentDescription?.toString() == "Dismiss notification"
                    }
                assertNotNull(dismissA11y, "BannerDismissButton must expose accessibility node")
                val rect = android.graphics.Rect()
                @Suppress("DEPRECATION") dismissA11y.getBoundsInScreen(rect)
                assertTrue(
                    rect.width() >= 48 && rect.height() >= 48,
                    "BannerDismissButton accessibility bounds must meet 48dp minimum touch target, got ${rect.width()}x${rect.height()}",
                )

                // Tapping 4dp outside the 36dp visual top edge (inside the 48dp expanded target)
                // dismisses.
                app.tap(visualBounds.centerX, visualBounds.top - 4f)
                app.settle()
                assertTrue(
                    dismissed,
                    "Tap outside 36dp visual box but inside 48dp minimumTouchTarget must dismiss",
                )
            }
    }

    @Test
    fun b10_m3ProgressIndicators_obeyLiveReducedMotion() {
        headless(widthDp = 320, heightDp = 160, density = 1f) {
                MaterialTheme {
                    Column(Modifier.padding(16.dp)) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        CircularProgressIndicator()
                    }
                }
            }
            .use { app ->
                app.frame(dtMillis = 16L)
                val progressNodes = collectNodes(app) { it.role == LNode.ROLE_PROGRESS }
                assertEquals(2, progressNodes.size)
                val linearBar = collectNodes(app) { it.parent === progressNodes[0] }.first()
                val circular = progressNodes[1]

                repeat(10) { app.frame(dtMillis = 32L) }

                app.setReducedMotion(true)
                app.frame(dtMillis = 16L)
                val linScaleAfter = linearBar.layerProperties()[3]
                val linTxAfter = linearBar.layerProperties()[1]
                val circRotAfter = circular.layerProperties()[5]

                repeat(15) { app.frame(dtMillis = 32L) }
                assertEquals(
                    linScaleAfter,
                    linearBar.layerProperties()[3],
                    1e-4f,
                    "LinearProgressIndicator must stop on live reducedMotion=true",
                )
                assertEquals(
                    linTxAfter,
                    linearBar.layerProperties()[1],
                    1e-4f,
                    "LinearProgressIndicator tx must freeze on live reducedMotion=true",
                )
                assertEquals(
                    circRotAfter,
                    circular.layerProperties()[5],
                    1e-4f,
                    "CircularProgressIndicator must stop rotating on live reducedMotion=true",
                )
            }
    }

    @Test
    fun r09_rippleIndication_drawsDraggedStateLayer() {
        val interaction = Interaction()
        headless(widthDp = 80, heightDp = 80, density = 1f) {
                MaterialTheme {
                    Box(
                        Modifier.size(80.dp)
                            .background(0xFFFFFFFF.toInt())
                            .interaction(interaction)
                            .indication(interaction, ripple(color = 0xFF000000.toInt()))
                    )
                }
            }
            .use { app ->
                app.settle()
                val f1 =
                    java.io.File.createTempFile("m3-ripple-idle-", ".png").apply { deleteOnExit() }
                val f2 =
                    java.io.File.createTempFile("m3-ripple-dragged-", ".png").apply {
                        deleteOnExit()
                    }
                val idlePng = app.png(f1).readBytes()
                val idleBmp = BitmapFactory.decodeByteArray(idlePng, 0, idlePng.size)
                val idlePixel = idleBmp.getPixel(40, 40)

                interaction.set(Interaction.DRAGGED, true)
                app.settle()
                val draggedPng = app.png(f2).readBytes()
                val draggedBmp = BitmapFactory.decodeByteArray(draggedPng, 0, draggedPng.size)
                val draggedPixel = draggedBmp.getPixel(40, 40)
                f1.delete()
                f2.delete()

                assertNotEquals(
                    idlePixel,
                    draggedPixel,
                    "RippleIndication must draw RippleDefaults.DraggedAlpha state layer when Interaction.DRAGGED is active",
                )
            }
    }

    @Test
    fun d01_textField_supportingTextUsesBodySmallAndDisabledKeepsTextFieldNode() {
        val customTypography = Typography(bodySmall = TextStyle(fontSizeSp = 15f))
        val state = TextState("Locked")
        headless(widthDp = 320, heightDp = 240, density = 1f) {
                MaterialTheme(typography = customTypography) {
                    Column(Modifier.padding(16.dp)) {
                        TextField(
                            state = state,
                            enabled = false,
                            supportingText = { Text("Helper hint") },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val helper =
                    collectNodes(app) { it is TextNode && it.text.toString() == "Helper hint" }
                        .single() as TextNode
                assertEquals(
                    15f,
                    fontSizePxOf(helper),
                    0.5f,
                    "TextField supportingText must follow MaterialTheme.typography.bodySmall (15sp), not hardcoded 12sp",
                )
                val fieldNode = collectNodes(app) { it is TextFieldNode }.singleOrNull()
                assertNotNull(
                    fieldNode,
                    "Disabled M3 TextField must keep CoreTextField(enabled=false) mounted instead of unmounting it",
                )
            }
    }

    @Test
    fun renderMaterial3VisualFixesSnapshot() {
        val outPath = System.getenv("CROW_AUDIT_PNG_DIR") ?: return
        val scheme = lightColorScheme()
        val sliderInteraction = Interaction()
        val dragInteraction = Interaction()
        val bannerData =
            object : NotificationBannerData {
                override val id: Long = 1L
                override val visuals: NotificationBannerVisuals =
                    object : NotificationBannerVisuals {
                        override val title: String = "Sync complete"
                        override val message: String? =
                            "48dp dismiss button + primary ListItem + BadgedBox"
                        override val detail: String? = null
                        override val actionLabel: String? = null
                        override val duration: NotificationBannerDuration =
                            NotificationBannerDuration.Indefinite
                    }

                override fun performAction() {}

                override fun dismiss() {}
            }
        headless(widthDp = 390, heightDp = 640, density = 2f) {
                MaterialTheme(colorScheme = scheme) {
                    Column(Modifier.fillMaxSize().background(scheme.background).padding(16.dp)) {
                        ListItem(
                            headlineContent = { Text("Primary ListItem (onPrimary ink)") },
                            supportingContent = {
                                Text("Readable supporting text on primary container")
                            },
                            containerColor = scheme.primary,
                        )
                        Box(Modifier.padding(top = 16.dp)) {
                            BadgedBox(badge = { Badge { Text("1") } }) {
                                Box(Modifier.size(48.dp).background(scheme.secondaryContainer))
                            }
                        }
                        Box(Modifier.padding(top = 40.dp)) {
                            Slider(
                                value = 0.65f,
                                onValueChange = {},
                                interaction = sliderInteraction,
                                valueLabel = { "${(it * 100).toInt()}%" },
                            )
                        }
                        Box(Modifier.padding(top = 16.dp)) {
                            NotificationBanner(bannerData = bannerData)
                        }
                        Box(
                            Modifier.padding(top = 16.dp)
                                .fillMaxWidth()
                                .size(width = 358.dp, height = 48.dp)
                                .background(scheme.surfaceContainerHigh)
                                .interaction(dragInteraction)
                                .indication(dragInteraction, ripple())
                        ) {
                            Text(
                                "Dragged ripple state layer (16%)",
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                sliderInteraction.set(Interaction.PRESSED, true)
                dragInteraction.set(Interaction.DRAGGED, true)
                app.settle()
                val dir = java.io.File(outPath).apply { mkdirs() }
                app.png(java.io.File(dir, "material3-visual-fixes.png"))
            }
    }
}
