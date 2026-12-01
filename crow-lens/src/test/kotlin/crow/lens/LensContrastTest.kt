package crow.lens

import crow.color.ColorContrast
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LensContrastTest {

    private val allAccents: List<Pair<String, Int>> =
        listOf(
            "Zinc" to LensColors.Zinc,
            "Slate" to LensColors.Slate,
            "Blue" to LensColors.Blue,
            "Indigo" to LensColors.Indigo,
            "Purple" to LensColors.Purple,
            "Pink" to LensColors.Pink,
            "Teal" to LensColors.Teal,
            "Mint" to LensColors.Mint,
        )

    @Test
    fun everyTextTokenAndEveryAccentPassesWcagAaOnAllFourTextSurfacesInBothModes() {
        var dark by signal(false)
        var accent by signal(LensColors.Blue)
        lateinit var colors: LensColors

        headless(widthDp = 120, heightDp = 120, density = 1f) {
                LensTheme(dark = dark, accent = accent) {
                    colors = Lens.colors
                    Box(Modifier.size(40.dp))
                }
            }
            .use { app ->
                app.settle()
                for (isDark in listOf(false, true)) {
                    dark = isDark
                    val modeName = if (isDark) "dark" else "light"
                    for ((accentName, rawAccent) in allAccents) {
                        accent = rawAccent
                        app.frame(dtMillis = 0L)

                        val surfaces =
                            listOf(
                                "background" to colors.background,
                                "secondaryBackground" to colors.secondaryBackground,
                                "groupedBackground" to colors.groupedBackground,
                                "secondaryGroupedBackground" to colors.secondaryGroupedBackground,
                            )
                        val textTokens =
                            listOf(
                                "label" to colors.label,
                                "secondaryLabel" to colors.secondaryLabel,
                                "red" to colors.red,
                                "green" to colors.green,
                                "orange" to colors.orange,
                                "accent" to colors.accent,
                            )

                        for ((tokenName, fg) in textTokens) {
                            for ((surfaceName, bg) in surfaces) {
                                val ratio = ColorContrast.wcagRatio(fg, bg)
                                assertTrue(
                                    ratio >= ColorContrast.WCAG_AA,
                                    "[$modeName / $accentName] $tokenName (#${fg.toUInt().toString(16)}) on $surfaceName (#${bg.toUInt().toString(16)}) = ${"%.2f".format(ratio)}:1 (< 4.5:1)",
                                )
                            }
                        }

                        // Derived accent aliases must match the adapted accent.
                        assertEquals(
                            colors.accent,
                            colors.primary,
                            "[$modeName / $accentName] primary must equal adapted accent",
                        )
                        assertEquals(
                            colors.onAccent,
                            colors.primaryForeground,
                            "[$modeName / $accentName] primaryForeground must equal onAccent",
                        )
                        assertEquals(
                            (colors.accent and 0x00FFFFFF) or 0x80000000.toInt(),
                            colors.ring,
                            "[$modeName / $accentName] ring must derive from adapted accent",
                        )

                        // onAccent on adapted accent must also pass WCAG AA >= 4.5:1.
                        val onAccentRatio = ColorContrast.wcagRatio(colors.onAccent, colors.accent)
                        assertTrue(
                            onAccentRatio >= ColorContrast.WCAG_AA,
                            "[$modeName / $accentName] onAccent (#${colors.onAccent.toUInt().toString(16)}) on adapted accent (#${colors.accent.toUInt().toString(16)}) = ${"%.2f".format(onAccentRatio)}:1 (< 4.5:1)",
                        )
                    }
                }
            }
    }

    @Test
    fun repeatedReadsOfAdaptedAccentAndOnAccentAllocateNothing() {
        var dark by signal(true)
        var accent by signal(LensColors.Zinc)
        lateinit var colors: LensColors

        headless(widthDp = 120, heightDp = 120, density = 1f) {
                LensTheme(dark = dark, accent = accent) {
                    colors = Lens.colors
                    Box(Modifier.size(40.dp))
                }
            }
            .use { app ->
                app.settle()
                // Warm up the derived cache and JIT.
                var sink = 0
                repeat(500) {
                    sink =
                        sink xor
                            colors.accent xor
                            colors.onAccent xor
                            colors.primary xor
                            colors.primaryForeground xor
                            colors.ring
                }

                val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                @Suppress("DEPRECATION") val tid = Thread.currentThread().id
                val minAllocated =
                    (1..3).minOf {
                        val before = threads.getThreadAllocatedBytes(tid)
                        repeat(2000) {
                            sink =
                                sink xor
                                    colors.accent xor
                                    colors.onAccent xor
                                    colors.primary xor
                                    colors.primaryForeground xor
                                    colors.ring
                        }
                        threads.getThreadAllocatedBytes(tid) - before
                    }
                assertTrue(sink != Int.MIN_VALUE || sink == Int.MIN_VALUE) // keep sink live
                assertEquals(
                    0L,
                    minAllocated,
                    "Repeated reads of adapted accent/onAccent must allocate 0 bytes, allocated $minAllocated B over 2000 reads",
                )
            }
    }

    @Test
    fun renderHeadlessContrastLightAndDarkPairs() {
        val outDir =
            if (System.getenv("CROW_WRITE_CONTRAST_PNGS") == "1") {
                File("build/test-pngs/lens-contrast").apply { mkdirs() }
            } else {
                File(System.getProperty("java.io.tmpdir"), "crow-lens-contrast-pngs").apply {
                    mkdirs()
                }
            }

        for ((accentName, accentArgb) in
            listOf("zinc" to LensColors.Zinc, "mint" to LensColors.Mint)) {
            for ((modeName, isDark) in listOf("light" to false, "dark" to true)) {
                headless(widthDp = 360, heightDp = 420, density = 2f) {
                        LensTheme(dark = isDark, accent = accentArgb) {
                            Column(
                                Modifier.fillMaxSize()
                                    .background(Lens.colors.background)
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    "Lens Contrast — $accentName ($modeName)",
                                    style = Lens.typography.title3,
                                )
                                Text(
                                    "Secondary caption meets WCAG AA (>= 4.5:1)",
                                    style = Lens.typography.footnote,
                                    color = Lens.colors.secondaryLabel,
                                )
                                Card(Modifier.fillMaxWidth()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(
                                            "Primary Accent Text",
                                            style = Lens.typography.headline,
                                            color = Lens.colors.accent,
                                        )
                                        Text(
                                            "Success status (green >= 4.5:1)",
                                            style = Lens.typography.subheadline,
                                            color = Lens.colors.green,
                                        )
                                        Text(
                                            "Warning status (orange >= 4.5:1)",
                                            style = Lens.typography.subheadline,
                                            color = Lens.colors.orange,
                                        )
                                        Text(
                                            "Destructive status (red >= 4.5:1)",
                                            style = Lens.typography.subheadline,
                                            color = Lens.colors.red,
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Button(
                                                onClick = {},
                                                variant = ButtonVariant.Default,
                                                size = ButtonSize.Sm,
                                            ) {
                                                Text("Primary")
                                            }
                                            Button(
                                                onClick = {},
                                                variant = ButtonVariant.Secondary,
                                                size = ButtonSize.Sm,
                                            ) {
                                                Text("Secondary")
                                            }
                                            Button(
                                                onClick = {},
                                                variant = ButtonVariant.Outline,
                                                size = ButtonSize.Sm,
                                            ) {
                                                Text("Outline")
                                            }
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Badge("Active", variant = BadgeVariant.Default)
                                            Badge("Secondary", variant = BadgeVariant.Secondary)
                                            Badge("Error", variant = BadgeVariant.Destructive)
                                        }
                                    }
                                }
                                Column(
                                    Modifier.fillMaxWidth()
                                        .background(Lens.colors.secondaryBackground)
                                        .padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        "On secondaryBackground:",
                                        style = Lens.typography.caption1,
                                        color = Lens.colors.secondaryLabel,
                                    )
                                    Text(
                                        "Adapted Accent Label",
                                        style = Lens.typography.body,
                                        color = Lens.colors.accent,
                                    )
                                }
                            }
                        }
                    }
                    .use { app ->
                        app.settle()
                        val file =
                            app.png(
                                File(outDir, "headless-lens-contrast-$accentName-$modeName.png")
                            )
                        assertTrue(
                            file.length() > 1024,
                            "Expected rendered PNG at ${file.absolutePath}",
                        )
                    }
            }
        }
    }
}
