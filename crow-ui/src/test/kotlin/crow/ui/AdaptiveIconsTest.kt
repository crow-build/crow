package crow.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import crow.image.ByteArrayImageSource
import crow.image.DataSource
import crow.image.Fetcher
import crow.image.ImageLoader
import crow.image.ImageRequest
import crow.image.SourceFetchResult
import crow.image.loadAdaptiveIconBitmap
import crow.image.loadAdaptiveIconPng
import crow.signals.flush
import crow.ui.node.SymbolFonts
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AdaptiveIconsTest {

    @Before
    fun setUp() {
        SymbolFonts.clearCachesForTest()
    }

    @After
    fun tearDown() {
        SymbolFonts.clearCachesForTest()
    }

    private fun loadSubsetFontFile(): File {
        val bytes =
            requireNotNull(
                    javaClass.classLoader?.getResourceAsStream("symbol-fonts/outlined-subset.ttf")
                ) {
                    "missing test font symbol-fonts/outlined-subset.ttf"
                }
                .use { it.readBytes() }
        return File.createTempFile("adaptive-outlined-subset", ".ttf").apply {
            writeBytes(bytes)
            deleteOnExit()
        }
    }

    private data class PixelBounds(
        val count: Int,
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int,
        val sumX: Double,
        val sumY: Double,
        val maxRadiusSqFromCenter: Double,
    ) {
        val centroidX: Double
            get() = sumX / count

        val centroidY: Double
            get() = sumY / count
    }

    private fun measureNonBackgroundPixels(bitmap: Bitmap, background: Int): PixelBounds {
        val w = bitmap.width
        val h = bitmap.height
        val cx = w / 2.0
        val cy = h / 2.0
        var count = 0
        var minX = w
        var maxX = -1
        var minY = h
        var maxY = -1
        var sumX = 0.0
        var sumY = 0.0
        var maxR2 = 0.0
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (bitmap.getPixel(x, y) != background) {
                    count++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    sumX += x
                    sumY += y
                    val dx = (x + 0.5) - cx
                    val dy = (y + 0.5) - cy
                    val r2 = dx * dx + dy * dy
                    if (r2 > maxR2) maxR2 = r2
                }
            }
        }
        return PixelBounds(count, minX, maxX, minY, maxY, sumX, sumY, maxR2)
    }

    private fun assertFullBleedAndSafeZoneCentered(
        bitmap: Bitmap,
        background: Int,
        label: String,
        centroidTolerancePx: Double = 8.0,
    ) {
        val size = bitmap.width
        assertEquals(size, bitmap.height, "$label must be square")
        assertEquals(Bitmap.Config.ARGB_8888, bitmap.config, "$label must be ARGB_8888")

        // 108 dp bleed: all four outer corners and the entire outer 18 dp ring must be solid
        // background.
        val bleedPx = size / 6 // 18 dp / 108 dp = 1/6 (36 px at 216 px)
        for ((x, y) in
            listOf(
                0 to 0,
                size - 1 to 0,
                0 to size - 1,
                size - 1 to size - 1,
                size / 2 to 0,
                size / 2 to size - 1,
                0 to size / 2,
                size - 1 to size / 2,
            )) {
            assertEquals(
                background,
                bitmap.getPixel(x, y),
                "$label outer 108 dp bleed pixel ($x,$y) must equal background",
            )
        }

        val bounds = measureNonBackgroundPixels(bitmap, background)
        assertTrue(bounds.count > 50, "$label must draw visible foreground pixels (got ${bounds.count})")

        // 72 dp safe zone circle has radius = size / 3 (72 px at 216 px).
        val safeRadius = size / 3.0
        assertTrue(
            bounds.minX >= bleedPx &&
                bounds.maxX < size - bleedPx &&
                bounds.minY >= bleedPx &&
                bounds.maxY < size - bleedPx,
            "$label foreground [${bounds.minX}..${bounds.maxX}, ${bounds.minY}..${bounds.maxY}] " +
                "must stay inside [$bleedPx..${size - bleedPx - 1}] safe-zone box",
        )
        assertTrue(
            bounds.maxRadiusSqFromCenter <= safeRadius * safeRadius,
            "$label foreground must stay inside 72 dp safe-zone circle (maxR=${kotlin.math.sqrt(bounds.maxRadiusSqFromCenter)} > $safeRadius)",
        )

        val center = size / 2.0
        assertTrue(
            abs(bounds.centroidX - center) <= centroidTolerancePx &&
                abs(bounds.centroidY - center) <= centroidTolerancePx,
            "$label centroid (${bounds.centroidX}, ${bounds.centroidY}) must be centered near ($center, $center)",
        )
    }

    @Test
    fun adaptiveIconSizePxClampsBetween216And324AndValidatesInput() {
        assertEquals(216, adaptiveIconSizePx(1.0f))
        assertEquals(216, adaptiveIconSizePx(1.5f))
        assertEquals(216, adaptiveIconSizePx(2.0f))
        assertEquals(270, adaptiveIconSizePx(2.5f))
        assertEquals(324, adaptiveIconSizePx(3.0f))
        assertEquals(324, adaptiveIconSizePx(4.0f))

        assertFailsWith<IllegalArgumentException> { adaptiveIconSizePx(0f) }
        assertFailsWith<IllegalArgumentException> { adaptiveIconSizePx(-2f) }
        assertFailsWith<IllegalArgumentException> { adaptiveIconSizePx(Float.NaN) }
        assertFailsWith<IllegalArgumentException> { adaptiveIconSizePx(Float.POSITIVE_INFINITY) }
    }

    @Test
    fun vectorSymbolGlyphRendersInside72DpSafeZoneWith108DpBleed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val face = Typeface.createFromFile(loadSubsetFontFile())
        val bg = 0xFF4F46E5.toInt()
        val fg = 0xFFFFFFFF.toInt()

        // Codepoint 0xe9b2 ('home') is kept in outlined-subset.ttf. Give the symbol an off-center
        // corner-only vector fallback so we also prove the variable-font glyph path was taken
        // rather than the vector fallback.
        val symbol =
            vectorSymbol(
                name = "home",
                pathData = "M0,0H3V3H0Z",
                viewport = 24f,
                glyph = SymbolGlyph("test/adaptive-home.ttf", 0xe9b2),
            )

        val bitmap =
            symbol.renderAdaptiveIconBitmap(
                tint = fg,
                background = bg,
                sizePx = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
                style = SymbolStyle.Regular,
                context = context,
                resolveTypeface = { _, _ -> face },
            )
        try {
            assertEquals(216, bitmap.width)
            assertEquals(216, bitmap.height)
            assertFullBleedAndSafeZoneCentered(bitmap, bg, label = "VectorSymbol glyph (home)")

            // If the corner-only vector had been drawn instead of the font glyph, pixels near
            // (60..72, 60..72) would be solid white and the center (108, 108) area would be empty.
            val vectorOnly =
                symbol.renderAdaptiveIconBitmap(
                    tint = fg,
                    background = bg,
                    sizePx = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
                    style = SymbolStyle.Regular,
                    context = null,
                )
            try {
                val glyphBounds = measureNonBackgroundPixels(bitmap, bg)
                val vectorBounds = measureNonBackgroundPixels(vectorOnly, bg)
                assertTrue(
                    glyphBounds.count > vectorBounds.count * 2,
                    "Glyph render (${glyphBounds.count} px) must differ clearly from corner dummy vector (${vectorBounds.count} px)",
                )
            } finally {
                vectorOnly.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun vectorSymbolFallsBackToCenteredVectorWhenGlyphIsEmptiedMissingOrSoft() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val face = Typeface.createFromFile(loadSubsetFontFile())
        val bg = 0xFF0EA5E9.toInt()
        val fg = 0xFFFFFFFF.toInt()

        // Centered 16x16 square inside 24x24 viewport (spans 4..20 in both axes), paired with
        // codepoint 0xe781 ('zoom_in') which the subsetter emptied in outlined-subset.ttf.
        val emptiedGlyphSymbol =
            vectorSymbol(
                name = "zoom_in",
                pathData = "M4,4H20V20H4Z",
                viewport = 24f,
                glyph = SymbolGlyph("test/adaptive-emptied.ttf", 0xe781),
            )

        val fallbackBitmap =
            emptiedGlyphSymbol.renderAdaptiveIconBitmap(
                tint = fg,
                background = bg,
                sizePx = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
                style = SymbolStyle.Regular,
                context = context,
                resolveTypeface = { _, _ -> face },
            )
        try {
            assertFullBleedAndSafeZoneCentered(
                fallbackBitmap,
                bg,
                label = "VectorSymbol emptied-glyph fallback",
                centroidTolerancePx = 2.0,
            )
            // Exact expected bounds of M4,4H20V20H4Z scaled into 96x96 box centered at 108:
            // 48dp box is [60, 156]; 4/24 of 96 = 16 px inset -> [76, 140].
            assertEquals(fg, fallbackBitmap.getPixel(108, 108))
            assertEquals(bg, fallbackBitmap.getPixel(50, 108))
            assertEquals(bg, fallbackBitmap.getPixel(166, 108))
        } finally {
            fallbackBitmap.recycle()
        }

        // Context = null (no font asset available) and PNG round-trip.
        val pngBytes = emptiedGlyphSymbol.toAdaptiveIconPng(tint = fg, background = bg)
        val decoded = assertNotNull(BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size))
        try {
            assertEquals(216, decoded.width)
            assertEquals(216, decoded.height)
            assertFullBleedAndSafeZoneCentered(
                decoded,
                bg,
                label = "VectorSymbol toAdaptiveIconPng",
                centroidTolerancePx = 2.0,
            )
            assertEquals(fg, decoded.getPixel(108, 108))
        } finally {
            decoded.recycle()
        }

        // SymbolStyle.Soft forces vector rendering even when a kept font glyph exists.
        val softSymbol =
            vectorSymbol(
                name = "home_soft",
                pathData = "M4,4H20V20H4Z",
                viewport = 24f,
                glyph = SymbolGlyph("test/adaptive-soft.ttf", 0xe9b2),
            )
        val softBitmap =
            softSymbol.renderAdaptiveIconBitmap(
                tint = fg,
                background = bg,
                sizePx = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
                style = SymbolStyle.Soft,
                context = context,
                resolveTypeface = { _, _ -> face },
            )
        try {
            assertFullBleedAndSafeZoneCentered(
                softBitmap,
                bg,
                label = "VectorSymbol Soft vector path",
                centroidTolerancePx = 2.0,
            )
            assertEquals(fg, softBitmap.getPixel(108, 108))
        } finally {
            softBitmap.recycle()
        }
    }

    @Test
    fun bitmapToAdaptiveIconCenterCropsLandscapeAndPortraitFullBleedWithoutMutatingSource() {
        // Landscape 400x200: red outer strips, green 200x200 center.
        val landscape = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        landscape.eraseColor(Color.RED)
        Canvas(landscape).drawRect(100f, 0f, 300f, 200f, Paint().apply { color = Color.GREEN })

        val croppedLandscape = landscape.toAdaptiveIconBitmap(sizePx = 216)
        try {
            assertFalse(landscape.isRecycled, "Source bitmap must not be recycled")
            assertEquals(216, croppedLandscape.width)
            assertEquals(216, croppedLandscape.height)
            assertEquals(Color.GREEN, croppedLandscape.getPixel(0, 0))
            assertEquals(Color.GREEN, croppedLandscape.getPixel(215, 0))
            assertEquals(Color.GREEN, croppedLandscape.getPixel(0, 215))
            assertEquals(Color.GREEN, croppedLandscape.getPixel(215, 215))
            assertEquals(Color.GREEN, croppedLandscape.getPixel(108, 108))
        } finally {
            croppedLandscape.recycle()
            landscape.recycle()
        }

        // Portrait 200x400: blue top/bottom strips, yellow 200x200 center, via PNG round-trip.
        val portrait = Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888)
        portrait.eraseColor(Color.BLUE)
        Canvas(portrait).drawRect(0f, 100f, 200f, 300f, Paint().apply { color = Color.YELLOW })

        val png = portrait.toAdaptiveIconPng(sizePx = 216)
        assertFalse(portrait.isRecycled, "Source bitmap must not be recycled")
        portrait.recycle()

        val decoded = assertNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
        try {
            assertEquals(216, decoded.width)
            assertEquals(216, decoded.height)
            assertEquals(Color.YELLOW, decoded.getPixel(0, 0))
            assertEquals(Color.YELLOW, decoded.getPixel(215, 215))
            assertEquals(Color.YELLOW, decoded.getPixel(108, 108))
        } finally {
            decoded.recycle()
        }
    }

    private fun <T> runWithMainLooperPumping(timeoutMs: Long = 5_000L, block: suspend () -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val result = CompletableDeferred<Result<T>>()
        scope.launch { result.complete(runCatching { block() }) }
        try {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!result.isCompleted && System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                flush()
                Thread.sleep(10)
            }
            assertTrue(result.isCompleted, "Timed out after ${timeoutMs}ms waiting for suspend work")
            return runBlocking { result.await() }.getOrThrow()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun imageLoaderAdaptiveIconLoadsCrowImageSourcesCenterCroppedAndReusesCache() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // Build a wide 600x300 PNG: red side strips (x < 150 or x >= 450), cyan 300x300 center.
        val src = Bitmap.createBitmap(600, 300, Bitmap.Config.ARGB_8888)
        src.eraseColor(Color.RED)
        Canvas(src).drawRect(150f, 0f, 450f, 300f, Paint().apply { color = Color.CYAN })
        val pngBytes =
            ByteArrayOutputStream().use { out ->
                src.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        src.recycle()

        val fetchCount = AtomicInteger(0)
        val loader =
            ImageLoader.Builder(context)
                .diskCache(null)
                .components {
                    add(
                        Fetcher.Factory { data, _, _ ->
                            val url = data as? String ?: return@Factory null
                            if (!url.startsWith("https://crow.test/")) return@Factory null
                            Fetcher {
                                fetchCount.incrementAndGet()
                                SourceFetchResult(
                                    source = ByteArrayImageSource(pngBytes),
                                    mimeType = "image/png",
                                    dataSource = DataSource.Network,
                                )
                            }
                        }
                    )
                }
                .build()

        val tmpFile = File.createTempFile("crow-image-adaptive", ".png", context.cacheDir)
        try {
            // 1. Custom ImageRequest with allowHardware = true (must force software internally).
            val request =
                ImageRequest("https://crow.test/avatar.png") { allowHardware = true }
            val loadedBmp =
                runWithMainLooperPumping { loader.loadAdaptiveIconBitmap(request, sizePx = 216) }
            try {
                assertEquals(216, loadedBmp.width)
                assertEquals(216, loadedBmp.height)
                assertEquals(Bitmap.Config.ARGB_8888, loadedBmp.config)
                assertEquals(Color.CYAN, loadedBmp.getPixel(0, 0))
                assertEquals(Color.CYAN, loadedBmp.getPixel(215, 0))
                assertEquals(Color.CYAN, loadedBmp.getPixel(0, 215))
                assertEquals(Color.CYAN, loadedBmp.getPixel(215, 215))
                assertEquals(Color.CYAN, loadedBmp.getPixel(108, 108))
            } finally {
                loadedBmp.recycle()
            }
            assertEquals(1, fetchCount.get(), "Initial load must fetch once")

            // Second call for the same ImageRequest reuses ImageLoader's memory cache.
            val loadedPng =
                runWithMainLooperPumping { loader.loadAdaptiveIconPng(request, sizePx = 216) }
            assertEquals(1, fetchCount.get(), "Second load must hit ImageLoader cache")
            val decodedPng =
                assertNotNull(BitmapFactory.decodeByteArray(loadedPng, 0, loadedPng.size))
            try {
                assertEquals(216, decodedPng.width)
                assertEquals(216, decodedPng.height)
                assertEquals(Color.CYAN, decodedPng.getPixel(0, 0))
                assertEquals(Color.CYAN, decodedPng.getPixel(108, 108))
            } finally {
                decodedPng.recycle()
            }

            // 2. Plain File source through ImageLoader.loadAdaptiveIconBitmap(source: Any).
            tmpFile.writeBytes(pngBytes)
            val fileBmp =
                runWithMainLooperPumping { loader.loadAdaptiveIconBitmap(tmpFile, sizePx = 216) }
            try {
                assertEquals(216, fileBmp.width)
                assertEquals(216, fileBmp.height)
                assertEquals(Color.CYAN, fileBmp.getPixel(0, 0))
                assertEquals(Color.CYAN, fileBmp.getPixel(215, 215))
            } finally {
                fileBmp.recycle()
            }
        } finally {
            tmpFile.delete()
            loader.close()
        }
    }
}
