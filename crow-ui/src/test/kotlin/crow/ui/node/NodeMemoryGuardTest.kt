package crow.ui.node

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RenderNode
import crow.image.ByteArrayImageSource
import crow.image.DecodeOptions
import crow.image.DecodedFetchResult
import crow.image.Extras
import crow.image.Fetcher
import crow.image.ImageLoader
import crow.image.ImageRequest
import crow.image.SourceFetchResult
import crow.runtime.Ui
import crow.signals.Owner
import crow.signals.currentOwner
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.ContentScale
import crow.ui.Image
import crow.ui.LazyColumn
import crow.ui.LazyVerticalGrid
import crow.ui.LocalImageLoader
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.shadow
import crow.ui.sharedElement
import crow.ui.size
import crow.ui.test.headless
import java.io.ByteArrayOutputStream
import java.util.IdentityHashMap
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Deterministic retained-memory regression guards per mounted node type, per lazy item, and for
 * image decode sizing/budget on the headless harness (64-bit HotSpot compressed OOPs).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NodeMemoryGuardTest {
    private val bodyStyle = TextStyle(fontSizeSp = 15f, color = 0xFF1B1B1F.toInt())

    private fun measureExactAllocation(make: () -> Any): Long {
        val sink = ArrayList<Any>(2000)
        repeat(200) { sink.add(make()) }
        sink.clear()
        val before = PerfGuardHelpers.allocatedBytes()
        val n = 1000
        repeat(n) { sink.add(make()) }
        val after = PerfGuardHelpers.allocatedBytes()
        assertEquals(n, sink.size)
        return (after - before) / n
    }

    @Test
    fun walkerMatchesHotSpotShallowSizesAndBounds() {
        val textStyle = TextNodeStyle(14f, Color.BLACK)
        val lnodeActual = measureExactAllocation { LNode(LNode.BOX) }
        val extActual = measureExactAllocation { NodeExt() }
        val textActual = measureExactAllocation { TextNode("hi", textStyle) }
        val imageActual = measureExactAllocation { ImageNode() }

        val lnodeEst = RetainedMemoryWalker.shallowSizeOf(LNode(LNode.BOX)).toLong()
        val extEst = RetainedMemoryWalker.shallowSizeOf(NodeExt()).toLong()
        val textEst = RetainedMemoryWalker.shallowSizeOf(TextNode("hi", textStyle)).toLong()
        val imageEst = RetainedMemoryWalker.shallowSizeOf(ImageNode()).toLong()

        println(
            "SHALLOW_SIZES: LNode actual=$lnodeActual est=$lnodeEst | NodeExt actual=$extActual est=$extEst | TextNode actual=$textActual est=$textEst | ImageNode actual=$imageActual est=$imageEst"
        )
        assertTrue(
            kotlin.math.abs(lnodeActual - lnodeEst) <= 8,
            "LNode shallow mismatch: actual=$lnodeActual est=$lnodeEst",
        )
        assertTrue(
            kotlin.math.abs(extActual - extEst) <= 16,
            "NodeExt shallow mismatch: actual=$extActual est=$extEst",
        )
        assertTrue(
            kotlin.math.abs(textActual - textEst) <= 16,
            "TextNode shallow mismatch: actual=$textActual est=$textEst",
        )
        assertTrue(
            kotlin.math.abs(imageActual - imageEst) <= 16,
            "ImageNode shallow mismatch: actual=$imageActual est=$imageEst",
        )
        // Guard shallow footprints directly against accidental field bloat.
        assertTrue(lnodeActual <= 120, "LNode shallow grew to $lnodeActual B (budget 120 B)")
        assertTrue(extActual <= 48, "NodeExt shallow grew to $extActual B (budget 48 B)")
        assertTrue(textActual <= 176, "TextNode shallow grew to $textActual B (budget 176 B)")
        assertTrue(imageActual <= 176, "ImageNode shallow grew to $imageActual B (budget 176 B)")
    }

    private fun measurePerMountedUnit(
        name: String,
        n: Int = 50,
        ready: (LNode) -> Boolean = { true },
        content: @Ui (index: Int) -> Unit,
    ): RetainedMemoryWalker.Report {
        fun snapshot(count: Int): RetainedMemoryWalker.Report {
            var rootOwner: Owner? = null
            headless(widthDp = 360, heightDp = 640, density = 2f) {
                    rootOwner = currentOwner()
                    Column(Modifier.fillMaxSize()) {
                        for (i in 0 until count) {
                            content(i)
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    // Decodes finish on worker threads: measure only once every image has landed,
                    // or an in-flight request is counted as retained (flaky on a cold JVM).
                    var waits = 0
                    while (!ready(app.root) && waits++ < 500) {
                        Thread.sleep(10)
                        app.settle()
                    }
                    check(ready(app.root)) { "$name never became ready" }
                    return RetainedMemoryWalker.measure(listOf(app.root, rootOwner))
                }
        }
        val r1 = snapshot(1)
        val rN = snapshot(1 + n)
        val diff = RetainedMemoryWalker.diffPerItem(r1, rN, n)
        val top =
            diff.topClasses(12).joinToString(", ") { "${it.className}=${it.bytes}B(x${it.count})" }
        println("MEM_NODE $name: ${diff.totalBytes} B/item (${diff.totalObjects} objs) | $top")
        return diff
    }

    private fun allImagesLoaded(node: LNode): Boolean {
        if (node is ImageNode && node.bitmap == null) return false
        for (i in 0 until node.childCount) if (!allImagesLoaded(node.child(i))) return false
        return true
    }

    private fun assertBudget(name: String, actual: Long, maxBytes: Long) {
        assertTrue(
            actual <= maxBytes,
            "$name retained $actual B/item, exceeding budget $maxBytes B/item",
        )
    }

    @Test
    fun mountedNodeRetainedBytesStayUnderBudget() {
        val sampleBmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        val btnStyle = style {
            background(0xFF6750A4.toInt())
            padding(horizontal = 16.dp, vertical = 10.dp)
            pressed { background(0xFF4F378B.toInt()) }
        }
        val dynamicLabel = signal("Item")
        val names = Array(64) { "Pokemon $it" }

        assertBudget("Box_plain", measurePerMountedUnit("Box_plain") { Box(Modifier.size(48.dp)) }.totalBytes, 132)
        assertBudget(
            "Box_rounded_bg",
            measurePerMountedUnit("Box_rounded_bg") {
                    Box(
                        Modifier.size(48.dp)
                            .background(0xFF336699.toInt(), RoundedCornerShape(14.dp))
                    )
                }
                .totalBytes,
            232,
        )
        assertBudget(
            "Row_plain",
            measurePerMountedUnit("Row_plain") { Row(Modifier.fillMaxWidth()) {} }.totalBytes,
            132,
        )
        assertBudget(
            "Column_plain",
            measurePerMountedUnit("Column_plain") { Column(Modifier.fillMaxWidth()) {} }.totalBytes,
            132,
        )
        assertBudget(
            "Column_spacedBy",
            measurePerMountedUnit("Column_spacedBy") {
                    Column(
                        Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {}
                }
                .totalBytes,
            240,
        )
        assertBudget(
            "Text_static",
            measurePerMountedUnit("Text_static") { i ->
                    Text(names[i % names.size], style = bodyStyle)
                }
                .totalBytes,
            344,
        )
        assertBudget(
            "Text_dynamic",
            measurePerMountedUnit("Text_dynamic") { Text(dynamicLabel.value, style = bodyStyle) }
                .totalBytes,
            380,
        )
        assertBudget(
            "Image_bitmap",
            measurePerMountedUnit("Image_bitmap") { i ->
                    Image(
                        sampleBmp,
                        contentDescription = names[i % names.size],
                        modifier = Modifier.size(120.dp),
                    )
                }
                .totalBytes,
            368,
        )

        val ctx = RuntimeEnvironment.getApplication()
        val sharedLoader =
            ImageLoader.Builder(ctx)
                .diskCache(null)
                .components {
                    add(Fetcher.Factory { _, _, _ -> Fetcher { DecodedFetchResult(sampleBmp) } })
                }
                .build()
        try {
            assertBudget(
                "Image_url_loaded",
                measurePerMountedUnit("Image_url_loaded", ready = ::allImagesLoaded) { i ->
                        LocalImageLoader(sharedLoader) {
                            Image(
                                "https://img.test/$i.png",
                                contentDescription = names[i % names.size],
                                modifier = Modifier.size(120.dp),
                                contentScale = ContentScale.Inside,
                                crossfade = false,
                            )
                        }
                    }
                    .totalBytes,
                560,
            )
        } finally {
            sharedLoader.close()
        }

        assertBudget(
            "Clickable_box",
            measurePerMountedUnit("Clickable_box") { Box(Modifier.size(48.dp).clickable {}) }
                .totalBytes,
            264,
        )
        assertBudget(
            "ButtonBase",
            measurePerMountedUnit("ButtonBase") { i ->
                    ButtonBase(onClick = {}, style = btnStyle) {
                        Text(names[i % names.size], style = bodyStyle)
                    }
                }
                .totalBytes,
            1520,
        )
    }

    @Test
    fun textNodeReleasesCharArrayAfterHardwareDraw() {
        val sampleText = "Pikachu evolves from Pichu"
        headless(widthDp = 360, heightDp = 200, density = 2f) {
                Text(sampleText, style = bodyStyle, maxLines = 1)
            }
            .use { app ->
                app.settle()
                val textNode = findFirst(app.root, TextNode::class.java)
                assertNotNull(textNode, "Expected mounted TextNode")
                val rn = RenderNode("text-hw")
                rn.setPosition(0, 0, 720, 400)
                val hwCanvas = rn.beginRecording()
                textNode.draw(hwCanvas, 0f, 0f)
                rn.endRecording()
                rn.discardDisplayList()
                val excluded = IdentityHashMap<Any, Boolean>()
                textNode.parent?.let { excluded[it] = true }
                val report = RetainedMemoryWalker.measure(listOf(textNode), excluded)
                val charArrayBytes = report.byClass["char[]"]?.bytes ?: 0L
                val measuredBytes = report.byClass["android.graphics.text.MeasuredText"]?.bytes ?: 0L
                println(
                    "MEM_TEXT_HW: total=${report.totalBytes}B char[]=${charArrayBytes}B MeasuredText=${measuredBytes}B"
                )
                assertEquals(
                    0L,
                    charArrayBytes,
                    "TextNode should not retain a CharArray copy after hardware draw",
                )
                assertEquals(
                    0L,
                    measuredBytes,
                    "TextNode should release MeasuredText after hardware draw",
                )
            }
    }

    @Test
    fun lazyColumnAndGridRetainedBytesStayUnderBudget() {
        // 1. Keyed LazyColumn (200 items, 2-viewport scroll populates top & bottom retain windows).
        run {
            val items = List(200) { "Row #$it" }
            var rootOwner: Owner? = null
            headless(widthDp = 360, heightDp = 640, density = 2f) {
                    rootOwner = currentOwner()
                    LazyColumn(items = items, key = { it }, modifier = Modifier.fillMaxSize()) {
                        label ->
                        Box(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 16.dp)) {
                            Text(label, style = bodyStyle)
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    val lazyNode = findFirst(app.root, LazyListNode::class.java)
                    assertNotNull(lazyNode)
                    app.drag(180f, 560f, 180f, 100f, steps = 10)
                    app.drag(180f, 560f, 180f, 100f, steps = 10)
                    app.settle()
                    val mountedAfter = lazyNode.nodes.size
                    val report = RetainedMemoryWalker.measure(listOf(app.root, rootOwner))
                    val perMounted = report.totalBytes / mountedAfter.coerceAtLeast(1)
                    val contextOwners = report.byClass["ContextOwner"]?.count ?: 0
                    println(
                        "MEM_LAZY_COLUMN_KEYED: mounted=$mountedAfter total=${report.totalBytes}B (~${perMounted}B/mounted) ContextOwner=x$contextOwners"
                    )
                    assertTrue(mountedAfter in 12..20, "Unexpected mounted window: $mountedAfter")
                    assertBudget("LazyColumn_keyed_total", report.totalBytes, 43_500)
                    assertBudget("LazyColumn_keyed_per_item", perMounted, 2_720)
                    assertTrue(
                        contextOwners <= 8 && contextOwners < mountedAfter,
                        "Expected hoisted LocalLazyItemInserted (<=8 ContextOwners, <$mountedAfter mounted), got $contextOwners",
                    )
                }
        }

        // 2. Index-keyed LazyColumn (key == null): zero indexByKey HashMap overhead.
        run {
            val items = List(200) { "Row #$it" }
            var rootOwner: Owner? = null
            headless(widthDp = 360, heightDp = 640, density = 2f) {
                    rootOwner = currentOwner()
                    LazyColumn(items = items, modifier = Modifier.fillMaxSize()) { label ->
                        Box(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 16.dp)) {
                            Text(label, style = bodyStyle)
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    val lazyNode = findFirst(app.root, LazyListNode::class.java)
                    assertNotNull(lazyNode)
                    app.drag(180f, 560f, 180f, 100f, steps = 10)
                    app.drag(180f, 560f, 180f, 100f, steps = 10)
                    app.settle()
                    val mountedAfter = lazyNode.nodes.size
                    val report = RetainedMemoryWalker.measure(listOf(app.root, rootOwner))
                    val perMounted = report.totalBytes / mountedAfter.coerceAtLeast(1)
                    println(
                        "MEM_LAZY_COLUMN_INDEX: mounted=$mountedAfter total=${report.totalBytes}B (~${perMounted}B/mounted)"
                    )
                    assertBudget("LazyColumn_index_total", report.totalBytes, 31_000)
                    assertBudget("LazyColumn_index_per_item", perMounted, 1_950)
                }
        }

        // 3. Pokédex-like LazyVerticalGrid (2 columns, elevated cards, images, sharedElement).
        val sampleBmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        val ctx = RuntimeEnvironment.getApplication()
        val loader =
            ImageLoader.Builder(ctx)
                .diskCache(null)
                .components {
                    add(Fetcher.Factory { _, _, _ -> Fetcher { DecodedFetchResult(sampleBmp) } })
                }
                .build()
        try {
            val items = List(200) { id -> id + 1 }
            var rootOwner: Owner? = null
            headless(widthDp = 393, heightDp = 873, density = 2.75f) {
                    rootOwner = currentOwner()
                    LocalImageLoader(loader) {
                        LazyVerticalGrid(
                            items = items,
                            columns = 2,
                            key = { it },
                            modifier = Modifier.fillMaxSize().padding(all = 12.dp),
                            horizontalSpacing = 12.dp,
                            verticalSpacing = 12.dp,
                        ) { id ->
                            var paletteColor by signal<Int?>(null)
                            Column(
                                Modifier.fillMaxWidth()
                                    .shadow(4.dp, RoundedCornerShape(14.dp))
                                    .background(
                                        paletteColor ?: 0xFFF4EBF4.toInt(),
                                        RoundedCornerShape(14.dp),
                                    )
                                    .clickable {}
                            ) {
                                Box(
                                    Modifier.fillMaxWidth().padding(top = 20.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Image(
                                        "https://img.test/$id.png",
                                        contentDescription = "pokemon-$id",
                                        modifier =
                                            Modifier.size(120.dp).sharedElement("artwork-$id"),
                                        contentScale = ContentScale.Inside,
                                        allowHardware = false,
                                        crossfade = false,
                                        onLoaded = { paletteColor = 0xFF88CC88.toInt() },
                                    )
                                }
                                Text(
                                    "pokemon-$id",
                                    style =
                                        TextStyle(
                                            fontSizeSp = 16f,
                                            color = 0xFF000000.toInt(),
                                            textAlign = TextAlign.Center,
                                        ),
                                    modifier = Modifier.fillMaxWidth().padding(all = 12.dp),
                                )
                            }
                        }
                    }
                }
                .use { app ->
                    repeat(5) {
                        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                        app.frame()
                    }
                    val gridNode = findFirst(app.root, LazyGridNode::class.java)
                    assertNotNull(gridNode)
                    repeat(3) {
                        app.drag(200f, 750f, 200f, 150f, steps = 10)
                        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                        app.frame()
                    }
                    app.settle()
                    var waits = 0
                    while (!allImagesLoaded(app.root) && waits++ < 500) {
                        Thread.sleep(10)
                        app.settle()
                    }
                    check(allImagesLoaded(app.root)) { "grid images never loaded" }
                    val mountedAfter = gridNode.nodes.size
                    val report = RetainedMemoryWalker.measure(listOf(app.root, rootOwner))
                    val perMounted = report.totalBytes / mountedAfter.coerceAtLeast(1)
                    println(
                        "MEM_LAZY_GRID_POKEDEX: mounted=$mountedAfter total=${report.totalBytes}B (~${perMounted}B/cell)"
                    )
                    assertTrue(mountedAfter in 10..18, "Unexpected grid mounted window: $mountedAfter")
                    assertBudget("LazyGrid_pokedex_total", report.totalBytes, 58_000)
                    assertBudget("LazyGrid_pokedex_per_cell", perMounted, 4_150)
                }
        } finally {
            loader.close()
        }
    }

    @Test
    fun lazyEvictionDiscardsLayersAndSkipsRedundantWrapper() {
        val items = List(100) { it }
        headless(widthDp = 360, heightDp = 640, density = 2f) {
                LazyVerticalGrid(
                    items = items,
                    columns = 2,
                    key = { it },
                    modifier = Modifier.fillMaxSize(),
                ) { id ->
                    Column(
                        Modifier.fillMaxWidth()
                            .height(140.dp)
                            .shadow(4.dp, RoundedCornerShape(12.dp))
                            .background(0xFFEFEFEF.toInt(), RoundedCornerShape(12.dp))
                    ) {
                        Text("Card $id", style = bodyStyle)
                    }
                }
            }
            .use { app ->
                app.settle()
                val gridNode = findFirst(app.root, LazyGridNode::class.java)
                assertNotNull(gridNode)
                val firstWrapper = gridNode.nodes[0]
                assertNotNull(firstWrapper, "Expected item 0 wrapper to be mounted")
                val firstCard = firstWrapper.child(0)
                // Draw on a hardware RecordingCanvas so RenderNodes are allocated.
                val rootRn = RenderNode("grid-hw")
                rootRn.setPosition(0, 0, 720, 1280)
                val hwCanvas = rootRn.beginRecording()
                app.root.draw(hwCanvas, 0f, 0f)
                rootRn.endRecording()
                rootRn.discardDisplayList()

                assertNull(
                    firstWrapper.extOrNull?.layer,
                    "Bare lazyItemWrapper should not allocate a redundant RenderNode when its sole child already owns a hardware layer",
                )
                assertNotNull(
                    firstCard.extOrNull?.layer,
                    "Elevated card child should own a RenderNode after hardware draw",
                )

                // Scroll far enough down that item 0 is evicted from the retain window.
                repeat(6) { app.drag(180f, 560f, 180f, 80f, steps = 8) }
                app.settle()
                assertNull(gridNode.nodes[0], "Expected item 0 to be evicted after scrolling")
                assertNull(
                    firstCard.extOrNull?.layer,
                    "Evicted lazy item should discard and clear its RenderNode immediately",
                )
            }
    }

    @Test
    fun imageDecodeSizeConfigAndMemoryBudgetGuard() {
        val ctx = RuntimeEnvironment.getApplication()
        // 1. Default memory budget is screen-proportional and strictly capped (<= 20 MB normal, <= 8 MB low-RAM).
        val dm = ctx.resources.displayMetrics
        val savedW = dm.widthPixels
        val savedH = dm.heightPixels
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val shadowAm = Shadows.shadowOf(am)
        try {
            dm.widthPixels = 1080
            dm.heightPixels = 2400
            shadowAm.setIsLowRamDevice(false)
            val normalBudget = ImageLoader.memoryBudget(ctx)
            val expectedScreenBudget = (1080L * 2400L * 4L * 3L) / 2L // 1.5 screens = ~15.5 MB
            assertTrue(
                normalBudget in (4L * 1024 * 1024)..(20L * 1024 * 1024),
                "Normal memoryBudget out of bounds: $normalBudget",
            )
            assertTrue(
                normalBudget <= expectedScreenBudget,
                "Normal memoryBudget ($normalBudget) should not exceed 1.5x screen ARGB_8888 ($expectedScreenBudget)",
            )

            // Large 4K display still respects the 20 MB hard cap.
            dm.widthPixels = 2160
            dm.heightPixels = 3840
            assertTrue(
                ImageLoader.memoryBudget(ctx) <= 20L * 1024 * 1024,
                "4K display memoryBudget exceeded 20 MB cap",
            )

            // Low-RAM device respects the 8 MB cap.
            shadowAm.setIsLowRamDevice(true)
            assertTrue(
                ImageLoader.memoryBudget(ctx) <= 8L * 1024 * 1024,
                "Low-RAM memoryBudget exceeded 8 MB cap",
            )
        } finally {
            dm.widthPixels = savedW
            dm.heightPixels = savedH
            shadowAm.setIsLowRamDevice(false)
        }

        // 2. Decode bounds on the 32 px grid (animated boxes reuse the cached decode) and
        // fit-vs-cover decode targets.
        val loader = ImageLoader.Builder(ctx).diskCache(null).build()
        try {
            val coverKey = loader.keyFor(ImageRequest("https://img.test/1.png"), 330, 330)
            assertEquals(352, coverKey.width, "ImageKey width should round up to the 32 px grid")
            assertEquals(352, coverKey.height, "ImageKey height should round up to the 32 px grid")
            assertEquals(coverKey, loader.keyFor(ImageRequest("https://img.test/1.png"), 340, 323))

            val fitReq =
                loader.normalizeRequest("https://img.test/1.png", allowHardware = false, fitDecode = true)
            val fitKey = loader.keyFor(fitReq, 330, 330)
            assertTrue(
                fitKey.variantKey.contains("fit"),
                "Fit decode request should isolate its cache variant key: ${fitKey.variantKey}",
            )

            // 1000x500 source into 300x300 box: fit decodes to 300x150 (not cover's 600x300).
            assertEquals(300 to 150, ImageLoader.targetSize(1000, 500, 300, 300, fitDecode = true))
            assertEquals(600 to 300, ImageLoader.targetSize(1000, 500, 300, 300, fitDecode = false))
            // Small source is never upscaled.
            assertEquals(100 to 80, ImageLoader.targetSize(100, 80, 300, 300, fitDecode = true))
        } finally {
            loader.close()
        }

        // 3. End-to-end platform decoder downscales to target fit size with ARGB_8888 config.
        val srcBmp = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888)
        srcBmp.eraseColor(Color.RED)
        val pngBytes =
            ByteArrayOutputStream().use { out ->
                srcBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        val decodeLoader = ImageLoader.Builder(ctx).diskCache(null).build()
        try {
            val opts =
                DecodeOptions(
                    widthPx = 300,
                    heightPx = 300,
                    allowHardware = false,
                    extras = Extras.Empty.newBuilder().set(ImageLoader.FIT_DECODE_KEY, true).build(),
                )
            val decoder =
                decodeLoader.components.newDecoder(
                    SourceFetchResult(ByteArrayImageSource(pngBytes), mimeType = "image/png"),
                    opts,
                    decodeLoader,
                )
            assertNotNull(decoder, "Expected built-in platform bitmap decoder")
            val decoded = runBlocking { decoder.first.decode().image as Bitmap }
            assertTrue(
                decoded.width <= 300 && decoded.height <= 150,
                "Expected fit-downscaled bitmap <= 300x150, got ${decoded.width}x${decoded.height}",
            )
            assertEquals(
                Bitmap.Config.ARGB_8888,
                decoded.config,
                "Expected ARGB_8888 bitmap config",
            )
        } finally {
            decodeLoader.close()
        }
    }

    private fun <T : LNode> findFirst(node: LNode, cls: Class<T>): T? {
        if (cls.isInstance(node)) return cls.cast(node)
        for (i in 0 until node.childCount) {
            findFirst(node.child(i), cls)?.let { return it }
        }
        return null
    }
}
