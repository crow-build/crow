package crow.material3

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import crow.motion.Spring
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.setValue
import crow.signals.signal
import crow.style.LocalMotionScheme
import crow.style.MotionScheme
import crow.ui.FontWeight
import crow.ui.LocalTextStyle
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.node.CrowView
import crow.ui.node.TextNode
import crow.ui.setContent
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TypographyMotionThemeTest {
    @Before
    fun manualScheduler() {
        Reactivity.scheduler = Scheduler.Manual
    }

    @Test
    fun rolesHaveMaterialsWeights() {
        val medium = setOf(7, 8, 12, 13, 14)
        allRoles(Typography()).forEachIndexed { i, role ->
            assertEquals(if (i in medium) FontWeight.Medium else FontWeight.Normal, role.fontWeight, "role $i")
        }
    }

    @Test
    fun labelsOfButtonsChipsAndTabsFollowTheAppsTypography() {
        val mine = TextStyle(fontSizeSp = 19f, letterSpacingSp = 1f)
        val title = TextStyle(fontSizeSp = 21f)
        val seen = ArrayList<TextStyle>()
        crow.ui.test
            .headless(widthDp = 360, heightDp = 640) {
                MaterialTheme(typography = Typography(labelLarge = mine, titleSmall = title)) {
                    Button(onClick = {}) { seen += LocalTextStyle.current }
                    AssistChip(onClick = {}, label = { seen += LocalTextStyle.current })
                    ExtendedFloatingActionButton(onClick = {}, content = { seen += LocalTextStyle.current })
                    PrimaryTabRow(selectedTabIndex = 0) {
                        Tab(selected = true, onClick = {}, text = { seen += LocalTextStyle.current })
                    }
                }
            }
            .use { app -> app.settle() }
        assertEquals(listOf(mine, mine, mine, title), seen)
    }

    @Test
    fun applyFromCoversAll15RolesAndOnlyNotifiesChangedReaders() = root { dispose ->
        val target = Typography()
        val displaySizes = ArrayList<Float>()
        var labelSmallRuns = 0
        renderEffect({ target.displayLarge.fontSizeSp }) { v, _ -> displaySizes += v }
        renderEffect({ target.labelSmall }) { _, _ -> labelSmallRuns++ }
        flush()

        // Change only displayLarge: labelSmall reader must not re-run.
        val partial =
            Typography(displayLarge = TextStyle(fontSizeSp = 64f, fontWeight = FontWeight.Bold))
        target.applyFrom(partial)
        flush()
        assertEquals(listOf(57f, 64f), displaySizes)
        assertEquals(1, labelSmallRuns)

        // Apply distinct values to every single role.
        val distinct =
            Typography(
                displayLarge = TextStyle(fontSizeSp = 1f),
                displayMedium = TextStyle(fontSizeSp = 2f),
                displaySmall = TextStyle(fontSizeSp = 3f),
                headlineLarge = TextStyle(fontSizeSp = 4f),
                headlineMedium = TextStyle(fontSizeSp = 5f),
                headlineSmall = TextStyle(fontSizeSp = 6f),
                titleLarge = TextStyle(fontSizeSp = 7f),
                titleMedium = TextStyle(fontSizeSp = 8f),
                titleSmall = TextStyle(fontSizeSp = 9f),
                bodyLarge = TextStyle(fontSizeSp = 10f),
                bodyMedium = TextStyle(fontSizeSp = 11f),
                bodySmall = TextStyle(fontSizeSp = 12f),
                labelLarge = TextStyle(fontSizeSp = 13f),
                labelMedium = TextStyle(fontSizeSp = 14f),
                labelSmall = TextStyle(fontSizeSp = 15f),
            )
        target.applyFrom(distinct)
        flush()
        assertEquals(allRoles(distinct), allRoles(target))
        assertEquals(2, labelSmallRuns)
        dispose()
    }

    @Test
    fun materialThemeSwitchesTypographyLiveWithoutRemounting() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = CrowView(context)
        val regular = Typography()
        val compact =
            Typography(
                headlineMedium = TextStyle(fontSizeSp = 22f, fontWeight = FontWeight.SemiBold)
            )
        var useCompact by signal(false)
        var mounts = 0
        val owner = host.setContent {
            MaterialTheme(typography = if (useCompact) compact else regular) {
                mounts++
                Text("Heading", style = MaterialTheme.typography.headlineMedium)
            }
        }
        try {
            flush()
            val textNode = host.root!!.child(0) as TextNode
            assertEquals(1, mounts)
            val regularStyle = textNode.style

            useCompact = true
            flush()
            assertEquals(1, mounts)
            val compactStyle = textNode.style
            assertNotSame(regularStyle, compactStyle)

            // Switching back restores the cached regular style without mutating either caller-owned
            // Typography.
            useCompact = false
            flush()
            assertEquals(1, mounts)
            assertSame(regularStyle, textNode.style)
            assertEquals(28f, regular.headlineMedium.fontSizeSp)
            assertEquals(22f, compact.headlineMedium.fontSizeSp)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun materialThemeProvidesDefaultAndCustomMotionScheme() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = CrowView(context)
        var defaultLocal: MotionScheme? = null
        var defaultTheme: MotionScheme? = null
        var customLocal: MotionScheme? = null
        var customTheme: MotionScheme? = null
        val custom = MotionScheme(spatial = Spring.Gentle, effects = Spring.Snappy)

        val owner = host.setContent {
            MaterialTheme {
                defaultLocal = LocalMotionScheme.current
                defaultTheme = MaterialTheme.motionScheme
                MaterialTheme(motionScheme = custom) {
                    customLocal = LocalMotionScheme.current
                    customTheme = MaterialTheme.motionScheme
                }
            }
        }
        try {
            flush()
            assertSame(MotionScheme.Bouncy, defaultLocal)
            assertSame(MotionScheme.Bouncy, defaultTheme)
            assertSame(custom, customLocal)
            assertSame(custom, customTheme)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun everyRoleHasMaterialsLineHeightAndLetterSpacing() {
        val expected =
            listOf(
                Triple(57f, 64f, -0.25f),
                Triple(45f, 52f, 0f),
                Triple(36f, 44f, 0f),
                Triple(32f, 40f, 0f),
                Triple(28f, 36f, 0f),
                Triple(24f, 32f, 0f),
                Triple(22f, 28f, 0f),
                Triple(16f, 24f, 0.15f),
                Triple(14f, 20f, 0.1f),
                Triple(16f, 24f, 0.5f),
                Triple(14f, 20f, 0.25f),
                Triple(12f, 16f, 0.4f),
                Triple(14f, 20f, 0.1f),
                Triple(12f, 16f, 0.5f),
                Triple(11f, 16f, 0.5f),
            )
        val actual =
            allRoles(Typography()).map {
                Triple(it.fontSizeSp, it.lineHeightSp, it.letterSpacingSp.takeIf { s -> !s.isNaN() } ?: 0f)
            }
        assertEquals(expected, actual)
    }

    private fun allRoles(t: Typography): List<TextStyle> =
        listOf(
            t.displayLarge,
            t.displayMedium,
            t.displaySmall,
            t.headlineLarge,
            t.headlineMedium,
            t.headlineSmall,
            t.titleLarge,
            t.titleMedium,
            t.titleSmall,
            t.bodyLarge,
            t.bodyMedium,
            t.bodySmall,
            t.labelLarge,
            t.labelMedium,
            t.labelSmall,
        )
}
