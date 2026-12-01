package crow.material3

import android.content.Context
import android.view.View.MeasureSpec
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.clearAndSetSemantics
import crow.ui.contentDescription
import crow.ui.node.CrowView
import crow.ui.setContent
import crow.ui.size
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MaterialAccessibilityTest {
    private lateinit var context: Context
    private lateinit var parent: FrameLayout
    private lateinit var host: CrowView

    @Before
    fun setUp() {
        Reactivity.scheduler = Scheduler.Manual
        context = ApplicationProvider.getApplicationContext()
        parent = FrameLayout(context)
        host = CrowView(context)
        parent.addView(host)
    }

    private fun layout(width: Int = 400, height: Int = 800) {
        parent.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        parent.layout(0, 0, width, height)
    }

    private fun allA11yNodes(provider: AccessibilityNodeProvider): List<AccessibilityNodeInfo> {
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

    @Test
    fun indeterminateProgressIndicatorsReportProgressBarRoleWithoutRangeInfo() {
        var progress by signal(0.35f)
        val owner = host.setContent {
            MaterialTheme {
                Column {
                    LinearProgressIndicator()
                    CircularProgressIndicator()
                    LinearProgressIndicator(progress = { progress })
                    CircularProgressIndicator(progress = { progress })
                }
            }
        }
        try {
            flush()
            layout()
            val provider = host.accessibilityNodeProvider
            val rootInfo =
                provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)!!
            assertEquals(4, rootInfo.childCount)

            val infos =
                allA11yNodes(provider).filter { it.className == "android.widget.ProgressBar" }
            assertEquals(4, infos.size)

            // First two are indeterminate: ProgressBar role with null RangeInfo.
            assertNull(infos[0].rangeInfo)
            assertNull(infos[1].rangeInfo)

            // Last two are determinate: ProgressBar role with populated RangeInfo.
            assertNotNull(infos[2].rangeInfo)
            assertEquals(0.35f, infos[2].rangeInfo.current, 1e-3f)
            assertNotNull(infos[3].rangeInfo)
            assertEquals(0.35f, infos[3].rangeInfo.current, 1e-3f)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun iconOnlyNavigationBarItemAnnouncesItsLabelSlotText() {
        var selectedIndex by signal(0)
        val owner = host.setContent {
            MaterialTheme {
                NavigationBar {
                    NavigationBarItem(
                        selected = selectedIndex == 0,
                        onClick = { selectedIndex = 0 },
                        icon = { Text("⌂", modifier = Modifier.clearAndSetSemantics {}) },
                        label = { Text("Home") },
                        alwaysShowLabel = false,
                    )
                    NavigationBarItem(
                        selected = selectedIndex == 1,
                        onClick = { selectedIndex = 1 },
                        icon = { Text("⌕", modifier = Modifier.clearAndSetSemantics {}) },
                        label = { Text("Search") },
                        alwaysShowLabel = false,
                    )
                }
            }
        }
        try {
            flush()
            layout()
            val provider = host.accessibilityNodeProvider
            val tabs =
                allA11yNodes(provider).filter {
                    it.extras.getString(" AccessibilityNodeInfo.roleDescription") == "Tab" ||
                        it.isSelected ||
                        it.text?.toString() == "Search"
                }
            val homeTab =
                provider
                    .findAccessibilityNodeInfosByText(
                        "Home",
                        AccessibilityNodeProvider.HOST_VIEW_ID,
                    )
                    .orEmpty()
                    .single()
            val searchTab =
                provider
                    .findAccessibilityNodeInfosByText(
                        "Search",
                        AccessibilityNodeProvider.HOST_VIEW_ID,
                    )
                    .orEmpty()
                    .single()

            assertTrue(homeTab.isSelected)
            assertEquals("Home", homeTab.text.toString())

            // Unselected icon-only item still announces its label slot text ("Search").
            assertFalse(searchTab.isSelected)
            assertEquals("Search", searchTab.text.toString())
            assertTrue(tabs.size >= 2)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun collapsedExtendedFloatingActionButtonAnnouncesItsTextSlot() {
        var expanded by signal(false)
        val owner = host.setContent {
            MaterialTheme {
                ExtendedFloatingActionButton(
                    text = { Text("Compose") },
                    icon = { Text("✎", modifier = Modifier.clearAndSetSemantics {}) },
                    onClick = { expanded = !expanded },
                    expanded = expanded,
                )
            }
        }
        try {
            flush()
            layout()
            val provider = host.accessibilityNodeProvider
            val fab =
                provider
                    .findAccessibilityNodeInfosByText(
                        "Compose",
                        AccessibilityNodeProvider.HOST_VIEW_ID,
                    )
                    .orEmpty()
                    .single()
            assertEquals("android.widget.Button", fab.className)
            assertEquals("Compose", fab.text.toString())
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun listItemMergesSlotTextsWhileKeepingInteractiveTrailingControlSeparate() {
        var dark by signal(false)
        val owner = host.setContent {
            MaterialTheme {
                ListItem(
                    headlineContent = { Text("Dark theme") },
                    overlineContent = { Text("Appearance") },
                    supportingContent = { Text("Switch between light and dark palettes") },
                    trailingContent = {
                        Switch(
                            checked = dark,
                            onCheckedChange = { dark = it },
                            modifier = Modifier.contentDescription("Toggle dark theme"),
                        )
                    },
                )
            }
        }
        try {
            flush()
            layout()
            val provider = host.accessibilityNodeProvider
            val matches =
                provider
                    .findAccessibilityNodeInfosByText(
                        "Dark theme",
                        AccessibilityNodeProvider.HOST_VIEW_ID,
                    )
                    .orEmpty()
            val itemNode = matches.single { it.className != "android.widget.Switch" }
            assertEquals(
                "Appearance, Dark theme, Switch between light and dark palettes",
                itemNode.text.toString(),
            )

            val switchNode = matches.single { it.className == "android.widget.Switch" }
            assertEquals("Toggle dark theme", switchNode.contentDescription.toString())
            assertTrue(switchNode.isCheckable)
        } finally {
            owner.dispose()
        }
    }
}
