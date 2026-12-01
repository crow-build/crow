package crow.bench.e1

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import crow.image.ImageFetcher
import crow.image.ImageLoader
import crow.material3.MaterialTheme
import crow.ui.test.headless
import java.io.File
import java.io.IOException

internal data class HeadlessRenderResult(
    val screen: String,
    val pngFile: File,
    val dumpFile: File,
    val dump: String,
)

/**
 * Installs an offline [ImageFetcher] on the shared [ImageLoader] for the duration of [block] so
 * network sprite URLs in [DemoScreen] immediately fall back to their placeholder color without
 * making network requests during headless tests or CLI renders. Local resources (`R.raw.*`,
 * `R.drawable.*`) do not go through [ImageFetcher] and still decode normally.
 */
internal inline fun <T> withOfflineImages(
    context: Context = ApplicationProvider.getApplicationContext(),
    block: () -> T,
): T {
    val loader = ImageLoader.get(context)
    val previousFetcher = loader.fetcher
    loader.fetcher = ImageFetcher { throw IOException("offline headless render") }
    return try {
        block()
    } finally {
        loader.fetcher = previousFetcher
    }
}

/**
 * Renders a named screen from the demo app (`"gallery"`, `"home"`, `"detail"`, `"form"`, or
 * `"feed"`) into `<outDir>/<screen>.png` and `<outDir>/<screen>.txt` without an Android device or
 * emulator.
 */
internal fun renderNamedScreen(
    screen: String,
    outDir: File,
    widthDp: Int = 411,
    heightDp: Int = 891,
    density: Float = 2.625f,
    frames: Int? = null,
): HeadlessRenderResult {
    val normalized = screen.trim().lowercase()
    outDir.mkdirs()
    val pngFile = File(outDir, "$normalized.png")
    val dumpFile = File(outDir, "$normalized.txt")

    return withOfflineImages {
        val app =
            when (normalized) {
                "gallery" ->
                    headless(widthDp = widthDp, heightDp = heightDp, density = density) {
                        MaterialTheme {
                            MaterialGalleryScreen(onBack = {})
                        }
                    }
                "home" ->
                    headless(widthDp = widthDp, heightDp = heightDp, density = density) {
                        DemoScreen()
                    }
                "detail",
                "form",
                "feed",
                "dialog",
                "menu",
                "scaffold",
                "scaffold-scrolled",
                "scaffold-back",
                "lens",
                "lens-icons" ->
                    headless(widthDp = widthDp, heightDp = heightDp, density = density) {
                        DemoScreen(instantTransitions = true)
                    }
                else ->
                    throw IllegalArgumentException(
                        "Unknown screen '$screen'. Expected one of: gallery, home, detail, form, feed, dialog, menu, scaffold, scaffold-scrolled, scaffold-back, lens, lens-icons"
                    )
            }

        app.use {
            when (normalized) {
                "detail" -> {
                    app.frames(5)
                    app.tap("Open details →")
                }
                "form" -> {
                    app.frames(5)
                    app.tap("Open form (text input) →")
                }
                "feed" -> {
                    app.frames(5)
                    app.tap("Open feed (10,000 lazy rows) →")
                }
                "dialog",
                "menu" -> {
                    app.frames(5)
                    app.tap("Open overlays (dialog, menu) →")
                    app.settle()
                    app.tap(if (normalized == "dialog") "Show dialog" else "More ⋮")
                }
                "lens",
                "lens-icons" -> {
                    app.frames(5)
                    app.tap("Open Lens design system →")
                    app.frames(60) // the gallery has continuous symbol effects: it never settles
                    if (normalized == "lens-icons") {
                        app.drag(200f, 800f, 200f, 100f)
                        app.drag(200f, 700f, 200f, 420f)
                        app.frames(60)
                    }
                }
                "scaffold",
                "scaffold-scrolled",
                "scaffold-back" -> {
                    app.frames(5)
                    app.tap("Open scaffold (collapsing bars) →")
                    app.settle()
                    if (normalized != "scaffold") {
                        app.drag(
                            200f,
                            700f,
                            200f,
                            300f,
                        ) // the bar collapses, the navigation bar floats away
                        app.settle()
                    }
                    if (normalized == "scaffold-back") {
                        app.drag(
                            200f,
                            400f,
                            200f,
                            440f,
                        ) // a little back: the navigation bar returns, the FAB grows
                        app.settle()
                    }
                }
            }

            if (frames != null) {
                app.frames(frames)
            } else {
                // Step up to 60 frames (~1s at 60Hz) so entrance animations settle while screens
                // with continuous indeterminate animations (like MaterialGalleryScreen) render
                // cleanly.
                var step = 0
                while (step < 60 && app.hasPendingWork()) {
                    app.frame()
                    step++
                }
            }

            app.png(pngFile)
            val dump = app.dump()
            dumpFile.writeText(dump + "\n")
            HeadlessRenderResult(
                screen = normalized,
                pngFile = pngFile,
                dumpFile = dumpFile,
                dump = dump,
            )
        }
    }
}
