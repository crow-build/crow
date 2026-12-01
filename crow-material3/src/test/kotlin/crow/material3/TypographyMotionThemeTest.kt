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
    fun all15RolesMatch2024Material3Spec() {
        val t = Typography()
        assertEquals(TextStyle(fontSizeSp = 57f, fontWeight = FontWeight.Normal), t.displayLarge)
        assertEquals(TextStyle(fontSizeSp = 45f, fontWeight = FontWeight.Normal), t.displayMedium)
        assertEquals(TextStyle(fontSizeSp = 36f, fontWeight = FontWeight.Normal), t.displaySmall)
        assertEquals(TextStyle(fontSizeSp = 32f, fontWeight = FontWeight.Normal), t.headlineLarge)
        assertEquals(TextStyle(fontSizeSp = 28f, fontWeight = FontWeight.Normal), t.headlineMedium)
        assertEquals(TextStyle(fontSizeSp = 24f, fontWeight = FontWeight.Normal), t.headlineSmall)
        assertEquals(TextStyle(fontSizeSp = 22f, fontWeight = FontWeight.Normal), t.titleLarge)
        assertEquals(TextStyle(fontSizeSp = 16f, fontWeight = FontWeight.Medium), t.titleMedium)
        assertEquals(TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Medium), t.titleSmall)
        assertEquals(TextStyle(fontSizeSp = 16f, fontWeight = FontWeight.Normal), t.bodyLarge)
        assertEquals(TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Normal), t.bodyMedium)
        assertEquals(TextStyle(fontSizeSp = 12f, fontWeight = FontWeight.Normal), t.bodySmall)
        assertEquals(TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Medium), t.labelLarge)
        assertEquals(TextStyle(fontSizeSp = 12f, fontWeight = FontWeight.Medium), t.labelMedium)
        assertEquals(TextStyle(fontSizeSp = 11f, fontWeight = FontWeight.Medium), t.labelSmall)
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
