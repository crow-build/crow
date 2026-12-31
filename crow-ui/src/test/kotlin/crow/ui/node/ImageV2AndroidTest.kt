@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui.node

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import crow.image.BlurTransformation
import crow.image.ByteArrayImageSource
import crow.image.CircleCropTransformation
import crow.image.DataSource
import crow.image.DecodeOptions
import crow.image.DecodedFetchResult
import crow.image.Fetcher
import crow.image.GrayscaleTransformation
import crow.image.ImageFetcher
import crow.image.ImageLoader
import crow.image.ImageRequest
import crow.image.Keyer
import crow.image.Mapper
import crow.image.PipelineContext
import crow.image.RoundedCornersTransformation
import crow.image.SoftwareSource
import crow.image.SourceFetchResult
import crow.image.SvgDecoder
import crow.image.VideoFrameDecoder
import crow.runtime.Ui
import crow.signals.flush
import crow.signals.renderEffect
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Box
import crow.ui.ContentScale
import crow.ui.Image
import crow.ui.LocalImageLoader
import crow.ui.Modifier
import crow.ui.dp
import crow.ui.imageResource
import crow.ui.size
import crow.ui.test.headless
import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImageV2AndroidTest {

    class TestImageCrowApp : CrowApplication()

    class LoaderProbeActivity : CrowActivity() {
        var resolvedDefault: ImageLoader? = null
        var resolvedOverride: ImageLoader? = null
        lateinit var customLoader: ImageLoader

        @Ui
        override fun Content() {
            val ctx = applicationContext
            resolvedDefault = crow.ui.resolveImageLoader(ctx)
            LocalImageLoader(customLoader) {
                resolvedOverride = crow.ui.resolveImageLoader(ctx)
                Box(Modifier.size(64.dp))
            }
        }
    }

    private fun solidBitmap(w: Int, h: Int, color: Int): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun encodePng(bitmap: Bitmap): ByteArray {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
        return baos.toByteArray()
    }

    @Test
    fun contentScaleNoneDrawsNativeDimensionsCenteredAndClipsWhenLarger() {
        // 1. Small 20x20 red bitmap inside 100x100 box -> drawn at 40..60, NOT stretched to edges.
        val smallBmp = solidBitmap(20, 20, Color.RED)
        val node =
            ImageNode().apply {
                width = 100
                height = 100
                contentScale = ContentScale.None.value
                setBitmap(smallBmp)
            }
        val out = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        node.measure(100, 100)
        node.place()
        node.draw(Canvas(out), 0f, 0f)

        assertEquals(Color.RED, out.getPixel(50, 50))
        assertEquals(
            0,
            Color.alpha(out.getPixel(10, 10)),
            "ContentScale.None must not upscale small bitmap",
        )

        // 2. Large 100x100 blue bitmap inside 40x40 box drawn at offset (20, 20) -> clipped to box
        // bounds!
        val bigBmp = solidBitmap(100, 100, Color.BLUE)
        val clippedNode =
            ImageNode().apply {
                width = 40
                height = 40
                contentScale = ContentScale.None.value
                setBitmap(bigBmp)
            }
        val out2 = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        clippedNode.measure(40, 40)
        clippedNode.place()
        clippedNode.draw(Canvas(out2), 20f, 20f)

        assertEquals(Color.BLUE, out2.getPixel(40, 40))
        assertEquals(
            0,
            Color.alpha(out2.getPixel(5, 5)),
            "ContentScale.None must clip overflow outside box",
        )
    }

    @Test
    @Config(application = TestImageCrowApp::class)
    fun localImageLoaderResolvesProcessHostUnderCrowApplicationAndSupportsOverride() {
        val app = RuntimeEnvironment.getApplication() as TestImageCrowApp
        val custom = ImageLoader.Builder(app).diskCache(null).build()
        try {
            val controller = Robolectric.buildActivity(LoaderProbeActivity::class.java)
            controller.get().customLoader = custom
            controller.setup()
            val activity = controller.get()

            assertSame(custom, activity.resolvedOverride)
            assertNotNull(activity.resolvedDefault)
            assertNotSame(custom, activity.resolvedDefault)
            // Stored on ProcessHost under ImageLoader.ProcessKey.
            assertSame(activity.resolvedDefault, app.processHost.get(ImageLoader.ProcessKey))
            controller.pause().stop().destroy()
        } finally {
            custom.close()
        }
    }

    @Test
    @Config(application = Application::class)
    fun plainApplicationFallsBackToContextBackedImageLoader() {
        val app = RuntimeEnvironment.getApplication()
        assertNull(app.crowProcessHost)
        val resolved = crow.ui.resolveImageLoader(app)
        assertSame(ImageLoader.get(app), resolved)
    }

    @Test
    fun transformationsProduceExpectedPixelsAndIsolateVariantKeys() = runBlocking {
        // 1. CircleCrop: 60x40 red -> 40x40 circle (center red, corner transparent).
        val rect = solidBitmap(60, 40, Color.RED)
        val circle = CircleCropTransformation().transformBitmap(rect, 40, 40)
        assertEquals(40, circle.width)
        assertEquals(40, circle.height)
        assertEquals(Color.RED, circle.getPixel(20, 20))
        assertEquals(0, Color.alpha(circle.getPixel(0, 0)))

        // 2. RoundedCorners: 40x40 green with 16px corners -> center green, corner (0, 0)
        // transparent.
        val square = solidBitmap(40, 40, Color.GREEN)
        val rounded = RoundedCornersTransformation(16f).transformBitmap(square, 40, 40)
        assertEquals(Color.GREEN, rounded.getPixel(20, 20))
        assertEquals(0, Color.alpha(rounded.getPixel(0, 0)))

        // 3. Grayscale: pure red -> equal R/G/B luminance channels.
        val gray = GrayscaleTransformation().transformBitmap(square, 40, 40)
        val px = gray.getPixel(20, 20)
        assertEquals(Color.red(px), Color.green(px))
        assertEquals(Color.green(px), Color.blue(px))
        assertTrue(Color.red(px) > 50)

        // 4. Blur: black left half / white right half -> boundary pixel blends to intermediate
        // gray!
        val split = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        for (y in 0 until 40) {
            for (x in 0 until 40) {
                split.setPixel(x, y, if (x < 20) Color.BLACK else Color.WHITE)
            }
        }
        val blurred = BlurTransformation(radius = 6f).transformBitmap(split, 40, 40)
        val midRed = Color.red(blurred.getPixel(20, 20))
        assertTrue(
            midRed in 40..220,
            "Expected blurred boundary pixel between black and white, got $midRed",
        )

        // 5. ImageLoader isolates variantKeys between raw, software-only, and transformed requests.
        val ctx = RuntimeEnvironment.getApplication()
        val loader =
            ImageLoader.Builder(ctx)
                .diskCache(null)
                .components {
                    add(
                        Fetcher.Factory { data, _, _ ->
                            if (data == "mem://sample") {
                                Fetcher { DecodedFetchResult(solidBitmap(40, 40, Color.RED)) }
                            } else {
                                null
                            }
                        }
                    )
                }
                .build()
        try {
            val rawKey = loader.keyFor(ImageRequest("mem://sample"), 40, 40)
            val swKey =
                loader.keyFor(ImageRequest("mem://sample") { allowHardware = false }, 40, 40)
            val circleKey =
                loader.keyFor(
                    ImageRequest("mem://sample") { transformations(CircleCropTransformation()) },
                    40,
                    40,
                )
            assertEquals("", rawKey.variantKey)
            assertEquals("sw", swKey.variantKey)
            assertTrue(circleKey.variantKey.contains("CircleCropTransformation"))
            assertNotEquals(rawKey, swKey)
            assertNotEquals(rawKey, circleKey)

            @Suppress("DEPRECATION")
            val legacySwKey =
                loader.keyFor(SoftwareSource("mem://sample"), 40, 40, allowHardware = true)
            assertEquals(swKey, legacySwKey)
        } finally {
            loader.close()
        }
    }

    @Test
    fun svgDecoderRendersShapesGroupsTransformsAndRejectsNonSvg() = runBlocking {
        val svg =
            """
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 100 100">
              <rect x="0" y="0" width="100" height="100" fill="#00FF00"/>
              <g transform="translate(50, 50)">
                <circle cx="0" cy="0" r="25" fill="#FF0000"/>
              </g>
              <path d="M 0 0 L 20 0 L 20 20 L 0 20 Z" fill="blue"/>
              <polygon points="80,80 100,80 100,100 80,100" fill="rgb(255,255,0)"/>
            </svg>
            """
                .trimIndent()
                .encodeToByteArray()

        val factory = SvgDecoder.Factory()
        val dummyContext =
            object : PipelineContext {
                override val diskCache = null
                override val components = crow.image.ComponentRegistry.Empty
            }
        val opts = DecodeOptions(widthPx = 100, heightPx = 100)

        // PNG header is rejected.
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertNull(
            factory.create(
                SourceFetchResult(ByteArrayImageSource(pngBytes), "image/png"),
                opts,
                dummyContext,
            )
        )

        // SVG payload is claimed and rasterized accurately.
        val decoder =
            factory.create(
                SourceFetchResult(ByteArrayImageSource(svg), "image/svg+xml"),
                opts,
                dummyContext,
            )
        assertNotNull(decoder)
        val bmp = decoder.decode().image as Bitmap
        assertEquals(100, bmp.width)
        assertEquals(100, bmp.height)
        assertEquals(Color.RED, bmp.getPixel(50, 50), "Translated <g><circle> center should be red")
        assertEquals(Color.BLUE, bmp.getPixel(10, 10), "Top-left <path> should be blue")
        assertEquals(Color.YELLOW, bmp.getPixel(90, 90), "Bottom-right <polygon> should be yellow")
        assertEquals(Color.GREEN, bmp.getPixel(90, 10), "Background <rect> should be green")
    }

    @Test
    fun anAssetUriLoadsTheFilePackedInTheApk() {
        val app = RuntimeEnvironment.getApplication()
        val loader =
            ImageLoader.Builder(app).diskCache(null).components { add(SvgDecoder.Factory()) }.build()
        val request = ImageRequest(Uri.parse("file:///android_asset/images/square.svg"))
        // Off the main thread, whose looper the loader needs while this waits.
        val loading = CompletableFuture.supplyAsync { runBlocking { loader.execute(request, 8, 8) } }
        val deadline = System.currentTimeMillis() + 5_000L
        while (!loading.isDone && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals(Color.RED, loading.getNow(null)?.getPixel(4, 4))
    }

    @Test
    fun videoFrameDecoderMatchesVideoInputsExtractsFrameAtRequestedMicrosAndReleasesRetriever() =
        runBlocking {
            var seenMicros = -1L
            var seenOption = -1
            var released = false
            var sawDataSource = false
            val expectedFrame = solidBitmap(64, 36, Color.CYAN)

            val fakeRetriever =
                object : MediaMetadataRetriever() {
                    override fun setDataSource(dataSource: MediaDataSource?) {
                        sawDataSource = dataSource != null && dataSource.size > 0
                    }

                    override fun extractMetadata(keyCode: Int): String? =
                        when (keyCode) {
                            METADATA_KEY_VIDEO_WIDTH -> "1280"
                            METADATA_KEY_VIDEO_HEIGHT -> "720"
                            METADATA_KEY_VIDEO_ROTATION -> "0"
                            else -> null
                        }

                    override fun getScaledFrameAtTime(
                        timeUs: Long,
                        option: Int,
                        dstWidth: Int,
                        dstHeight: Int,
                    ): Bitmap {
                        seenMicros = timeUs
                        seenOption = option
                        return expectedFrame
                    }

                    override fun getFrameAtTime(timeUs: Long, option: Int): Bitmap {
                        seenMicros = timeUs
                        seenOption = option
                        return expectedFrame
                    }

                    override fun release() {
                        released = true
                    }
                }

            val factory = VideoFrameDecoder.Factory { fakeRetriever }
            val dummyContext =
                object : PipelineContext {
                    override val diskCache = null
                    override val components = crow.image.ComponentRegistry.Empty
                }

            // PNG bytes without video MIME/extras are ignored.
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0, 0, 0, 0, 0, 0, 0, 0)
            assertNull(
                factory.create(
                    SourceFetchResult(ByteArrayImageSource(pngBytes), "image/png"),
                    DecodeOptions(128, 128),
                    dummyContext,
                )
            )

            // MP4 magic bytes (`....ftypisom`) match automatically and forward extras.
            val mp4Stub =
                byteArrayOf(
                    0,
                    0,
                    0,
                    20,
                    'f'.code.toByte(),
                    't'.code.toByte(),
                    'y'.code.toByte(),
                    'p'.code.toByte(),
                    'i'.code.toByte(),
                    's'.code.toByte(),
                    'o'.code.toByte(),
                    'm'.code.toByte(),
                )
            val extras =
                crow.image.Extras.Builder()
                    .set(VideoFrameDecoder.VIDEO_FRAME_MICROS_KEY, 2_500_000L)
                    .set(
                        VideoFrameDecoder.VIDEO_FRAME_OPTION_KEY,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                    )
                    .build()
            val opts = DecodeOptions(widthPx = 128, heightPx = 128, extras = extras)

            val decoder =
                factory.create(
                    SourceFetchResult(ByteArrayImageSource(mp4Stub), mimeType = null),
                    opts,
                    dummyContext,
                )
            assertNotNull(decoder)
            val result = decoder.decode()
            assertSame(expectedFrame, result.image)
            assertTrue(sawDataSource)
            assertEquals(2_500_000L, seenMicros)
            assertEquals(MediaMetadataRetriever.OPTION_CLOSEST, seenOption)
            assertTrue(released, "MediaMetadataRetriever must always be released")
        }

    @Test
    fun imageAndImageResourceWithTypedRequestCleanUpWithZeroLeaks() {
        val ctx = RuntimeEnvironment.getApplication()
        val svgPayload =
            """
            <svg viewBox="0 0 40 40"><rect x="0" y="0" width="40" height="40" fill="#FF0000"/></svg>
            """
                .trimIndent()
                .encodeToByteArray()

        data class Badge(val id: String)

        val loader =
            ImageLoader.Builder(ctx)
                .diskCache(null)
                .components {
                    add(Mapper<Badge, String> { b, _ -> "badge://${b.id}.svg" })
                    add(Keyer<String> { s, _ -> if (s.startsWith("badge://")) s else null })
                    add(
                        Fetcher.Factory { data, _, _ ->
                            if (data is String && data.startsWith("badge://")) {
                                Fetcher {
                                    SourceFetchResult(
                                        source = ByteArrayImageSource(svgPayload),
                                        mimeType = "image/svg+xml",
                                        dataSource = DataSource.Memory,
                                    )
                                }
                            } else {
                                null
                            }
                        }
                    )
                    add(SvgDecoder.Factory())
                }
                .build()

        val reqSignal =
            signal(
                ImageRequest(Badge("gold")) {
                    transformations(CircleCropTransformation())
                }
            )
        var loadedImage: Bitmap? = null
        var loadedResource: Bitmap? = null
        val app =
            headless(widthDp = 200, heightDp = 200, density = 1f) {
                LocalImageLoader(loader) {
                    val res = imageResource(request = reqSignal.value, widthPx = 40, heightPx = 40)
                    renderEffect({ if (!res.isPending) res.peek() else null }) { bmp, _ ->
                        if (bmp != null) loadedResource = bmp
                    }
                    Image(
                        request = reqSignal.value,
                        contentDescription = "Gold badge",
                        modifier = Modifier.size(40.dp),
                        contentScale = ContentScale.None,
                        crossfade = false,
                        onLoaded = { bmp -> loadedImage = bmp },
                    )
                }
            }
        try {
            // Pump worker + main looper until async decode completes.
            val deadline = System.currentTimeMillis() + 5_000L
            while (
                (loadedImage == null || loadedResource == null) &&
                    System.currentTimeMillis() < deadline
            ) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                app.frame()
                Thread.sleep(10)
            }
            assertNotNull(loadedImage, "Image(request = ...) should deliver transformed SVG bitmap")
            assertNotNull(
                loadedResource,
                "imageResource(request = ...) should deliver transformed SVG bitmap",
            )
            assertSame(
                loadedImage,
                loadedResource,
                "Image and imageResource should coalesce on same ImageKey",
            )
            assertEquals(Color.RED, loadedImage.getPixel(20, 20))
            assertEquals(
                0,
                Color.alpha(loadedImage.getPixel(0, 0)),
                "CircleCrop should clear corners",
            )
        } finally {
            app.close()
            assertEquals(
                0,
                subscriberCount(reqSignal),
                "Signal subscribers must be cleaned up on dispose",
            )
            assertEquals(
                0,
                loader.engine.loadsInFlight,
                "All in-flight loads must be cleaned up on dispose",
            )
            loader.close()
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun legacyImageFetcherRemainsSourceCompatible() {
        val ctx = RuntimeEnvironment.getApplication()
        val pngBytes = encodePng(solidBitmap(24, 24, Color.MAGENTA))
        val loader = ImageLoader.Builder(ctx).diskCache(null).build()
        loader.fetcher = ImageFetcher { source ->
            if (source == "legacy://item") pngBytes else null
        }
        try {
            var decoded: Bitmap? = null
            val handle =
                loader.request(ImageRequest("legacy://item"), 24, 24) { res ->
                    decoded = res.getOrNull()
                }
            val deadline = System.currentTimeMillis() + 5_000L
            while (decoded == null && System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                flush()
                Thread.sleep(10)
            }
            assertNotNull(decoded, "Legacy ImageFetcher bridge must decode returned bytes")
            assertEquals(24, decoded!!.width)
            handle.cancel()
        } finally {
            loader.close()
        }
    }
}
