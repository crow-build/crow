package crow.bench.e1

import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Entry point for the `:benchmarks:e1:headlessRender` Gradle task:
 * ```bash
 * gradle :benchmarks:e1:headlessRender -Pscreen=gallery
 * ```
 *
 * Skips automatically during regular `test*UnitTest` runs when `-Dcrow.headless.screen` is unset.
 */
@RunWith(RobolectricTestRunner::class)
class HeadlessScreenRenderer {
    @Test
    fun renderScreen() {
        val screen = System.getProperty("crow.headless.screen").orEmpty()
        assumeTrue(
            "HeadlessScreenRenderer runs only via :benchmarks:e1:headlessRender (-Dcrow.headless.screen=...)",
            screen.isNotBlank(),
        )
        val outDir = File(System.getProperty("crow.headless.outDir") ?: "build/headless")
        val widthDp = System.getProperty("crow.headless.widthDp")?.toIntOrNull() ?: 411
        val heightDp = System.getProperty("crow.headless.heightDp")?.toIntOrNull() ?: 891
        val density = System.getProperty("crow.headless.density")?.toFloatOrNull() ?: 2.625f
        val frames = System.getProperty("crow.headless.frames")?.toIntOrNull()

        val result =
            renderNamedScreen(
                screen = screen,
                outDir = outDir,
                widthDp = widthDp,
                heightDp = heightDp,
                density = density,
                frames = frames,
            )
        println("Rendered screen '${result.screen}':")
        println("  PNG : ${result.pngFile.absolutePath} (${result.pngFile.length()} bytes)")
        println("  Dump: ${result.dumpFile.absolutePath} (${result.dump.lines().size} lines)")
    }
}
