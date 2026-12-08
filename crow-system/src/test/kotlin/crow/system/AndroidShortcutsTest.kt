package crow.system

import android.app.Activity
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Looper
import crow.router.Route
import crow.runtime.EXTRA_SHORTCUT_ID
import crow.runtime.MemoryPressure
import crow.runtime.TestProcessHost
import crow.runtime.reportShortcutUsed
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.ui.node.CrowApplication
import crow.ui.vectorSymbol
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowShortcutManager
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class AndroidShortcutsTest {

    class TestShortcutsApp : CrowApplication()

    class ForegroundProbeActivity : Activity()

    private data class ChatRoute(val id: Long) : Route {
        override val url: String = "/chats/$id?from=shortcut"
    }

    @After
    fun tearDown() {
        SystemLog.sink = null
    }

    private fun samplePngBytes(color: Int, width: Int = 64, height: Int = 32): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun processHostResolvesAndroidShortcutsAndEnforcesBudgetAndOrdering() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        val shadowSm = shadowOf(sm)
        shadowSm.setMaxShortcutCountPerActivity(4)
        shadowSm.setManifestShortcuts(
            listOf(
                ShortcutInfo.Builder(app, "static_glass")
                    .setShortLabel("Glass")
                    .setIntent(Intent(Intent.ACTION_VIEW, Uri.parse("crow://showcase/glass")))
                    .build()
            )
        )

        val shortcuts = app.processHost.shortcuts
        assertTrue(shortcuts is AndroidShortcuts, "Expected AndroidShortcuts on CrowApplication")
        assertEquals(3, shortcuts.maxDynamicCount)

        val applied =
            shortcuts.setDynamic(
                listOf(
                    Shortcut(
                        id = "third",
                        shortLabel = "Third",
                        target = ShortcutTarget.Uri("crow://third"),
                        rank = 10,
                    ),
                    Shortcut(
                        id = "first",
                        shortLabel = "First",
                        target = ShortcutTarget.Route(ChatRoute(42L)),
                        longLabel = "Open Chat 42",
                        disabledMessage = "Chat gone",
                        icon = ShortcutIcon.Monogram("ch", backgroundColor = Color.BLUE),
                        rank = 1,
                    ),
                    Shortcut(
                        id = "second",
                        shortLabel = "Second",
                        target = ShortcutTarget.Uri("crow://second"),
                        icon = ShortcutIcon.Resource(android.R.drawable.ic_menu_add),
                        rank = 1,
                    ),
                    Shortcut(
                        id = "dropped",
                        shortLabel = "Dropped",
                        target = ShortcutTarget.Uri("crow://dropped"),
                        rank = 99,
                    ),
                )
            )
        assertTrue(applied)
        (shortcuts as AndroidShortcuts).awaitPendingPublish()

        val published = sm.dynamicShortcuts.sortedBy { it.rank }
        assertEquals(listOf("first", "second", "third"), published.map { it.id })
        assertEquals(listOf(0, 1, 2), published.map { it.rank })

        val firstInfo = published[0]
        assertEquals("First", firstInfo.shortLabel?.toString())
        assertEquals("Open Chat 42", firstInfo.longLabel?.toString())
        assertEquals("Chat gone", firstInfo.disabledMessage?.toString())
        assertNotNull(
            ReflectionHelpers.callInstanceMethod<Icon?>(firstInfo, "getIcon"),
            "Published dynamic shortcut must carry its rasterized icon",
        )
        assertNotNull(
            ReflectionHelpers.callInstanceMethod<Icon?>(published[1], "getIcon"),
            "Published resource shortcut must carry its icon",
        )
        assertEquals(Intent.ACTION_VIEW, firstInfo.intent?.action)
        assertEquals("crow-shortcut://chats/42?from=shortcut", firstInfo.intent?.dataString)
        assertEquals("first", firstInfo.intent?.getStringExtra(EXTRA_SHORTCUT_ID))
        assertEquals(app.packageName, firstInfo.intent?.`package` ?: firstInfo.intent?.component?.packageName)
        assertTrue(
            ((firstInfo.intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0,
            "Dynamic shortcut intent should include FLAG_ACTIVITY_SINGLE_TOP",
        )

        // Remove one, then remove all.
        shortcuts.remove(listOf("second"))
        shortcuts.awaitPendingPublish()
        assertEquals(listOf("first", "third"), sm.dynamicShortcuts.sortedBy { it.rank }.map { it.id })
        shortcuts.removeAll()
        shortcuts.awaitPendingPublish()
        assertTrue(sm.dynamicShortcuts.isEmpty())
        ShadowLooper.idleMainLooper()
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun reportUsedAndProcessHostHookRecordUsageInShortcutManager() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        val shadowSm = shadowOf(sm)
        val shortcuts = app.processHost.shortcuts

        shortcuts.reportUsed("chat:1")
        assertTrue(app.processHost.reportShortcutUsed("chat:2"))

        assertEquals(listOf("chat:1", "chat:2"), shadowSm.reportedShortcutsUsed)
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun requestPinUpdatesPinnedIdsReactivelyHandlesAlreadyPinnedAndDisables() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        val shadowSm = shadowOf(sm)
        val shortcuts = app.processHost.shortcuts

        val pinnedHistory = ArrayList<Set<String>>()
        runWithOwner(app.processHost.owner) {
            effect({ shortcuts.pinnedIds.value }) { ids, _ -> pinnedHistory += ids }
        }
        flush()
        assertEquals(listOf(emptySet()), pinnedHistory)

        val target =
            Shortcut(
                id = "pin_1",
                shortLabel = "Pinned",
                target = ShortcutTarget.Uri("crow://pinned/1"),
                icon = ShortcutIcon.Monogram("P1", backgroundColor = Color.MAGENTA),
            )

        // Unsupported launcher -> ShortcutPinResult.Unsupported.
        shadowSm.setIsRequestPinShortcutSupported(false)
        assertFalse(shortcuts.isPinSupported)
        assertEquals(ShortcutPinResult.Unsupported, shortcuts.requestPin(target))

        // Supported launcher -> Requested; ShadowShortcutManager adds to pinnedShortcuts and fires
        // IntentSender callback broadcast so pinnedIds refreshes reactively.
        shadowSm.setIsRequestPinShortcutSupported(true)
        assertTrue(shortcuts.isPinSupported)
        assertEquals(ShortcutPinResult.Requested, shortcuts.requestPin(target))
        ShadowLooper.idleMainLooper()
        flush()

        assertTrue("pin_1" in sm.pinnedShortcuts.map { it.id })
        assertEquals(setOf("pin_1"), shortcuts.pinnedIds.peek())
        assertEquals(listOf(emptySet(), setOf("pin_1")), pinnedHistory)

        // Second requestPin for an already-pinned id returns AlreadyPinned.
        assertEquals(ShortcutPinResult.AlreadyPinned, shortcuts.requestPin(target))

        // Disable moves the pinned shortcut from activePinnedShortcuts into disabledPinnedShortcuts
        // in Robolectric's ShadowShortcutManager.
        shortcuts.disable(listOf("pin_1"), "No longer available")
        (shortcuts as AndroidShortcuts).awaitPendingPublish()
        val activePinned =
            ReflectionHelpers.getStaticField<Map<String, ShortcutInfo>>(
                ShadowShortcutManager::class.java,
                "activePinnedShortcuts",
            )
        val disabledPinned =
            ReflectionHelpers.getStaticField<Map<String, ShortcutInfo>>(
                ShadowShortcutManager::class.java,
                "disabledPinnedShortcuts",
            )
        assertFalse("pin_1" in activePinned, "Disabled pinned shortcut must leave activePinnedShortcuts")
        assertTrue("pin_1" in disabledPinned, "Disabled pinned shortcut must enter disabledPinnedShortcuts")
        ShadowLooper.idleMainLooper()
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun rateLimitingDefersDynamicSyncUntilProcessReturnsToForeground() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        shadowOf(sm).setMaxShortcutCountPerActivity(5)

        var simulatedRateLimited = true
        val androidShortcuts =
            AndroidShortcuts(
                process = app.processHost,
                context = app,
                isRateLimiting = { simulatedRateLimited },
            )
        try {
            // While backgrounded and rate-limited, setDynamic defers and returns false.
            assertFalse(app.processHost.isForeground.peek())
            assertFalse(
                androidShortcuts.setDynamic(
                    listOf(
                        Shortcut("s1", "One", ShortcutTarget.Uri("crow://1")),
                        Shortcut("s2", "Two", ShortcutTarget.Uri("crow://2")),
                    )
                )
            )
            assertTrue(sm.dynamicShortcuts.isEmpty())

            // Removing s1 while deferred must filter it before foreground flush.
            androidShortcuts.remove(listOf("s1"))

            // Returning to foreground lifts rate limit and flushes the remaining deferred list.
            simulatedRateLimited = false
            val actCtrl = Robolectric.buildActivity(ForegroundProbeActivity::class.java).setup()
            assertTrue(app.processHost.isForeground.peek())
            androidShortcuts.awaitPendingPublish()
            assertEquals(listOf("s2"), sm.dynamicShortcuts.map { it.id })
            actCtrl.pause().stop().destroy()
        } finally {
            androidShortcuts.close()
        }
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun shortcutIconsBuildAdaptiveBitmapsAndResourceIconsCleanly() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp

        // 1. Resource icon.
        val resIcon =
            AndroidShortcuts.buildShortcutIcon(
                app,
                ShortcutIcon.Resource(android.R.drawable.ic_menu_search),
            )
        assertNotNull(resIcon)
        if (Build.VERSION.SDK_INT >= 28) {
            assertEquals(Icon.TYPE_RESOURCE, resIcon.type)
        }

        // 2. Monogram bitmap dimensions, background fill, and 2-char formatting.
        assertEquals("DS", AndroidShortcuts.formatMonogramText("  ds  "))
        assertEquals("AL", AndroidShortcuts.formatMonogramText("Alice"))
        assertEquals("H", AndroidShortcuts.formatMonogramText("h"))
        val monoBmp =
            AndroidShortcuts.renderMonogramBitmap(
                ShortcutIcon.Monogram("DS", backgroundColor = 0xFF4F46E5.toInt())
            )
        assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, monoBmp.width)
        assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, monoBmp.height)
        assertEquals(0xFF4F46E5.toInt(), monoBmp.getPixel(0, 0))
        monoBmp.recycle()

        val monoIcon =
            AndroidShortcuts.buildShortcutIcon(
                app,
                ShortcutIcon.Monogram("DS", backgroundColor = 0xFF4F46E5.toInt()),
            )
        assertNotNull(monoIcon)
        if (Build.VERSION.SDK_INT >= 28) {
            assertEquals(Icon.TYPE_ADAPTIVE_BITMAP, monoIcon.type)
        }

        // 3. AdaptiveImage bytes & AdaptiveFile path.
        val png = samplePngBytes(Color.GREEN)
        val imgIcon = AndroidShortcuts.buildShortcutIcon(app, ShortcutIcon.AdaptiveImage(png))
        assertNotNull(imgIcon)
        if (Build.VERSION.SDK_INT >= 28) {
            assertEquals(Icon.TYPE_ADAPTIVE_BITMAP, imgIcon.type)
        }

        val tmpFile = File.createTempFile("crow-shortcut-icon", ".png", app.cacheDir)
        try {
            tmpFile.writeBytes(png)
            val fileIcon =
                AndroidShortcuts.buildShortcutIcon(app, ShortcutIcon.AdaptiveFile(tmpFile.path))
            assertNotNull(fileIcon)
            if (Build.VERSION.SDK_INT >= 28) {
                assertEquals(Icon.TYPE_ADAPTIVE_BITMAP, fileIcon.type)
            }
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun adaptiveImageAndFileDownsampleCenterCropAndHandleCorruptInputs() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp

        assertEquals(1, AndroidShortcuts.computeInSampleSize(100, 100))
        assertEquals(1, AndroidShortcuts.computeInSampleSize(431, 1000))
        assertEquals(2, AndroidShortcuts.computeInSampleSize(1024, 512))
        assertEquals(8, AndroidShortcuts.computeInSampleSize(2048, 2048))
        assertEquals(1, AndroidShortcuts.computeInSampleSize(0, 0))

        // 1024x512 image: red outer strips (x < 256 or x >= 768), green 512x512 center square.
        val wide = Bitmap.createBitmap(1024, 512, Bitmap.Config.ARGB_8888)
        wide.eraseColor(Color.RED)
        val canvas = android.graphics.Canvas(wide)
        val greenPaint = android.graphics.Paint().apply { color = Color.GREEN }
        canvas.drawRect(256f, 0f, 768f, 512f, greenPaint)
        val out = ByteArrayOutputStream()
        wide.compress(Bitmap.CompressFormat.PNG, 100, out)
        wide.recycle()
        val widePng = out.toByteArray()

        val croppedBytes = AndroidShortcuts.decodeAdaptiveBitmapFromBytes(widePng)
        assertNotNull(croppedBytes)
        assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, croppedBytes.width)
        assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, croppedBytes.height)
        assertEquals(Color.GREEN, croppedBytes.getPixel(0, 0))
        assertEquals(Color.GREEN, croppedBytes.getPixel(108, 108))
        assertEquals(Color.GREEN, croppedBytes.getPixel(215, 215))
        croppedBytes.recycle()

        val tmpFile = File.createTempFile("crow-shortcut-wide", ".png", app.cacheDir)
        try {
            tmpFile.writeBytes(widePng)
            val croppedFile = AndroidShortcuts.decodeAdaptiveBitmapFromFile(tmpFile.path)
            assertNotNull(croppedFile)
            assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, croppedFile.width)
            assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, croppedFile.height)
            assertEquals(Color.GREEN, croppedFile.getPixel(0, 0))
            assertEquals(Color.GREEN, croppedFile.getPixel(108, 108))
            croppedFile.recycle()
        } finally {
            tmpFile.delete()
        }

        // Corrupt bytes & missing file log warnings and return null cleanly.
        val warnings = ArrayList<String>()
        SystemLog.sink = { _, _, msg, _ -> warnings += msg }
        assertNull(
            AndroidShortcuts.buildShortcutIcon(
                app,
                ShortcutIcon.AdaptiveImage(byteArrayOf(1, 2, 3, 4)),
            )
        )
        assertNull(
            AndroidShortcuts.buildShortcutIcon(
                app,
                ShortcutIcon.AdaptiveFile(File(app.cacheDir, "does-not-exist.png").path),
            )
        )
        assertTrue(warnings.size >= 2, "Expected warnings for corrupt bytes and missing file")
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun closeStopsFurtherPinRequests() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        shadowOf(app.getSystemService(ShortcutManager::class.java))
            .setIsRequestPinShortcutSupported(true)
        val androidShortcuts = AndroidShortcuts(app.processHost, app)
        androidShortcuts.close()
        assertEquals(
            ShortcutPinResult.Unsupported,
            androidShortcuts.requestPin(
                Shortcut("after_close", "Closed", ShortcutTarget.Uri("crow://closed"))
            ),
        )
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun monogramAdaptiveBitmapFills108DpBleedAndCentersInside72DpSafeZone() {
        val bg = 0xFF4F46E5.toInt()
        val fg = 0xFFFFFFFF.toInt()
        for (raw in listOf("DS", "A", "WW")) {
            val bmp =
                AndroidShortcuts.renderMonogramBitmap(
                    ShortcutIcon.Monogram(raw, backgroundColor = bg, textColor = fg)
                )
            try {
                val size = bmp.width
                assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, size)
                assertEquals(size, bmp.height)
                assertEquals(Bitmap.Config.ARGB_8888, bmp.config)

                // Full 108 dp bleed on all edges.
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
                    assertEquals(bg, bmp.getPixel(x, y), "Monogram '$raw' bleed ($x,$y)")
                }

                val cx = size / 2.0
                val cy = size / 2.0
                val safeRadius = size / 3.0
                val bleedPx = size / 6
                var count = 0
                var sumX = 0.0
                var sumY = 0.0
                var maxR2 = 0.0
                var minX = size
                var maxX = -1
                var minY = size
                var maxY = -1
                for (y in 0 until size) {
                    for (x in 0 until size) {
                        if (bmp.getPixel(x, y) != bg) {
                            count++
                            sumX += x
                            sumY += y
                            if (x < minX) minX = x
                            if (x > maxX) maxX = x
                            if (y < minY) minY = y
                            if (y > maxY) maxY = y
                            val dx = (x + 0.5) - cx
                            val dy = (y + 0.5) - cy
                            val r2 = dx * dx + dy * dy
                            if (r2 > maxR2) maxR2 = r2
                        }
                    }
                }
                assertTrue(count > 40, "Monogram '$raw' must render visible glyph pixels")
                assertTrue(
                    minX >= bleedPx && maxX < size - bleedPx && minY >= bleedPx && maxY < size - bleedPx,
                    "Monogram '$raw' pixels [$minX..$maxX, $minY..$maxY] must stay inside safe-zone box",
                )
                assertTrue(
                    maxR2 <= safeRadius * safeRadius,
                    "Monogram '$raw' must fit inside 72 dp safe-zone circle (maxR=${sqrt(maxR2)} > $safeRadius)",
                )
                val centroidX = sumX / count
                val centroidY = sumY / count
                assertTrue(
                    abs(centroidX - cx) <= 10.0 && abs(centroidY - cy) <= 10.0,
                    "Monogram '$raw' centroid ($centroidX, $centroidY) must sit near ($cx, $cy)",
                )
            } finally {
                bmp.recycle()
            }
        }
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun setDynamicRasterizesOffMainThreadCachesRepeatedSyncsAndInvalidatesUpdatedFiles() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        val shadowSm = shadowOf(sm)
        shadowSm.setMaxShortcutCountPerActivity(6)
        shadowSm.setIsRequestPinShortcutSupported(true)

        val rasterThread = AtomicReference<Thread?>()
        val rasterCalls = AtomicInteger(0)
        val pngA = samplePngBytes(Color.CYAN, 64, 64)
        val pngB = samplePngBytes(Color.YELLOW, 64, 64)
        val avatarFile = File.createTempFile("crow-shortcut-cache", ".png", app.cacheDir)
        avatarFile.writeBytes(pngA)

        TestProcessHost().use { process ->
            val androidShortcuts =
                AndroidShortcuts(
                    process = process,
                    context = app,
                    maxCacheEntries = 8,
                    iconRasterizer = { ctx, icon, sizePx ->
                        rasterThread.set(Thread.currentThread())
                        rasterCalls.incrementAndGet()
                        AndroidShortcuts.buildShortcutIcon(ctx, icon, sizePx)
                    },
                )
            try {
                val shortcutsList =
                    listOf(
                        Shortcut(
                            id = "mono",
                            shortLabel = "Mono",
                            target = ShortcutTarget.Uri("crow://mono"),
                            icon = ShortcutIcon.Monogram("DS", Color.BLUE),
                        ),
                        Shortcut(
                            id = "img",
                            shortLabel = "Img",
                            target = ShortcutTarget.Uri("crow://img"),
                            icon = ShortcutIcon.AdaptiveImage(pngA.copyOf()),
                        ),
                        Shortcut(
                            id = "file",
                            shortLabel = "File",
                            target = ShortcutTarget.Uri("crow://file"),
                            icon = ShortcutIcon.AdaptiveFile(avatarFile.path),
                        ),
                    )

                assertTrue(androidShortcuts.setDynamic(shortcutsList))
                androidShortcuts.awaitPendingPublish()

                val worker = assertNotNull(rasterThread.get())
                assertNotEquals(
                    Looper.getMainLooper().thread,
                    worker,
                    "Shortcut icon rasterization must run off the main thread",
                )
                assertEquals(3, rasterCalls.get())
                assertEquals(3, androidShortcuts.iconCache.size)

                // Repeated sync with fresh AdaptiveImage byte array copy hits cache: zero re-decodes.
                val secondList =
                    listOf(
                        shortcutsList[0],
                        shortcutsList[1].copy(icon = ShortcutIcon.AdaptiveImage(pngA.copyOf())),
                        shortcutsList[2],
                    )
                assertTrue(androidShortcuts.setDynamic(secondList))
                androidShortcuts.awaitPendingPublish()
                assertEquals(3, rasterCalls.get(), "Repeated sync must not re-decode cached icons")
                assertEquals(3L, androidShortcuts.iconCache.hitCount)

                // requestPin for an already-cached shortcut also reuses the LRU cache.
                assertEquals(ShortcutPinResult.Requested, androidShortcuts.requestPin(shortcutsList[0]))
                assertEquals(3, rasterCalls.get(), "requestPin must reuse cached icon")

                // Updating the file on disk (different content + mtime) invalidates cache and re-decodes.
                avatarFile.writeBytes(pngB)
                avatarFile.setLastModified(avatarFile.lastModified() + 5_000L)
                assertTrue(androidShortcuts.setDynamic(secondList))
                androidShortcuts.awaitPendingPublish()
                assertEquals(4, rasterCalls.get(), "Modified AdaptiveFile must re-decode")

                // Memory pressure trims / clears cache.
                process.trimMemory(MemoryPressure.Moderate)
                assertTrue(androidShortcuts.iconCache.size <= 4)
                process.trimMemory(MemoryPressure.Critical)
                assertEquals(0, androidShortcuts.iconCache.size)
            } finally {
                androidShortcuts.close()
                avatarFile.delete()
            }
        }
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun supersededSetDynamicNeverOverwritesNewerListOrRemovals() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        shadowOf(sm).setMaxShortcutCountPerActivity(5)

        val executor = Executors.newFixedThreadPool(2)
        val slowEntered = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)

        TestProcessHost().use { process ->
            val androidShortcuts =
                AndroidShortcuts(
                    process = process,
                    context = app,
                    workDispatcher = executor.asCoroutineDispatcher(),
                    iconRasterizer = { ctx, icon, sizePx ->
                        if (icon is ShortcutIcon.Monogram && icon.text == "OL") {
                            slowEntered.countDown()
                            releaseSlow.await(5, TimeUnit.SECONDS)
                        }
                        AndroidShortcuts.buildShortcutIcon(ctx, icon, sizePx)
                    },
                )
            try {
                // Start slow publish for [old].
                assertTrue(
                    androidShortcuts.setDynamic(
                        listOf(
                            Shortcut(
                                id = "old",
                                shortLabel = "Old",
                                target = ShortcutTarget.Uri("crow://old"),
                                icon = ShortcutIcon.Monogram("OL", Color.RED),
                            )
                        )
                    )
                )
                assertTrue(
                    slowEntered.await(5, TimeUnit.SECONDS),
                    "Slow rasterizer must start before superseding",
                )

                // Supersede with [new] while [old] is blocked mid-decode. [new] waits its turn
                // behind [old]; [old] then sees it was replaced and never publishes.
                assertTrue(
                    androidShortcuts.setDynamic(
                        listOf(
                            Shortcut(
                                id = "new",
                                shortLabel = "New",
                                target = ShortcutTarget.Uri("crow://new"),
                                icon = ShortcutIcon.Monogram("NW", Color.GREEN),
                            )
                        )
                    )
                )
                releaseSlow.countDown()
                androidShortcuts.awaitPendingPublish()
                assertEquals(listOf("new"), sm.dynamicShortcuts.map { it.id })
                assertNotNull(
                    ReflectionHelpers.callInstanceMethod<Icon?>(sm.dynamicShortcuts.single(), "getIcon")
                )

                // Also verify removeAll racing an in-flight slow list leaves ShortcutManager empty.
                val slowEntered2 = CountDownLatch(1)
                val releaseSlow2 = CountDownLatch(1)
                val androidShortcuts2 =
                    AndroidShortcuts(
                        process = process,
                        context = app,
                        workDispatcher = executor.asCoroutineDispatcher(),
                        iconRasterizer = { ctx, icon, sizePx ->
                            if (icon is ShortcutIcon.Monogram && icon.text == "S2") {
                                slowEntered2.countDown()
                                releaseSlow2.await(5, TimeUnit.SECONDS)
                            }
                            AndroidShortcuts.buildShortcutIcon(ctx, icon, sizePx)
                        },
                    )
                try {
                    assertTrue(
                        androidShortcuts2.setDynamic(
                            listOf(
                                Shortcut(
                                    id = "s2",
                                    shortLabel = "S2",
                                    target = ShortcutTarget.Uri("crow://s2"),
                                    icon = ShortcutIcon.Monogram("S2", Color.MAGENTA),
                                )
                            )
                        )
                    )
                    assertTrue(slowEntered2.await(5, TimeUnit.SECONDS))
                    androidShortcuts2.removeAll()
                    releaseSlow2.countDown()
                    androidShortcuts2.awaitPendingPublish()
                    assertTrue(
                        sm.dynamicShortcuts.isEmpty(),
                        "Superseded publish must not resurrect shortcuts after removeAll()",
                    )
                } finally {
                    androidShortcuts2.close()
                }
            } finally {
                androidShortcuts.close()
                executor.shutdownNow()
            }
        }
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun symbolIconPublishesFullBleedAdaptiveIconAndReusesTheCache() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        shadowOf(sm).setMaxShortcutCountPerActivity(5)

        val sym = vectorSymbol("badge", "M4,4H20V20H4Z", viewport = 24f)
        val indigo = 0xFF6366F1.toInt()
        fun badge() =
            Shortcut(
                id = "sym_badge",
                shortLabel = "Badge",
                target = ShortcutTarget.Uri("crow://badge"),
                icon = ShortcutIcon.Symbol(sym, tint = Color.WHITE, background = indigo),
            )
        // Same symbol and colors compare equal, so AppShortcuts skips a redundant push.
        assertEquals(badge(), badge())

        val shortcuts = app.processHost.shortcuts as AndroidShortcuts
        assertTrue(shortcuts.setDynamic(listOf(badge())))
        shortcuts.awaitPendingPublish()

        val published = sm.dynamicShortcuts.single()
        assertEquals("sym_badge", published.id)
        val icon =
            assertNotNull(ReflectionHelpers.callInstanceMethod<Icon?>(published, "getIcon"))
        if (Build.VERSION.SDK_INT >= 28) {
            assertEquals(Icon.TYPE_ADAPTIVE_BITMAP, icon.type)
            val bmp = ReflectionHelpers.callInstanceMethod<Bitmap>(icon, "getBitmap")
            // Background fills the bleed; the white symbol sits in the middle.
            assertEquals(indigo, bmp.getPixel(0, 0))
            assertEquals(Color.WHITE, bmp.getPixel(bmp.width / 2, bmp.height / 2))
        }

        // A second publish of the same icon is a cache hit, not a second rasterization.
        val misses = shortcuts.iconCache.missCount
        val hits = shortcuts.iconCache.hitCount
        assertTrue(shortcuts.setDynamic(listOf(badge().copy(shortLabel = "Badge 2"))))
        shortcuts.awaitPendingPublish()
        assertEquals(misses, shortcuts.iconCache.missCount)
        assertEquals(hits + 1, shortcuts.iconCache.hitCount)
        assertEquals("Badge 2", sm.dynamicShortcuts.single().shortLabel)
    }

    @Test
    fun adaptiveIconSizeFollowsDensityBetween216And324() {
        assertEquals(216, AndroidShortcuts.adaptiveIconSizePx(1.0f))
        assertEquals(216, AndroidShortcuts.adaptiveIconSizePx(2.0f))
        assertEquals(270, AndroidShortcuts.adaptiveIconSizePx(2.5f))
        assertEquals(324, AndroidShortcuts.adaptiveIconSizePx(3.0f))
        assertEquals(324, AndroidShortcuts.adaptiveIconSizePx(4.0f))
        assertFailsWith<IllegalArgumentException> { AndroidShortcuts.adaptiveIconSizePx(0f) }
        assertFailsWith<IllegalArgumentException> { AndroidShortcuts.adaptiveIconSizePx(Float.NaN) }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun centerCropFillsTheCanvasFromTheMiddleWithoutTouchingTheSource() {
        // Landscape 400x200: red side strips, green 200x200 middle.
        val landscape = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        landscape.eraseColor(Color.RED)
        Canvas(landscape).drawRect(100f, 0f, 300f, 200f, Paint().apply { color = Color.GREEN })
        val cropped = AndroidShortcuts.centerCropAdaptiveBitmap(landscape, 216)
        assertFalse(landscape.isRecycled)
        assertEquals(216, cropped.width)
        for ((x, y) in listOf(0 to 0, 215 to 0, 0 to 215, 215 to 215, 108 to 108)) {
            assertEquals(Color.GREEN, cropped.getPixel(x, y), "($x, $y)")
        }

        // Portrait 200x400: blue top and bottom, yellow middle.
        val portrait = Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888)
        portrait.eraseColor(Color.BLUE)
        Canvas(portrait).drawRect(0f, 100f, 200f, 300f, Paint().apply { color = Color.YELLOW })
        val croppedPortrait = AndroidShortcuts.centerCropAdaptiveBitmap(portrait, 216)
        assertEquals(Color.YELLOW, croppedPortrait.getPixel(0, 0))
        assertEquals(Color.YELLOW, croppedPortrait.getPixel(215, 215))
    }
}
